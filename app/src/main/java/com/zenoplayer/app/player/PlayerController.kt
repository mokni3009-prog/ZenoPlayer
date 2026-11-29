package com.zenoplayer.app.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.PowerManager
import android.view.SurfaceView
import com.zenoplayer.app.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * PlayerController — the single brain of playback (plan §3, §4, §7, §9, §10).
 *
 * Golden rule, enforced by construction: ONE engine active at a time.
 * The other engine is always fully Released. One Surface, one
 * AudioFocus, one WakeLock, one MediaSession, one notification — all
 * owned here, never by an engine. The UI only ever sees the unified
 * state; it never knows which engine is running.
 *
 * Switching (plan §7): snapshot -> stop notification to "switching" ->
 * Stop + full Release of the old engine -> confirmed release -> init
 * the new engine with the same snapshot -> resume (VOD from the same
 * second, live from the live edge). At most one switch per item; after
 * that, an honest error message.
 */
class PlayerController(private val context: Context) {

    sealed class UiEvent {
        data class Toast(val text: String) : UiEvent()
        data class Error(val text: String) : UiEvent()
        object RequestNextEpisode : UiEvent()
        object Ended : UiEvent()
        data class EngineChanged(val engine: EngineId) : UiEvent()
        data class SkipNotice(val text: String) : UiEvent()
    }

    data class UiState(
        val engineState: EngineState = EngineState.Idle,
        val engine: EngineId = EngineId.EXO,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val bufferedMs: Long = 0L,
        val speed: Float = 1f,
        val volume: Float = 1f,
        val audioTracks: List<TrackInfo> = emptyList(),
        val subtitleTracks: List<TrackInfo> = emptyList(),
        val audioTrackId: String? = null,
        val subtitleTrackId: String? = null,
        val videoWidth: Int = 0,
        val videoHeight: Int = 0,
        val isLive: Boolean = false,
        val title: String = ""
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<UiEvent> = _events

    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager =
        context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mediaSession: MediaSession? = null

    val stability = StabilityManager(context)

    private var engine: IPlayerEngine? = null
    private var currentEngineId: EngineId = EngineId.EXO
    private var currentSource: PlaySource? = null
    private var snapshot = PlaybackSnapshot()
    private var surfaceView: SurfaceView? = null
    private var skip: SkipManager.SkipPoints? = null
    private var introSkipped = false
    private var outroHandled = false
    private var switchedOnce = false
    private val failedPairs = mutableSetOf<Pair<String, EngineId>>()
    private var prepareTimeoutJob: kotlinx.coroutines.Job? = null
    private var eventJob: kotlinx.coroutines.Job? = null
    private var stateJob: kotlinx.coroutines.Job? = null
    private var freezeCheckDone = false

    var onRequestNextEpisode: (() -> Unit)? = null
    var onEnded: (() -> Unit)? = null

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    fun attachSurface(view: SurfaceView?) {
        surfaceView = view
        engine?.attachSurface(view)
    }

    fun play(source: PlaySource, startPositionMs: Long = 0L) {
        val mode = when (Prefs.defaultEngine) {
            "vlc" -> EngineRouter.Mode.VLC_ONLY
            "exo" -> EngineRouter.Mode.EXO_ONLY
            else -> EngineRouter.Mode.AUTO
        }
        val first = stability.stickyEngine
            ?: EngineRouter.firstEngine(source, mode, EngineId.EXO)
        currentSource = source
        snapshot = PlaybackSnapshot(
            positionMs = startPositionMs,
            wasPlaying = true,
            speed = Prefs.playbackSpeed,
            volume = currentVolumeFraction(),
            audioLanguage = snapshot.audioLanguage,
            subtitleLanguage = snapshot.subtitleLanguage
        )
        skip = SkipManager.computeSkip(source)
        introSkipped = false
        outroHandled = false
        switchedOnce = false
        freezeCheckDone = false
        stability.resetRetries()
        _uiState.value = _uiState.value.copy(
            title = source.title, isLive = source.isLive, engine = first,
            durationMs = 0L, positionMs = startPositionMs
        )
        startEngine(first, source, startPositionMs)
        ensureMediaSession()
        requestAudioFocus()
        acquireWakeLock()
        stability.startWatchdog(
            isPlaying = { engine?.isPlaying() == true },
            positionMs = { engine?.currentPositionMs() ?: 0L }
        ) { onFreeze() }
    }

    private fun createEngine(id: EngineId): IPlayerEngine {
        return when (id) {
            EngineId.EXO -> ExoEngine(context)
            EngineId.VLC -> VlcEngine(context)
        }
    }

    private fun startEngine(id: EngineId, source: PlaySource, positionMs: Long) {
        releaseCurrentEngine()
        currentEngineId = id
        val eng = createEngine(id)
        engine = eng
        eng.setQualityPolicy(QualityPolicy())
        eng.attachSurface(surfaceView)
        eng.setSpeed(snapshot.speed)
        eng.setVolume(snapshot.volume)
        _uiState.value = _uiState.value.copy(engine = id)
        _events.tryEmit(UiEvent.EngineChanged(id))
        eng.prepare(source, positionMs)
        observeEngine(eng)
        armPrepareTimeout(source, id)
    }

    private fun observeEngine(eng: IPlayerEngine) {
        eventJob?.cancel()
        stateJob?.cancel()
        eventJob = scope.launch {
            eng.events.collect { ev ->
                when (ev) {
                    is EngineEvent.Position -> {
                        _uiState.value = _uiState.value.copy(
                            positionMs = ev.positionMs,
                            durationMs = ev.durationMs
                        )
                        checkAutoSkip(ev.positionMs)
                    }
                    is EngineEvent.Buffered -> {
                        _uiState.value = _uiState.value.copy(bufferedMs = ev.bufferedMs)
                    }
                    is EngineEvent.TracksChanged -> {
                        _uiState.value = _uiState.value.copy(
                            audioTracks = ev.audio, subtitleTracks = ev.subtitles
                        )
                        restoreTrackSelection()
                    }
                    is EngineEvent.VideoSize -> {
                        _uiState.value = _uiState.value.copy(
                            videoWidth = ev.width, videoHeight = ev.height
                        )
                    }
                    is EngineEvent.Error -> onEngineError(ev.error, ev.message)
                    is EngineEvent.Stalled -> onEngineError(PlaybackError.NETWORK, "Stalled")
                }
            }
        }
        scope.launch {
            eng.state.collect { st ->
                _uiState.value = _uiState.value.copy(engineState = st)
                if (st is EngineState.Error) onEngineError(st.error, st.message)
                if (st is EngineState.Ended) onPlaybackEnded()
            }
        }.also { stateJob = it }
    }

    private fun armPrepareTimeout(source: PlaySource, id: EngineId) {
        prepareTimeoutJob?.cancel()
        prepareTimeoutJob = scope.launch {
            delay(StabilityManager.PREPARE_TIMEOUT_MS)
            // Still preparing after the timeout = frozen engine (§7).
            if (_uiState.value.engineState is EngineState.Preparing) {
                onEngineError(PlaybackError.ENGINE_CRASH, "Prepare timeout")
            }
        }
    }

    // ------------------------------------------------------------------
    // Auto intro/outro skip + auto next episode (prototype §8.6)
    // ------------------------------------------------------------------

    private fun checkAutoSkip(positionMs: Long) {
        val s = skip ?: return
        val source = currentSource ?: return
        if (!introSkipped && Prefs.skipIntro && SkipManager.inIntro(positionMs, s)) {
            val end = s.introEndMs ?: return
            introSkipped = true
            engine?.seekTo(end)
            _events.tryEmit(
                UiEvent.SkipNotice(
                    if (s.fromChapters) context.getString(
                        com.zenoplayer.app.R.string.intro_skipped
                    ) else context.getString(
                        com.zenoplayer.app.R.string.intro_skipped_source
                    )
                )
            )
        }
        if (!outroHandled && Prefs.skipOutro && SkipManager.inOutro(positionMs, s)) {
            outroHandled = true
            if (source.seriesId != null && Prefs.autoNextEpisode) {
                _events.tryEmit(
                    UiEvent.SkipNotice(
                        context.getString(com.zenoplayer.app.R.string.outro_next_auto)
                    )
                )
                scope.launch {
                    delay(1500)
                    onRequestNextEpisode?.invoke()
                    _events.tryEmit(UiEvent.RequestNextEpisode)
                }
            } else {
                _events.tryEmit(
                    UiEvent.SkipNotice(
                        if (s.fromChapters) context.getString(
                            com.zenoplayer.app.R.string.outro_skipped
                        ) else context.getString(
                            com.zenoplayer.app.R.string.outro_skipped_source
                        )
                    )
                )
                engine?.seekTo(engine?.durationMs() ?: positionMs)
            }
        }
    }

    private fun onPlaybackEnded() {
        val source = currentSource
        if (source?.seriesId != null && Prefs.autoNextEpisode) {
            _events.tryEmit(
                UiEvent.SkipNotice(
                    context.getString(com.zenoplayer.app.R.string.episode_done_next)
                )
            )
            scope.launch {
                delay(1200)
                onRequestNextEpisode?.invoke()
                _events.tryEmit(UiEvent.RequestNextEpisode)
            }
        } else {
            onEnded?.invoke()
            _events.tryEmit(UiEvent.Ended)
        }
    }

    // ------------------------------------------------------------------
    // Errors, fallback, recovery (plan §7, §16)
    // ------------------------------------------------------------------

    private fun onFreeze() {
        if (freezeCheckDone) return
        freezeCheckDone = true
        onEngineError(PlaybackError.ENGINE_CRASH, "Playback frozen (watchdog)")
    }

    private fun onEngineError(error: PlaybackError, message: String) {
        val source = currentSource ?: return
        when (error) {
            PlaybackError.NETWORK -> {
                // Layer 1: silent retry on the same engine (§16).
                if (stability.noteSilentRetry()) {
                    scope.launch {
                        delay(stability.backoffMs())
                        engine?.prepare(source, engine?.currentPositionMs() ?: 0L)
                    }
                    return
                }
            }
            PlaybackError.SOURCE_NOT_FOUND -> {
                stop()
                _events.tryEmit(
                    UiEvent.Error(context.getString(com.zenoplayer.app.R.string.error_play))
                )
                return
            }
            PlaybackError.DRM -> {
                stop()
                _events.tryEmit(
                    UiEvent.Error(context.getString(com.zenoplayer.app.R.string.error_play))
                )
                return
            }
            else -> { /* fall through to the engine switch */ }
        }
        // Layer 3: switch engine once (§7). Session blacklist: a failed
        // (item, engine) pair is never retried in this session.
        val pair = source.id to currentEngineId
        if (!switchedOnce && pair !in failedPairs) {
            failedPairs += pair
            switchedOnce = true
            val next = EngineRouter.nextEngine(currentEngineId)
            if (next != null) {
                snapshot = snapshot.copy(
                    positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
                    wasPlaying = true
                )
                stability.markEngineWin(next)
                startEngine(next, source, snapshot.positionMs)
                return
            }
        }
        // Both engines tried — honest error, no infinite loop.
        stop()
        _events.tryEmit(
            UiEvent.Error(context.getString(com.zenoplayer.app.R.string.error_play))
        )
    }

    private fun restoreTrackSelection() {
        val audioLang = snapshot.audioLanguage ?: return
        val match = _uiState.value.audioTracks.firstOrNull { it.language == audioLang }
        match?.let { engine?.selectAudioTrack(it.id) }
        val subLang = snapshot.subtitleLanguage ?: return
        val sub = _uiState.value.subtitleTracks.firstOrNull { it.language == subLang }
        sub?.let { engine?.selectSubtitleTrack(it.id) }
    }

    // ------------------------------------------------------------------
    // Transport (called by the UI and by MediaSession callbacks)
    // ------------------------------------------------------------------

    fun togglePlayPause() {
        if (engine?.isPlaying() == true) pause() else playResume()
    }

    fun playResume() {
        engine?.play()
        requestAudioFocus()
        acquireWakeLock()
    }

    fun pause() {
        snapshot = snapshot.copy(
            positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
            wasPlaying = false
        )
        engine?.pause()
    }

    fun seekTo(positionMs: Long) {
        engine?.seekTo(positionMs)
        introSkipped = true // manual seek cancels the intro jump
    }

    fun seekBy(deltaMs: Long) {
        val pos = (engine?.currentPositionMs() ?: 0L) + deltaMs
        seekTo(pos.coerceAtLeast(0L))
    }

    fun setSpeed(speed: Float) {
        Prefs.playbackSpeed = speed
        snapshot = snapshot.copy(speed = speed)
        engine?.setSpeed(speed)
        _uiState.value = _uiState.value.copy(speed = speed)
    }

    /**
     * Volume 0..2.0 (0..200%). Same rule as Zeno Play: 0..100% moves the
     * device STREAM_MUSIC volume; 100..200% keeps the device at max and
     * adds the extra gain inside the app (ExoPlayer gain stage / VLC
     * 200% volume). The slider therefore moves the device volume and
     * the device buttons move the slider (two-way sync).
     */
    fun setVolumeFraction(fraction: Float) {
        val f = fraction.coerceIn(0f, 2f)
        snapshot = snapshot.copy(volume = f)
        engine?.setVolume(f)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC, (minOf(f, 1f) * max.toFloat()).toInt(), 0
        )
        _uiState.value = _uiState.value.copy(volume = f)
    }

    fun currentVolumeFraction(): Float {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return 1f
        return audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max.toFloat()
    }

    fun selectAudioTrack(id: String?) {
        engine?.selectAudioTrack(id)
        val lang = _uiState.value.audioTracks.firstOrNull { it.id == id }?.language
        snapshot = snapshot.copy(audioTrackId = id, audioLanguage = lang)
        _uiState.value = _uiState.value.copy(audioTrackId = id)
    }

    fun selectSubtitleTrack(id: String?) {
        engine?.selectSubtitleTrack(id)
        val lang = _uiState.value.subtitleTracks.firstOrNull { it.id == id }?.language
        snapshot = snapshot.copy(subtitleTrackId = id, subtitleLanguage = lang)
        _uiState.value = _uiState.value.copy(subtitleTrackId = id)
    }

    fun switchEngine(id: EngineId) {
        val source = currentSource ?: return
        if (id == currentEngineId) return
        snapshot = snapshot.copy(
            positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
            wasPlaying = engine?.isPlaying() == true
        )
        switchedOnce = false
        startEngine(id, source, snapshot.positionMs)
        _events.tryEmit(
            UiEvent.Toast(
                context.getString(
                    com.zenoplayer.app.R.string.engine_switched,
                    if (id == EngineId.EXO) "ExoPlayer" else "VLC"
                )
            )
        )
    }

    fun stop() {
        prepareTimeoutJob?.cancel()
        eventJob?.cancel()
        stateJob?.cancel()
        releaseCurrentEngine()
        abandonAudioFocus()
        releaseWakeLock()
        _uiState.value = _uiState.value.copy(engineState = EngineState.Idle)
    }

    fun release() {
        stop()
        mediaSession?.release()
        mediaSession = null
        stability.stop()
    }

    private fun releaseCurrentEngine() {
        try { engine?.stop() } catch (_: Exception) {}
        try { engine?.release() } catch (_: Exception) {}
        engine = null
    }

    // ------------------------------------------------------------------
    // Audio focus, wake lock, MediaSession (plan §9, §10)
    // ------------------------------------------------------------------

    private fun requestAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> pause()
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                        engine?.setVolume(snapshot.volume * 0.3f)
                    AudioManager.AUDIOFOCUS_GAIN ->
                        engine?.setVolume(snapshot.volume)
                }
            }
            .build()
        audioFocusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        audioFocusRequest = null
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "ZenoPlayer:playback"
        ).apply {
            setReferenceCounted(false)
            acquire(10 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    private fun ensureMediaSession() {
        if (mediaSession != null) return
        mediaSession = MediaSession(context, "ZenoPlayer").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = playResume()
                override fun onPause() = pause()
                override fun onSeekTo(pos: Long) = seekTo(pos)
                override fun onSkipToNext() = seekBy(10_000)
                override fun onSkipToPrevious() = seekBy(-10_000)
            })
            isActive = true
        }
        updatePlaybackState()
    }

    fun updatePlaybackState() {
        val ms = mediaSession ?: return
        val state = if (engine?.isPlaying() == true)
            PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        ms.setPlaybackState(
            PlaybackState.Builder()
                .setState(state, engine?.currentPositionMs() ?: 0L, snapshot.speed)
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .build()
        )
        ms.setMetadata(
            android.media.MediaMetadata.Builder()
                .putString(
                    android.media.MediaMetadata.METADATA_KEY_TITLE,
                    _uiState.value.title
                )
                .build()
        )
    }

    fun getMediaSession(): MediaSession? = mediaSession
    fun currentSnapshot(): PlaybackSnapshot = snapshot.copy(
        positionMs = engine?.currentPositionMs() ?: snapshot.positionMs
    )
}
