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

    /**
     * The SINGLE arbitration owner for every stability action (plan
     * §34): all recovery decisions (retry / switch / give-up / defer)
     * are taken here. The controller only EXECUTES the action the
     * coordinator returns — no stability code path decides on its own.
     */
    private val coordinator = StabilityCoordinator()

    private var engine: IPlayerEngine? = null
    private var currentEngineId: EngineId = EngineId.EXO
    private var currentSource: PlaySource? = null
    private var snapshot = PlaybackSnapshot()
    private var surfaceView: SurfaceView? = null
    private var skip: SkipManager.SkipPoints? = null
    private var introSkipped = false
    private var outroHandled = false
    private var prepareTimeoutJob: kotlinx.coroutines.Job? = null
    private var eventJob: kotlinx.coroutines.Job? = null
    private var stateJob: kotlinx.coroutines.Job? = null
    private var networkJob: kotlinx.coroutines.Job? = null

    init {
        // Network class changes feed the coordinator: OFFLINE defers
        // retries (rule 5), and the return of the network fires a
        // deferred retry. Ignored while idle (no item playing).
        networkJob = scope.launch {
            stability.networkClass.collect { cls ->
                val action = coordinator.onSignal(
                    StabilityCoordinator.Signal.NetworkClassChanged(cls)
                )
                executeStabilityAction(action)
            }
        }
    }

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
        coordinator.start(source, first)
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
            // The coordinator decides (rule 4) — and coalesces it if a
            // switch is already in flight.
            if (_uiState.value.engineState is EngineState.Preparing) {
                val action = coordinator.onSignal(
                    StabilityCoordinator.Signal.PrepareTimeout
                )
                executeStabilityAction(action)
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
        // Watchdog freeze -> the coordinator decides (rule 4: a frozen
        // engine is never retried on itself). The old one-shot flag is
        // gone: a freeze that persists after a recovery escalates
        // through the coordinator instead of being ignored.
        val action = coordinator.onSignal(StabilityCoordinator.Signal.Freeze)
        executeStabilityAction(action)
    }

    private fun onEngineError(error: PlaybackError, message: String) {
        // EVERY stability decision goes through the coordinator (§34).
        // The same failure arrives twice (engine event AND engine
        // state) — the coordinator coalesces the second copy into the
        // in-flight action, so the retry budget is never counted twice.
        val action = coordinator.onSignal(
            StabilityCoordinator.Signal.EngineError(error, message)
        )
        executeStabilityAction(action)
    }

    /**
     * The ONE place that executes stability actions. The coordinator
     * decides; this function only carries the decision out (engine
     * lifecycle, snapshot, UI events). The position is read live at
     * execution time — never frozen into the decision.
     */
    private fun executeStabilityAction(action: StabilityCoordinator.Action) {
        val source = currentSource ?: return
        when (action) {
            is StabilityCoordinator.Action.RetrySameEngine -> {
                scope.launch {
                    delay(action.backoffMs)
                    // The user may have acted meanwhile — a dead token
                    // means the retry is dropped (rule 1).
                    if (!coordinator.isCurrent(action.token)) return@launch
                    val pos = engine?.currentPositionMs() ?: snapshot.positionMs
                    // Rule 10: a recovery re-prepare re-arms auto-skip.
                    introSkipped = false
                    outroHandled = false
                    engine?.prepare(source, pos)
                    coordinator.resolveAction(action.token)
                }
            }
            is StabilityCoordinator.Action.SwitchEngine -> {
                snapshot = snapshot.copy(
                    positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
                    wasPlaying = true
                )
                stability.markEngineWin(action.next)
                introSkipped = false
                outroHandled = false
                startEngine(action.next, source, snapshot.positionMs)
                coordinator.resolveAction(action.token)
            }
            is StabilityCoordinator.Action.DeferUntilNetwork -> {
                // Nothing to do — the retry fires when the network
                // returns (NetworkClassChanged signal, rule 5).
            }
            is StabilityCoordinator.Action.GiveUp -> {
                coordinator.resolveAction(action.token)
                stop()
                _events.tryEmit(
                    UiEvent.Error(context.getString(com.zenoplayer.app.R.string.error_play))
                )
            }
            is StabilityCoordinator.Action.None -> {
                // Coalesced duplicate, user won, or nothing to do.
            }
        }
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
        // Manual pause beats any pending automatic action (rule 1).
        coordinator.onSignal(StabilityCoordinator.Signal.UserPause)
        snapshot = snapshot.copy(
            positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
            wasPlaying = false
        )
        engine?.pause()
    }

    fun seekTo(positionMs: Long) {
        // Manual seek beats any pending automatic action (rule 1).
        coordinator.onSignal(StabilityCoordinator.Signal.UserSeek)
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
        // Manual switch beats any pending automatic action (rule 1)
        // and resets the once-per-item automatic budget.
        coordinator.onSignal(StabilityCoordinator.Signal.UserSwitchEngine)
        coordinator.setCurrentEngine(id)
        snapshot = snapshot.copy(
            positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
            wasPlaying = engine?.isPlaying() == true
        )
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
        coordinator.stop()
        releaseCurrentEngine()
        abandonAudioFocus()
        releaseWakeLock()
        _uiState.value = _uiState.value.copy(engineState = EngineState.Idle)
    }

    fun release() {
        stop()
        networkJob?.cancel()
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
