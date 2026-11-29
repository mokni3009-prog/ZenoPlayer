package com.zenoplayer.app.ui

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration

/**
 * Device-type detection (plan §8 + the UI-detection rule):
 * - TV: the system declares itself (Leanback feature / UI_MODE_TYPE_TELEVISION).
 * - Tablet vs phone: smallest screen width — sw >= 600dp is a tablet.
 * The app never guesses: it asks the system, at startup, and picks the
 * matching layout. v1.0.0 ships the phone UI; the tablet layout (sw600dp)
 * and the Leanback TV UI are later milestones that plug into this same
 * detection.
 */
object AppTheme {

    fun isTv(context: Context): Boolean {
        val pm = context.packageManager
        if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return true
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    fun isTablet(context: Context): Boolean {
        return context.resources.configuration.smallestScreenWidthDp >= 600
    }
}
