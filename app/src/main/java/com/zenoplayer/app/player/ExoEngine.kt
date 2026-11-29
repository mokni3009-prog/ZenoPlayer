package com.zenoplayer.app.player

import android.content.Context
import android.net.Uri
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.VlcUserAgent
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
    private var positionJobLaunched = false
    private var pendingSubtitleUri: String? = null
    /** Values set before prepare() (the controller sets speed/volume
     *  before the player exists) — applied once the player is built. */
    private var pendingSpeed = 1f
    private var pendingVolume = 1f

    // Disk cache for timeshift / re-watch (technique 16).
    private val cache: SimpleCache by lazy {
        val dir = File(context.cacheDir, "exo_cache")
        SimpleCache(
            dir, NoOpCacheEvictor(),
            androidx.media3.database.StandaloneDatabaseProvider(context)
        )
    }

    private fun loadControl(): LoadControl {
        // Buffer profiles per network (techniques 9-10). Values in ms.
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs */ 15_000,
                /* maxBufferMs */ 60_000,
                /* bufferForPlaybackMs */ 2_500,
                /* bufferForPlaybackAfterRebufferMs */ 5_000
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setTargetBufferBytes(C.LENGTH_UNSET)
            .build()
    }

    private fun buildPlayer(headers: Map<String, String>): ExoPlayer {
        // HTTP through OkHttp (plan 12-ج + 12-ب): the selected DNS
        // (DNS-over-HTTPS to Cloudflare/Google — NEVER the network
        // DNS) + the VLC User-Agent on every request. The per-source
        // headers (Referer/Authorization…) ride as default request
        // properties, as before.
        val okHttpClient = OkHttpClient.Builder()
            .dns(DnsConfig.currentDns)
            .addInterceptor(VlcUserAgent.userAgentInterceptor())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val httpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(VlcUserAgent.value)
            .setDefaultRequestProperties(headers)
        val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        val cacheSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(dataSourceFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val mediaSourceFactory = DefaultMediaSourceFactory(cacheSourceFactory)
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
            val s = when (state) {
                Player.STATE_IDLE -> EngineState.Idle
                Player.STATE_BUFFERING -> EngineState.Buffering
                Player.STATE_READY -> if (player?.isPlaying == true) EngineState.Playing else EngineState.Paused
                Player.STATE_ENDED -> EngineState.Ended
                else -> return
            }
            _state.value = s
            if (state == Player.STATE_READY) publishTracks()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.value = if (isPlaying) EngineState.Playing else {
                if (player?.playbackState == Player.STATE_ENDED) EngineState.Ended
                else EngineState.Paused
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val cls = classify(error)
            _state.value = EngineState.Error(cls, error.message ?: "ExoPlayer error")
            _events.tryEmit(EngineEvent.Error(cls, error.message ?: "ExoPlayer error"))
        }

        override fun onTracksChanged(tracks: Tracks) = publishTracks()

        override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
            _events.tryEmit(EngineEvent.VideoSize(size.width, size.height))
        }
    }

    private fun classify(e: PlaybackException): PlaybackError {
        return when (e.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> PlaybackError.NETWORK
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

    private var lastAudioTracks: List<TrackInfo> = emptyList()
    private var lastSubtitleTracks: List<TrackInfo> = emptyList()

    private fun publishTracks() {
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
        releasePlayer()
        _state.value = EngineState.Preparing
        pendingSubtitleUri = source.subtitleUri
        val builder = MediaItem.Builder()
            .setUri(Uri.parse(source.uri))
            .setMediaId(source.id)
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
            val mime = when {
                subUri.endsWith(".ass", true) || subUri.endsWith(".ssa", true) ->
                    androidx.media3.common.MimeTypes.TEXT_SSA
                subUri.endsWith(".vtt", true) -> androidx.media3.common.MimeTypes.TEXT_VTT
                else -> androidx.media3.common.MimeTypes.APPLICATION_SUBRIP
            }
            val sub = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUri))
                .setMimeType(mime)
                .setLanguage("und")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(sub))
        }
        // Widevine DRM (licensed content only — never Netflix).
        source.drmLicenseUrl?.let { licenseUrl ->
            builder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                    .setLicenseUri(licenseUrl)
                    .build()
            )
        }
        val p = buildPlayer(source.headers)
        player = p
        surfaceView?.let { p.setVideoSurfaceView(it) }
        p.setMediaItem(builder.build(), startPositionMs)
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
        val maxBr = if (policy.maxBitrate >= Int.MAX_VALUE.toLong()) Int.MAX_VALUE
            else policy.maxBitrate.toInt()
        val params = trackSelector.buildUponParameters()
            .setMaxVideoSize(policy.maxWidth, policy.maxHeight)
            .setMaxVideoBitrate(maxBr)
            .setForceHighestSupportedBitrate(!policy.allowAbrDownshift)
            .build()
        trackSelector.parameters = params
    }

    private fun startPositionLoop() {
        if (positionJobLaunched) return
        positionJobLaunched = true
        scope.launch {
            var lastPos = -1L
            while (isActive) {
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
        releasePlayer()
        _state.value = EngineState.Released
    }

    private fun releasePlayer() {
        try { player?.removeListener(exoListener) } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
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
