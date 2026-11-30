package com.zenoplayer.app.player

/**
 * P-037 + P-044 — per-item cooldowns after a GiveUp (session-scoped,
 * in-memory; a restart clears them, by design — the user can always
 * retry after relaunching).
 *
 * Two rules, the longer one wins:
 *  - P-037 graded cooldown: 2 min after the 1st GiveUp, 10 min
 *    after the 2nd, 30 min after the 3rd and later.
 *  - P-044 dead-stream cooldown: 2 failures within 15 min → 1 h.
 *    A stream that fails twice in a quarter of an hour is dead for
 *    the hour; re-trying it every zap only burns the provider.
 *
 * A successful play clears the key (the stream is alive again).
 * The controller checks [remainingMs] BEFORE starting an item and
 * refuses with a clear message while the cooldown runs.
 */
class CooldownStore {

    private data class Record(
        var giveUps: Int = 0,
        var lastGiveUpMs: Long = 0L,
        val failures: ArrayDeque<Long> = ArrayDeque()
    )

    private val map = HashMap<String, Record>()

    /** Record a terminal failure (GiveUp) for [key]. */
    fun recordGiveUp(key: String) {
        val now = System.currentTimeMillis()
        val rec = map.getOrPut(key) { Record() }
        rec.giveUps++
        rec.lastGiveUpMs = now
        rec.failures.addLast(now)
        // Keep only the last 15 min of failures (P-044 window).
        while (rec.failures.isNotEmpty() &&
            now - rec.failures.first() > DEAD_STREAM_WINDOW_MS
        ) {
            rec.failures.removeFirst()
        }
    }

    /** Cooldown remaining for [key], 0 when the item may be played. */
    fun remainingMs(key: String): Long {
        val rec = map[key] ?: return 0L
        val now = System.currentTimeMillis()
        val graded = when (rec.giveUps) {
            0 -> 0L
            1 -> GRADED_FIRST_MS
            2 -> GRADED_SECOND_MS
            else -> GRADED_THIRD_MS
        }
        val gradedLeft = graded - (now - rec.lastGiveUpMs)
        // Dead-stream: 2 failures in the window → 1 h from the 2nd.
        val failuresInWindow = rec.failures.count { now - it <= DEAD_STREAM_WINDOW_MS }
        val deadLeft = if (failuresInWindow >= DEAD_STREAM_FAILURES) {
            DEAD_STREAM_COOLDOWN_MS - (now - rec.failures.last())
        } else {
            0L
        }
        return maxOf(gradedLeft, deadLeft, 0L)
    }

    /** The stream played — it is alive again. */
    fun clear(key: String) {
        map.remove(key)
    }

    companion object {
        const val GRADED_FIRST_MS = 2 * 60 * 1000L
        const val GRADED_SECOND_MS = 10 * 60 * 1000L
        const val GRADED_THIRD_MS = 30 * 60 * 1000L
        const val DEAD_STREAM_WINDOW_MS = 15 * 60 * 1000L
        const val DEAD_STREAM_FAILURES = 2
        const val DEAD_STREAM_COOLDOWN_MS = 60 * 60 * 1000L
    }
}
