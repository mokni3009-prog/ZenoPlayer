package com.zenoplayer.app.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import com.zenoplayer.app.VlcUserAgent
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
 * cannot play.
 *
 * v1.0.2 native-crash hardening (P5 — Prysm VlcPlayerController):
 * VLC events arrive on a native thread and the Surface can die
 * before release() runs, so every callback is guarded by a
 * `released` flag, every native call is wrapped in `catch
 * (Throwable)` (VLC throws native Errors, not Exceptions), and
 * release() follows the documented order: released=true →
 * setEventListener(null) → save position → null the references →
 * stop() → detachViews() → player.release() → libVLC.release().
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
    /** P5: set FIRST in release() — every native callback checks it
     *  before touching a MediaPlayer that may be mid-teardown. */
    @Volatile
    private var released = false
    /** C-2: play() is DEFERRED until a surface is attached. The old
     *  code called mp.play() in prepare() — before PlayerActivity
     *  even existed — so VLC rendered into a dead/missing surface. */
    private var pendingPlay = false
    private var pendingStartPositionMs: Long = 0L
    private var surfaceAttached = false
    /** Last error reason, for the controller's GiveUp report (C-8):
     *  libVLC's EncounteredError carries no detail, so the exact
     *  reason (e.g. the HLS probe failure) is attached by the
     *  controller instead of classifying everything UNKNOWN. */
    @Volatile
    var lastErrorReason: String? = null
        private set

    private fun libVlc(): LibVLC {
        libVlc?.let { return it }
        // P-10 (Prysm T-16): VLC caching unified at 3000 ms
        // (network / live / http / file) — was 1500/1500/1000 and
        // no http-caching. The same four values are also set on
        // the Media in prepare() (Prysm sets them in both places).
        val options = arrayListOf(
            "--network-caching=3000",
            "--live-caching=3000",
            "--http-caching=3000",
            "--file-caching=3000",
            "--adaptive-logic=predictive",
            "--clock-jitter=0",
            "--no-stats",
            "--no-video-title-show",
            // M2 (stability pack): reconnect + timeout + deinterlace.
            "--http-reconnect",
            "--http-timeout=10",
            "--deinterlace=1",
            "--deinterlace-mode=yadif"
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

    /** P-05: true once a video output exists (Vout event). */
    @Volatile
    private var firstVideoSeen = false
    /** P-05: the 8 s no-video check, armed on Playing. */
    private var noVideoRunnable: Runnable? = null

    private val eventListener = MediaPlayer.EventListener { event ->
        mainHandler.post {
            // P5 (2): an event can arrive after release() started
            // (native thread) — drop it before touching natives.
            if (released) return@post
            val mp = mediaPlayer ?: return@post
            when (event.type) {
                MediaPlayer.Event.Opening -> _state.value = EngineState.Preparing
                MediaPlayer.Event.Buffering -> {
                    _state.value = EngineState.Buffering
                }
                MediaPlayer.Event.Playing -> {
                    _state.value = EngineState.Playing
                    // P-05: 8 s after Playing, audio running with a
                    // video track but no video output = dead picture
                    // pipeline → hand over to the other engine.
                    armNoVideoCheck()
                    publishTracks()
                }
                MediaPlayer.Event.Vout -> {
                    // A video output exists: the picture pipeline
                    // is alive — the no-video check stands down.
                    if (event.voutCount > 0) {
                        firstVideoSeen = true
                        cancelNoVideoCheck()
                    }
                }
                MediaPlayer.Event.Paused -> _state.value = EngineState.Paused
                MediaPlayer.Event.Stopped -> _state.value = EngineState.Idle
                MediaPlayer.Event.EndReached -> _state.value = EngineState.Ended
                MediaPlayer.Event.EncounteredError -> {
                    // libVLC does not say why — the Router switches once
                    // (UNKNOWN) and the controller shows an honest message.
                    // C-8: the exact reason (HLS probe, if any) is
                    // attached by the controller at GiveUp time.
                    lastErrorReason = "VLC EncounteredError"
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
                    _events.tryEmit(
                        EngineEvent.Position(mp.time, durationMsCache)
                    )
                }
                MediaPlayer.Event.LengthChanged -> {
                    // Prysm rule: a "duration" over 24 h is not a
                    // duration at all (live) — report 0 (helps P6).
                    durationMsCache = if (event.lengthChanged > 86_400_000L) 0L
                    else event.lengthChanged
                }
                MediaPlayer.Event.ESSelected -> publishTracks()
            }
        }
    }

    /**
     * P-05: arm the no-video check on Playing. Fires once, 8 s
     * later, only if the engine is still playing, the media HAS a
     * video track, and no Vout ever appeared. Audio-only media
     * (no video track) never fires.
     */
    private fun armNoVideoCheck() {
        cancelNoVideoCheck()
        val check = Runnable {
            if (released) return@Runnable
            val mp = mediaPlayer ?: return@Runnable
            val hasVideo = try {
                mp.videoTracksCount > 0
            } catch (_: Throwable) {
                false
            }
            if (!firstVideoSeen && hasVideo && mp.isPlaying) {
                _events.tryEmit(EngineEvent.NoVideo)
            }
        }
        noVideoRunnable = check
        mainHandler.postDelayed(check, 8_000)
    }

    private fun cancelNoVideoCheck() {
        noVideoRunnable?.let { mainHandler.removeCallbacks(it) }
        noVideoRunnable = null
    }

    private fun publishTracks() {
        // P5 (5): never read MediaPlayer tracks while releasing.
        if (released) return
        val mp = mediaPlayer ?: return
        val audio = try {
            (mp.audioTracks ?: emptyArray()).map {
                TrackInfo(
                    id = "a:${it.id}",
                    language = languageFromTrackName(it.name),
                    label = it.name ?: "Audio ${it.id}"
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
        val subs = try {
            (mp.spuTracks ?: emptyArray()).map {
                TrackInfo(
                    id = "s:${it.id}",
                    language = languageFromTrackName(it.name),
                    label = it.name ?: "Sub ${it.id}"
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
        lastAudioTracks = audio
        lastSubtitleTracks = subs
        _events.tryEmit(EngineEvent.TracksChanged(audio, subs))
    }

    /**
     * H2: libVLC track descriptions carry no language field — only a
     * display name. Derive an ISO code when the name IS a language
     * ("English", "Français", "العربية", "en", "fr"…), else null.
     * The controller matches tracks by this language, so a null
     * here simply means "no language known" (never a wrong one).
     */
    private fun languageFromTrackName(name: String?): String? {
        val n = name?.trim()?.lowercase() ?: return null
        if (n.isEmpty()) return null
        return when {
            n == "en" || n.startsWith("english") -> "en"
            n == "fr" || n.startsWith("fran") || n.startsWith("french") -> "fr"
            n == "ar" || n.startsWith("arab") || n == "العربية" -> "ar"
            n == "de" || n.startsWith("deutsch") || n.startsWith("german") -> "de"
            n == "es" || n.startsWith("espa") || n.startsWith("spanish") -> "es"
            n == "it" || n.startsWith("ital") -> "it"
            n == "pt" || n.startsWith("portugu") -> "pt"
            n == "ru" || n.startsWith("russ") -> "ru"
            n == "tr" || n.startsWith("turk") -> "tr"
            n == "ja" || n.startsWith("japan") -> "ja"
            n == "zh" || n.startsWith("chinese") || n.startsWith("mandarin") -> "zh"
            n == "nl" || n.startsWith("dutch") -> "nl"
            n.matches(Regex("[a-z]{2,3}")) -> n
            else -> null
        }
    }

    override fun prepare(source: PlaySource, startPositionMs: Long) {
        released = false
        releasePlayer()
        firstVideoSeen = false
        cancelNoVideoCheck()
        _state.value = EngineState.Preparing
        currentSource = source
        pendingStartPositionMs = startPositionMs
        val vlc = libVlc()
        val mp = MediaPlayer(vlc)
        mediaPlayer = mp
        mp.setEventListener(eventListener)
        val media = Media(vlc, Uri.parse(source.uri))
        // C-3: hardware decoding with software fallback allowed.
        media.setHWDecoderEnabled(true, true)
        // P-10: the same unified 3000 ms caching on the Media.
        media.addOption(":network-caching=3000")
        media.addOption(":live-caching=3000")
        media.addOption(":http-caching=3000")
        media.addOption(":file-caching=3000")
        applyQualityPolicyTo(media)
        // P4 — UA + per-channel headers (rule 12-ب: the default UA
        // stays VLC on every request; a channel-specific User-Agent
        // from its playlist headers (P3) replaces it for that media).
        // Prysm passes the same set via :http-user-agent (once) +
        // :http-custom-header per header.
        val headers = source.headers
        val channelUa = headers.entries.firstOrNull {
            it.key.equals("User-Agent", ignoreCase = true)
        }?.value
        media.addOption(":http-user-agent=${channelUa ?: VlcUserAgent.value}")
        for ((key, value) in headers) {
            if (key.equals("User-Agent", ignoreCase = true)) continue
            media.addOption(":http-custom-header=$key: $value")
        }
        // External subtitles: libVLC takes them as a slave media option.
        source.subtitleUri?.let { sub ->
            media.addOption(":sub-file=${Uri.parse(sub)}")
        }
        mp.media = media
        media.release()
        // C-2: play ONLY once a surface is attached. Before
        // PlayerActivity exists there is no surface — the old code
        // played immediately into nothing.
        if (surfaceAttached && surfaceView != null) {
            surfaceView?.let { attachToSurface(mp, it) }
            startPlayback(mp)
        } else {
            pendingPlay = true
        }
        // Apply the pending speed/volume (set before prepare).
        mp.setRate(pendingSpeed)
        mp.setVolume((pendingVolume * 100).toInt().coerceIn(0, 200))
        if (source.isLive && pendingSpeed == 1f) {
            // Manual catch-up for live (technique 20): the shared layer
            // watches the lag and nudges the rate 1.02-1.04x.
            mp.setRate(1.02f)
        }
    }

    /** Starts playback + the deferred seek, once (prepare or attach). */
    private fun startPlayback(mp: MediaPlayer) {
        pendingPlay = false
        try {
            mp.play()
        } catch (_: Throwable) {
            return
        }
        // Seek after play: libVLC ignores setTime before playback starts.
        if (pendingStartPositionMs > 0) {
            val pos = pendingStartPositionMs
            mainHandler.postDelayed(
                { if (!released) try { mp.time = pos } catch (_: Throwable) {} },
                300
            )
        }
    }

    private fun attachToSurface(mp: MediaPlayer, view: SurfaceView) {
        try {
            // P5 (4): detach the old output before attaching the new
            // one — attachVideoOutput() can run several times (channel
            // switch, PiP return) and listeners/outputs must not stack.
            try { mp.vlcVout.detachViews() } catch (_: Throwable) {}
            mp.vlcVout.setVideoView(view)
            mp.vlcVout.attachViews()
            surfaceAttached = true
        } catch (_: Throwable) {
            // Surface not ready yet — the controller re-attaches on resume.
            surfaceAttached = false
        }
    }

    override fun play() {
        if (released) return
        val mp = mediaPlayer ?: return
        if (!surfaceAttached && surfaceView == null) {
            // No surface yet — defer until attachSurface() runs.
            pendingPlay = true
            return
        }
        try { mp.play() } catch (_: Throwable) {}
    }

    override fun pause() {
        if (released) return
        try { mediaPlayer?.pause() } catch (_: Throwable) {}
    }

    override fun stop() {
        if (released) return
        try { mediaPlayer?.stop() } catch (_: Throwable) {}
    }

    override fun release() {
        // P5 release order (Prysm): released=true FIRST so every
        // native callback drops out, then listeners off, then the
        // player teardown, then libVLC. catch (Throwable): VLC
        // throws native Errors, not Exceptions.
        if (released) return
        released = true
        pendingPlay = false
        surfaceAttached = false
        cancelNoVideoCheck()
        val mp = mediaPlayer
        val vlcLib = libVlc
        mediaPlayer = null
        libVlc = null
        surfaceView = null
        try {
            mp?.let {
                try { it.setEventListener(null) } catch (_: Throwable) {}
                try { it.stop() } catch (_: Throwable) {}
                try { it.vlcVout.detachViews() } catch (_: Throwable) {}
                try { it.release() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
        }
        try { vlcLib?.release() } catch (_: Throwable) {}
        _state.value = EngineState.Released
    }

    /** Releases the current player WITHOUT marking the engine
     *  released (prepare() reuses the engine). Order mirrors
     *  release(): listener off → stop → detach → release. */
    private fun releasePlayer() {
        val mp = mediaPlayer ?: return
        mediaPlayer = null
        surfaceAttached = false
        cancelNoVideoCheck()
        try { mp.setEventListener(null) } catch (_: Throwable) {}
        try { mp.stop() } catch (_: Throwable) {}
        try { mp.vlcVout.detachViews() } catch (_: Throwable) {}
        try { mp.release() } catch (_: Throwable) {}
    }

    override fun seekTo(positionMs: Long) {
        if (released) return
        val mp = mediaPlayer ?: return
        try { if (mp.isSeekable) mp.time = positionMs } catch (_: Throwable) {}
    }

    override fun setSpeed(speed: Float) {
        // libVLC rate keeps pitch by default (scaletempo).
        pendingSpeed = speed
        if (released) return
        try { mediaPlayer?.setRate(speed) } catch (_: Throwable) {}
    }

    override fun setVolume(volume: Float) {
        pendingVolume = volume
        // libVLC volume is 0..200 — the 100..200 range is the in-app
        // boost (device already at max), same rule as Zeno Play.
        if (released) return
        try {
            mediaPlayer?.setVolume((volume * 100).toInt().coerceIn(0, 200))
        } catch (_: Throwable) {
        }
    }

    override fun selectAudioTrack(id: String?) {
        if (released) return
        val mp = mediaPlayer ?: return
        val wanted = id?.let { w -> lastAudioTracks.firstOrNull { it.id == w } }
        val trackId = wanted?.id?.substringAfter("a:")?.toIntOrNull() ?: -1
        try { mp.audioTrack = trackId } catch (_: Throwable) {}
    }

    override fun selectSubtitleTrack(id: String?) {
        if (released) return
        val mp = mediaPlayer ?: return
        val wanted = id?.let { w -> lastSubtitleTracks.firstOrNull { it.id == w } }
        val trackId = wanted?.id?.substringAfter("s:")?.toIntOrNull() ?: -1
        try { mp.spuTrack = trackId } catch (_: Throwable) {}
    }

    override fun attachSurface(surface: Any?) {
        // C-2: surface=null DETACHES immediately (the old code only
        // nulled the reference — VLC kept drawing into a dead
        // surface). PlayerActivity.onDestroy is too late; the
        // detach also runs from onPause() / surfaceDestroyed().
        val view = surface as? SurfaceView
        if (view == null) {
            val mp = mediaPlayer
            surfaceView = null
            surfaceAttached = false
            if (mp != null && !released) {
                try { mp.vlcVout.detachViews() } catch (_: Throwable) {}
            }
            return
        }
        surfaceView = view
        val mp = mediaPlayer ?: return
        if (released) return
        attachToSurface(mp, view)
        // Deferred play (C-2): prepare() ran before the surface
        // existed — start now that it is attached.
        if (pendingPlay) startPlayback(mp)
    }

    override fun setQualityPolicy(policy: QualityPolicy) {
        this.policy = policy
    }

    override fun currentPositionMs(): Long =
        if (released) 0L else try { mediaPlayer?.time ?: 0L } catch (_: Throwable) { 0L }
    override fun durationMs(): Long = durationMsCache
    override fun bufferedMs(): Long = 0L // libVLC exposes no buffered position
    override fun isPlaying(): Boolean =
        if (released) false else try { mediaPlayer?.isPlaying == true } catch (_: Throwable) { false }
}
