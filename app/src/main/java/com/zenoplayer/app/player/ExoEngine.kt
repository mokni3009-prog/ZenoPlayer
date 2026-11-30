package com.zenoplayer.app.player

import android.content.Context
import android.net.Uri
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.datasource.HttpDataSource
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.VlcUserAgent
import com.zenoplayer.app.sources.HttpRateLimit
import com.zenoplayer.app.sources.ResponseDeadline
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * ExoPlayer engine (plan §2a, §5, §15, §16).
 * Default engine: standard MP4/WebM, HLS (m3u8) / DASH, Widevine DRM,
 * hardware decoding first, LL-HLS/LL-DASH native.
 *
 * Stability hooks (plan §16 / §22): EWMA bandwidth meter, adaptive track
 * selection with highest-stable-quality policy, per-network LoadControl
 * profiles, live target offset 5-15 s, catch-up speed 1.02-1.04x,
 * disk cache for timeshift (SimpleCache, LRU).
 */
class ExoEngine(private val context: Context) : IPlayerEngine {

    override val id = EngineId.EXO
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<EngineEvent> = _events

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val bandwidthMeter = DefaultBandwidthMeter.Builder(context)
        .setResetOnNetworkTypeChange(true)
        .build()
    private val trackSelector = DefaultTrackSelector(
        context,
        AdaptiveTrackSelection.Factory()
    )
    private var player: ExoPlayer? = null
    private var surfaceView: SurfaceView? = null
    private var policy = QualityPolicy()
    private var bufferProfile = StabilityManager.PROFILES.getValue(
        StabilityManager.NetworkClass.FAST
    )
    private var positionJob: Job? = null
    private var pendingSubtitleUri: String? = null
    /** P5 principle (clarification 2026-11-30 17:01): the released
     *  guard + catch (Throwable) + "never call a released engine"
     *  apply to ExoEngine too, not VLC only. Set first in
     *  release(); every listener callback and prepare() check it.
     *  The controller creates a FRESH engine per switch, so
     *  prepare-after-release never happens in practice — the guard
     *  makes it fail safe instead of building a player on a
     *  cancelled scope. */
    @Volatile
    private var released = false
    /** Values set before prepare() (the controller sets speed/volume
     *  before the player exists) — applied once the player is built. */
    private var pendingSpeed = 1f
    private var pendingVolume = 1f
    /** Current item, kept for the one-shot HLS retry (P2). */
    private var currentSource: PlaySource? = null
    private var currentStartPositionMs: Long = 0L
    /** P2: true while the HLS-fallback re-prepare is in flight.
     *  Reset on STATE_READY (a successful play re-arms the retry)
     *  and on every fresh prepare() (a new item). */
    private var pendingHlsFallback = false
    /**
     * P-04 (OwnTV T-05): decoder-rebuild ladder — delays in ms for
     * the 1st/2nd/3rd rebuild after a decoder-init failure, then
     * the error is emitted (coordinator switches engine). Reset on
     * every fresh prepare() and on STATE_READY.
     */
    private var decoderRetryCount = 0
    private val decoderLadderMs = longArrayOf(500L, 1_500L, 3_000L)
    /**
     * P-06 (Easy Xtream T-14/T-15): rebuffers after the first READY.
     * At 3, Auto quality drops to the lowest variant at once.
     * [downshifted] survives applyQualityPolicy() calls.
     */
    private var rebufferCount = 0
    private var hasReachedReady = false
    private var downshifted = false
    /**
     * P-06 ABR caps (recomputed at prepare() and on READY, when a
     * bandwidth estimate exists): Auto = highest variant at or
     * below bandwidth × 0.8 (20% margin); no measurement yet =
     * size capped at the screen or FHD, whichever is smaller.
     */
    private var abrMaxBitrate: Int? = null
    private var abrMaxWidth = Int.MAX_VALUE
    private var abrMaxHeight = Int.MAX_VALUE
    /**
     * P-12 (Easy Xtream T-13): bytes actually loaded this item
     * (AnalyticsListener), for the slow-connection diagnosis.
     */
    private var bytesLoadedTotal = 0L
    /** P-05: true once the first video frame rendered. */
    private var firstFrameSeen = false
    private var noVideoJob: Job? = null

    // Disk cache for timeshift / re-watch (technique 16).
    // G2 FIX (v1.0.2): the old code created a NEW SimpleCache on the
    // same folder at every engine creation and NEVER released it —
    // the second engine threw IllegalStateException("Another
    // SimpleCache instance uses the folder") uncaught in prepare(),
    // crashing exactly in the fallback path (Exo→VLC→Exo, or a
    // second item). The cache is now ONE nullable instance, created
    // lazily and RELEASED in release() (never in prepare()).
    // C-6 FIX: NoOpCacheEvictor is replaced by a 512 MB LRU evictor
    // (an unbounded cache grew forever).
    private var cache: SimpleCache? = null

    private fun obtainCache(): SimpleCache {
        cache?.let { return it }
        val dir = File(context.cacheDir, "exo_cache")
        return SimpleCache(
            dir,
            LeastRecentlyUsedCacheEvictor(512L * 1024 * 1024),
            androidx.media3.database.StandaloneDatabaseProvider(context)
        ).also { cache = it }
    }

    private fun releaseCache() {
        try { cache?.release() } catch (_: Throwable) {}
        cache = null
    }

    private fun loadControl(): LoadControl {
        // Buffer profiles per network (techniques 9-10) — H3: the
        // profile is now WIRED (setBufferProfile, called by the
        // controller from StabilityManager.bufferProfile()) instead
        // of dead code. Values in ms.
        val p = bufferProfile
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs */ p.minBufferMs,
                /* maxBufferMs */ p.maxBufferMs,
                /* bufferForPlaybackMs */ p.forPlaybackMs,
                /* bufferForPlaybackAfterRebufferMs */ p.forPlaybackAfterRebufferMs
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setTargetBufferBytes(C.LENGTH_UNSET)
            .build()
    }

    override fun setBufferProfile(profile: StabilityManager.BufferProfile) {
        bufferProfile = profile
    }

    private fun buildPlayer(
        headers: Map<String, String>,
        useCache: Boolean,
        isLive: Boolean
    ): Pair<ExoPlayer, DataSource.Factory> {
        // HTTP through OkHttp (plan 12-ج + 12-ب): the selected DNS
        // (DNS-over-HTTPS to Cloudflare/Google — NEVER the network
        // DNS) + the VLC User-Agent on every request. The per-source
        // headers (Referer/Authorization…) ride as default request
        // properties, as before.
        //
        // P3/P4 — headers reach EXOPLAYER too, not VLC only
        // (clarification 2026-11-30 17:01): the SAME OkHttpDataSource
        // factory serves the manifest, every segment AND the AES-128
        // key requests (HlsMediaSource uses one factory for all of
        // them), so the channel headers + UA apply to all three.
        // The channel User-Agent (if the playlist asked for one) is
        // set explicitly via setUserAgent and STRIPPED from the
        // default-properties map, so the result does not depend on
        // Media3's internal ordering of setUserAgent vs
        // defaultRequestProperties; the UA interceptor also leaves
        // an already-set User-Agent alone (see VlcUserAgent).
        val channelUa = headers.entries.firstOrNull {
            it.key.equals("User-Agent", ignoreCase = true)
        }?.value
        val requestHeaders = headers.filterKeys {
            !it.equals("User-Agent", ignoreCase = true)
        }
        val okHttpClient = OkHttpClient.Builder()
            .dns(DnsConfig.currentDns)
            .addInterceptor(VlcUserAgent.userAgentInterceptor())
            // P-01: ResponseDeadline (4 s for headers, per hop).
            .addInterceptor(ResponseDeadline.interceptor())
            // P-02: 429 Retry-After (OwnTV T-02) — honour the
            // server's wait literally, once, bounded to 30 s of
            // sleep on the network thread. A longer demand is
            // recorded (HttpRateLimit) for the tune-budget
            // extension and the 429 surfaces as a network error.
            .addInterceptor { chain ->
                val first = chain.proceed(chain.request())
                if (first.code != 429) return@addInterceptor first
                val waitMs = HttpRateLimit.record(first)
                if (waitMs in 1..30_000) {
                    first.close()
                    try {
                        Thread.sleep(waitMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    chain.proceed(chain.request())
                } else {
                    first
                }
            }
            // P-11: player timeouts 8 s connect / 12 s read (Easy
            // Xtream); live gets a direct 5 s connect (OwnTV).
            .connectTimeout(if (isLive) 5 else 8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val httpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(channelUa ?: VlcUserAgent.value)
            .setDefaultRequestProperties(requestHeaders)
        val upstreamFactory = DefaultDataSource.Factory(context, httpFactory)
        // C-6: the disk cache is for progressive VOD ONLY. Caching a
        // live HLS playlist (CacheDataSource + NoOpCacheEvictor used
        // to cache it forever) freezes live playback on stale
        // segments — live/HLS goes through the upstream factory
        // directly, uncached.
        val dataSourceFactory: DataSource.Factory = if (useCache) {
            CacheDataSource.Factory()
                .setCache(obtainCache())
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } else {
            upstreamFactory
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        // Gain stage (plan §29, P0): volume boost to 200%. ExoPlayer's
        // own volume is clamped to 1.0, so the extra gain is applied by
        // an audio processor in the renderers factory — the same
        // approach as Zeno Play v1.0.14. The factory is built by ONE
        // shared helper so every rebuild path keeps the gain stage.
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink? {
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf<AudioProcessor>(gainProcessor))
                    .build()
            }
        }
        return ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl())
            .setBandwidthMeter(bandwidthMeter)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .apply {
                addListener(exoListener)
                // P-12: count the bytes actually loaded (manifests +
                // segments) for the slow-connection diagnosis.
                addAnalyticsListener(bytesListener)
            } to dataSourceFactory
    }

    /** P-12: accumulate bytes loaded (all load types). */
    private val bytesListener = object : AnalyticsListener {
        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            if (!released) bytesLoadedTotal += loadEventInfo.bytesLoaded
        }
    }

    /** 16-bit PCM gain processor: multiplies samples, clamps to int16. */
    private class GainAudioProcessor : BaseAudioProcessor() {
        @Volatile
        var gain: Float = 1f

        override fun onConfigure(
            inputAudioFormat: AudioProcessor.AudioFormat
        ): AudioProcessor.AudioFormat {
            return if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
                inputAudioFormat
            } else {
                AudioProcessor.AudioFormat.NOT_SET
            }
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val g = gain
            if (g == 1f || inputBuffer.remaining() < 2) {
                val out = replaceOutputBuffer(inputBuffer.remaining())
                out.put(inputBuffer)
                out.flip()
                return
            }
            val out = replaceOutputBuffer(inputBuffer.remaining())
            while (inputBuffer.remaining() >= 2) {
                val sample = inputBuffer.short
                val amplified = (sample * g).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out.putShort(amplified.toShort())
            }
            out.flip()
        }
    }

    private val gainProcessor = GainAudioProcessor()

    private val exoListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (released) return
            val s = when (state) {
                Player.STATE_IDLE -> EngineState.Idle
                Player.STATE_BUFFERING -> EngineState.Buffering
                Player.STATE_READY -> if (player?.isPlaying == true) EngineState.Playing else EngineState.Paused
                Player.STATE_ENDED -> EngineState.Ended
                else -> return
            }
            _state.value = s
            if (state == Player.STATE_READY) {
                // P2: a successful play re-arms the one-shot HLS retry.
                pendingHlsFallback = false
                // P-04: a READY clears the decoder ladder.
                decoderRetryCount = 0
                // P-06: refresh the Auto ×0.8 cap now that a
                // bandwidth estimate may exist; rebuffers count
                // only after this first READY.
                hasReachedReady = true
                computeAbrCaps()
                applyQualityPolicy()
                // P-05: 8 s after READY, audio playing with a video
                // track but no frame rendered = dead picture
                // pipeline → hand over to the other engine.
                noVideoJob?.cancel()
                noVideoJob = scope.launch {
                    delay(8_000)
                    if (!released && player?.isPlaying == true &&
                        hasVideoTrack() && !firstFrameSeen
                    ) {
                        _events.tryEmit(EngineEvent.NoVideo)
                    }
                }
                publishTracks()
            }
            if (state == Player.STATE_BUFFERING && hasReachedReady) {
                // P-06: a BUFFERING after the start is a rebuffer.
                // At 3 (Auto only) drop to the lowest variant now —
                // the ABR downshift tunes the running engine, it
                // never re-prepares or switches (coordinator rule 8).
                rebufferCount++
                if (rebufferCount == 3 && policy.allowAbrDownshift && !downshifted) {
                    downshifted = true
                    applyQualityPolicy()
                }
            }
        }

        override fun onRenderedFirstFrame() {
            if (released) return
            // P-05: a frame exists — the no-video watchdog stands down.
            firstFrameSeen = true
            noVideoJob?.cancel()
            noVideoJob = null
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (released) return
            _state.value = if (isPlaying) EngineState.Playing else {
                if (player?.playbackState == Player.STATE_ENDED) EngineState.Ended
                else EngineState.Paused
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (released) return
            // P-04 — decoder-rebuild ladder (OwnTV T-05): a decoder
            // that fails to initialise is rebuilt (new player) after
            // 0.5 / 1.5 / 3 s, up to 3 times. Like the P2 HLS retry,
            // this is a below-coordinator rebuild, not a recovery
            // re-prepare: the error only reaches the coordinator
            // once the ladder is spent.
            val source = currentSource
            if (source != null &&
                (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED) &&
                decoderRetryCount < decoderLadderMs.size
            ) {
                val waitMs = decoderLadderMs[decoderRetryCount]
                decoderRetryCount++
                scope.launch {
                    delay(waitMs)
                    if (!released && currentSource != null) {
                        prepare(
                            currentSource!!, currentStartPositionMs,
                            forceHls = false, isDecoderRetry = true
                        )
                    }
                }
                return
            }
            // P2 — one-shot HLS retry (Prysm): Media3 returns
            // ERROR_CODE_IO_UNSPECIFIED when a wrongly-typed source
            // tries to read an HLS stream as progressive. If the
            // MIME was unknown (null) and the URL looks like IPTV,
            // re-prepare ONCE with HLS forced. A second failure
            // reaches the user (no loop — the flag is already set).
            if (!pendingHlsFallback &&
                error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED &&
                source != null &&
                StreamMime.getStreamMimeType(source.uri) == null &&
                StreamMime.looksLikeIptv(source.uri)
            ) {
                pendingHlsFallback = true
                prepare(source, currentStartPositionMs, forceHls = true)
                return
            }
            pendingHlsFallback = false
            val cls = classify(error)
            // P-12: attach the slow-connection diagnosis, if any.
            val diagnosis = bandwidthDiagnosis(error)
            _state.value = EngineState.Error(cls, error.message ?: "ExoPlayer error")
            _events.tryEmit(
                EngineEvent.Error(
                    cls, error.message ?: "ExoPlayer error", diagnosis
                )
            )
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (released) return
            publishTracks()
        }

        override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
            if (released) return
            _events.tryEmit(EngineEvent.VideoSize(size.width, size.height))
        }
    }

    private fun classify(e: PlaybackException): PlaybackError {
        // M1: a missing file/URL is NOT a network error (no retry or
        // switch can help), and HTTP 404/401/403 are distinguished
        // from a generic network failure via the response code.
        val httpCode = httpResponseCode(e)
        if (httpCode != null) {
            return when (httpCode) {
                404 -> PlaybackError.SOURCE_NOT_FOUND
                401, 403 -> PlaybackError.UNKNOWN
                else -> PlaybackError.NETWORK
            }
        }
        return when (e.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> PlaybackError.NETWORK
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> PlaybackError.SOURCE_NOT_FOUND
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> PlaybackError.CORRUPT_FILE
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> PlaybackError.UNSUPPORTED_CODEC
            PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
            PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
            PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
            PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR -> PlaybackError.DRM
            else -> if (e.cause is OutOfMemoryError) PlaybackError.ENGINE_CRASH
            else PlaybackError.UNKNOWN
        }
    }

    /** HTTP response code from the cause chain, if any. */
    private fun httpResponseCode(e: PlaybackException): Int? {
        var cause: Throwable? = e.cause
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                return cause.responseCode
            }
            cause = cause.cause
        }
        return null
    }

    private var lastAudioTracks: List<TrackInfo> = emptyList()
    private var lastSubtitleTracks: List<TrackInfo> = emptyList()

    private fun publishTracks() {
        if (released) return
        val p = player ?: return
        val audio = mutableListOf<TrackInfo>()
        val subs = mutableListOf<TrackInfo>()
        for (group in p.currentTracks.groups) {
            if (!group.isSelected && group.type != C.TRACK_TYPE_AUDIO &&
                group.type != C.TRACK_TYPE_TEXT
            ) continue
            for (i in 0 until group.length) {
                val f = group.getTrackFormat(i)
                val info = TrackInfo(
                    id = "${group.type}:$i",
                    language = f.language,
                    label = f.label ?: f.language ?: "Track ${i + 1}",
                    format = f.sampleMimeType
                )
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> audio += info
                    C.TRACK_TYPE_TEXT -> subs += info
                }
            }
        }
        _events.tryEmit(EngineEvent.TracksChanged(audio, subs))
        lastAudioTracks = audio
        lastSubtitleTracks = subs
    }

    override fun prepare(source: PlaySource, startPositionMs: Long) {
        prepare(source, startPositionMs, forceHls = false)
    }

    /** [forceHls] is the P2 retry: MIME forced to HLS, once. */
    fun prepare(
        source: PlaySource,
        startPositionMs: Long,
        forceHls: Boolean,
        isDecoderRetry: Boolean = false
    ) {
        // P5: never (re)build on a released engine — release()
        // cancels the coroutine scope, so a re-prepare here would
        // build a player with a dead position loop. The controller
        // always creates a fresh engine per switch.
        if (released) return
        releasePlayer()
        _state.value = EngineState.Preparing
        currentSource = source
        currentStartPositionMs = startPositionMs
        if (!forceHls) pendingHlsFallback = false
        // Fresh prepare (not a decoder-ladder rebuild): the P-04 /
        // P-06 / P-12 per-item counters restart here.
        if (!isDecoderRetry) {
            decoderRetryCount = 0
            rebufferCount = 0
            hasReachedReady = false
            downshifted = false
            bytesLoadedTotal = 0L
        }
        firstFrameSeen = false
        noVideoJob?.cancel()
        noVideoJob = null
        computeAbrCaps()
        pendingSubtitleUri = source.subtitleUri
        // P1/C-5 — explicit MIME on the MAIN MediaItem (never rely on
        // Media3 inferring the type from the path extension: an
        // extension-less IPTV URL such as get.php?...&output=m3u8
        // was classified "progressive" and failed). The stored
        // mimeType wins; else StreamMime's extension + heuristics;
        // unknown stays null (never forced) — P2 covers that case.
        val mime = source.mimeType
            ?: StreamMime.getStreamMimeType(source.uri, forceHls = forceHls)
        val builder = MediaItem.Builder()
            .setUri(Uri.parse(source.uri))
            .setMediaId(source.id)
        if (mime != null) builder.setMimeType(mime)
        if (source.isLive) {
            // Stability before latency (technique 21) + catch-up 1.02-1.04x.
            builder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(10_000)
                    .setMinPlaybackSpeed(1.02f)
                    .setMaxPlaybackSpeed(1.04f)
                    .build()
            )
        }
        // External subtitles (SRT/ASS/VTT beside the video or chosen by user).
        source.subtitleUri?.let { subUri ->
            val subMime = when {
                subUri.endsWith(".ass", true) || subUri.endsWith(".ssa", true) ->
                    MimeTypes.TEXT_SSA
                subUri.endsWith(".vtt", true) -> MimeTypes.TEXT_VTT
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val sub = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUri))
                .setMimeType(subMime)
                .setLanguage("und")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(sub))
        }
        // Widevine DRM (licensed content only — never Netflix).
        // P7: HLS AES-128 (#EXT-X-KEY:METHOD=AES-128) is NATIVE HLS
        // whole-segment encryption — ExoPlayer decrypts it directly
        // through the same DataSource (same headers/UA). It is NEVER
        // configured as DRM here: only an explicit drmLicenseUrl on
        // the PlaySource creates a DrmConfiguration. SAMPLE-AES /
        // SAMPLE-AES-CTR (real DRM) would arrive the same way.
        source.drmLicenseUrl?.let { licenseUrl ->
            builder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                    .setLicenseUri(licenseUrl)
                    .build()
            )
        }
        val item = builder.build()
        // C-6: cache progressive VOD only — never live/HLS/DASH.
        val useCache = !source.isLive &&
            !StreamMime.isHlsMime(mime) && !StreamMime.isDashMime(mime)
        val (p, dataSourceFactory) = buildPlayer(source.headers, useCache, source.isLive)
        player = p
        surfaceView?.let { p.setVideoSurfaceView(it) }
        // C-5: build the HLS / DASH source EXPLICITLY (not via the
        // default factory's inference). With external subtitles the
        // DefaultMediaSourceFactory is used instead — it merges the
        // subtitle track, which the explicit factories do not.
        val mediaSource: MediaSource = if (source.subtitleUri == null) {
            when {
                StreamMime.isHlsMime(mime) ->
                    HlsMediaSource.Factory(dataSourceFactory).createMediaSource(item)
                StreamMime.isDashMime(mime) ->
                    DashMediaSource.Factory(dataSourceFactory).createMediaSource(item)
                else ->
                    DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(item)
            }
        } else {
            DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(item)
        }
        p.setMediaSource(mediaSource, startPositionMs)
        p.prepare()
        p.playWhenReady = true
        // Apply the pending speed/volume (set before prepare).
        p.setPlaybackSpeed(pendingSpeed)
        p.volume = pendingVolume.coerceIn(0f, 1f)
        gainProcessor.gain = if (pendingVolume > 1f) pendingVolume else 1f
        applyQualityPolicy()
        startPositionLoop()
    }

    private fun applyQualityPolicy() {
        // P-06: the policy caps are ceilings; the Auto ABR caps
        // (bandwidth × 0.8, screen/FHD size) only ever lower them.
        val policyBr = if (policy.maxBitrate >= Int.MAX_VALUE.toLong()) Int.MAX_VALUE
            else policy.maxBitrate.toInt()
        val maxBr = minOf(policyBr, abrMaxBitrate ?: Int.MAX_VALUE)
        val maxW = minOf(policy.maxWidth, abrMaxWidth)
        val maxH = minOf(policy.maxHeight, abrMaxHeight)
        val params = trackSelector.buildUponParameters()
            .setMaxVideoSize(maxW, maxH)
            .setMaxVideoBitrate(maxBr)
            .setForceHighestSupportedBitrate(!policy.allowAbrDownshift)
            // P-06: after 3 rebuffers, Auto stays on the lowest
            // variant for the rest of the item.
            .setForceLowestBitrate(downshifted)
            .build()
        trackSelector.parameters = params
    }

    /**
     * P-06 (Easy Xtream T-15): Auto ABR caps. With a bandwidth
     * estimate: highest variant at or below estimate × 0.8, size
     * capped at the screen. Without one (cold start): size capped
     * at the screen or FHD, whichever is smaller — never an
     * uncapped 4K guess on a phone.
     */
    private fun computeAbrCaps() {
        val dm = context.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val estimate = try {
            bandwidthMeter.bitrateEstimate
        } catch (_: Exception) {
            0L
        }
        if (estimate > 0) {
            val capped = (estimate * 0.8).toLong()
                .coerceIn(300_000L, Int.MAX_VALUE.toLong())
            abrMaxBitrate = capped.toInt()
            abrMaxWidth = screenW
            abrMaxHeight = screenH
        } else {
            abrMaxBitrate = null
            abrMaxWidth = minOf(screenW, 1920)
            abrMaxHeight = minOf(screenH, 1080)
        }
    }

    /** P-05: does the current item have a video track at all? */
    private fun hasVideoTrack(): Boolean {
        val p = player ?: return false
        return try {
            p.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * P-12 (Easy Xtream T-13): slow-connection diagnosis. At least
     * 80 KB were actually pulled, the measured throughput is under
     * 1.5 Mbps, and there is NO HTTP error code — so the failure is
     * the link, not the server. Returns the technical token (the
     * controller maps it to a user message); null otherwise.
     */
    private fun bandwidthDiagnosis(e: PlaybackException): String? {
        if (httpResponseCode(e) != null) return null
        val estimate = try {
            bandwidthMeter.bitrateEstimate
        } catch (_: Exception) {
            0L
        }
        return if (bytesLoadedTotal >= 80_000 && estimate > 0 &&
            estimate < 1_500_000
        ) {
            "slow-connection"
        } else {
            null
        }
    }

    private fun startPositionLoop() {
        // C-10: the old loop ran FOREVER after release() (the
        // `positionJobLaunched` flag was never reset and the scope
        // was never cancelled). The Job is now kept and cancelled
        // in release().
        if (positionJob?.isActive == true) return
        positionJob = scope.launch {
            var lastPos = -1L
            while (isActive && !released) {
                delay(500)
                val p = player ?: continue
                val pos = p.currentPosition
                if (pos != lastPos) {
                    lastPos = pos
                    _events.tryEmit(
                        EngineEvent.Position(pos, if (p.duration > 0) p.duration else 0L)
                    )
                    _events.tryEmit(EngineEvent.Buffered(p.bufferedPosition))
                }
            }
        }
    }

    override fun play() {
        player?.playWhenReady = true
        player?.play()
    }

    override fun pause() {
        player?.pause()
    }

    override fun stop() {
        player?.stop()
    }

    override fun release() {
        // P5: released=true FIRST, so every in-flight callback
        // drops out; then the same teardown as before.
        if (released) return
        released = true
        try { positionJob?.cancel() } catch (_: Throwable) {}
        positionJob = null
        releasePlayer()
        // G2: release the disk cache so the NEXT engine can create
        // its own SimpleCache on the same folder.
        releaseCache()
        try { scope.cancel() } catch (_: Throwable) {}
        _state.value = EngineState.Released
    }

    private fun releasePlayer() {
        try { player?.removeListener(exoListener) } catch (_: Throwable) {}
        try { player?.release() } catch (_: Throwable) {}
        player = null
    }

    override fun seekTo(positionMs: Long) {
        player?.seekTo(positionMs)
    }

    override fun setSpeed(speed: Float) {
        // Media3 preserves pitch by default (Sonic) — speed without chipmunks.
        pendingSpeed = speed
        player?.setPlaybackSpeed(speed)
    }

    override fun setVolume(volume: Float) {
        // 0..1: normal player volume. 1..2: device is already at max,
        // the extra gain comes from the audio processor (up to +100%).
        pendingVolume = volume
        player?.volume = volume.coerceIn(0f, 1f)
        gainProcessor.gain = if (volume > 1f) volume else 1f
    }

    fun audioSessionId(): Int = player?.audioSessionId ?: 0

    override fun selectAudioTrack(id: String?) {
        val p = player ?: return
        val params = trackSelector.buildUponParameters()
        // Match by language (contract §14), looked up from the published list.
        val lang = id?.let { wanted -> lastAudioTracks.firstOrNull { it.id == wanted }?.language }
        params.setPreferredAudioLanguage(lang)
        trackSelector.parameters = params.build()
        p.playWhenReady = true
    }

    override fun selectSubtitleTrack(id: String?) {
        val p = player ?: return
        val params = trackSelector.buildUponParameters()
        val lang = id?.let { wanted -> lastSubtitleTracks.firstOrNull { it.id == wanted }?.language }
        if (lang == null) {
            params.setPreferredTextLanguage(null)
            params.setSelectUndeterminedTextLanguage(false)
        } else {
            params.setPreferredTextLanguage(lang)
            params.setSelectUndeterminedTextLanguage(true)
        }
        trackSelector.parameters = params.build()
    }

    override fun attachSurface(surface: Any?) {
        surfaceView = surface as? SurfaceView
        player?.setVideoSurfaceView(surfaceView)
    }

    override fun setQualityPolicy(policy: QualityPolicy) {
        this.policy = policy
        applyQualityPolicy()
    }

    override fun currentPositionMs(): Long = player?.currentPosition ?: 0L
    override fun durationMs(): Long = player?.duration?.takeIf { it > 0 } ?: 0L
    override fun bufferedMs(): Long = player?.bufferedPosition ?: 0L
    override fun isPlaying(): Boolean = player?.isPlaying == true
}
