package com.jipix.resonance.playback

import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import android.content.Context
import android.util.Log
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Real crossfade: the tail of the outgoing track and the head of the incoming one
 * genuinely overlap.
 *
 * The obvious design — two players alternating as "the" player — means the media
 * session has to follow whichever one is live, and Media3 binds a session to one
 * `Player` for its lifetime. So this inverts it: the session's player always owns
 * the queue and always holds the *incoming* track. A throwaway second player is
 * handed the *outgoing* track's tail and fades it out underneath.
 *
 * The consequences of that choice, stated plainly:
 * - Session, notification and queue state are correct from the first frame of the
 *   fade. Nothing has to be handed over mid-flight.
 * - The seam lands on the outgoing track (a seek into the tail), not the incoming
 *   one. That is the right place for it: the tail is already fading to silence.
 *
 * Crossfade is fundamentally incompatible with audio offload — the DSP renders one
 * stream, not two — so [PlaybackService] drops back to CPU decoding whenever this
 * is enabled. That is the battery cost, and it is why the feature is opt-in.
 *
 * ## Pause
 *
 * Two earlier attempts at mirroring `primary`'s pause state onto the tail were
 * reverted because both produced an audible cut, and the decision was written
 * down here as closed. It is reopened, because the reason it failed was *how*
 * it paused, not that it paused: stopping a stream dead at mid-volume is a
 * discontinuity, and a discontinuity is a click. Nothing about that argues for
 * leaving the outgoing track audible for up to `fadeMs` after the user has
 * pressed pause — which, at a 10 s crossfade, is a long time to keep hearing
 * music you just silenced.
 *
 * So pause ducks instead of stopping: the tail ramps to zero over
 * [PAUSE_FADE_MS] and only then stops. No discontinuity, so no click, and the
 * music is gone in a fraction of a second rather than a fraction of a minute.
 * The ramp is deliberately far shorter than any `fadeMs` the user can pick —
 * pause has to feel immediate.
 *
 * ## Who owns `primary.volume`
 *
 * This engine does, for as long as [isFading] is true, and nothing else may
 * write it in that window. Volume is also how [PlaybackService] applies
 * loudness normalisation, and its listener fires on the very
 * `seekToNextMediaItem` this class uses to advance the queue — so the gain
 * write landed in the middle of the fade-in ramp and slammed the incoming
 * track to full scale. Measured on four runs of the same pair of tracks, the
 * resulting jump was +1.6, +4.0 and +5.7 dB: same input, different result,
 * because the write landed at a different point in the ramp each time.
 *
 * The engine therefore ramps toward [gainCeiling] rather than toward 1.0, and
 * the service holds its gain back until the fade is done. The outgoing track
 * keeps whatever gain it was already playing at, captured when the fade starts.
 *
 * ## The transition glitch, and why this is a rewrite rather than another patch
 *
 * Three earlier versions of this file all captured `primary.currentPosition`
 * once, then set the tail up cold — `setMediaItem`/`prepare`/`seekTo`/`play` —
 * *at* the moment the fade was supposed to start. Every one of those calls
 * takes real wall-clock time, during which `primary` kept playing forward
 * (its volume was not zeroed until after the tail's setup). By the time the
 * tail actually became audible, the position it had been told to seek to was
 * already stale — the listener had already heard `primary` play *past* that
 * point — so the tail taking over read as the track rewinding a beat before
 * resuming. Waiting for `Player.STATE_READY` (tried in the previous version)
 * narrowed this but could not close it: readiness is about the decoder, not
 * about the captured position already being behind by the time it is used.
 *
 * This version removes the stale-position problem instead of racing it: the
 * tail is started *playing* — muted, not just prepared — during the approach
 * window, seeked once to `primary`'s position at that moment and then simply
 * left running in real time alongside it. By the time [crossfade] actually
 * needs it, the tail has been keeping pace with `primary` on its own for up
 * to [APPROACH_MS] — no seek, no cold start, nothing captured-then-stale.
 * Making it audible is just raising its volume from 0.
 *
 * ## Why the tail is seeked exactly once
 *
 * Starting the tail playing still leaves it a couple of hundred milliseconds
 * behind `primary`, because `prepare()` and the first audible sample are not
 * the same instant. A fourth version tried to close that by measuring the
 * drift repeatedly through the approach window and re-seeking. It did not
 * converge, and the log says why: the tail read 40 ms of drift 0.6 s after a
 * seek and 259 ms of drift 1.4 s after the *same* seek. A position report
 * becomes truthful when the audio sink has drained and refilled, not when the
 * decoder reports ready — so every correction was computed from a number still
 * on its way to the truth, and each one re-seeked before the last had settled.
 *
 * So the tail is seeked once, on arming, and then left alone. The handover is
 * the only place both players are genuinely reporting audible positions, so it
 * is the only place the drift is measured — and the correction it yields is
 * carried to the next fade. See [learnSeekLead].
 */
@OptIn(UnstableApi::class)
class CrossfadeEngine(
    private val context: Context,
    private val primary: ExoPlayer,
    private val scope: CoroutineScope,
    /** Told right before the queue is advanced for a fade, so the session's
     * stats listener can tell that transition apart from a real user skip. */
    private val onAdvance: () -> Unit = {},
    /** The level the *incoming* track should end up at — the loudness-
     * normalisation gain [PlaybackService] would otherwise be writing itself.
     * Read on every ramp step rather than once, so a gain that resolves from
     * the database mid-fade is picked up smoothly instead of as a jump. */
    private val gainCeiling: () -> Float = { 1f },
) {

    var enabled: Boolean = false
        set(value) {
            field = value
            // Nothing left to fade with once it is switched off — free the extra
            // decoder pipeline rather than let it sit around idle.
            if (!value) releaseTail()
        }
    var fadeMs: Long = 6_000L

    private var watchJob: Job? = null
    private var tail: ExoPlayer? = null
    private var fading = false

    /**
     * True while this engine is driving `primary.volume`. [PlaybackService]
     * checks it before writing a normalisation gain; see the class doc for
     * what happened when nothing did.
     */
    val isFading: Boolean get() = fading

    /** Set when `primary` is paused mid-fade. The ramp loop checks it every
     * step and bails out into [duckTailOut]. */
    private var pauseRequested = false

    /**
     * How far ahead of `primary` a tail seek has to aim to land level with
     * it, learned from the drift its last correction left behind. See
     * [learnSeekLead]. Survives fades on purpose — it has to: the only
     * reading worth trusting arrives at the handover, too late to help the
     * fade it came from, so every fade is corrected by the one before it.
     */
    private var seekLeadMs: Long = 0L

    /** The item [tail] is currently muted and playing in real-time sync with
     * `primary` for, so [crossfade] only has to raise its volume. Cleared
     * (and the tail paused) the moment `primary` moves on to something else
     * without a fade happening — a manual skip during the approach window,
     * for instance — so it never sits there quietly wasting battery on a
     * track nobody is fading into any more. */
    private var syncedItem: MediaItem? = null

    /**
     * Mirrors `primary`'s pause state onto the tail. Uses
     * [Player.Listener.onPlayWhenReadyChanged] rather than `onIsPlayingChanged`
     * on purpose: the latter also fires for buffering stalls and for transient
     * focus loss, neither of which is the user asking for silence.
     */
    private val primaryListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) onPrimaryResumed() else onPrimaryPaused()
        }
    }

    private fun onPrimaryPaused() {
        // DIAG CrossfadeDiag — tells a pause that landed mid-fade (which
        // should duck) apart from one that landed outside it (which should
        // just stop an armed, silent tail).
        Log.d("CrossfadeDiag", "primary paused: fading=$fading armed=${syncedItem != null}")
        if (fading) {
            // The ramp loop owns the tail right now; let it duck out rather
            // than cutting the stream from under it.
            pauseRequested = true
            return
        }
        // Armed but silent — there is nothing to duck, and no reason to keep
        // a second decoder running while the user is not listening.
        if (syncedItem != null) tail?.playWhenReady = false
    }

    private fun onPrimaryResumed() {
        pauseRequested = false
        val player = tail ?: return
        if (fading || syncedItem == null) return
        // Only re-arm if the tail is still aimed at what primary is playing;
        // otherwise the watch loop will clear it on its next pass.
        if (syncedItem != primary.currentMediaItem) return
        // Both players stopped together, so drift should be nil. The seek is
        // cheap insurance against them having stopped a beat apart, and the
        // tail is muted, so a re-buffer here costs nothing audible.
        player.seekTo(primary.currentPosition)
        player.volume = 0f
        player.playWhenReady = true
    }

    fun start() {
        if (watchJob?.isActive == true) return
        primary.addListener(primaryListener)
        watchJob = scope.launch {
            while (isActive) {
                // The sync target went stale — primary moved on (a manual
                // skip, a seek past the fade window) without a fade ever
                // happening. Stop wasting cycles on it.
                if (syncedItem != null && syncedItem != primary.currentMediaItem) {
                    tail?.playWhenReady = false
                    syncedItem = null
                }

                // Idle polling is the whole cost of having this armed, so it stays
                // coarse until a fade is actually within reach.
                if (!enabled || fading || !primary.isPlaying) {
                    delay(IDLE_POLL_MS)
                    continue
                }

                val duration = primary.duration
                val remaining = duration - primary.currentPosition
                when {
                    duration <= 0 || duration == C.TIME_UNSET -> delay(IDLE_POLL_MS)

                    // Repeat-one would fade a track into itself, and the last item
                    // has nothing to fade into.
                    !primary.hasNextMediaItem() -> delay(IDLE_POLL_MS)

                    remaining <= fadeMs -> crossfade()

                    remaining <= fadeMs + APPROACH_MS -> {
                        startSyncedTail()
                        assertTailSilent()
                        delay(APPROACH_POLL_MS)
                    }

                    else -> delay(IDLE_POLL_MS)
                }
            }
        }
    }

    fun stop() {
        primary.removeListener(primaryListener)
        watchJob?.cancel()
        watchJob = null
        releaseTail()
        fading = false
        pauseRequested = false
        // Hand volume back at the level the current track is supposed to play
        // at, not at full scale — otherwise switching crossfade off undoes
        // loudness normalisation until the next track change.
        primary.volume = gainCeiling()
    }

    /**
     * Gets the tail actually playing — muted — alongside `primary`, well
     * before the fade needs it. One seek to align it, then it just keeps
     * running in real time; see the class doc for why that matters more than
     * it sounds like it should.
     */
    private fun startSyncedTail() {
        val current = primary.currentMediaItem ?: return
        if (syncedItem == current) return
        val player = obtainTail()
        player.setMediaItem(current)
        // Start out already compensated by whatever lead was learned, so the
        // corrections below have far less to walk off.
        player.seekTo(primary.currentPosition + seekLeadMs)
        player.volume = 0f
        player.prepare()
        player.playWhenReady = true
        syncedItem = current
        // Belt and braces: once more after prepare(). See [assertTailSilent].
        player.volume = 0f
        // DIAG CrossfadeDiag — see crossfade(). Fires once per arming, not
        // per poll, because of the syncedItem guard above.
        Log.d("CrossfadeDiag", "tail armed at ${primary.currentPosition}ms")
    }

    /**
     * Keeps the tail inaudible for the whole approach window.
     *
     * The tail plays the *same* track as `primary`, from a position that
     * drifts a little from it — so if it is audible at all, what the listener
     * hears is the song doubled against itself a beat apart, for the
     * [APPROACH_MS] before the fade. That is exactly what was reported, and
     * it is the one failure mode of this design that is worse than no
     * crossfade at all.
     *
     * Setting the volume once in [startSyncedTail] is not enough to rely on.
     * It is set before `prepare()`, when the player has no audio renderer
     * yet, and a renderer created afterwards starts at full scale; whether
     * the stored value reaches it is an ExoPlayer internal this code should
     * not be betting silence on. Asserting it on every approach poll costs a
     * field read and removes the bet.
     */
    private fun assertTailSilent() {
        val player = tail ?: return
        if (player.volume == 0f) return
        // DIAG CrossfadeDiag — if this ever fires, the single set in
        // startSyncedTail() was indeed being lost.
        Log.w("CrossfadeDiag", "tail audible at ${player.volume} during approach — forcing 0")
        player.volume = 0f
    }

    private suspend fun crossfade() {
        val outgoing = primary.currentMediaItem ?: return
        fading = true
        pauseRequested = false

        // Whatever gain the outgoing track has been playing at. The tail has
        // to take over at exactly this level or the handover is a step, and a
        // step is the "subidón" this fix exists to remove.
        val outgoingLevel = primary.volume

        try {
            val secondary = obtainTail()

            // `isPlaying` is the real question — playWhenReady AND
            // STATE_READY AND nothing suppressing it. The old guard only
            // excluded STATE_IDLE, so a tail still BUFFERING counted as
            // "synced", skipped the wait below, and was handed a volume it
            // had no samples to apply it to.
            val cold = syncedItem != outgoing || !secondary.isPlaying
            if (cold) {
                // Missed the sync window — a very short track, or crossfade
                // only just switched on mid-song. Falls back to the cold-start
                // path rather than skipping the fade outright; this is the
                // rare case, not the one being optimised for.
                secondary.setMediaItem(outgoing)
                secondary.seekTo(primary.currentPosition + seekLeadMs)
                secondary.volume = 0f
                secondary.prepare()
                secondary.playWhenReady = true
            }

            // DIAG CrossfadeDiag: which path the fade took, and whether the
            // tail ever came up. Recordings show the queue advancing at
            // exactly remaining == fadeMs with no ramp at all, which is the
            // signature of the awaitReady() below returning false — but
            // whether the tail is slow, erroring or never armed is not
            // something the audio can tell us. Remove once that is answered.
            val waitStart = android.os.SystemClock.elapsedRealtime()
            val ready = secondary.awaitReady()
            Log.d(
                "CrossfadeDiag",
                "fade start: cold=$cold armed=${syncedItem != null} " +
                    "tailState=${secondary.playbackState} ready=$ready " +
                    "waited=${android.os.SystemClock.elapsedRealtime() - waitStart}ms " +
                    "tailErr=${secondary.playerError?.errorCodeName} " +
                    "outLevel=$outgoingLevel fadeMs=$fadeMs",
            )

            if (!ready) {
                // The tail never came up. Advance normally rather than mute
                // primary against silence: a plain track change is a far
                // better failure than a gap.
                onAdvance()
                primary.seekToNextMediaItem()
                return
            }

            // Only now, with the tail confirmed audible, is it safe to take
            // primary's audio away, and not in one step.
            // DIAG CrossfadeDiag — the one drift reading in the cycle that is
            // worth believing: the tail was seeked once, APPROACH_MS ago, so
            // both players are reporting audible positions rather than
            // intended ones. See [learnSeekLead].
            val drift = primary.currentPosition - secondary.currentPosition
            Log.d("CrossfadeDiag", "handover drift=${drift}ms lead=${seekLeadMs}ms")
            learnSeekLead(drift)
            spliceToTail(secondary, outgoingLevel)

            // The queue moves on immediately; only the audio lags behind. This
            // seek is a fade completing, not a skip, so the stats listener is
            // told before it fires — otherwise it reads as MEDIA_ITEM_TRANSITION_
            // REASON_SEEK and every crossfaded track gets counted as skipped.
            onAdvance()
            primary.seekToNextMediaItem()

            // primary just handed the session to a media item it may not have
            // buffered yet. This can take a moment, and that is fine now: the
            // tail is still at full level underneath, so the wait is covered.
            primary.awaitReady()

            val steps = (fadeMs / STEP_MS).toInt().coerceAtLeast(1)
            val rampStart = android.os.SystemClock.elapsedRealtime()
            var done = 0
            for (step in 1..steps) {
                if (pauseRequested) break
                val progress = step.toFloat() / steps
                primary.volume = gainCeiling() * progress
                secondary.volume = outgoingLevel * (1f - progress)
                done = step
                delay(STEP_MS)
            }

            // DIAG CrossfadeDiag — the other half of the question the "fade
            // start" line opens: a ramp that is entered is not a ramp that
            // runs. Logs how far it actually got and how long that took, so
            // a ramp cut short or running at the wrong rate is visible
            // without another recording.
            Log.d(
                "CrossfadeDiag",
                "ramp end: $done/$steps steps in " +
                    "${android.os.SystemClock.elapsedRealtime() - rampStart}ms " +
                    "paused=$pauseRequested primaryVol=${primary.volume} " +
                    "tailVol=${secondary.volume}",
            )

            if (pauseRequested) {
                duckTailOut(secondary)
                Log.d("CrossfadeDiag", "tail ducked out for pause")
            }
        } finally {
            primary.volume = gainCeiling()
            tail?.playWhenReady = false
            tail?.volume = 0f
            syncedItem = null
            fading = false
            pauseRequested = false
        }
    }

    /**
     * Updates [seekLeadMs] from the drift the fade that just started is
     * handing over on — for the *next* fade, not this one.
     *
     * The previous version corrected continuously during the approach window
     * and did not converge. Logged over four fades it read
     * `+112, +324, -291, +40` and then handed over on +259 anyway. The
     * readings were not noise, they were taken too soon: the controller
     * re-seeked every [APPROACH_POLL_MS] and measured 600 ms later, but the
     * same tail read 40 ms of drift 0.6 s after a seek and 259 ms of drift
     * 1.4 s after the same seek. A position report does not become truthful
     * when the decoder is ready; it becomes truthful when the audio sink has
     * actually drained and refilled, which takes seconds. So every correction
     * was computed from a number that was still on its way to the truth, and
     * each one seeked again before the last had settled.
     *
     * Hence: seek once, at arming, and never again. [APPROACH_MS] is long
     * enough that by the handover the single seek is thoroughly settled, which
     * makes the drift read there the only measurement in the whole cycle worth
     * believing. One clean sample per fade beats six dirty ones, even though
     * it means the correction lands a track late.
     *
     * The correction is applied in full rather than damped, which is the
     * opposite of what caution suggests and is what the measurements ask for.
     * Five fades of one clean sample each gave leads of 0, 101, 265, 248, 309
     * against drifts of +202, +329, -35, +123, +126: a correlation of -0.64
     * and a slope near -0.66, so a millisecond of lead buys about two thirds
     * of a millisecond of correction. With a gain below one, a full step
     * leaves roughly a third of the error and converges without overshoot,
     * while halving the step leaves two thirds and takes three times as long
     * to get anywhere. Damping here does not buy safety, it buys delay — and
     * the delay is measured in whole tracks, since there is one sample per
     * fade.
     *
     * What a global lead cannot fix is the spread in where the target sits.
     * Implied by those same five fades it ranged from about 200 ms to 435 ms,
     * which is not drift in the measurement but a real difference between
     * tracks — different sample rates and codecs put different amounts of
     * audio in flight. So this converges to something that is right on
     * average and up to ~100 ms wrong on any given pair. Closing that would
     * mean correcting inside the fade rather than across fades, which is a
     * larger change and only worth making if ~100 ms still reads as a
     * repetition.
     */
    private fun learnSeekLead(drift: Long) {
        if (kotlin.math.abs(drift) <= SYNC_TOLERANCE_MS) return
        seekLeadMs = (seekLeadMs + drift).coerceIn(0L, MAX_SEEK_LEAD_MS)
        // DIAG CrossfadeDiag — the learning curve, one line per fade. The
        // lead should settle and the drift should shrink with it; a lead that
        // keeps climbing against a flat drift means the seek is not the lever.
        Log.d("CrossfadeDiag", "lead -> ${seekLeadMs}ms")
    }

    /**
     * Hands the outgoing track from `primary` to the tail over
     * [SPLICE_MS] instead of in one step.
     *
     * Even aligned, the two players are not sample-accurate with each other,
     * and a hard swap between two copies of the same audio is a splice —
     * which is heard as a click or a knock however small the offset is. A
     * short cross-ramp turns the splice into a blend, the same thing an
     * editor does to hide a cut.
     *
     * Equal power rather than linear: both sides are the *same material*, so
     * they sum coherently, and a linear pair would sag through the middle.
     */
    private suspend fun spliceToTail(secondary: ExoPlayer, level: Float) {
        val steps = (SPLICE_MS / SPLICE_STEP_MS).toInt().coerceAtLeast(1)
        for (step in 1..steps) {
            val progress = step.toFloat() / steps * (Math.PI.toFloat() / 2f)
            secondary.volume = level * kotlin.math.sin(progress)
            primary.volume = level * kotlin.math.cos(progress)
            delay(SPLICE_STEP_MS)
        }
        secondary.volume = level
        primary.volume = 0f
    }

    /**
     * Takes the tail to silence fast enough that pause feels immediate, but
     * as a ramp rather than a cut — see the class doc on why the two previous
     * pause-mirroring attempts clicked.
     */
    private suspend fun duckTailOut(player: ExoPlayer) {
        val from = player.volume
        val steps = (PAUSE_FADE_MS / PAUSE_STEP_MS).toInt().coerceAtLeast(1)
        for (step in 1..steps) {
            player.volume = from * (1f - step.toFloat() / steps)
            delay(PAUSE_STEP_MS)
        }
        player.volume = 0f
        player.playWhenReady = false
    }

    /** Suspends until this player reaches [Player.STATE_READY], returning
     * whether it got there before [timeoutMs] — so a stuck player cannot hang
     * the fade, and the caller can tell that it was stuck. */
    private suspend fun ExoPlayer.awaitReady(timeoutMs: Long = 1_200L): Boolean {
        if (playbackState == Player.STATE_READY) return true
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val listener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            removeListener(this)
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                }
                addListener(listener)
                continuation.invokeOnCancellation { removeListener(listener) }
            }
        } != null
    }

    private fun obtainTail(): ExoPlayer {
        tail?.let { return it }

        val player = ExoPlayer.Builder(context)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                // The primary player already holds focus. Asking for it again
                // would duck or stop the very stream we are fading against.
                /* handleAudioFocus = */ false,
            )
            .build()

        // Two offloaded streams are not a thing; ask for software rendering so the
        // request cannot be silently refused mid-fade.
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setAudioOffloadPreferences(
                AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                    .build()
            )
            .build()

        // DIAG CrossfadeDiag — a tail that fails to open looks, from the
        // audio alone, exactly like a tail that is merely slow. This is the
        // only way to tell those apart. See crossfade().
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // DIAG CrossfadeDiag
                Log.e("CrossfadeDiag", "tail error: ${error.errorCodeName}", error)
            }

            /**
             * The earliest point the audio renderer certainly exists, and so
             * the earliest the volume can certainly be made to stick. Catches
             * the window between `prepare()` and the next approach poll that
             * [assertTailSilent] would otherwise leave audible.
             */
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && !fading) player.volume = 0f
            }
        })

        tail = player
        return player
    }

    private fun releaseTail() {
        tail?.release()
        tail = null
        syncedItem = null
    }

    private companion object {
        const val IDLE_POLL_MS = 1_000L
        /**
         * How long before the fade the tail starts playing muted in sync.
         *
         * Has to stay comfortably larger than [IDLE_POLL_MS]: the window is
         * entered on an idle poll, so in the worst case almost a full
         * [IDLE_POLL_MS] of it is already gone before the tail is armed. At
         * the old 2 s that left as little as ~1 s to open a file, buffer and
         * start rendering, which is not always enough — and falling short
         * meant falling into the cold-start path at the exact moment there
         * was no time for it.
         *
         * It is now far longer than buffering needs, because its job changed:
         * the tail is seeked once on arming and the handover reading has to be
         * taken long enough afterwards to be true. See [learnSeekLead]. The
         * cost is a second decoder running muted for this long before every
         * transition — which is real, but crossfade has already given up audio
         * offload by the time this code runs, so it is the smaller half of a
         * bill that is being paid anyway.
         */
        const val APPROACH_MS = 10_000L

        /** Only [assertTailSilent] runs on this now, so it no longer has to be
         * fast enough to steer a control loop. */
        const val APPROACH_POLL_MS = 250L
        const val STEP_MS = 50L

        /** Pause has to feel immediate, so this is short on purpose and is
         * never scaled by `fadeMs` — a 10 s crossfade still pauses in 300 ms. */
        const val PAUSE_FADE_MS = 300L
        const val PAUSE_STEP_MS = 20L

        /** How far the tail may sit from `primary` before [learnSeekLead]
         * bothers to correct. Below this the splice ramp hides what is left. */
        const val SYNC_TOLERANCE_MS = 30L

        /** Ceiling on the learned lead. Still far tighter than the 1.5 s it
         * started at — a tail seeked that far off is worse than one seeked not
         * at all — but no longer tight enough to bind: the lead has to be able
         * to reach the target divided by the loop gain, and measured targets
         * already reach ~435 ms against a gain near two thirds. */
        const val MAX_SEEK_LEAD_MS = 900L

        /** The cross-ramp that hides the handover splice. Long enough to
         * blend, short enough that the two copies of the same track are never
         * both loud for long enough to sound doubled. */
        const val SPLICE_MS = 120L
        const val SPLICE_STEP_MS = 10L
    }
}
