package com.jipix.resonance.playback

import android.app.PendingIntent
import android.content.Intent
import android.media.AudioManager
import android.os.HandlerThread
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.jipix.resonance.ResonanceApp
import com.jipix.resonance.data.media.MediaStoreScanner
import com.jipix.resonance.widget.WidgetState
import com.jipix.resonance.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The only component that owns players. Everything else — the UI, the
 * notification, Bluetooth — talks to it through a MediaController, so there is
 * exactly one source of truth for what is playing.
 *
 * "Players", because crossfade alternates between two. The session is bound to
 * one at a time and [player] is always that one; with crossfade off there is no
 * second.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private lateinit var crossfade: CrossfadeEngine

    /** The player the session is bound to. Never hold on to it: a crossfade
     * replaces it. */
    private val player: ExoPlayer get() = crossfade.active

    /** One playback thread for every player, owned here rather than by whichever
     * was built first, because either of them can be the one released. See
     * [CrossfadeEngine] for why they have to share it. */
    private val playbackThread =
        HandlerThread("Resonance:Playback", Process.THREAD_PRIORITY_AUDIO)

    private val statsListener = StatsListener()
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()

        playbackThread.start()

        crossfade = CrossfadeEngine(
            first = createPlayer(),
            scope = scope,
            createPlayer = ::createPlayer,
            gainCeiling = { currentGain },
            // "Finish the current track" means its real end, not where a fade
            // would have started.
            mayFade = {
                !(application as ResonanceApp).container.playerConnection.isAwaitingTrackEnd
            },
            onHandover = ::onCrossfadeHandover,
        )
        crossfade.start()

        player.addListener(statsListener)
        observeSettings()

        // Deliberately no publishWidgetState() here. At this point the player
        // has just been constructed and holds nothing, so publishing would
        // overwrite a perfectly good "last played" state with an empty one — and
        // since the widget's own seeding binds this service, the widget was
        // wiping itself the moment it tried to read.
        session = MediaSession.Builder(this, player)
            .setCallback(ResumptionCallback())
            .setSessionActivity(openAppIntent())
            .build()
    }

    private fun createPlayer(): ExoPlayer =
        ExoPlayer.Builder(this)
            .setRenderersFactory(
                // Software decoders would run on the CPU even when the DSP could
                // do the work; extension renderers stay off for the same reason.
                DefaultRenderersFactory(this)
                    .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setPlaybackLooper(playbackThread.looper)
            // Lets ExoPlayer hold the wake lock only while it is actually
            // rendering, instead of us holding one for the whole session.
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setHandleAudioBecomingNoisy(true)
            .setSkipSilenceEnabled(false)
            .build()

    /**
     * Follows a crossfade onto its new player. A listener would not see this as a
     * track change — each player only ever sees its own — so what
     * [StatsListener.onMediaItemTransition] does for the others is done here.
     */
    private fun onCrossfadeHandover(outgoing: ExoPlayer, incoming: ExoPlayer) {
        outgoing.removeListener(statsListener)
        incoming.addListener(statsListener)
        session?.player = incoming

        lastItemId?.let { finished ->
            val repo = (application as ResonanceApp).container.musicRepository
            scope.launch { repo.recordPlay(finished) }
        }
        onTrackChanged(incoming.currentMediaItem)
    }

    /** Everything that follows from a different track being current. */
    private fun onTrackChanged(mediaItem: MediaItem?) {
        lastItemId = mediaItem?.songId()
        applyGainForCurrentItem()
        publishWidgetState()
        rememberQueue()
    }

    /**
     * Offload and crossfade are mutually exclusive: the DSP renders one stream, and
     * a crossfade needs two. Whenever the setting flips, the renderer preference is
     * rebuilt to match.
     */
    private fun observeSettings() {
        scope.launch {
            (application as ResonanceApp).container.settingsStore.settings.collect { settings ->
                normalizeVolume = settings.normalizeVolume
                analyseOnPlay = settings.analyseOnPlay
                applyGainForCurrentItem()
                crossfade.enabled = settings.crossfade
                crossfade.fadeMs = settings.crossfadeSeconds * 1000L
                if (settings.crossfade) disableAudioOffload() else enableAudioOffload()
            }
        }
    }

    private fun disableAudioOffload() {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setAudioOffloadPreferences(
                AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                    .build()
            )
            .build()
    }

    /**
     * Hands decoding to the device's audio DSP so the CPU can idle between
     * buffer refills. This is the single biggest battery win over a player that
     * decodes on the main audio thread — with the screen off it is the difference
     * between the CPU waking hundreds of times a second and waking once every
     * few seconds.
     *
     * Requiring gapless support means the platform will refuse offload rather
     * than silently insert a gap between tracks; correctness wins over the
     * saving if a device cannot do both.
     */
    private fun enableAudioOffload() {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setAudioOffloadPreferences(
                AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                    .setIsGaplessSupportRequired(true)
                    .setIsSpeedChangeSupportRequired(false)
                    .build()
            )
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /**
     * Swiping the app away should not kill music that is still playing, but
     * leaving an idle service (and its notification) behind is exactly the kind
     * of thing that drains a battery overnight.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        session?.release()
        session = null
        crossfade.release()
        scope.cancel()
        playbackThread.quitSafely()
        super.onDestroy()
    }

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /**
     * Feeds the "most played / skipped" stats. A track counts as played once it
     * reaches the end; anything the user jumps away from early counts as a skip.
     */
    private inner class StatsListener : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val previous = lastItemId ?: return
            val repo = (application as ResonanceApp).container.musicRepository

            scope.launch {
                when {
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> repo.recordPlay(previous)
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> repo.recordSkip(previous)
                    else -> Unit
                }
            }
            onTrackChanged(mediaItem)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            publishWidgetState()
            rememberQueue()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY && lastItemId == null) {
                lastItemId = player.currentMediaItem?.songId()
            }
        }

        // Diagnostic trio for the Bluetooth<->local routing glitch — a device
        // switch that forces DefaultAudioSink to rebuild its AudioTrack would
        // show up here as a speed excursion away from 1.0 and/or a position
        // discontinuity with reason INTERNAL, rather than as anything this app's
        // own code triggers.
        override fun onPlaybackParametersChanged(
            playbackParameters: androidx.media3.common.PlaybackParameters,
        ) {
        }

    }

    private var lastItemId: Long? = null
    /**
     * Pushes the current track to any placed widget.
     *
     * Called on the events that change what a widget shows — a track change and
     * a play/pause — and on nothing else. Position deliberately never reaches
     * the widget: see WidgetState for why a home-screen progress bar is a
     * background wakeup nobody asked for.
     */
    /**
     * Stores the queue so playback can resume after the process is gone.
     *
     * Written on track changes and play/pause rather than continuously: the
     * position is a few seconds stale at worst, and a DataStore write on every
     * position tick is exactly the kind of background churn this project exists
     * to avoid.
     */
    private fun rememberQueue() {
        if (player.mediaItemCount == 0) return
        val ids = (0 until player.mediaItemCount)
            .mapNotNull { player.getMediaItemAt(it).songId() }
        if (ids.isEmpty()) return

        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        scope.launch {
            (application as ResonanceApp).container.lastQueueStore
                .save(ids, index, position)
        }
    }

    /**
     * Restores the last queue when something asks to play with nothing loaded —
     * the widget or the notification after the app has been killed.
     *
     * Without this the service starts, finds an empty player, and does nothing
     * visible, which reads as a dead button.
     */
    private inner class ResumptionCallback : MediaSession.Callback {
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            scope.launch {
                val container = (application as ResonanceApp).container
                val stored = container.lastQueueStore.load()
                if (stored == null) {
                    future.setException(UnsupportedOperationException("No queue to resume"))
                    return@launch
                }

                // Ordered by the stored queue, not by whatever order the lookup
                // returns — a playlist is its sequence.
                val byId = container.musicRepository.getSongs(stored.songIds)
                    .associateBy { it.id }
                val items = stored.songIds.mapNotNull { byId[it] }.toMediaItems()

                if (items.isEmpty()) {
                    future.setException(UnsupportedOperationException("Queue no longer resolves"))
                    return@launch
                }
                future.set(
                    MediaSession.MediaItemsWithStartPosition(
                        items,
                        stored.index.coerceIn(0, items.lastIndex),
                        stored.positionMs,
                    )
                )
            }
            return future
        }
    }

    private fun publishWidgetState() {
        val metadata = player.mediaMetadata
        scope.launch {
            WidgetState.publish(
                context = this@PlaybackService,
                title = metadata.title?.toString().orEmpty(),
                artist = metadata.artist?.toString().orEmpty(),
                artworkUri = metadata.artworkUri?.toString(),
                isPlaying = player.isPlaying,
                hasQueue = player.mediaItemCount > 0,
            )
        }
    }

    /**
     * True for the duration of [switchOutput]'s pause/switch/resume, so
     * [applyGainForCurrentItem] doesn't write player.volume out from under
     * it — the same collision that motivated locking gain changes out
     * during a crossfade, applied here for the same reason.
     */

    private var normalizeVolume: Boolean = false
    private var analyseOnPlay: Boolean = true

    /**
     * The level the current track is supposed to play at. Kept as a field
     * rather than written straight to `player.volume`, because the crossfade
     * engine owns that property while a fade is running.
     *
     * Not keeping them apart was a real bug, not a theoretical one: a fade is
     * itself a track change, and a track change is what sets the gain, so the
     * write landed in the middle of the fade-in ramp and jumped the incoming
     * track to full scale.
     * Because the write is sometimes synchronous (normalisation off) and
     * sometimes a coroutine resolving a database lookup (normalisation on),
     * it landed at a different point in the ramp every time — which is why
     * the same pair of tracks produced a different jump on each run.
     */
    private var currentGain: Float = 1f

    /**
     * Sets the level the current track should play at, deferring the actual
     * write while the crossfade engine owns the volume. The engine reads
     * [currentGain] on every ramp step, so a gain resolved mid-fade is picked
     * up as part of the ramp instead of fighting it, and its `finally` leaves
     * the player at this value.
     */
    private fun setGain(value: Float) {
        currentGain = value
        if (crossfade.isFading) return
        player.volume = value
    }
    /** Guards against queueing a second analysis for a track already in flight. */
    private val analysing = java.util.Collections.synchronizedSet(HashSet<Long>())

    /**
     * Levels the current track against [LoudnessAnalyzer.TARGET_LUFS].
     *
     * Applied through `Player.volume`, which the renderer scales at the
     * AudioTrack — not an AudioProcessor, so offload survives. That is the whole
     * reason this is a per-track gain rather than a compressor: a compressor
     * would need to see the samples.
     *
     * A track with no measurement yet plays at full scale and is queued for
     * analysis, so it is levelled from its second play onward. Measuring during
     * the first play is not possible without putting a processor in the audio
     * path, which is the trade this refuses.
     */
    private fun applyGainForCurrentItem() {
        // A gapless auto-advance landing mid-switch (see switchOutput) would
        // otherwise apply a gain change while the player is deliberately
        // paused for the route change — harmless in practice, but there is
        // no reason for the two to interleave at all.
        val songId = player.currentMediaItem?.songId()
        if (!normalizeVolume || songId == null) {
            setGain(1f)
            return
        }

        scope.launch {
            val repo = (application as ResonanceApp).container.musicRepository
            val known = repo.loudnessOf(songId)
            if (known != null) {
                setGain(LoudnessAnalyzer.gainFor(known))
                return@launch
            }

            setGain(1f)
            if (!analyseOnPlay) return@launch
            if (!analysing.add(songId)) return@launch
            try {
                val measured = LoudnessAnalyzer.analyse(
                    this@PlaybackService,
                    MediaStoreScanner.songUri(songId),
                )
                if (measured != null && measured.isFinite()) {
                    repo.storeLoudness(songId, measured)
                    // Only if it is still the track playing: the analysis
                    // outlives short tracks and skips.
                    if (player.currentMediaItem?.songId() == songId) {
                        setGain(LoudnessAnalyzer.gainFor(measured))
                    }
                }
            } finally {
                analysing.remove(songId)
            }
        }
    }
}
