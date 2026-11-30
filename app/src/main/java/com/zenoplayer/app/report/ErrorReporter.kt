package com.zenoplayer.app.report

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Error reporter (v1.0.2 redesign, plan §20).
 *
 * PAYLOAD CONTRACT (literal, per the crash-reporter worker):
 *  - `type` (string), `message` (REQUIRED — a report without it is
 *    dropped by the server), `stacktrace`, `app_version`,
 *    `version_code`, `device_model`, `device_brand`,
 *    `android_version`, `sdk_int`, `context` (JSON object).
 *  - The table has NO `app` column: the app name rides INSIDE
 *    `context` as `context.app = "zeno-player"`.
 *  - Allowed types: `crash`, `prev-session-crashed`,
 *    `prev-session-interrupted`, `playback-giveup`, `self-test`.
 *  The v1.0.1 fields (`stack`, `version`, `device`, `android`,
 *  `extra`) are gone — the worker never read them.
 *
 * PRIVACY — strict scrubbing (rule 12-d): NO user data ever leaves
 * the device. Every report field goes through [CrashScrubber]
 * before sending: URLs, MACs, IPs, file paths, credential
 * parameters, .m3u/.m3u8 tokens and bare domains are redacted, and
 * any report that still contains user data after scrubbing is
 * REJECTED and never sent. The FULL trace is always kept in the
 * on-device log (Logs/zeno-player.log) — scrubbing applies to
 * SENDING only. A `PlaySource.uri` / `subtitleUri` must NEVER
 * appear in any report field.
 *
 * RELIABILITY — the crash path is DISK ONLY, no network:
 *  - the crash handler writes the log + enqueues the scrubbed
 *    report to disk SYNCHRONOUSLY (with fsync) and NOTHING else
 *    (the old synchronous send died with
 *    NetworkOnMainThreadException on main-thread crashes, so
 *    reports were lost);
 *  - ALL network runs on one single-thread background dispatcher
 *    ([ioScope]): [flushPendingReports] only launches work there
 *    and returns immediately, so Application.onCreate never blocks
 *    and never touches the network on the main thread;
 *  - the queue file is only ever mutated under [queueLock], and the
 *    flush re-reads the file before removing sent lines, so reports
 *    enqueued during a flush are never lost.
 *  - the report-path User-Agent is the FIXED string
 *    "VLC/3.0.25 LibVLC/3.0.25" — never `VlcUserAgent.value`
 *    (a native libVLC call that must not run on the crash path).
 */
object ErrorReporter {

    private const val ENDPOINT = "https://zeno-crash-reporter.streammaster.workers.dev/report"

    /** Fixed report-path User-Agent (never a native call). */
    const val REPORT_USER_AGENT = "VLC/3.0.25 LibVLC/3.0.25"

    /** Pending (unsent) reports, one JSON object per line. Private files dir. */
    private const val QUEUE_FILE = "pending-crash-reports.jsonl"

    /** Max queued reports — oldest dropped first. */
    private const val MAX_QUEUED = 50

    /** P-075: cap on the message and the stack trace (chars each). */
    const val MAX_PAYLOAD_TEXT_CHARS = 2048

    /**
     * P-075 — Log Viewer backend: the last [maxLines] lines of the
     * local log (Logs/zeno-player.log), scrubbed the same way as a
     * report (no URLs, no user data — the viewer shows technical
     * lines only). The viewer UI itself is blocked by the UI
     * freeze; this accessor is the backend it will read.
     */
    fun readLocalLogs(context: Context, maxLines: Int = 200): List<String> {
        return try {
            val file = java.io.File(
                com.zenoplayer.app.data.DeviceStorage.subfolder(context, "Logs"),
                "zeno-player.log"
            )
            if (!file.exists()) return emptyList()
            val lines = file.readLines()
            val tail = lines.takeLast(maxLines.coerceAtLeast(1))
            tail.mapNotNull { line ->
                CrashScrubber.scrubReport(line, "", emptyMap())?.first
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Written by the PlaybackService while an item is loaded; deleted
     *  on a clean stop. Present at startup = the previous session ended
     *  while playback was active (crash inside the video engine /
     *  native code, or a kill). Technical context ONLY — engine,
     *  live/VOD, timestamp. Never a title or a URL. */
    private const val SESSION_MARKER_FILE = "playback-session.marker"

    /** All network + queue read-modify-write work runs here, on ONE
     *  background thread — never on the main thread, never in
     *  parallel with itself. */
    private val ioScope = CoroutineScope(
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "zeno-player-report-io").apply { isDaemon = true }
        }.asCoroutineDispatcher() + SupervisorJob()
    )

    /** Guards every queue-file mutation (enqueue / remove / flush
     *  rewrite). The lock is NEVER held across network I/O: the
     *  crash-path enqueue must not wait behind a slow send. */
    private val queueLock = Any()

    /** True while a flush is running; a second flush request is
     *  skipped (the running one re-checks the queue before it ends). */
    private val flushInFlight = AtomicBoolean(false)

    /** True once [installCrashHandler] has run — installing twice
     *  would chain the handler to itself and double-report. */
    private val handlerInstalled = AtomicBoolean(false)

    private val http = OkHttpClient.Builder()
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("User-Agent", REPORT_USER_AGENT)
                    .build()
            )
        }
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private var appVersion = "1.0.0"
    private var versionCode = 1

    /** Reads versionName + versionCode from PackageManager. */
    fun init(context: Context) {
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            versionCode = info.versionCode
            appVersion = info.versionName ?: appVersion
        } catch (_: Exception) {
        }
    }

    /** Reporting is ON by default, opt-out in Settings. Read through
     *  runCatching so the crash handler can be installed BEFORE
     *  Prefs.init (see ZenoPlayerApp.onCreate): if Prefs is not ready
     *  yet, reporting defaults to ON rather than throwing inside
     *  the handler. Never throws. */
    fun reportingEnabled(): Boolean =
        runCatching { Prefs.errorReporting }.getOrDefault(true)

    // ------------------------------------------------------------------
    // Playback context (§19): technical-only snapshot, updated by the
    // PlayerController at every phase change. Read at build time so a
    // crash report says WHERE playback was, never WHAT was playing.
    // ------------------------------------------------------------------

    @Volatile
    private var playbackEngine: String? = null
    @Volatile
    private var playbackPhase: String = "idle"
    @Volatile
    private var playbackIsLive: Boolean? = null
    @Volatile
    private var playbackPositionSec: Long? = null
    @Volatile
    private var lastStabilityAction: String? = null
    @Volatile
    private var networkClass: String? = null

    /**
     * Called by PlayerController on phase changes (preparing /
     * playing / paused / seeking / switching / background / idle).
     * The phase lives in a `@Volatile` var in the controller and is
     * mirrored here. Never throws.
     */
    fun updatePlaybackContext(
        engine: String? = null,
        phase: String? = null,
        isLive: Boolean? = null,
        positionSec: Long? = null,
        lastAction: String? = null,
        network: String? = null
    ) {
        try {
            if (engine != null) playbackEngine = engine
            if (phase != null) playbackPhase = phase
            if (isLive != null) playbackIsLive = isLive
            if (positionSec != null) playbackPositionSec = positionSec
            if (lastAction != null) lastStabilityAction = lastAction
            if (network != null) networkClass = network
        } catch (_: Exception) {
        }
    }

    fun setPhase(phase: String) {
        playbackPhase = phase
    }

    // ------------------------------------------------------------------
    // Crash handler
    // ------------------------------------------------------------------

    /**
     * Global crash handler (real): (a) ALWAYS saves the full stack
     * trace to Logs/zeno-player.log on the device (no network, no
     * privacy issue), (b) persists the scrubbed report to the local
     * queue SYNCHRONOUSLY with fsync — the process is dying, so the
     * disk write is the whole delivery guarantee; there is
     * deliberately NO network send here (on the main thread it
     * throws NetworkOnMainThreadException, and on any thread the
     * process can die mid-send), (c) chains to the previous default
     * handler so the system still shows the crash dialog. The queued
     * report is flushed in the background on the next app start.
     * Catches [Throwable] (not Exception) — including
     * OutOfMemoryError, which gets a MINI payload (message + type +
     * memory, no full stack trace).
     *
     * Install this FIRST in Application.onCreate, before any other
     * initialisation — any code that runs before it is unprotected.
     */
    fun installCrashHandler(context: Context) {
        if (!handlerInstalled.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            try {
                com.zenoplayer.app.data.DeviceStorage.writeLog(
                    appContext, "crash",
                    "${t.javaClass.simpleName}: ${t.message}\n${t.stackTraceToString()}"
                )
            } catch (_: Throwable) {
            }
            try {
                if (reportingEnabled()) {
                    val isOom = t is OutOfMemoryError
                    val payload = buildPayload(
                        appContext,
                        "crash",
                        t.message ?: t.javaClass.simpleName,
                        if (isOom) null else t.stackTraceToString(),
                        isOom = isOom
                    )
                    if (payload != null) {
                        // Synchronous, fsync'd — must complete before
                        // the process dies. No network here, ever.
                        enqueue(appContext, payload)
                    } else {
                        com.zenoplayer.app.data.DeviceStorage.writeLog(
                            appContext, "crash",
                            "Report rejeté : données utilisateur après nettoyage"
                        )
                    }
                }
            } catch (_: Throwable) {
            }
            try {
                previous?.uncaughtException(thread, t)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Build a report payload per the server contract. Returns null
     * when the report contains user data that cannot be cleaned —
     * the caller must DROP it. Only generic technical fields are
     * ever put in the payload. Never throws.
     *
     * P-075: the message and the stack trace are capped at 2048
     * characters each (a runaway stack must never bloat the queue
     * or the request).
     */
    fun buildPayload(
        context: Context,
        type: String,
        message: String,
        stackTrace: String?,
        extra: Map<String, String> = emptyMap(),
        isOom: Boolean = false
    ): JSONObject? {
        return try {
            if (message.isBlank()) return null
            val scrubbed = CrashScrubber.scrubReport(message, stackTrace ?: "", extra)
                ?: return null
            val (rawMessage, rawStack, cleanExtra) = scrubbed
            val cleanMessage = rawMessage.take(MAX_PAYLOAD_TEXT_CHARS)
            val cleanStack = rawStack.take(MAX_PAYLOAD_TEXT_CHARS)
            val ctx = JSONObject()
            ctx.put("app", "zeno-player")
            for ((k, v) in cleanExtra) ctx.put(k, v)
            // Playback phase / memory (§19) — technical only.
            playbackEngine?.let { ctx.put("engine", it) }
            ctx.put("phase", playbackPhase)
            playbackIsLive?.let { ctx.put("isLive", it) }
            playbackPositionSec?.let { ctx.put("positionSec", it) }
            lastStabilityAction?.let { ctx.put("lastStabilityAction", it) }
            networkClass?.let { ctx.put("networkClass", it) }
            appendMemoryInfo(context, ctx)
            if (isOom) ctx.put("oom", true)
            JSONObject().apply {
                put("type", type)
                put("message", cleanMessage)
                put("stacktrace", cleanStack)
                put("app_version", appVersion)
                put("version_code", versionCode)
                put("device_model", Build.MODEL)
                put("device_brand", Build.MANUFACTURER)
                put("android_version", Build.VERSION.RELEASE)
                put("sdk_int", Build.VERSION.SDK_INT)
                put("context", ctx)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Memory snapshot (MB) into [ctx]. Never throws. */
    private fun appendMemoryInfo(context: Context, ctx: JSONObject) {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            ctx.put("memAvailMB", mi.availMem / (1024 * 1024))
            ctx.put("memTotalMB", mi.totalMem / (1024 * 1024))
            ctx.put("memLow", mi.lowMemory)
            ctx.put("nativeHeapMB", Debug.getNativeHeapAllocatedSize() / (1024 * 1024))
            val rt = Runtime.getRuntime()
            ctx.put("javaHeapMB", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
        } catch (_: Exception) {
        }
    }

    /**
     * Build + scrub + enqueue SYNCHRONOUSLY (disk only). Returns true
     * when the report is safely queued. Used by [report] (inside
     * ioScope) and by the self-test, which must only show
     * "report_sent" AFTER a successful enqueue.
     */
    fun enqueueReport(
        context: Context,
        type: String,
        message: String,
        stackTrace: String? = null,
        extra: Map<String, String> = emptyMap()
    ): Boolean {
        if (!reportingEnabled()) return false
        val payload = buildPayload(context, type, message, stackTrace, extra)
            ?: return false
        enqueue(context.applicationContext, payload)
        return true
    }

    fun report(
        context: Context,
        type: String,
        message: String,
        stackTrace: String? = null,
        extra: Map<String, String> = emptyMap()
    ) {
        if (!reportingEnabled()) return
        // Serial background dispatcher: network is allowed here, and
        // queue mutations stay serialised with the flush.
        ioScope.launch {
            val appContext = context.applicationContext
            val payload = buildPayload(appContext, type, message, stackTrace, extra)
                ?: run {
                    // Rejected: user data survived scrubbing. Keep the
                    // fact in the local log only — never send it.
                    try {
                        com.zenoplayer.app.data.DeviceStorage.writeLog(
                            appContext, "report",
                            "Rapport '$type' rejeté : données utilisateur après nettoyage"
                        )
                    } catch (_: Exception) {
                    }
                    return@launch
                }
            enqueue(appContext, payload)
            if (sendPayload(payload)) {
                removeFromQueue(appContext, payload)
            }
            // On failure it stays queued — flushed on the next start.
        }
    }

    fun reportCrash(context: Context, t: Throwable) {
        report(
            context, "crash",
            t.message ?: t.javaClass.simpleName,
            if (t is OutOfMemoryError) null else t.stackTraceToString()
        )
    }

    /**
     * "Previous session crashed" (generic session flag, NOT the
     * playback marker — see [checkPreviousSession]): the last run
     * was still in the foreground when it died, so it never exited
     * cleanly. Called from Application.onCreate on the main thread:
     * the enqueue is disk-only (synchronous, safe), the send is
     * handed to [flushPendingReports] in the background.
     * Technical context ONLY: last Activity class name, session age,
     * app version + SDK (already in every payload). Never a title,
     * a URL or any user text.
     */
    fun reportPreviousSessionCrashed(
        context: Context,
        lastActivity: String,
        prevStartedAt: Long
    ) {
        if (!reportingEnabled()) return
        val ageSec = if (prevStartedAt > 0) {
            (System.currentTimeMillis() - prevStartedAt) / 1000
        } else {
            -1
        }
        val payload = buildPayload(
            context, "prev-session-crashed",
            "Previous session ended while in foreground (no clean exit)",
            null,
            mapOf(
                "lastActivity" to lastActivity,
                "prevSessionAgeSec" to ageSec.toString()
            )
        ) ?: return
        enqueue(context.applicationContext, payload)
        flushPendingReports(context)
    }

    // ------------------------------------------------------------------
    // Pending-report queue (private files dir — never leaves the device
    // except as a scrubbed report to the crash endpoint).
    // ------------------------------------------------------------------

    private fun queueFile(context: Context): File =
        File(context.applicationContext.filesDir, QUEUE_FILE)

    /** Synchronous append + fsync: the crash path relies on this
     *  being durable BEFORE the dying process is killed. Caps the
     *  queue at [MAX_QUEUED] (oldest dropped). Never throws. Safe to
     *  call from any thread (including the main thread — disk only,
     *  no network). */
    private fun enqueue(context: Context, payload: JSONObject) {
        synchronized(queueLock) {
            try {
                val file = queueFile(context)
                FileOutputStream(file, true).use { out ->
                    out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                // Cap: drop oldest lines beyond MAX_QUEUED.
                val lines = file.readLines().filter { it.isNotBlank() }
                if (lines.size > MAX_QUEUED) {
                    val kept = lines.takeLast(MAX_QUEUED)
                    file.writeText(kept.joinToString("\n", postfix = "\n"))
                }
            } catch (_: Exception) {
            }
        }
    }

    /** Remove ONE occurrence of [payload] from the queue (a report
     *  that was just sent). Re-reads the file under the lock, so
     *  reports enqueued concurrently are preserved. Never throws.
     *  Call only from [ioScope]. */
    private fun removeFromQueue(context: Context, payload: JSONObject) {
        synchronized(queueLock) {
            removeLines(context, listOf(payload.toString()))
        }
    }

    /** Remove one occurrence of each line in [lines] from the queue
     *  file, reading the CURRENT content (reports enqueued after the
     *  flush started are kept). Caller must hold [queueLock]. */
    private fun removeLines(context: Context, lines: List<String>) {
        try {
            val file = queueFile(context)
            if (!file.exists() || lines.isEmpty()) return
            val remaining = file.readLines().filter { it.isNotBlank() }.toMutableList()
            for (line in lines) remaining.remove(line) // first occurrence only
            if (remaining.isEmpty()) file.delete()
            else file.writeText(remaining.joinToString("\n", postfix = "\n"))
        } catch (_: Exception) {
        }
    }

    /** Blocking POST. Background thread ONLY — never call this from
     *  the main thread (NetworkOnMainThreadException) or from the
     *  crash handler (dying process). Never throws. */
    private fun sendPayload(payload: JSONObject): Boolean {
        return try {
            val body = payload.toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(ENDPOINT).post(body).build()
            http.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Flush the pending queue (call on app start). Returns
     * IMMEDIATELY — all work runs on the background [ioScope], so
     * this is safe to call from Application.onCreate on the main
     * thread. Sends every queued scrubbed report (up to 3 passes);
     * reports that still fail stay queued for the next start. A
     * second call while a flush is running is skipped. Never throws.
     */
    fun flushPendingReports(context: Context) {
        if (!reportingEnabled()) return
        if (!flushInFlight.compareAndSet(false, true)) return
        ioScope.launch {
            try {
                val appContext = context.applicationContext
                var pass = 0
                while (pass < 3) {
                    pass++
                    val lines = synchronized(queueLock) {
                        val file = queueFile(appContext)
                        if (!file.exists()) emptyList()
                        else file.readLines().filter { it.isNotBlank() }
                    }
                    if (lines.isEmpty()) break
                    val sent = mutableListOf<String>()
                    for (line in lines) {
                        val payload = try {
                            JSONObject(line)
                        } catch (_: Exception) {
                            null
                        }
                        // Corrupt line: mark sent so it is dropped
                        // instead of retried on every start.
                        if (payload == null || sendPayload(payload)) sent += line
                    }
                    synchronized(queueLock) { removeLines(appContext, sent) }
                    if (sent.size < lines.size) break // rest failed: retry next start
                }
            } catch (_: Exception) {
            } finally {
                flushInFlight.set(false)
            }
        }
    }

    // ------------------------------------------------------------------
    // Previous-session marker (crashes the handler never sees).
    // ------------------------------------------------------------------

    private fun markerFile(context: Context): File =
        File(context.applicationContext.filesDir, SESSION_MARKER_FILE)

    /**
     * Called by the PlaybackService while an item is loaded (engine +
     * live/VOD only — never a title or a URL). Deleted on a clean stop.
     */
    fun markPlaybackSessionActive(context: Context, engine: String, isLive: Boolean) {
        try {
            markerFile(context).writeText(
                "engine=$engine;live=$isLive;startedAt=${System.currentTimeMillis()}"
            )
        } catch (_: Exception) {
        }
    }

    /** Called by the PlaybackService / PlayerController on a clean stop. */
    fun clearPlaybackSessionMarker(context: Context) {
        try {
            markerFile(context).delete()
        } catch (_: Exception) {
        }
    }

    /**
     * Call on app start: if the marker is present, the previous session
     * ended while playback was active (crash inside the video engine /
     * native code, or a kill) — send that scrubbed context, then clear
     * the marker. Never throws. This only covers playback; crashes
     * elsewhere are covered by the generic session flag —
     * [reportPreviousSessionCrashed].
     */
    fun checkPreviousSession(context: Context) {
        try {
            val marker = markerFile(context)
            if (!marker.exists()) return
            val raw = marker.readText().trim()
            marker.delete()
            if (!reportingEnabled()) return
            val engine = Regex("engine=([^;]+)").find(raw)?.groupValues?.get(1) ?: "unknown"
            val isLive = raw.contains("live=true")
            val startedAt = Regex("startedAt=(\\d+)").find(raw)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val ageSec = if (startedAt > 0) {
                (System.currentTimeMillis() - startedAt) / 1000
            } else {
                -1
            }
            report(
                context, "prev-session-interrupted",
                "Previous session ended while playback was active",
                extra = mapOf(
                    "engine" to CrashScrubber.scrub(engine),
                    "live" to isLive.toString(),
                    "sessionAgeSec" to ageSec.toString()
                )
            )
        } catch (_: Exception) {
        }
    }
}
