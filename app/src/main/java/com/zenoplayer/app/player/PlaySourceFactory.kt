package com.zenoplayer.app.player

import com.zenoplayer.app.data.ContentKind
import com.zenoplayer.app.data.LibraryItemEntity
import com.zenoplayer.app.data.M3uParser
import org.json.JSONObject

/**
 * PlaySource factory (v1.0.2, C-5): every PlaySource is built here
 * so `mimeType` and `headers` are ALWAYS filled — the four call
 * sites used to pass `emptyMap()` headers and no MIME at all.
 *
 * - mimeType: the stored value wins, else StreamMime detection
 *   (extension before '?' + IPTV heuristics, null when unknown).
 * - headers: the library item's stored playlist headers (P3), or
 *   the VLC `|` suffix of a pasted URL.
 * - isLive: channels are live; a pasted URL is live when it is HLS.
 *
 * NEVER put a PlaySource.uri / subtitleUri into a crash report —
 * headers here may contain a channel User-Agent / Referer, which
 * is user data: it rides to the ENGINES only, never to reporting.
 */
object PlaySourceFactory {

    /** PlaySource from a stored library item. */
    fun fromLibraryItem(item: LibraryItemEntity): PlaySource {
        return PlaySource(
            id = item.id,
            title = item.title,
            uri = item.uri,
            mimeType = StreamMime.getStreamMimeType(item.uri),
            isLive = item.kind == ContentKind.CHANNEL.name,
            headers = parseHeadersJson(item.headersJson),
            seriesId = item.seriesId,
            season = item.season,
            episodeIndex = item.episode ?: -1,
            // P-049: the declared manifest type rides to routeFor().
            manifestType = item.manifestType
        )
    }

    /** PlaySource from a pasted/opened URL (supports `|` headers). */
    fun fromUrl(url: String, title: String? = null): PlaySource {
        val (cleanUrl, pipeHeaders) = M3uParser.parseUrlHeaders(url.trim())
        val mime = StreamMime.getStreamMimeType(cleanUrl)
        return PlaySource(
            id = "stream-${cleanUrl.hashCode()}",
            uri = cleanUrl,
            title = title ?: cleanUrl,
            mimeType = mime,
            isLive = StreamMime.isHlsMime(mime) ||
                StreamMime.isHlsUrl(cleanUrl),
            headers = pipeHeaders
        )
    }

    /** Stored headers JSON ({"User-Agent":"…",…}) → map. Never throws. */
    fun parseHeadersJson(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            val obj = JSONObject(json)
            val out = mutableMapOf<String, String>()
            for (key in obj.keys()) {
                val v = obj.optString(key, "")
                if (v.isNotBlank()) out[key] = v
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
