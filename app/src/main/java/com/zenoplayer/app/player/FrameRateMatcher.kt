package com.zenoplayer.app.player

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView

/**
 * P-078 — AFR (automatic frame-rate matching).
 *
 * The display refresh rate follows the video's frame rate, so a
 * 25 fps stream plays on a 50 Hz display and a 24 fps film on
 * 48 Hz — no judder from a 60 Hz panel. Applied through
 * [android.view.Surface.setFrameRate] (API 31+), debounced 1200 ms
 * so a mid-stream fps change does not flicker the panel. Below
 * API 31 the matcher is a no-op (the platform has no API for it).
 * An fps of 0 (unknown) or a value outside 10..240 never applies.
 */
class FrameRateMatcher {

    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var lastAppliedFps: Float = 0f

    /** Apply [fps] to the surface of [view] (debounced 1200 ms). */
    fun apply(view: SurfaceView?, fps: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (view == null) return
        if (fps < 10f || fps > 240f) return
        if (fps == lastAppliedFps) return
        pending?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            pending = null
            if (fps == lastAppliedFps) return@Runnable
            try {
                view.holder.surface.setFrameRate(
                    fps,
                    android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                )
                lastAppliedFps = fps
            } catch (_: Exception) {
                // A surface that is gone or a panel that refuses
                // the rate: AFR is best-effort, never a failure.
            }
        }
        pending = task
        handler.postDelayed(task, 1200)
    }

    /** Cancel a pending apply (engine released / item changed). */
    fun cancel() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
    }
}
