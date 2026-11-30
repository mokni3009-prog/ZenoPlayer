package com.zenoplayer.app.sources

import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.VlcUserAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * HLS pre-check (v1.0.2, C-8): validates an HLS URL in the sources
 * layer BEFORE the engine's prepare(), so a dead source fails fast
 * with an EXACT reason instead of surfacing as a generic engine
 * error (and instead of burning the retry/switch budget on a URL
 * that can never play).
 *
 * What it fetches: the first ~2 KB only (Range request, short
 * timeouts), through the app's OkHttp client (DoH + VLC User-Agent).
 * What it checks: HTTP status, `Content-Type:
 * application/vnd.apple.mpegurl` (or `application/x-mpegURL`), a
 * `#EXTM3U` marker in the first bytes, and absence of a BOM.
 * A 200 carrying an HTML error page, or a 404 for the key/segment,
 * is a SOURCE failure — it triggers the fallback chain with the
 * exact reason recorded, it is not retried silently.
 *
 * Result contract: [ProbeResult.Ok] means "looks like a real HLS
 * playlist — proceed". [ProbeResult.SourceFailure] means "this URL
 * cannot play — exact reason attached". [ProbeResult.Inconclusive]
 * means "the probe itself could not run (network down, timeout…)"
 * — playback proceeds anyway and the engine decides (the probe
 * must never block playback on its own failure).
 */
object HlsProbe {

    sealed class ProbeResult {
        /** Real playlist (or a Content-Type that says so). */
        data class Ok(val contentType: String?) : ProbeResult()

        /** Definitive: the source cannot play. [reason] is technical
         *  only (status code / content type / missing marker) — never
         *  a URL or user data. */
        data class SourceFailure(val reason: String) : ProbeResult()

        /** Probe could not run — proceed, let the engine decide. */
        data class Inconclusive(val reason: String) : ProbeResult()
    }

    private const val MAX_PROBE_BYTES = 2048
    private const val CONNECT_TIMEOUT_S = 5L
    private const val READ_TIMEOUT_S = 5L

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        // P-01: ResponseDeadline (4 s for headers, per hop).
        .addInterceptor(ResponseDeadline.interceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    /** Probe [url] (http/https only; anything else is [ProbeResult.Ok]
     *  — local files and rtsp:// are not HTTP playlists). */
    suspend fun probe(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): ProbeResult = withContext(Dispatchers.IO) {
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext ProbeResult.Ok(null)
        }
        try {
            val builder = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-${MAX_PROBE_BYTES - 1}")
            for ((k, v) in headers) {
                // Never send a channel User-Agent twice: the interceptor
                // already stamps the default VLC UA; a channel UA replaces it.
                if (k.equals("User-Agent", ignoreCase = true)) builder.header(k, v)
                else builder.addHeader(k, v)
            }
            val req = builder.build()
            http.newCall(req).execute().use { resp ->
                val code = resp.code
                if (code == 404 || code == 410) {
                    return@withContext ProbeResult.SourceFailure("HTTP $code")
                }
                if (!resp.isSuccessful && code != 206) {
                    return@withContext ProbeResult.SourceFailure("HTTP $code")
                }
                val contentType = resp.header("Content-Type")
                    ?.substringBefore(';')?.trim()?.lowercase()
                val body = resp.body?.byteStream()?.use { stream ->
                    val buf = ByteArray(MAX_PROBE_BYTES)
                    var read = 0
                    var n = 0
                    while (read < MAX_PROBE_BYTES &&
                        stream.read(buf, read, MAX_PROBE_BYTES - read)
                            .also { n = it } != -1
                    ) {
                        read += n
                    }
                    buf.copyOf(read)
                } ?: ByteArray(0)
                // A UTF-8 BOM before #EXTM3U breaks naive parsers.
                val text = String(body, Charsets.UTF_8)
                    .removePrefix("\uFEFF")
                val hasMarker = text.contains("#EXTM3U")
                val isHlsType = contentType == "application/vnd.apple.mpegurl" ||
                    contentType == "application/x-mpegurl"
                val looksHtml = text.trimStart().startsWith("<", ignoreCase = true) ||
                    contentType?.contains("text/html") == true
                return@withContext when {
                    isHlsType && !looksHtml -> ProbeResult.Ok(contentType)
                    hasMarker -> ProbeResult.Ok(contentType)
                    looksHtml -> ProbeResult.SourceFailure(
                        "HTTP 200 with an HTML error page (not a playlist)"
                    )
                    // A 200 without a marker and without an HLS
                    // Content-Type is NOT definitive (some servers
                    // serve playlists as octet-stream) — inconclusive.
                    else -> ProbeResult.Inconclusive(
                        "no #EXTM3U marker in first $MAX_PROBE_BYTES bytes"
                    )
                }
            }
        } catch (e: Exception) {
            ProbeResult.Inconclusive(e.message ?: e.javaClass.simpleName)
        }
    }
}
