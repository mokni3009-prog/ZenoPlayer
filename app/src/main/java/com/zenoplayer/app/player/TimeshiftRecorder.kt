package com.zenoplayer.app.player

/**
 * P-076 — Timeshift: pause a live stream and resume from the
 * paused point (up to 60 s back), or jump back to the live edge.
 *
 * The window itself is the engine's back-buffer (ExoPlayer
 * `setBackBuffer(60_000, true)` — 60 s of live kept behind the
 * playhead). This class is the controller-side state: when the
 * pause started, whether the window is still valid, and how far
 * behind live the viewer is.
 *
 * The 60 s window is a hard limit of the buffer: pausing longer
 * than 60 s means the paused point scrolled out of the buffer —
 * resuming then jumps to the oldest buffered point, never to a
 * black screen. [isWindowValid] tells the controller which case
 * it is in.
 */
class TimeshiftRecorder {

    /** Back-buffer window (ms) — matches the engine's setBackBuffer. */
    companion object {
        const val WINDOW_MS = 60_000L
    }

    private var pausedAtMs: Long = 0L
    private var pausedPositionMs: Long = 0L

    /** True while a live pause is in progress. */
    val isTimeshifted: Boolean get() = pausedAtMs != 0L

    /** Pause a live stream at [positionMs] (the playhead). */
    fun pauseLive(positionMs: Long) {
        pausedAtMs = System.currentTimeMillis()
        pausedPositionMs = positionMs
    }

    /** How long the live pause has lasted (ms). */
    fun pausedForMs(): Long =
        if (pausedAtMs == 0L) 0L else System.currentTimeMillis() - pausedAtMs

    /** True when the paused point is still inside the 60 s window. */
    fun isWindowValid(): Boolean = pausedForMs() <= WINDOW_MS

    /** The paused position (the resume point when still valid). */
    fun pausedPositionMs(): Long = pausedPositionMs

    /** Back to the live edge: clear the timeshift state. */
    fun goLive() {
        pausedAtMs = 0L
        pausedPositionMs = 0L
    }
}
