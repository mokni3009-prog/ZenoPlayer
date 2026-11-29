package com.zenoplayer.app.ui.tv

import android.view.KeyEvent
import android.view.View

/**
 * Shared remote-control layer for the future TV UI (Leanback).
 *
 * The remote-control plan (full button map per screen + first-focus
 * rules + anticipated problems and solutions) is a REAL requirement
 * for the real app — not prototype-only. When the TV interface lands,
 * it implements the plan on top of this layer. v1.0.0 is phone-first:
 * nothing here is used by the phone UI and nothing here changes
 * phone behavior.
 *
 * Three things live here, once, shared by every TV screen:
 *  - focus memory (where the user was, per screen),
 *  - key handling (DPAD / OK / Back / media keys),
 *  - Back behavior (sheet first, then player, then screen).
 */
object TvRemote {

    /** Remembers the last focused view per screen key. */
    class FocusMemory {
        private val lastFocus = mutableMapOf<String, Int>()

        fun remember(screen: String, viewId: Int) {
            lastFocus[screen] = viewId
        }

        fun lastFocusedViewId(screen: String): Int? = lastFocus[screen]

        fun restore(root: View, screen: String): Boolean {
            val id = lastFocus[screen] ?: return false
            val view = root.findViewById<View>(id) ?: return false
            return view.requestFocus()
        }

        fun clear(screen: String) {
            lastFocus.remove(screen)
        }
    }

    /** Result of handling one key event. */
    enum class KeyResult { HANDLED, NOT_HANDLED, EXIT_SCREEN }

    /**
     * Central key routing. Screens call this first in
     * onKeyDown/onKeyUp; only keys it does not claim fall through to
     * the screen's own map. Media keys always go to the PlayerController.
     */
    fun routeKey(keyCode: Int, event: KeyEvent): KeyResult {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> KeyResult.NOT_HANDLED // screen's own map
            KeyEvent.KEYCODE_BACK -> KeyResult.EXIT_SCREEN
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_REWIND -> KeyResult.HANDLED // controller
            else -> KeyResult.NOT_HANDLED
        }
    }

    /** Back behavior: close the topmost layer first, never exit abruptly. */
    enum class BackLayer { SHEET, PLAYER, SCREEN }

    fun backLayer(openSheet: Boolean, playerOpen: Boolean): BackLayer {
        return when {
            openSheet -> BackLayer.SHEET
            playerOpen -> BackLayer.PLAYER
            else -> BackLayer.SCREEN
        }
    }
}
