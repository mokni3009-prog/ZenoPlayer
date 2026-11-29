package com.zenoplayer.app.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import com.zenoplayer.app.ui.FullScreenActivity
import com.zenoplayer.app.R

/**
 * Splash screen — the FIRST loading screen (user decision 2026-11-29).
 * Dark navy, centered Zeno Player logo (neon Z gold-to-cyan + play
 * triangle) with an elegant animation (pulsing neon glow gold-to-cyan
 * + moving shine + light pulse, logo stays clear and readable), app
 * name "Zeno Player", three promises in French, then the library.
 *
 * Duration: ONE AND A HALF SECONDS (1.5 s — user decision 2026-11-29
 * 13:12, corrected from 3 s). Tap skips immediately. Force full
 * screen (immersive) like the rest of the app.
 */
class SplashActivity : FullScreenActivity() {

    companion object {
        /** Splash duration in ms — 1.5 s, per the user's decision. */
        const val SPLASH_DURATION_MS = 1500L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var navigated = false

    private val goToLibrary = Runnable { navigate() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)

        val logo = findViewById<ImageView>(R.id.splashLogo)
        startLogoAnimation(logo)

        // Tap anywhere to skip.
        findViewById<View>(R.id.splashRoot).setOnClickListener { navigate() }

        handler.postDelayed(goToLibrary, SPLASH_DURATION_MS)
    }

    private fun startLogoAnimation(logo: ImageView) {
        // Pulsing neon glow: gentle scale pulse (logo stays readable).
        val pulse = ObjectAnimator.ofFloat(logo, "scaleX", 1f, 1.06f, 1f).apply {
            duration = 750
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val pulseY = ObjectAnimator.ofFloat(logo, "scaleY", 1f, 1.06f, 1f).apply {
            duration = 750
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        // Moving shine: subtle alpha shimmer.
        val shine = ObjectAnimator.ofFloat(logo, "alpha", 1f, 0.85f, 1f).apply {
            duration = 750
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        pulse.start()
        pulseY.start()
        shine.start()
    }

    private fun navigate() {
        if (navigated) return
        navigated = true
        handler.removeCallbacks(goToLibrary)
        startActivity(Intent(this, MainActivity::class.java))
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacks(goToLibrary)
        super.onDestroy()
    }
}
