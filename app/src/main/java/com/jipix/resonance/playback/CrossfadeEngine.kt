package com.jipix.resonance.playback

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.PlayerTransferState
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Crossfade with two equal players that take turns.
 *
 * [active] is the player the media session is bound to. Shortly before its track
 * ends, the queue is copied to a second player — [standby] — parked at the start
 * of the next track, buffered and paused. When the fade is due, the standby
 * starts playing and *becomes* the active player, and the old one plays its own
 * track out underneath, fading, until it is retired and becomes the standby.
 *
 * What makes this work is that **no track ever changes player**. Each one is
 * played by a single `ExoPlayer` from start to finish, so there is never a moment
 * where two copies of the same audio have to line up.
 *
 * ## Why it is not the other way round any more
 *
 * This class used to keep the session on one player for good, on the belief that
 * Media3 binds a session to one `Player` for its lifetime. It does not:
 * `MediaSession.setPlayer` exists for exactly this. The workaround for that
 * imaginary limit was to hand the *outgoing* track to a throwaway second player
 * mid-song, which meant playing the same audio twice and trying to align the two
 * copies. They never lined up closer than about a hundred milliseconds, which is
 * heard as a beat of the song repeating at the seam. No amount of tuning the
 * alignment fixes a design that needs it.
 *
 * ## Audio focus
 *
 * Every `ExoPlayer` that handles focus requests its own, and the platform tells
 * the previous holder it lost it — permanently — even inside the same app. Left
 * alone, starting the incoming player would stop the outgoing one dead. So the
 * outgoing player gives focus up *before* the incoming one asks. That order is
 * only guaranteed because both share a playback looper: focus is handled on that
 * thread, not on this one. See `PlaybackService.createPlayer`.
 *
 * ## Interruptions
 *
 * Pausing, skipping, losing focus or emptying the queue mid-fade all end the fade
 * the same way: the outgoing track ducks to silence over [DUCK_MS] and is gone.
 * A ramp rather than a stop, because cutting a stream at mid-volume is a
 * discontinuity and a discontinuity is a click; and a fixed short one rather than
 * the rest of the fade, because pause has to feel immediate whatever [fadeMs] is.
 *
 * ## Cost
 *
 * Two simultaneous streams rule out audio offload, so [PlaybackService] turns it
 * off whenever this is enabled. That is the battery price and why the feature is
 * opt-in. The second decoder only runs for the fade itself, and nothing here
 * polls: the loop sleeps until the fade is due or until the player reports
 * something that changes when that is.
 */
@OptIn(UnstableApi::class)
class CrossfadeEngine(
    first: ExoPlayer,
    private val scope: CoroutineScope,
    /** Builds the second player. Must configure it exactly like [first] and put
     * it on the same playback looper; see the class doc on audio focus. */
    private val createPlayer: () -> ExoPlayer,
    /** The level the active track should play at — the loudness-normalisation
     * gain. Read on every ramp step rather than once, so a gain that resolves
     * from the database mid-fade is folded into the ramp. */
    private val gainCeiling: () -> Float,
    /** Asked when a fade is due. False lets the track play to its real end. */
    private val mayFade: () -> Boolean,
    /** Told the instant [active] changes, before the ramp starts, so the session
     * and its listeners can follow. */
    private val onHandover: (outgoing: ExoPlayer, incoming: ExoPlayer) -> Unit,
) {

    /** The player the session is bound to. */
    var active: ExoPlayer = first
        private set

    var enabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                // A fade in flight ducks out on its own and cleans up after
                // itself; otherwise there is nothing left to fade with.
                interrupted = true
                if (!isFading) releaseStandby()
            }
            wake()
        }

    var fadeMs: Long = 6_000L
        set(value) {
            field = value
            wake()
        }

    /**
     * True while this engine is driving `active.volume`. [PlaybackService] checks
     * it before writing a normalisation gain: its listener fires on the same track
     * change the fade is built around, and the two used to fight over the ramp.
     */
    var isFading = false
        private set

    private var standby: ExoPlayer? = null

    /** What [standby] is parked on, null when it is empty. */
    private var armed: Arming? = null

    private data class Arming(val index: Int, val queueVersion: Int)

    /** Bumped whenever the queue, repeat mode or shuffle changes, so a standby
     * holding an outdated copy is recognised and refilled. */
    private var queueVersion = 0
    private var queueChangedAt = 0L

    private var interrupted = false
    private var released = false
    private var loop: Job? = null
    private val wakeUps = Channel<Unit>(Channel.CONFLATED)

    private fun wake() {
        wakeUps.trySend(Unit)
    }

    private val activeListener = object : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            // SOURCE_UPDATE only means a duration was filled in.
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) onQueueChanged()
        }

        override fun onRepeatModeChanged(repeatMode: Int) = onQueueChanged()

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = onQueueChanged()

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            interrupted = true
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) interrupted = true
        }

        // A phone call or another app: playWhenReady stays true, but the player
        // is silent and the outgoing one, which no longer listens for focus, must
        // not be left playing over it.
        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                interrupted = true
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                interrupted = true
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            // Not every event: a volume ramp alone would wake this 20 times a second.
            if (events.containsAny(*SCHEDULE_EVENTS)) wake()
        }
    }

    private val standbyListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) = wake()

        override fun onPlayerError(error: PlaybackException) {
            // DIAG CrossfadeDiag — the active player will hit the same file when
            // it gets there and report it through the session.
            Log.w("CrossfadeDiag", "standby failed: ${error.errorCodeName}")
            wake()
        }
    }

    private fun onQueueChanged() {
        queueVersion++
        queueChangedAt = SystemClock.elapsedRealtime()
    }

    fun start() {
        if (loop?.isActive == true) return
        active.addListener(activeListener)
        // Plain Main, not Main.immediate: a wake-up is sent from inside a player
        // callback, and swapping players from there would be re-entrant.
        loop = scope.launch(Dispatchers.Main) {
            while (isActive) {
                val sleepMs = advance()
                if (sleepMs == null) {
                    wakeUps.receive()
                } else {
                    withTimeoutOrNull(sleepMs.coerceAtLeast(1L)) { wakeUps.receive() }
                }
            }
        }
    }

    /** Stops everything and releases both players. */
    fun release() {
        released = true
        loop?.cancel()
        loop = null
        releaseStandby()
        active.removeListener(activeListener)
        active.release()
    }

    /**
     * Does whatever is due and returns how long until something else might be, or
     * null when only a player event can change that.
     */
    private suspend fun advance(): Long? {
        if (!enabled || !active.isPlaying) return null

        val next = nextIndex()
        val duration = active.duration
        if (next == null || duration == C.TIME_UNSET) {
            disarm()
            return null
        }

        val fade = fadeLength(duration, active.getMediaItemAt(next))
        if (fade < MIN_FADE_MS) {
            disarm()
            return null
        }

        val untilFade = duration - active.currentPosition - fade
        if (untilFade > ARM_AHEAD_MS) {
            // Also the way back out: seeking away from the end lands here.
            disarm()
            return untilFade - ARM_AHEAD_MS
        }

        if (armed != Arming(next, queueVersion)) {
            // Copying the queue once per step of a drag would be wasteful, so an
            // edit gets a moment to settle — unless there is no moment left.
            val settling = QUEUE_SETTLE_MS - (SystemClock.elapsedRealtime() - queueChangedAt)
            if (untilFade > 0 && settling > 0) return minOf(untilFade, settling)
            arm(next)
        }
        if (untilFade > 0) return untilFade

        val remaining = duration - active.currentPosition
        val incoming = standby
        // Every way of not fading ends in the same place: the active player
        // reaches the end of the track and moves on by itself, gaplessly.
        if (incoming == null || remaining < MIN_FADE_MS || !mayFade()) return null
        if (incoming.playbackState != Player.STATE_READY) return null

        crossfade(incoming, minOf(fade, remaining))
        return 0L
    }

    /** The queue index to fade into, or null when there is nothing to fade into. */
    private fun nextIndex(): Int? {
        // Asked explicitly because nextMediaItemIndex answers as if repeat-one
        // were off: it is what the "next" button would do.
        if (active.repeatMode == Player.REPEAT_MODE_ONE) return null
        return active.nextMediaItemIndex
            .takeIf { it != C.INDEX_UNSET && it != active.currentMediaItemIndex }
    }

    /** [fadeMs], shortened so that neither track spends more than half its length
     * fading — otherwise a short interlude would still be coming in when it had to
     * start going out. */
    private fun fadeLength(duration: Long, next: MediaItem): Long {
        val nextDuration = next.mediaMetadata.extras?.getLong(EXTRA_DURATION) ?: 0L
        val shortest = if (nextDuration > 0) minOf(duration, nextDuration) else duration
        return minOf(fadeMs, shortest / 2)
    }

    /** Parks the standby at the start of queue item [index], buffered and paused. */
    private fun arm(index: Int) {
        val startedAt = SystemClock.elapsedRealtime()
        val player = standby ?: createPlayer().also {
            it.addListener(standbyListener)
            standby = it
        }
        PlayerTransferState.builderFromPlayer(active)
            .setPlayWhenReady(false)
            .setCurrentMediaItemIndex(index)
            .setCurrentPosition(0L)
            .build()
            .setToPlayer(player)
        // Not part of the transfer state. Without it the incoming player would
        // shuffle afresh, and the queue would change order at every fade.
        player.setShuffleOrder(active.shuffleOrder)
        player.setAudioAttributes(active.audioAttributes, /* handleAudioFocus = */ true)
        player.pauseAtEndOfMediaItems = false
        player.volume = 0f
        player.prepare()
        armed = Arming(index, queueVersion)
        Log.d(
            "CrossfadeDiag",
            "armed: index=$index items=${player.mediaItemCount} " +
                "took=${SystemClock.elapsedRealtime() - startedAt}ms",
        )
    }

    private suspend fun crossfade(incoming: ExoPlayer, lengthMs: Long) {
        val outgoing = active
        val outgoingLevel = outgoing.volume
        isFading = true
        interrupted = false
        try {
            handOver(outgoing, incoming)

            val startedAt = SystemClock.elapsedRealtime()
            var progress = 0f
            while (!interrupted && progress < 1f) {
                incoming.volume = gainCeiling() * progress
                outgoing.volume = outgoingLevel * (1f - progress)
                delay(STEP_MS)
                // From the clock, not from counting steps: late steps would
                // otherwise stretch the fade past the end of the outgoing track.
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                progress = (elapsed.toFloat() / lengthMs).coerceAtMost(1f)
            }

            Log.d(
                "CrossfadeDiag",
                "fade end: progress=$progress of ${lengthMs}ms interrupted=$interrupted " +
                    "in=${incoming.currentPosition}ms out=${outgoing.currentPosition}ms",
            )
            if (interrupted) {
                // After a skip the new track is already sounding and belongs at
                // full level now. After a pause, raising it would be heard in
                // whatever the output has not finished playing.
                if (incoming.isPlaying) incoming.volume = gainCeiling()
                duckOut(outgoing)
            }
        } finally {
            isFading = false
            if (!released) {
                incoming.volume = gainCeiling()
                retire(outgoing)
                if (!enabled) releaseStandby()
            }
        }
    }

    /** Starts [incoming] and makes it the active player, leaving [outgoing] to
     * finish the track it is on and nothing else. */
    private fun handOver(outgoing: ExoPlayer, incoming: ExoPlayer) {
        outgoing.removeListener(activeListener)
        outgoing.pauseAtEndOfMediaItems = true
        // Before incoming.play(), never after. See the class doc.
        outgoing.setAudioAttributes(outgoing.audioAttributes, /* handleAudioFocus = */ false)

        incoming.removeListener(standbyListener)
        incoming.addListener(activeListener)
        // Playing before the session sees it: if the session ever saw a paused
        // player here, the service could drop out of the foreground, and Android 17
        // does not let it back in from the background with audio rights.
        incoming.play()

        active = incoming
        standby = outgoing
        armed = null
        onHandover(outgoing, incoming)
        Log.d(
            "CrossfadeDiag",
            "handover: index=${incoming.currentMediaItemIndex} playing=${incoming.isPlaying} " +
                "outRemaining=${outgoing.duration - outgoing.currentPosition}ms",
        )
    }

    private suspend fun duckOut(player: ExoPlayer) {
        val from = player.volume
        val steps = (DUCK_MS / DUCK_STEP_MS).toInt()
        for (step in 1..steps) {
            player.volume = from * (1f - step.toFloat() / steps)
            delay(DUCK_STEP_MS)
        }
    }

    /** Empties the outgoing player, freeing its decoder, and keeps the instance as
     * the next standby. */
    private fun retire(player: ExoPlayer) {
        player.volume = 0f
        player.stop()
        player.clearMediaItems()
        player.addListener(standbyListener)
    }

    private fun disarm() {
        if (armed == null) return
        armed = null
        standby?.stop()
        standby?.clearMediaItems()
    }

    private fun releaseStandby() {
        armed = null
        standby?.release()
        standby = null
    }

    private companion object {
        /** How long before a fade the next track is buffered. Local files are ready
         * in well under a second; the rest is margin for slow storage. */
        const val ARM_AHEAD_MS = 4_000L

        /** Below this a fade is not one, and a plain gapless change sounds better. */
        const val MIN_FADE_MS = 500L

        const val QUEUE_SETTLE_MS = 300L
        const val STEP_MS = 50L
        const val DUCK_MS = 300L
        const val DUCK_STEP_MS = 20L

        /** The events that can move the moment the next fade is due. */
        val SCHEDULE_EVENTS = intArrayOf(
            Player.EVENT_IS_PLAYING_CHANGED,
            Player.EVENT_MEDIA_ITEM_TRANSITION,
            Player.EVENT_POSITION_DISCONTINUITY,
            Player.EVENT_TIMELINE_CHANGED,
            Player.EVENT_REPEAT_MODE_CHANGED,
            Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
            Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
        )
    }
}
