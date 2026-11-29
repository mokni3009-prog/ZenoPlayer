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
 * results. Crash reports are sent automatically (on by default,
 * opt-out in Settings) like Zeno Play, so a crash can actually be
 * fixed; a crash the user never reports is a crash that never gets
 * fixed.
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

    /**
     * Global crash handler (v1.0.1 — Android 9 launch-crash fix):
     * v1.0.0 had NO uncaught-exception handler at all (the App
     * comment claimed one was installed) and report() was gated
     * behind errorReporting which defaulted OFF, so no crash report
     * ever reached the server. The handler (a) ALWAYS saves the
     * full stack trace to Logs/zeno-player.log on the device (no
     * network, no privacy issue), and (b) sends the crash report
     * to the server automatically when reporting is on. The send
     * is SYNCHRONOUS with short timeouts: the process is dying,
     * an async coroutine would never finish. Then it chains to
     * the previous default handler so the system still shows the
     * crash dialog.
     */
    fun installCrashHandler(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            try {
                com.zenoplayer.app.data.DeviceStorage.writeLog(
                    appContext, "crash",
                    "${t.javaClass.simpleName}: ${t.message}\n${t.stackTraceToString()}"
                )
            } catch (_: Exception) {
            }
            try {
                if (com.zenoplayer.app.Prefs.errorReporting) {
                    sendSync(
                        buildPayload(
                            "crash",
                            t.message ?: t.javaClass.simpleName,
                            t.stackTraceToString()
                        )
                    )
                }
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, t)
        }
    }

    /** Blocking POST with short timeouts (crash path only — the
     *  process is dying, waiting is pointless). Never throws. */
    private fun sendSync(payload: JSONObject) {
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(VlcUserAgent.userAgentInterceptor())
                .dns(DnsConfig.currentDns)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val body = payload.toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(ENDPOINT).post(body).build()
            client.newCall(req).execute().close()
        } catch (_: Exception) {
        }
    }

    private fun buildPayload(
        type: String,
        message: String,
        stackTrace: String?,
        extra: Map<String, String> = emptyMap()
    ): JSONObject = JSONObject().apply {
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

    fun report(
        context: Context,
        type: String,
        message: String,
        stackTrace: String? = null,
        extra: Map<String, String> = emptyMap()
    ) {
        if (!com.zenoplayer.app.Prefs.errorReporting) return
        val payload = buildPayload(type, message, stackTrace, extra)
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
