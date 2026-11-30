package com.zenoplayer.app.sources

import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.VlcUserAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * P-079 — multi-host probe (graded probe, before the tune).
 *
 * Before a tune starts, the host gets one cheap probe (HEAD, 2.5 s
 * timeout): a dead host fails FAST with the exact reason instead of
 * burning the retry ladder + the engine switch on a server that
 * will never answer. A live host costs one HEAD request.
 *
 * The multi-host RACE (try several mirrors in parallel, keep the
 * first that answers) has NO data in Player — one host per item —
 * so only the single-host probe is implemented; the race is
 * recorded as partial in the CHECKLIST.
 *
 * The probe never throws; an inconclusive result (timeout, any
 * error) returns null and playback proceeds normally — the engines
 * decide. Only a DEFINITIVE failure (a connection-level refusal
 * that proves the host is down) returns a reason.
 */
object HostProbe {

    private const val TIMEOUT_MS = 2_500L

    sealed class ProbeResult {
        object Ok : ProbeResult()
        /** Inconclusive — proceed with playback, engines decide. */
        object Inconclusive : ProbeResult()
        /** Definitive: the host is down — fail fast, like HlsProbe. */
        data class Dead(val reason: String) : ProbeResult()
    }

    private val http = OkHttpClient.Builder()
        .dns(DnsConfig.currentDns)
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .connectTimeout(2_500, TimeUnit.MILLISECONDS)
        .readTimeout(2_500, TimeUnit.MILLISECONDS)
        .callTimeout(2_500, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    suspend fun probe(url: String, headers: Map<String, String> = emptyMap()): ProbeResult {
        if (!url.startsWith("http", ignoreCase = true)) return ProbeResult.Ok
        return withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) { probeOnce(url, headers) }
        } ?: ProbeResult.Inconclusive
    }

    private fun probeOnce(url: String, headers: Map<String, String>): ProbeResult {
        val reqBuilder = Request.Builder().url(url).head()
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
                // Any HTTP answer — even a 4xx/5xx — proves the host
                // is alive; the engines handle the status.
                ProbeResult.Ok
            }
        } catch (e: java.net.UnknownHostException) {
            ProbeResult.Dead("DNS: ${e.message ?: "unknown host"}")
        } catch (e: java.net.ConnectException) {
            ProbeResult.Dead("connect: ${e.message ?: "refused"}")
        } catch (_: Exception) {
            // Timeout / SSL / anything else: inconclusive — the
            // engines decide, the probe never blocks playback.
            ProbeResult.Inconclusive
        }
    }
}
