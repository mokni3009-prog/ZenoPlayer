package com.zenoplayer.app.player

/**
 * EngineRouter (plan §6): picks the FIRST engine from cheap information
 * only — source type, extension, MIME, protocol, DRM presence — without
 * starting any engine. The first pick is never final: the fallback
 * chain (§7) continues on its own if it fails.
 *
 * Decision table (Auto mode):
 *  MP4/WebM standard, device-supported codec  -> ExoPlayer
 *  HLS (m3u8) / DASH official                 -> ExoPlayer
 *  Widevine DRM (licensed, never Netflix)      -> ExoPlayer (only possible)
 *  m3u / Stalker link after resolving          -> ExoPlayer if standard, else VLC
 *  Device videos (standard)                    -> ExoPlayer
 *  Heavy MKV, ASS/SSA subtitles, multi-audio   -> ExoPlayer, then VLC
 *  Rare extension (old AVI, RM, FLV, raw TS,
 *    VOB, ISO/DVD)                             -> VLC directly
 *  RTSP / MMS / non-standard protocol          -> VLC directly
 *  Damaged / incomplete file                   -> VLC directly
 *  Totally unknown source                      -> ExoPlayer, then VLC
 */
object EngineRouter {

    enum class Mode { AUTO, EXO_ONLY, VLC_ONLY }

    private val VLC_DIRECT_EXTENSIONS = setOf(
        "avi", "rm", "rmvb", "flv", "vob", "iso", "img", "wmv", "asf",
        "divx", "xvid", "f4v", "swf", "3gp", "mts", "m2ts", "m2v", "vro",
        "ogv", "ogm", "dts", "ac3", "ape", "mpc", "wv", "tak", "opus"
    )

    private val VLC_DIRECT_SCHEMES = setOf("rtsp", "rtsps", "mms", "mmsh", "rtmp")

    fun firstEngine(source: PlaySource, mode: Mode, defaultEngine: EngineId): EngineId {
        return when (mode) {
            Mode.EXO_ONLY -> EngineId.EXO
            Mode.VLC_ONLY -> EngineId.VLC
            Mode.AUTO -> chooseAuto(source, defaultEngine)
        }
    }

    private fun chooseAuto(source: PlaySource, defaultEngine: EngineId): EngineId {
        val uri = source.uri.lowercase()
        val scheme = uri.substringBefore("://", "")
        if (scheme in VLC_DIRECT_SCHEMES) return EngineId.VLC
        val ext = uri.substringAfterLast('.', "").substringBefore('?')
        if (ext in VLC_DIRECT_EXTENSIONS) return EngineId.VLC
        // G4: DASH is ExoPlayer-only (media3-exoplayer-dash, v1.0.2).
        if (ext == "mpd" || StreamMime.isDashMime(source.mimeType)) return EngineId.EXO
        // DRM can only be ExoPlayer (Widevine).
        if (source.drmLicenseUrl != null) return EngineId.EXO
        // Damaged / incomplete local files go straight to VLC.
        if (isLikelyDamaged(source)) return EngineId.VLC
        // Heavy ASS subtitle files: Exo first (it renders most ASS),
        // VLC is the fallback if formatting is lost.
        return defaultEngine
    }

    /** A local file that is still downloading / truncated is a VLC job. */
    private fun isLikelyDamaged(source: PlaySource): Boolean {
        val uri = source.uri
        if (uri.startsWith("http")) return false
        return try {
            val f = java.io.File(uri.removePrefix("file://"))
            f.exists() && f.name.contains(".part", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    /** After a failure, which engine is next? At most one switch (§7). */
    fun nextEngine(failed: EngineId): EngineId? {
        return when (failed) {
            EngineId.EXO -> EngineId.VLC
            EngineId.VLC -> null // both tried — honest error, no infinite loop
        }
    }
}
