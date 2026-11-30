package com.zenoplayer.app.sources

import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.VlcUserAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * P-020 — content sniff for AMBIGUOUS links only.
 *
 * When the MIME is unknown (no extension, no heuristic match) the
 * engine asks the server what the bytes are: the first 16 KB +
 * the Content-Type. The result is cached by URL for the session —
 * the same URL is never probed twice. Clear links (a known
 * extension) skip the probe entirely.
 *
 * Detection (in order):
 *  1. Content-Type: application/vnd.apple.mpegurl /
 *     application/x-mpegURL → HLS; video/mp2t → TS;
 *     application/dash+xml → DASH.
 *  2. Body prefix: "#EXTM3U" → HLS; MPEG-TS sync bytes (0x47 at
 *     0, 188, 376) → TS.
 *  3. Anything else → null (the caller keeps the MIME unknown and
 *     the one-shot HLS retry covers the failure).
 *
 * Never throws; a timeout or an error returns null. 4 s cap — an
 * inconclusive sniff never blocks playback.
 */
object ContentSniffer {

    private const val PROBE_BYTES = 16 * 1024L
    private const val TIMEOUT_MS = 4_000L

    private val cache = ConcurrentHashMap<String, String>()

    private val http = OkHttpClient.Builder()
        .dns(DnsConfig.currentDns)
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .addInterceptor(ResponseDeadline.interceptor())
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** MIME for [url], or null when it cannot be determined. */
    suspend fun sniff(url: String, headers: Map<String, String> = emptyMap()): String? {
        cache[url]?.let { return it }
        val mime = withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) { sniffOnce(url, headers) }
        }
        if (mime != null) cache[url] = mime
        return mime
    }

    private fun sniffOnce(url: String, headers: Map<String, String>): String? {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-${PROBE_BYTES - 1}")
        val channelUa = headers.entries.firstOrNull {
            it.key.equals("User-Agent", ignoreCase = true)
        }?.value
        if (channelUa != null) reqBuilder.header("User-Agent", channelUa)
        for ((k, v) in headers) {
            if (!k.equals("User-Agent", ignoreCase = true)) {
                reqBuilder.header(k, v)
            }
        }
        return try {
            http.newCall(reqBuilder.build()).execute().use { resp ->
                val ct = resp.header("Content-Type")
                    ?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                when (ct) {
                    "application/vnd.apple.mpegurl",
                    "application/x-mpegurl" -> return@use "application/x-mpegURL"
                    "video/mp2t" -> return@use "video/mp2t"
                    "application/dash+xml" -> return@use "application/dash+xml"
                }
                val body = resp.body ?: return@use null
                val bytes = body.byteStream().use { input ->
                    val buf = ByteArray(1024)
                    var read = 0
                    while (read < buf.size) {
                        val n = input.read(buf, read, buf.size - read)
                        if (n < 0) break
                        read += n
                    }
                    buf.copyOf(read)
                }
                when {
                    bytes.size >= 7 &&
                        String(bytes, 0, 7, Charsets.US_ASCII) == "#EXTM3U" ->
                        "application/x-mpegURL"
                    bytes.size >= 377 && bytes[0] == 0x47.toByte() &&
                        bytes[188] == 0x47.toByte() &&
                        bytes[376] == 0x47.toByte() -> "video/mp2t"
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
