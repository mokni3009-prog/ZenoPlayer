package com.zenoplayer.app.player

/**
 * P-027 — staged recovery policy (pure object, no Android, no I/O).
 *
 * One failed attempt moves through the stages in order:
 *   resync ×2 → reconnect ×1 → fail + cooldown.
 * A reconnect (a fresh session) only makes sense when the item has
 * actually played for a while — reconnecting a stream that never
 * played is just the same failure again, so a reconnect is only
 * allowed when [playedSeconds] ≥ 10.
 *
 * The DELAY of each attempt comes from the coordinator's
 * per-mode/per-category retry table (P-045); this object only
 * decides the STAGE and whether a further attempt is allowed at
 * all. The 800 ms resync settle is a floor: every table delay is
 * already ≥ 2 s, so the table value always wins.
 */
object RecoveryPolicy {

    enum class Stage { RESYNC, RECONNECT, FAIL }

    const val RESYNC_DELAY_FLOOR_MS = 800L
    const val RECONNECT_MIN_PLAYED_SECONDS = 10L

    /**
     * Stage of the attempt with index [attempt] (0-based: 0 = first
     * retry after the first failure). Attempts 0 and 1 are resyncs,
     * attempt 2 is the reconnect (gated on [playedSeconds]), attempt
     * 3 and later fail.
     */
    fun stageFor(attempt: Int, playedSeconds: Long): Stage = when {
        attempt < 0 -> Stage.FAIL
        attempt < 2 -> Stage.RESYNC
        attempt == 2 -> if (playedSeconds >= RECONNECT_MIN_PLAYED_SECONDS) {
            Stage.RECONNECT
        } else {
            Stage.FAIL
        }
        else -> Stage.FAIL
    }

    /** True when another silent attempt is allowed at all. */
    fun mayRetry(attempt: Int, playedSeconds: Long): Boolean =
        stageFor(attempt, playedSeconds) != Stage.FAIL
}
