package com.zenoplayer.app.sources

import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * HTTP 429 Retry-After handling (v1.0.2, P-02 — OwnTV T-02,
 * pattern only, no copied code).
 *
 * When a playback request is rate-limited, the server's
 * `Retry-After` header is the authority: the value is honoured
 * literally (seconds, or an HTTP date). [record] parses it, stores
 * it for the tune-budget extension ([takeLastRetryAfterMs]), and
 * returns the wait in milliseconds (0 when absent/unparseable).
 *
 * The recorded wait is capped at 120 s: a longer server demand is
 * still recorded (so the coordinator can extend the budget by the
 * full amount) but the engine's in-interceptor sleep is bounded
 * separately (30 s, see ExoEngine) — an unbounded sleep on the
 * player's network thread would hang playback indefinitely.
 *
 * Session-scoped only (in-memory, no persistence): a rate limit
 * from a previous run must not delay the next one.
 */
object HttpRateLimit {

    /** Cap for the recorded wait (2 minutes). */
    const val MAX_RECORDED_WAIT_MS = 120_000L

    /** Last observed Retry-After wait, in ms (0 = none). */
    @Volatile
    var lastRetryAfterMs: Long = 0L
        private set

    /** Parse `Retry-After` from [response] and record it. */
    fun record(response: Response): Long {
        val raw = response.header("Retry-After")?.trim()
        val waitMs = parseRetryAfter(raw, response.receivedResponseAtMillis)
        lastRetryAfterMs = waitMs.coerceIn(0L, MAX_RECORDED_WAIT_MS)
        return lastRetryAfterMs
    }

    /** Take (and clear) the recorded wait, for the tune budget. */
    fun takeLastRetryAfterMs(): Long {
        val v = lastRetryAfterMs
        lastRetryAfterMs = 0L
        return v
    }

    /** `Retry-After: 120` (seconds) or an HTTP date. */
    fun parseRetryAfter(raw: String?, nowMs: Long): Long {
        if (raw.isNullOrBlank()) return 0L
        raw.toLongOrNull()?.let { seconds ->
            return (seconds * 1_000L).coerceAtLeast(0L)
        }
        return try {
            val fmt = SimpleDateFormat(
                "EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US
            )
            val date = fmt.parse(raw) ?: return 0L
            (date.time - nowMs).coerceAtLeast(0L)
        } catch (_: Exception) {
            0L
        }
    }
}
