package com.zenoplayer.app.sources

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Interceptor
import okhttp3.Response

/**
 * ResponseDeadline (P-01 — OwnTV T-01, pattern only, no copied code):
 * a per-hop deadline for the ARRIVAL OF RESPONSE HEADERS, independent
 * of the read timeout.
 *
 * A silent server (headers never arrive) is cancelled as a TIMEOUT,
 * not left hanging until the read timeout: the interceptor schedules
 * a cancel of the call [deadlineMs] after dispatch, and cancels the
 * timer as soon as headers arrive. The body may then stream for as
 * long as the read timeout allows — the deadline guards headers
 * only, never the body.
 *
 * Cancellation caused by the deadline surfaces as a
 * [SocketTimeoutException] (not OkHttp's generic "Canceled"), so
 * the retry / switch logic treats it as a connection timeout
 * (a network failure that may be retried), never as a user cancel.
 *
 * "Per hop (panel then server)" in the study is the Xtream model
 * (panel API, then the stream server). Zeno Player has no panel:
 * each HTTP request here is one hop, and the deadline applies to
 * that hop. Applied to the playback/import HTTP clients
 * (ExoEngine, HlsProbe, SourceImporter) — the shared HTTP layer.
 */
object ResponseDeadline {

    /** Default: 4,000 ms per hop (OwnTV value). */
    const val DEFAULT_DEADLINE_MS = 4_000L

    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            ThreadFactory { r ->
                Thread(r, "zeno-response-deadline").apply { isDaemon = true }
            }
        )

    /** Interceptor: cancel the call if headers take longer than [deadlineMs]. */
    fun interceptor(deadlineMs: Long = DEFAULT_DEADLINE_MS): Interceptor =
        Interceptor { chain ->
            val call = chain.call()
            val deadlineFired = AtomicBoolean(false)
            val future = scheduler.schedule(
                {
                    if (deadlineFired.compareAndSet(false, true)) {
                        try {
                            call.cancel()
                        } catch (_: Exception) {
                        }
                    }
                },
                deadlineMs,
                TimeUnit.MILLISECONDS
            )
            try {
                val response: Response = chain.proceed(chain.request())
                future.cancel(false)
                response
            } catch (e: IOException) {
                future.cancel(false)
                // Our own cancel (deadline fired) reads as "Canceled":
                // re-throw as a timeout so callers classify it as a
                // connection failure, not a user cancellation.
                if (deadlineFired.get()) {
                    throw SocketTimeoutException(
                        "Response deadline exceeded (${deadlineMs}ms, no headers)"
                    )
                }
                throw e
            }
        }
}
