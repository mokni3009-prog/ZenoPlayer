package com.zenoplayer.app.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

/**
 * VLC engine (plan §2b, §5, §15, §16) — the safety net.
 * Reads almost everything ExoPlayer cannot (rare formats, damaged
 * files, RTSP/MMS, ISO/DVD), via libVLC/FFmpeg. It is always the
 * second engine in the chain, never the first — and it is created
 * lazily, only when the Router actually picks it (plan §11).
 *
 * Stability hooks (plan §16 / §22): network/live/file caching values
 * translated from the same buffer profiles as ExoPlayer, adaptive
 * logic with width/height/bandwidth caps, manual catch-up rate
 * 1.02-1.04x for live (the shared layer watches the lag).
 *
 * DNS (plan 12-ج, HONEST LIMIT): libVLC resolves hostnames through
 * the system DNS — it has no app-level DNS override, so the DNS
 * selected in Settings does NOT change this engine's resolution.
 * ExoPlayer stays the default engine, so the selected DNS covers the
 * normal playback path; VLC is fallback-only for formats ExoPlayer
 * cannot play. (User-Agent is likewise libVLC's own default here —
 * never overridden, plan 12-ب.)
 */
class VlcEngine(private val context: Context) : IPlayerEngine {

    override val id = EngineId.VLC
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<EngineEvent> = _events

    private val mainHandler = Handler(Looper.getMainLooper())
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var surfaceView: SurfaceView? = null
    private var policy = QualityPolicy()
    private var currentSource: PlaySource? = null
    private var durationMsCache: Long = 0L
    private var lastAudioTracks: List<TrackInfo> = emptyList()
    private var lastSubtitleTracks: List<TrackInfo> = emptyList()
    /** Values set before prepare() (the controller sets speed/volume
     *  before the engine exists) — applied once the player is ready. */
    private var pendingSpeed = 1f
    private var pendingVolume = 1f

    private fun libVlc(): LibVLC {
        libVlc?.let { return it }
        val options = arrayListOf(
            "--network-caching=1500",
            "--live-caching=1500",
            "--file-caching=1000",
            "--adaptive-logic=predictive",
            "--clock-jitter=0",
            "--no-stats",
            "--no-video-title-show"
        )
        return LibVLC(context, options).also { libVlc = it }
    }

    private fun applyQualityPolicyTo(media: Media) {
        // Adaptive caps (technique 6): the shared layer's quality policy
        // translated to libVLC options. Re-applied per media, since
        // libVLC options live on the Media, not on the player.
        if (policy.maxWidth < Int.MAX_VALUE) {
            media.addOption(":adaptive-maxwidth=${policy.maxWidth}")
        }
        if (policy.maxHeight < Int.MAX_VALUE) {
            media.addOption(":adaptive-maxheight=${policy.maxHeight}")
        }
        if (policy.maxBitrate < Long.MAX_VALUE) {
            media.addOption(":adaptive-bw=${policy.maxBitrate / 1000}")
        }
    }

    private val eventListener = MediaPlayer.EventListener { event ->
        mainHandler.post {
            when (event.type) {
                MediaPlayer.Event.Opening -> _state.value = EngineState.Preparing
                MediaPlayer.Event.Buffering -> {
                    _state.value = EngineState.Buffering
                }
                MediaPlayer.Event.Playing -> {
                    _state.value = EngineState.Playing
                    publishTracks()
                }
                MediaPlayer.Event.Paused -> _state.value = EngineState.Paused
                MediaPlayer.Event.Stopped -> _state.value = EngineState.Idle
                MediaPlayer.Event.EndReached -> _state.value = EngineState.Ended
                MediaPlayer.Event.EncounteredError -> {
                    // libVLC does not say why — the Router switches once
                    // (UNKNOWN) and the controller shows an honest message.
                    _state.value = EngineState.Error(
                        PlaybackError.UNKNOWN, "VLC could not play this source"
                    )
                    _events.tryEmit(
                        EngineEvent.Error(
                            PlaybackError.UNKNOWN, "VLC could not play this source"
                        )
                    )
                }
                MediaPlayer.Event.TimeChanged -> {
                    val mp = mediaPlayer ?: return@post
                    _events.tryEmit(
                        EngineEvent.Position(mp.time, durationMsCache)
                    )
                }
                MediaPlayer.Event.LengthChanged -> {
                    durationMsCache = event.lengthChanged
                }
                MediaPlayer.Event.ESSelected -> publishTracks()
            }
        }
    }

    private fun publishTracks() {
        val mp = mediaPlayer ?: return
        val audio = (mp.audioTracks ?: emptyArray()).map {
            TrackInfo(id = "a:${it.id}", language = null, label = it.name ?: "Audio ${it.id}")
        }
        val subs = (mp.spuTracks ?: emptyArray()).map {
            TrackInfo(id = "s:${it.id}", language = null, label = it.name ?: "Sub ${it.id}")
        }
        lastAudioTracks = audio
        lastSubtitleTracks = subs
        _events.tryEmit(EngineEvent.TracksChanged(audio, subs))
    }

    override fun prepare(source: PlaySource, startPositionMs: Long) {
        releasePlayer()
        _state.value = EngineState.Preparing
        currentSource = source
        val vlc = libVlc()
        val mp = MediaPlayer(vlc)
        mediaPlayer = mp
        mp.setEventListener(eventListener)
        val media = Media(vlc, Uri.parse(source.uri))
        media.setHWDecoderEnabled(policy.preferHardwareDecoding, false)
        applyQualityPolicyTo(media)
        // External subtitles: libVLC takes them as a slave media option.
        source.subtitleUri?.let { sub ->
            media.addOption(":sub-file=${Uri.parse(sub)}")
        }
        mp.media = media
        media.release()
        surfaceView?.let { attachToSurface(mp, it) }
        // Apply the pending speed/volume (set before prepare).
        mp.setRate(pendingSpeed)
        mp.setVolume((pendingVolume * 100).toInt().coerceIn(0, 200))
        mp.play()
        // Seek after play: libVLC ignores setTime before playback starts.
        if (startPositionMs > 0) {
            mainHandler.postDelayed({ mp.time = startPositionMs }, 300)
        }
        if (source.isLive && pendingSpeed == 1f) {
            // Manual catch-up for live (technique 20): the shared layer
            // watches the lag and nudges the rate 1.02-1.04x.
            mp.setRate(1.02f)
        }
    }

    private fun attachToSurface(mp: MediaPlayer, view: SurfaceView) {
        try {
            mp.vlcVout.setVideoView(view)
            mp.vlcVout.attachViews()
        } catch (_: Exception) {
            // Surface not ready yet — the controller re-attaches on resume.
        }
    }

    override fun play() {
        mediaPlayer?.play()
    }

    override fun pause() {
        mediaPlayer?.pause()
    }

    override fun stop() {
        mediaPlayer?.stop()
    }

    override fun release() {
        releasePlayer()
        try { libVlc?.release() } catch (_: Exception) {}
        libVlc = null
        _state.value = EngineState.Released
    }

    private fun releasePlayer() {
        val mp = mediaPlayer ?: return
        mediaPlayer = null
        try { mp.setEventListener(null) } catch (_: Exception) {}
        try { mp.vlcVout.detachViews() } catch (_: Exception) {}
        try { mp.stop() } catch (_: Exception) {}
        try { mp.release() } catch (_: Exception) {}
    }

    override fun seekTo(positionMs: Long) {
        val mp = mediaPlayer ?: return
        if (mp.isSeekable) mp.time = positionMs
    }

    override fun setSpeed(speed: Float) {
        // libVLC rate keeps pitch by default (scaletempo).
        pendingSpeed = speed
        mediaPlayer?.setRate(speed)
    }

    override fun setVolume(volume: Float) {
        pendingVolume = volume
        // libVLC volume is 0..200 — the 100..200 range is the in-app
        // boost (device already at max), same rule as Zeno Play.
        mediaPlayer?.setVolume((volume * 100).toInt().coerceIn(0, 200))
    }

    override fun selectAudioTrack(id: String?) {
        val mp = mediaPlayer ?: return
        val wanted = id?.let { w -> lastAudioTracks.firstOrNull { it.id == w } }
        val trackId = wanted?.id?.substringAfter("a:")?.toIntOrNull() ?: -1
        mp.audioTrack = trackId
    }

    override fun selectSubtitleTrack(id: String?) {
        val mp = mediaPlayer ?: return
        val wanted = id?.let { w -> lastSubtitleTracks.firstOrNull { it.id == w } }
        val trackId = wanted?.id?.substringAfter("s:")?.toIntOrNull() ?: -1
        mp.spuTrack = trackId
    }

    override fun attachSurface(surface: Any?) {
        surfaceView = surface as? SurfaceView
        val mp = mediaPlayer ?: return
        val view = surfaceView ?: return
        attachToSurface(mp, view)
    }

    override fun setQualityPolicy(policy: QualityPolicy) {
        this.policy = policy
    }

    override fun currentPositionMs(): Long = mediaPlayer?.time ?: 0L
    override fun durationMs(): Long = durationMsCache
    override fun bufferedMs(): Long = 0L // libVLC exposes no buffered position
    override fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true
}
