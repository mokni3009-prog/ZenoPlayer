package com.zenoplayer.app.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Engine identity — exactly two engines, never both active (plan §1, §4). */
enum class EngineId { EXO, VLC }

/** Unified error classification (plan §7). The UI and Router only ever
 *  see these classes, never library-specific codes. */
enum class PlaybackError {
    NETWORK,            // network cut / slow server — retry same engine
    SOURCE_NOT_FOUND,   // file/URL does not exist — no switch helps
    UNSUPPORTED_CODEC,  // codec unreadable — switch to the other engine
    CORRUPT_FILE,       // damaged file — switch to VLC
    DRM,                // unbreakable protection — stop and explain
    ENGINE_CRASH,       // engine died/froze — switch immediately + log
    UNKNOWN             // switch once, then honest message
}

/** What is being played. */
data class PlaySource(
    val id: String,
    val title: String,
    val uri: String,                 // file path, http(s) URL, rtsp://…
    val mimeType: String? = null,
    val isLive: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val drmLicenseUrl: String? = null,
    val subtitleUri: String? = null, // external subtitle file/URL
    val chapters: List<Chapter> = emptyList(),
    val introEndMs: Long? = null,    // source-provided intro marker
    val outroStartMs: Long? = null,  // source-provided outro marker
    val seriesId: String? = null,
    val season: Int? = null,
    val episodeIndex: Int = -1,
    val isVertical: Boolean = false,  // 9:16 — never force landscape
    /** Declared manifest type from KODIPROP (P-049: `hls` / `mpd`).
     *  A routing hint for routeFor(), never a header. */
    val manifestType: String? = null
)

data class Chapter(
    val title: String,
    val startMs: Long
)

data class TrackInfo(
    val id: String,          // engine-internal id (opaque to the UI)
    val language: String?,   // ISO code, e.g. "fr"
    val label: String,       // display name
    val format: String? = null
)

/** Unified quality policy (plan §15): one policy, translated per engine.
 *  "Highest quality" always means: no reduction, best stable variant. */
data class QualityPolicy(
    val preferHardwareDecoding: Boolean = true,
    val maxWidth: Int = Int.MAX_VALUE,
    val maxHeight: Int = Int.MAX_VALUE,
    val maxBitrate: Long = Long.MAX_VALUE,
    val allowAbrDownshift: Boolean = true // stability may step down first
)

/** Unified engine states (plan §5). */
sealed class EngineState {
    object Idle : EngineState()
    object Preparing : EngineState()
    object Ready : EngineState()
    object Playing : EngineState()
    object Paused : EngineState()
    object Buffering : EngineState()
    object Ended : EngineState()
    data class Error(val error: PlaybackError, val message: String) : EngineState()
    object Released : EngineState()
}

/** Unified engine events (plan §5). */
sealed class EngineEvent {
    data class Position(val positionMs: Long, val durationMs: Long) : EngineEvent()
    data class Buffered(val bufferedMs: Long) : EngineEvent()
    data class TracksChanged(val audio: List<TrackInfo>, val subtitles: List<TrackInfo>) : EngineEvent()
    data class VideoSize(val width: Int, val height: Int) : EngineEvent()
    data class Stalled(val stalledMs: Long) : EngineEvent()
    /**
     * P-12 diagnosis (technical token only, e.g. "slow-connection"):
     * why the failure happened, when the engine can tell. Never a
     * URL, never user data — the controller maps it to a message.
     */
    data class Error(
        val error: PlaybackError,
        val message: String,
        val diagnosis: String? = null,
        /** HTTP status when the engine knows it (P-028/P-050). */
        val httpCode: Int? = null
    ) : EngineEvent()
    /**
     * P-05: audio plays but no video frame arrived within 8 s of
     * READY (OwnTV T-07). The picture pipeline is dead even though
     * the position moves — the coordinator hands over to the other
     * engine, like a freeze.
     */
    object NoVideo : EngineEvent()
}

/** The single snapshot the Controller keeps (plan §4 rule 7).
 *  The engine dies, the state lives, the new engine resumes from it. */
data class PlaybackSnapshot(
    val positionMs: Long = 0L,
    val wasPlaying: Boolean = false,
    val speed: Float = 1f,
    val volume: Float = 1f,
    val audioLanguage: String? = null,
    val subtitleLanguage: String? = null,
    val audioTrackId: String? = null,
    val subtitleTrackId: String? = null
)

/**
 * The unified contract (plan §5). Every engine implements exactly this.
 * No engine talks to the UI, to AudioFocus, or to the other engine.
 */
interface IPlayerEngine {
    val id: EngineId
    val state: StateFlow<EngineState>
    val events: SharedFlow<EngineEvent>

    fun prepare(source: PlaySource, startPositionMs: Long) =
        prepare(source, startPositionMs, false)

    /** [softwareFirst] (P-046): rebuild the decoder with the
     *  software fallback enabled (ExoPlayer only; VLC ignores it). */
    fun prepare(source: PlaySource, startPositionMs: Long, softwareFirst: Boolean)

    /** Audio delay in ms (P-070): VLC applies it; ExoPlayer has no
     *  public API for it, so the default is a no-op — documented,
     *  never faked. */
    fun setAudioDelayMs(ms: Long) {}

    /** Subtitle sync offset in ms (P-070): VLC applies it via
     *  setSpuDelay; ExoPlayer has no public API — same rule. */
    fun setSubtitleSyncMs(ms: Long) {}

    /** Measured bandwidth estimate in bps (0 = unknown). The
     *  controller persists it every ~5 s (P-047). */
    fun bandwidthEstimateBps(): Long = 0L

    /** P-076: pause a live stream keeping the 60 s back-buffer
     *  (timeshift). Default = plain pause. */
    fun pauseLive() {
        pause()
    }

    /** P-076: return to the live edge after a timeshifted pause. */
    fun goLive() {}
    fun play()
    fun pause()
    fun stop()
    fun release()
    fun seekTo(positionMs: Long)
    fun setSpeed(speed: Float)
    fun setVolume(volume: Float) // 0..1 — the app volume at the Controller
    fun selectAudioTrack(id: String?)
    fun selectSubtitleTrack(id: String?)
    fun attachSurface(surface: Any?)
    fun setQualityPolicy(policy: QualityPolicy)

    /** Buffer profile for the current network (H3 — wired: the
     *  controller calls this from StabilityManager.bufferProfile()
     *  before prepare()). Default no-op: engines without adaptive
     *  buffers ignore it. */
    fun setBufferProfile(profile: StabilityManager.BufferProfile) {}
    fun currentPositionMs(): Long
    fun durationMs(): Long
    fun bufferedMs(): Long
    fun isPlaying(): Boolean
}
