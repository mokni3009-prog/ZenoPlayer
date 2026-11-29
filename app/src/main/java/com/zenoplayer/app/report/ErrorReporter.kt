package com.zenoplayer.app.report

import com.zenoplayer.app.DnsConfig

import com.zenoplayer.app.VlcUserAgent

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Error reporter (plan §20, from v1.0.0) — mirrors Zeno Play's client.
 * Reports are sent to صحبوش via the shared crash-reporter worker.
 * Payload includes app="zeno-player" so reports are distinguishable.
 * No listening/watching data is ever sent — only errors and self-test
 * results, and only with the user's consent (opt-in in Settings).
 */
object ErrorReporter {

    private const val ENDPOINT = "https://zeno-crash-reporter.streammaster.workers.dev/report"

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private var appVersion = "1.0.0"

    fun init(version: String) {
        appVersion = version
    }

    fun report(
        context: Context,
        type: String,
        message: String,
        stackTrace: String? = null,
        extra: Map<String, String> = emptyMap()
    ) {
        if (!com.zenoplayer.app.Prefs.errorReporting) return
        val payload = JSONObject().apply {
            put("app", "zeno-player")
            put("version", appVersion)
            put("type", type)
            put("message", message)
            put("stack", stackTrace ?: "")
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android", Build.VERSION.SDK_INT)
            put("ts", System.currentTimeMillis())
            val ex = JSONObject()
            extra.forEach { (k, v) -> ex.put(k, v) }
            put("extra", ex)
        }
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val body = payload.toString()
                    .toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url(ENDPOINT).post(body).build()
                http.newCall(req).execute().close()
            } catch (_: Exception) {
                // Reporting must never break playback.
            }
        }
    }

    fun reportCrash(context: Context, t: Throwable) {
        report(
            context, "crash",
            t.message ?: t.javaClass.simpleName,
            t.stackTraceToString()
        )
    }
}
