package com.zenoplayer.app.player

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.view.SurfaceView
import androidx.media3.common.C
import com.zenoplayer.app.Prefs
import com.zenoplayer.app.feature.AudioFxManager
import com.zenoplayer.app.feature.SubtitleSearch
import com.zenoplayer.app.report.ErrorReporter
import com.zenoplayer.app.sources.HostProbe
import com.zenoplayer.app.sources.HlsProbe
import com.zenoplayer.app.sources.HttpRateLimit
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
    /** Legacy (< API 26) audio-focus listener (G5: minSdk 23). */
    private var audioFocusListener: AudioManager.OnAudioFocusChangeListener? = null
    private var mediaSession: MediaSession? = null

    /** P6: a finite, positive duration under 10 h means VOD, even
     *  when the source claimed live (Prysm AdvancedVideoPlayer). */
    companion object {
        const val MAX_VOD_DURATION_MS = 10L * 60 * 60 * 1000
    }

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
    /** P-018: the current format rung (HLS/TS/OTHER). */
    private var currentFormat: StreamFormat = StreamFormat.HLS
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
    /** Last engine error class (enum name only — never a message
     *  that could carry a URL) for the GiveUp report (§20). */
    private var lastFailureReason: String? = null
    /** Last HTTP status of the failing request (P-028/P-050). */
    private var lastHttpCode: Int? = null
    /** P-12: last bandwidth diagnosis token ("slow-connection"). */
    private var lastDiagnosis: String? = null
    /** P-14: 60 s of continuous healthy playback reset the retry
     *  ladder (coordinator.markHealthyReset). */
    private var healthyJob: kotlinx.coroutines.Job? = null
    /** Exact HLS-probe failure, if any (C-8) — technical only. */
    private var lastProbeFailure: String? = null
    /** GiveUp is reported once per item (§20). */
    private var giveupReportedForItem: String? = null
    /** Play generation: guards the async probe/start against a
     *  newer play() superseding it. */
    private var playGeneration = 0L
    /** P-019: the lesson for this item was recorded (first Playing). */
    private var lessonRecorded = false
    /** P-081: alternate-source failover — tried once per GiveUp.
     *  Set by PlayerActivity (it owns the DAO). */
    var alternateLookup: (suspend (String) -> PlaySource?)? = null
    private var alternateTried = false
    /** P-070: sleep timer — the remaining ms (kept across pause). */
    private var sleepTimerJob: kotlinx.coroutines.Job? = null
    private var sleepDeadlineMs: Long = 0L
    private var sleepRemainingMs: Long = 0L
    /** P-076: live timeshift state (pause / go-live). */
    private val timeshift = TimeshiftRecorder()
    /** P-088: consecutive episodes of the same series. */
    private var consecutiveEpisodes = 0
    private var lastSeriesId: String? = null
    /** P-039/P-040: this session's rebuffer flag + start time. */
    private var hadRebuffer = false
    private var playStartedAtMs: Long = 0L
    /** P-038: zap preconnect throttle (at most once per 3 s). */
    private var lastPrefetchMs: Long = 0L

    /** Last playback phase (§19), mirrored to ErrorReporter. */
    @Volatile
    var lastPhase: String = "idle"
        private set

    private fun setPhase(phase: String) {
        lastPhase = phase
        ErrorReporter.setPhase(phase)
    }

    private fun logLocal(tag: String, message: String) {
        Log.i("ZenoPlayer", "$tag: $message")
        scope.launch(Dispatchers.IO) {
            try {
                com.zenoplayer.app.data.DeviceStorage.writeLog(
                    context, tag, message
                )
            } catch (_: Exception) {
            }
        }
    }

    init {
        // Network class changes feed the coordinator: OFFLINE defers
        // retries (rule 5), and the return of the network fires a
        // deferred retry. Ignored while idle (no item playing).
        networkJob = scope.launch {
            stability.networkClass.collect { cls ->
                ErrorReporter.updatePlaybackContext(network = cls.name)
                val action = coordinator.onSignal(
                    StabilityCoordinator.Signal.NetworkClassChanged(cls)
                )
                executeStabilityAction(action)
            }
        }
        // G3 FIX (v1.0.2): StabilityManager.start() was NEVER called
        // — network monitoring was completely dead (no callback, the
        // network class stayed FAST forever). Started here, stopped
        // in release().
        stability.start()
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
        play(source, startPositionMs, bypassCooldown = false)
    }

    /**
     * Start [source]. [bypassCooldown] is true ONLY for the P-081
     * alternate-source failover — the designated failover is not a
     * retry, so the cooldown of the failed item does not block it.
     */
    fun play(source: PlaySource, startPositionMs: Long = 0L, bypassCooldown: Boolean = false) {
        val mode = when (Prefs.defaultEngine) {
            "vlc" -> EngineRouter.Mode.VLC_ONLY
            "exo" -> EngineRouter.Mode.EXO_ONLY
            else -> EngineRouter.Mode.AUTO
        }
        val itemKey = EngineLessonStore.keyFor(source.uri)
        // P-037/P-044: a cooled-down item refuses to start — the
        // user gets an honest message, not a silent retry loop.
        if (!bypassCooldown) {
            val cooldownLeft = coordinator.cooldownRemainingMs(itemKey)
            if (cooldownLeft > 0L) {
                val minutes = (cooldownLeft / 60_000L + 1).coerceAtLeast(1L)
                _events.tryEmit(
                    UiEvent.Error(
                        context.getString(
                            com.zenoplayer.app.R.string.error_cooldown, minutes
                        )
                    )
                )
                return
            }
        }
        // P-049: routeFor() — forced engine > declared type >
        // host lesson > URL inference. The global sticky engine
        // (this session's winner) still wins in AUTO mode when no
        // per-item lesson exists.
        val lesson = coordinator.lessonFor(itemKey)
        val (routedEngine, routedFormat) =
            EngineRouter.routeFor(source, mode, EngineId.EXO, lesson)
        val first = if (mode == EngineRouter.Mode.AUTO) {
            stability.stickyEngine ?: routedEngine
        } else {
            routedEngine
        }
        currentFormat = routedFormat
        currentSource = source
        lastFailureReason = null
        lastHttpCode = null
        lastDiagnosis = null
        lastProbeFailure = null
        giveupReportedForItem = null
        lessonRecorded = false
        alternateTried = false
        hadRebuffer = false
        playStartedAtMs = System.currentTimeMillis()
        sleepRemainingMs = 0L
        sleepDeadlineMs = 0L
        // P-088: 3 consecutive episodes of the same series — a
        // "Still watching?" nudge (a real pause-and-ask dialog
        // needs a UI decision; the toast is the honest limit).
        if (source.seriesId != null) {
            consecutiveEpisodes =
                if (source.seriesId == lastSeriesId) consecutiveEpisodes + 1 else 1
            lastSeriesId = source.seriesId
            if (consecutiveEpisodes >= 3) {
                consecutiveEpisodes = 0
                _events.tryEmit(
                    UiEvent.Toast(
                        context.getString(
                            com.zenoplayer.app.R.string.still_watching
                        )
                    )
                )
            }
        } else {
            consecutiveEpisodes = 0
            lastSeriesId = null
        }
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
        coordinator.start(source, first, currentFormat)
        _uiState.value = _uiState.value.copy(
            title = source.title, isLive = source.isLive, engine = first,
            durationMs = 0L, positionMs = startPositionMs
        )
        setPhase("preparing")
        ErrorReporter.updatePlaybackContext(
            engine = first.name, isLive = source.isLive, positionSec = startPositionMs / 1000
        )
        // Previous-session marker (§16a): present at the next start
        // iff this session ends while playback is active.
        ErrorReporter.markPlaybackSessionActive(context, first.name, source.isLive)
        ensureMediaSession()
        requestAudioFocus()
        acquireWakeLock()
        // C-8: the HLS pre-check runs BEFORE prepare() — but only for
        // http(s) sources that look like HLS/live, and capped at 4 s
        // (an inconclusive probe never blocks playback: the engine
        // decides). A DEFINITIVE source failure fails fast with the
        // exact reason instead of burning retry + switch budget.
        val gen = ++playGeneration
        scope.launch {
            val effectiveStart = if (source.isLive && startPositionMs == 0L) {
                C.TIME_UNSET // live edge, not the DVR window start
            } else {
                startPositionMs
            }
            // P-079: graded host probe first — a dead host fails
            // fast with the exact reason, before the tune burns
            // the retry ladder + the engine switch.
            val hostProbe = probeHostIfNeeded(source)
            if (gen != playGeneration) return@launch // superseded
            if (hostProbe != null) {
                lastProbeFailure = hostProbe
                setPhase("idle")
                _events.tryEmit(UiEvent.Error(getProbeErrorText(hostProbe)))
                logLocal("host-probe", "Host dead before prepare: $hostProbe")
                return@launch
            }
            val probeFailure = probeHlsIfNeeded(source)
            if (gen != playGeneration) return@launch // superseded
            if (probeFailure != null) {
                lastProbeFailure = probeFailure
                setPhase("idle")
                _events.tryEmit(UiEvent.Error(getProbeErrorText(probeFailure)))
                logLocal("hls-probe", "Source failure before prepare: $probeFailure")
                return@launch
            }
            // P-038: manifest warm (≤ 128 KB, best-effort) — the
            // connection (DNS + TLS + first bytes) is warm when
            // the engine starts.
            warmManifest(source)
            if (gen != playGeneration) return@launch // superseded
            // P-072: online subtitle search (best-effort, 4 s) —
            // only for VOD, only when auto-download is on and a
            // key is set. A failure never blocks playback.
            var effectiveSource = source
            if (!source.isLive && source.subtitleUri == null &&
                Prefs.subtitlesAutoDownload && SubtitleSearch.isConfigured()
            ) {
                val lang = snapshot.subtitleLanguage ?: "fr"
                val hit = try {
                    SubtitleSearch.search(source.title, null, lang)
                } catch (_: Exception) {
                    null
                }
                val bytes = hit?.let {
                    try {
                        SubtitleSearch.downloadBytes(it.downloadUrl)
                    } catch (_: Exception) {
                        null
                    }
                }
                if (bytes != null) {
                    try {
                        val file = File(context.cacheDir, "subs-${source.id}.srt")
                        file.writeBytes(bytes)
                        effectiveSource = source.copy(
                            subtitleUri = Uri.fromFile(file).toString()
                        )
                    } catch (_: Exception) {
                    }
                }
            }
            startEngine(first, effectiveSource, effectiveStart)
            stability.startWatchdog(
                isPlaying = { engine?.isPlaying() == true },
                positionMs = { engine?.currentPositionMs() ?: 0L }
            ) { onFreeze() }
        }
    }

    /** P-079: graded host probe — null to proceed, a reason to fail fast. */
    private suspend fun probeHostIfNeeded(source: PlaySource): String? {
        val uri = source.uri
        if (!uri.startsWith("http://", ignoreCase = true) &&
            !uri.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        return withTimeoutOrNull(4_000) {
            when (val r = HostProbe.probe(uri, source.headers)) {
                is HostProbe.ProbeResult.Dead -> r.reason
                else -> null
            }
        }
    }

    /** P-038: manifest warm — fetch ≤ 128 KB of the manifest so the
     *  connection is warm when the engine starts. Best-effort,
     *  4 s cap, silent failure. */
    private suspend fun warmManifest(source: PlaySource) {
        val uri = source.uri
        if (!uri.startsWith("http", ignoreCase = true)) return
        if (!source.isLive && !StreamMime.isHlsMime(source.mimeType) &&
            !StreamMime.looksLikeIptv(uri)
        ) return
        withTimeoutOrNull(4_000) {
            try {
                val client = okhttp3.OkHttpClient.Builder()
                    .dns(com.zenoplayer.app.DnsConfig.currentDns)
                    .addInterceptor(com.zenoplayer.app.VlcUserAgent.userAgentInterceptor())
                    .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val reqBuilder = okhttp3.Request.Builder()
                    .url(uri)
                    .header("Range", "bytes=0-131071")
                val channelUa = source.headers.entries.firstOrNull {
                    it.key.equals("User-Agent", ignoreCase = true)
                }?.value
                if (channelUa != null) reqBuilder.header("User-Agent", channelUa)
                for ((k, v) in source.headers) {
                    if (!k.equals("User-Agent", ignoreCase = true)) {
                        reqBuilder.header(k, v)
                    }
                }
                client.newCall(reqBuilder.build()).execute().use { }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * P-038 — zap preconnect: open a raw TCP socket to each
     * neighbour host (2 s max, at most once per 3 s) so a channel
     * change starts on a warm connection. Socket-only — no HTTP
     * request, no data fetched. Silent failure: a neighbour that
     * does not answer costs nothing. The caller (ContentListActivity
     * for channels, PlayerActivity for episodes) opts in by calling
     * this with the adjacent URIs.
     */
    fun prefetchNeighbors(uris: List<String>) {
        val now = System.currentTimeMillis()
        if (now - lastPrefetchMs < 3_000L) return
        lastPrefetchMs = now
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            for (uri in uris) {
                try {
                    val parsed = URI(uri)
                    val host = parsed.host ?: continue
                    val port = when {
                        parsed.port > 0 -> parsed.port
                        parsed.scheme?.lowercase() == "https" -> 443
                        else -> 80
                    }
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(host, port), 2_000)
                    }
                } catch (_: Exception) {
                    // Silent: a neighbour that does not answer
                    // costs nothing.
                }
            }
        }
    }

    /** HLS probe for http(s) HLS-looking sources only. Returns the
     *  exact failure reason, or null to proceed. Never throws. */
    private suspend fun probeHlsIfNeeded(source: PlaySource): String? {
        val uri = source.uri
        if (!uri.startsWith("http://", ignoreCase = true) &&
            !uri.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        val mime = source.mimeType ?: StreamMime.getStreamMimeType(uri)
        val looksHls = StreamMime.isHlsMime(mime) || source.isLive ||
            StreamMime.looksLikeIptv(uri)
        if (!looksHls) return null
        return withTimeoutOrNull(4_000) {
            when (val r = HlsProbe.probe(uri, source.headers)) {
                is HlsProbe.ProbeResult.SourceFailure -> r.reason
                else -> null
            }
        }
    }

    /** Honest, technical error text for a probe failure (no URL). */
    private fun getProbeErrorText(reason: String): String =
        context.getString(
            com.zenoplayer.app.R.string.error_play
        ) + " ($reason)"

    private fun createEngine(id: EngineId): IPlayerEngine {
        return when (id) {
            EngineId.EXO -> ExoEngine(context)
            EngineId.VLC -> VlcEngine(context)
        }
    }

    private fun startEngine(
        id: EngineId,
        source: PlaySource,
        positionMs: Long,
        softwareFirst: Boolean = false
    ) {
        releaseCurrentEngine()
        currentEngineId = id
        val eng = createEngine(id)
        engine = eng
        eng.setQualityPolicy(QualityPolicy())
        // H3: buffer profiles are WIRED (network class → engine).
        eng.setBufferProfile(stability.bufferProfile())
        // P-049/P-018: the rung's format forces the MIME when the
        // source has none — a TS rung plays the URL as TS, an HLS
        // rung as HLS. An explicit MIME (DASH, MP4) is never
        // overridden by a rung.
        val effectiveSource = source.copy(
            mimeType = source.mimeType ?: currentFormat.forcedMime()
        )
        // P-021: after an Exo 401/403, VLC retries once with the
        // alternate UA (one-shot flag, consumed by prepare).
        if (id == EngineId.VLC &&
            (lastHttpCode == 401 || lastHttpCode == 403)
        ) {
            (eng as? VlcEngine)?.useAlternateUaOnce = true
        }
        // P-070: audio delay + subtitle sync, applied at prepare
        // (VLC media options) and live (setAudioDelay/setSpuDelay).
        eng.setAudioDelayMs(AudioFxManager.audioDelayMs())
        eng.setSubtitleSyncMs(AudioFxManager.subtitleSyncMs())
        eng.attachSurface(surfaceView)
        eng.setSpeed(snapshot.speed)
        eng.setVolume(snapshot.volume)
        _uiState.value = _uiState.value.copy(engine = id)
        _events.tryEmit(UiEvent.EngineChanged(id))
        ErrorReporter.updatePlaybackContext(engine = id.name)
        eng.prepare(effectiveSource, positionMs, softwareFirst)
        observeEngine(eng)
        armPrepareTimeout(effectiveSource, id)
    }

    private fun observeEngine(eng: IPlayerEngine) {
        eventJob?.cancel()
        stateJob?.cancel()
        eventJob = scope.launch {
            eng.events.collect { ev ->
                when (ev) {
                    is EngineEvent.Position -> {
                        // P6: correct Live/VOD by duration — a finite,
                        // positive duration under 10 h is VOD even
                        // when the source claimed live.
                        val effectiveLive =
                            if (ev.durationMs > 0 && ev.durationMs < MAX_VOD_DURATION_MS) {
                                false
                            } else {
                                currentSource?.isLive == true
                            }
                        _uiState.value = _uiState.value.copy(
                            positionMs = ev.positionMs,
                            durationMs = ev.durationMs,
                            isLive = effectiveLive
                        )
                        ErrorReporter.updatePlaybackContext(
                            isLive = effectiveLive,
                            positionSec = ev.positionMs / 1000
                        )
                        // P-027: the reconnect gate needs the played
                        // seconds; P-047: persist the bandwidth
                        // estimate (throttled to once per 5 s).
                        coordinator.setPlayedSeconds(ev.positionMs / 1000)
                        stability.persistBandwidthEstimate(
                            engine?.bandwidthEstimateBps() ?: 0L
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
                    is EngineEvent.Error -> {
                        lastDiagnosis = ev.diagnosis
                        onEngineError(ev.error, ev.message, ev.httpCode)
                    }
                    // P-041: a stall carries its duration — a 15 s
                    // stall (or 3 in 45 s) switches the engine.
                    is EngineEvent.Stalled -> {
                        val action = coordinator.onSignal(
                            StabilityCoordinator.Signal.Stalled(ev.stalledMs)
                        )
                        executeStabilityAction(action)
                    }
                    // P-05: audio without a video frame — the
                    // coordinator hands over to the other engine.
                    is EngineEvent.NoVideo -> {
                        val action = coordinator.onSignal(
                            StabilityCoordinator.Signal.NoVideo
                        )
                        executeStabilityAction(action)
                    }
                }
            }
        }
        scope.launch {
            eng.state.collect { st ->
                _uiState.value = _uiState.value.copy(engineState = st)
                when (st) {
                    is EngineState.Playing -> {
                        setPhase("playing")
                        // P-019: the item plays — record the lesson
                        // (engine + format that worked), once.
                        if (!lessonRecorded) {
                            lessonRecorded = true
                            coordinator.recordSuccess()
                        }
                        // P-070: arm the sleep timer (if one is set).
                        armSleepTimer()
                        // P-14: healthy playback — arm the 60 s reset.
                        armHealthyTimer()
                        stability.stopRebufferWatchdog()
                    }
                    is EngineState.Paused -> {
                        setPhase("paused")
                        // P-070: a pause keeps the remaining sleep
                        // time; the timer resumes on play.
                        cancelSleepTimer()
                        cancelHealthyTimer()
                        stability.stopRebufferWatchdog()
                    }
                    is EngineState.Buffering -> {
                        setPhase("preparing")
                        cancelHealthyTimer()
                        // P-039/P-040: this session rebuffered (the
                        // clean-play streak breaks) and the stutter
                        // detector may grow the buffer a level.
                        hadRebuffer = true
                        stability.recordRebuffer()
                        // P-07: one continuous BUFFERING stretch
                        // longer than 12 s hands over (Stalled).
                        stability.startRebufferWatchdog(
                            isBuffering = {
                                _uiState.value.engineState is EngineState.Buffering
                            }
                        ) {
                            val action = coordinator.onSignal(
                                StabilityCoordinator.Signal.Stalled(
                                    StabilityManager.REBUFFER_TIMEOUT_MS
                                )
                            )
                            executeStabilityAction(action)
                        }
                    }
                    else -> {
                        cancelHealthyTimer()
                        stability.stopRebufferWatchdog()
                    }
                }
                if (st is EngineState.Error) onEngineError(st.error, st.message)
                if (st is EngineState.Ended) onPlaybackEnded()
            }
        }.also { stateJob = it }
    }

    /** P-14: 60 s of continuous Playing reset the retry ladder. */
    private fun armHealthyTimer() {
        healthyJob?.cancel()
        healthyJob = scope.launch {
            delay(60_000)
            coordinator.markHealthyReset()
        }
    }

    private fun cancelHealthyTimer() {
        healthyJob?.cancel()
        healthyJob = null
    }

    private fun armPrepareTimeout(source: PlaySource, id: EngineId) {
        prepareTimeoutJob?.cancel()
        // P-036: prepare timeout — 10 s HTTP, 12 s RTSP.
        val timeoutMs = if (source.uri.startsWith("rtsp", ignoreCase = true)) {
            12_000L
        } else {
            StabilityManager.PREPARE_TIMEOUT_MS
        }
        prepareTimeoutJob = scope.launch {
            delay(timeoutMs)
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

    private fun onEngineError(
        error: PlaybackError, message: String, httpCode: Int? = null
    ) {
        // P-02: a 429 observed during this tune extends the tune
        // budget by the server's wait (consumed here, once).
        coordinator.extendTuneBudget(HttpRateLimit.takeLastRetryAfterMs())
        // EVERY stability decision goes through the coordinator (§34).
        // The same failure arrives twice (engine event AND engine
        // state) — the coordinator coalesces the second copy into the
        // in-flight action, so the retry budget is never counted twice.
        // The error CLASS (enum name only) is kept for the GiveUp
        // report — never the message, which can carry a URL.
        lastFailureReason = error.name
        lastHttpCode = httpCode
        val action = coordinator.onSignal(
            StabilityCoordinator.Signal.EngineError(error, message, httpCode)
        )
        // P-08: 2nd consecutive error — warn the user that playback
        // is unstable and a retry is running (Prysm's "dialog at
        // 2", via the existing transient Toast channel — no new
        // dialog UI, per the UI-freeze rule).
        if (coordinator.consecutiveErrorCount() == 2) {
            _events.tryEmit(
                UiEvent.Toast(
                    context.getString(
                        com.zenoplayer.app.R.string.stability_second_error
                    )
                )
            )
        }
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
        // §19: the last stability action rides in every report.
        ErrorReporter.updatePlaybackContext(lastAction = action.describe())
        when (action) {
            is StabilityCoordinator.Action.RetrySameEngine -> {
                scope.launch {
                    delay(action.backoffMs)
                    // The user may have acted meanwhile — a dead token
                    // means the retry is dropped (rule 1).
                    if (!coordinator.isCurrent(action.token)) return@launch
                    // C-9/H4: at the live edge, resume from the live
                    // edge (TIME_UNSET), never from a stored position.
                    val pos = if (action.atLiveEdge) C.TIME_UNSET
                    else engine?.currentPositionMs() ?: snapshot.positionMs
                    // Rule 10: a recovery re-prepare re-arms auto-skip.
                    introSkipped = false
                    outroHandled = false
                    // H5 — layer-2 recovery: a NEW session (full
                    // release + new engine instance), a RE-RESOLVED
                    // URL (fresh HLS probe, best-effort) and
                    // RE-APPLIED headers (re-auth) — not a re-prepare
                    // on the same tired engine/session.
                    if (source.uri.startsWith("http", ignoreCase = true)) {
                        val probe = withTimeoutOrNull(4_000) {
                            HlsProbe.probe(source.uri, source.headers)
                        }
                        if (probe is HlsProbe.ProbeResult.SourceFailure) {
                            // Definitive: the URL itself is dead — a
                            // re-prepare cannot help. Give up now with
                            // the exact reason (no budget burned).
                            lastProbeFailure = probe.reason
                            coordinator.resolveAction(action.token)
                            giveUp(source)
                            return@launch
                        }
                    }
                    setPhase("preparing")
                    startEngine(currentEngineId, source, pos, action.softwareFirst)
                    coordinator.resolveAction(action.token)
                }
            }
            is StabilityCoordinator.Action.SwitchFormat -> {
                // P-018: same engine, next format rung — the MIME
                // is forced by startEngine via currentFormat.
                val pos = if (action.atLiveEdge) C.TIME_UNSET
                else engine?.currentPositionMs() ?: snapshot.positionMs
                snapshot = snapshot.copy(
                    positionMs = if (action.atLiveEdge) 0L else pos,
                    wasPlaying = true
                )
                currentFormat = action.format
                coordinator.setCurrentFormat(action.format)
                introSkipped = false
                outroHandled = false
                logLocal(
                    "format-switch",
                    "Format ${currentEngineId.name} -> ${action.format.name} " +
                        "(reason=${lastFailureReason ?: "unknown"})"
                )
                setPhase("switching")
                startEngine(currentEngineId, source, pos)
                coordinator.resolveAction(action.token)
            }
            is StabilityCoordinator.Action.SwitchEngine -> {
                // C-9/H4: live switches resume at the live edge.
                val pos = if (action.atLiveEdge) C.TIME_UNSET
                else engine?.currentPositionMs() ?: snapshot.positionMs
                snapshot = snapshot.copy(
                    positionMs = if (action.atLiveEdge) 0L else pos,
                    wasPlaying = true
                )
                // P-018: a ladder switch carries its rung format.
                if (action.format != null) {
                    currentFormat = action.format
                    coordinator.setCurrentFormat(action.format)
                }
                stability.markEngineWin(action.next)
                introSkipped = false
                outroHandled = false
                // §20: a switch is NORMAL behaviour — no report, a
                // local-log line only.
                logLocal(
                    "engine-switch",
                    "Switch ${currentEngineId.name} -> ${action.next.name} " +
                        "(reason=${lastFailureReason ?: "unknown"})"
                )
                setPhase("switching")
                startEngine(action.next, source, pos)
                coordinator.resolveAction(action.token)
            }
            is StabilityCoordinator.Action.DeferUntilNetwork -> {
                // Nothing to do — the retry fires when the network
                // returns (NetworkClassChanged signal, rule 5).
            }
            is StabilityCoordinator.Action.GiveUp -> {
                coordinator.resolveAction(action.token)
                // P-081: before the honest error, try the alternate
                // source once (same URL, another source) — the
                // failover hook PlayerActivity sets from its DAO.
                if (!alternateTried) {
                    alternateTried = true
                    val lookup = alternateLookup
                    if (lookup != null) {
                        scope.launch {
                            val alt = try {
                                lookup(source.uri)
                            } catch (_: Exception) {
                                null
                            }
                            if (alt != null && alt.id != source.id) {
                                logLocal(
                                    "alternate-source",
                                    "Failover to alternate source for ${source.id}"
                                )
                                play(alt, bypassCooldown = true)
                            } else {
                                giveUp(source)
                            }
                        }
                        return
                    }
                }
                giveUp(source)
            }
            is StabilityCoordinator.Action.None -> {
                // Coalesced duplicate, user won, or nothing to do.
            }
        }
    }

    /**
     * P-081 — hand the current item to an external player
     * (ACTION_VIEW). Implemented but UNTRIGGERED: no UI element
     * calls it today (the UI is frozen) — the trigger needs a
     * coach decision. The URI is the user's own stream; nothing
     * else is shared with the external app.
     */
    fun openExternally() {
        val source = currentSource ?: return
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(source.uri), "video/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            _events.tryEmit(
                UiEvent.Toast(
                    context.getString(com.zenoplayer.app.R.string.error_play)
                )
            )
        }
    }

    // --- P-070 sleep timer + P-076 timeshift --------------------------

    /**
     * P-070: arm the sleep timer (minutes from the setting, or the
     * remaining time kept across a pause). Called on Playing and
     * by the sleep-timer dialog after it sets the pref. When the
     * timer fires the playback pauses. 0 minutes = off.
     */
    fun armSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        val remaining = if (sleepRemainingMs > 0L) {
            sleepRemainingMs
        } else {
            val mins = AudioFxManager.sleepTimerMinutes()
            if (mins <= 0) return
            mins * 60_000L
        }
        sleepDeadlineMs = System.currentTimeMillis() + remaining
        sleepRemainingMs = remaining
        sleepTimerJob = scope.launch {
            delay(remaining)
            sleepRemainingMs = 0L
            sleepDeadlineMs = 0L
            pause()
            _events.tryEmit(
                UiEvent.Toast(
                    context.getString(com.zenoplayer.app.R.string.sleep_timer_done)
                )
            )
        }
    }

    /** Cancel the sleep timer, keeping the remaining time. */
    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        if (sleepDeadlineMs > 0L) {
            sleepRemainingMs =
                (sleepDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
            sleepDeadlineMs = 0L
        }
    }

    /** P-076: pause a live stream keeping the 60 s back-buffer. */
    fun pauseLive() {
        val source = currentSource ?: return
        if (!source.isLive) {
            pause()
            return
        }
        timeshift.pauseLive(engine?.currentPositionMs() ?: 0L)
        pause()
    }

    /** P-076: return to the live edge after a timeshifted pause. */
    fun goLive() {
        val source = currentSource ?: return
        if (!source.isLive) return
        timeshift.goLive()
        // ExoPlayer seeks to the live edge; VLC restarts at it.
        if (currentEngineId == EngineId.VLC) {
            val pos = C.TIME_UNSET
            snapshot = snapshot.copy(positionMs = 0L, wasPlaying = true)
            startEngine(currentEngineId, source, pos)
        } else {
            engine?.goLive()
        }
    }

    /** True while a live pause is timeshifted (inside 60 s). */
    fun isTimeshifted(): Boolean = timeshift.isTimeshifted

    /**
     * §20: terminal failure — stop, show the honest error, and send
     * ONE `playback-giveup` report per item (technical context only:
     * engine, error class, probe reason, phase, memory — never a
     * URL, title or file name).
     */
    private fun giveUp(source: PlaySource) {
        if (giveupReportedForItem != source.id) {
            giveupReportedForItem = source.id
            val extra = mutableMapOf(
                "engine" to currentEngineId.name,
                "error" to (lastFailureReason ?: "UNKNOWN")
            )
            lastProbeFailure?.let { extra["probeFailure"] = it }
            // P-12: the diagnosis token rides in the report (no URL).
            lastDiagnosis?.let { extra["diagnosis"] = it }
            ErrorReporter.report(
                context, "playback-giveup",
                "Playback failed after all retries and engine switch",
                extra = extra
            )
        }
        stop()
        // P-12: a slow link gets its own honest message instead of
        // the generic playback error.
        val errorText = if (lastDiagnosis == "slow-connection") {
            context.getString(com.zenoplayer.app.R.string.error_slow_connection)
        } else {
            context.getString(com.zenoplayer.app.R.string.error_play)
        }
        _events.tryEmit(UiEvent.Error(errorText))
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
        // P-07/P-14: a pause stops both the rebuffer watchdog and
        // the healthy-playback clock (continuity is broken).
        cancelHealthyTimer()
        cancelSleepTimer()
        stability.stopRebufferWatchdog()
        snapshot = snapshot.copy(
            positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
            wasPlaying = false
        )
        setPhase("paused")
        engine?.pause()
    }

    fun seekTo(positionMs: Long) {
        // Manual seek beats any pending automatic action (rule 1).
        coordinator.onSignal(StabilityCoordinator.Signal.UserSeek)
        // P-040: rebuffers in the 4 s after a seek are the seek's
        // own refill, not stutter.
        stability.noteSeek()
        setPhase("seeking")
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
        // P-070: the fraction is capped at 1.0 when Volume Boost
        // is off — the in-app gain stage never runs then.
        val f = AudioFxManager.effectiveVolumeFraction(fraction)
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
        // Live switches resume at the live edge (C-9/H4).
        val pos = if (source.isLive) C.TIME_UNSET
        else engine?.currentPositionMs() ?: snapshot.positionMs
        snapshot = snapshot.copy(
            positionMs = if (source.isLive) 0L else pos,
            wasPlaying = engine?.isPlaying() == true
        )
        setPhase("switching")
        startEngine(id, source, pos)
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
        // Invalidate any pending async play()/probe launch.
        playGeneration++
        prepareTimeoutJob?.cancel()
        eventJob?.cancel()
        stateJob?.cancel()
        cancelHealthyTimer()
        cancelSleepTimer()
        sleepRemainingMs = 0L
        sleepDeadlineMs = 0L
        // P-039: a clean session (≥ 120 s, no rebuffer) counts
        // toward shrinking the learned buffer.
        val playedSec = (System.currentTimeMillis() - playStartedAtMs) / 1000
        if (playStartedAtMs > 0L && playedSec > 0) {
            stability.recordPlaySession(playedSec, hadRebuffer)
        }
        playStartedAtMs = 0L
        stability.stopWatchdog()
        stability.stopRebufferWatchdog()
        coordinator.stop()
        releaseCurrentEngine()
        abandonAudioFocus()
        releaseWakeLock()
        ErrorReporter.clearPlaybackSessionMarker(context)
        setPhase("idle")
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
        // G5: AudioFocusRequest needs API 26. Below 26 the legacy
        // requestAudioFocus(listener, stream, gain) is used instead.
        val onChange = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                    engine?.setVolume(snapshot.volume * 0.3f)
                AudioManager.AUDIOFOCUS_GAIN ->
                    engine?.setVolume(snapshot.volume)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(onChange)
                .build()
            audioFocusRequest = req
            audioFocusListener = null
            audioManager.requestAudioFocus(req)
        } else {
            audioFocusListener = onChange
            audioFocusRequest = null
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                onChange, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
            )
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            audioFocusListener?.let {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(it)
            }
        }
        audioFocusRequest = null
        audioFocusListener = null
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
