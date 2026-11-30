package com.zenoplayer.app.player

/**
 * Stream MIME detection (v1.0.2, P1 — Prysm study).
 *
 * Adapted from Prysm's `getStreamMimeType()` (ExoPlayerController.kt),
 * Prysm 1.5.1, Copyright (c) dereferencex — MIT License. The function
 * is ported almost verbatim (extension read before '?', IPTV
 * heuristics, null when unknown) because Media3 infers the source
 * type from the path extension: an extension-less IPTV URL such as
 * `get.php?...&output=m3u8` was classified "progressive" and failed.
 * Returning null (never forcing a type) is what makes the one-shot
 * HLS retry (P2) possible.
 *
 * DASH detection (G4) is part of the same table: ".mpd" and "/dash/"
 * route to ExoPlayer with `application/dash+xml`.
 */
object StreamMime {

    const val HLS_MIME = "application/x-mpegURL"
    const val DASH_MIME = "application/dash+xml"
    /** P-018: raw MPEG-TS MIME, forced by the TS ladder rungs. */
    const val TS_MIME = "video/mp2t"

    /** MIME for [url], or null when the type cannot be determined. */
    fun getStreamMimeType(url: String, forceHls: Boolean = false): String? {
        if (forceHls) return HLS_MIME
        val lower = url.lowercase().substringBefore('?')
        return when {
            lower.endsWith(".m3u8") || lower.endsWith(".m3u") -> HLS_MIME
            lower.endsWith(".ts") -> "video/mp2t"
            lower.endsWith(".mpd") -> DASH_MIME
            lower.endsWith(".ism/") || lower.endsWith(".ismc") ||
                lower.contains(".ism/manifest") -> "application/vnd.ms-sstr+xml"
            lower.endsWith(".mp4") || lower.endsWith(".m4s") -> "video/mp4"
            lower.endsWith(".aac") -> "audio/aac"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".mkv") || lower.endsWith(".webm") -> "video/x-matroska"
            lower.endsWith(".flv") -> "video/x-flv"
            lower.endsWith(".mpg") || lower.endsWith(".mpeg") ||
                lower.endsWith(".mpe") -> "video/mpeg"
            lower.endsWith(".3gp") -> "video/3gpp"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".ogg") || lower.endsWith(".oga") -> "audio/ogg"
            lower.endsWith(".ac3") || lower.endsWith(".ec3") -> "audio/eac3"
            lower.endsWith(".f4v") -> "video/x-flv"
            lower.contains("/stream/") && lower.contains("channel") -> "video/mp2t"
            lower.contains("/play/") && lower.contains("stream") -> "video/mp2t"
            lower.contains("/live/") ||
                lower.contains("/stream/") ||
                lower.contains("/channel/") ||
                lower.contains("/hls/") ||
                lower.contains("/dash/") ||
                lower.contains("m3u8") -> HLS_MIME
            else -> null
        }
    }

    /** True when the URL looks like an IPTV/HLS stream (P2 trigger). */
    fun looksLikeIptv(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("/live/") || lower.contains("/stream/") ||
            lower.contains("/channel/") || lower.contains("/hls/") ||
            lower.contains("m3u8")
    }

    /** True for HLS (playlist) MIME. */
    fun isHlsMime(mimeType: String?): Boolean =
        mimeType == HLS_MIME ||
            mimeType == androidx.media3.common.MimeTypes.APPLICATION_M3U8

    /** True for DASH MIME. */
    fun isDashMime(mimeType: String?): Boolean = mimeType == DASH_MIME

    /** URL without its query string (extension tests must ignore `?token=`). */
    fun stripQuery(url: String): String = url.substringBefore('?')

    /** True when [url] (query stripped) ends with .m3u8. */
    fun isHlsUrl(url: String): Boolean =
        stripQuery(url).lowercase().endsWith(".m3u8")
}
