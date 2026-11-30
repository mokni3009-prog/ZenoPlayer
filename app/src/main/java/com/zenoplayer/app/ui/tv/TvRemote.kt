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

    // --- P-086: assignable remote shortcuts --------------------------
    // A key-code → action map: the remote's buttons do what the
    // user assigned, not what the app guessed. The map lives in
    // Prefs as JSON (key code → action name); the defaults below
    // are the sensible TV layout. Any key can be re-assigned by
    // writing a new map — the assignment UI is a future Settings
    // entry (the UI is frozen); the wiring point is
    // [dispatchShortcut], which PlayerActivity calls from its own
    // key handling when it has one.
    //
    // Actions are plain strings so the map survives a version
    // bump: an unknown action name is ignored, never a crash.

    /** The 26 assignable actions (the MASTER's list). */
    object ShortcutAction {
        const val PLAY_PAUSE = "play_pause"
        const val STOP = "stop"
        const val SEEK_FORWARD_10 = "seek_forward_10"
        const val SEEK_BACK_10 = "seek_back_10"
        const val SEEK_FORWARD_30 = "seek_forward_30"
        const val SEEK_BACK_30 = "seek_back_30"
        const val NEXT_CHANNEL = "next_channel"
        const val PREV_CHANNEL = "prev_channel"
        const val NEXT_EPISODE = "next_episode"
        const val PREV_EPISODE = "prev_episode"
        const val VOLUME_UP = "volume_up"
        const val VOLUME_DOWN = "volume_down"
        const val MUTE = "mute"
        const val FULLSCREEN = "fullscreen"
        const val SUBTITLES = "subtitles"
        const val AUDIO_TRACK = "audio_track"
        const val SPEED_UP = "speed_up"
        const val SPEED_DOWN = "speed_down"
        const val SPEED_RESET = "speed_reset"
        const val INFO = "info"
        const val GUIDE = "guide"
        const val FAVORITE = "favorite"
        const val BACK = "back"
        const val MENU = "menu"
        const val EXIT = "exit"
        const val GO_LIVE = "go_live"
        const val RECORD = "record"
    }

    /** Default key-code → action map (TV remote layout). */
    fun defaultShortcutMap(): Map<Int, String> = mapOf(
        KeyEvent.KEYCODE_DPAD_CENTER to ShortcutAction.PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to ShortcutAction.PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY to ShortcutAction.PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PAUSE to ShortcutAction.PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP to ShortcutAction.STOP,
        KeyEvent.KEYCODE_DPAD_RIGHT to ShortcutAction.SEEK_FORWARD_10,
        KeyEvent.KEYCODE_DPAD_LEFT to ShortcutAction.SEEK_BACK_10,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to ShortcutAction.SEEK_FORWARD_30,
        KeyEvent.KEYCODE_MEDIA_REWIND to ShortcutAction.SEEK_BACK_30,
        KeyEvent.KEYCODE_CHANNEL_UP to ShortcutAction.NEXT_CHANNEL,
        KeyEvent.KEYCODE_CHANNEL_DOWN to ShortcutAction.PREV_CHANNEL,
        KeyEvent.KEYCODE_MEDIA_NEXT to ShortcutAction.NEXT_EPISODE,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS to ShortcutAction.PREV_EPISODE,
        KeyEvent.KEYCODE_VOLUME_UP to ShortcutAction.VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN to ShortcutAction.VOLUME_DOWN,
        KeyEvent.KEYCODE_MUTE to ShortcutAction.MUTE,
        KeyEvent.KEYCODE_MENU to ShortcutAction.MENU,
        KeyEvent.KEYCODE_BACK to ShortcutAction.BACK,
        KeyEvent.KEYCODE_GUIDE to ShortcutAction.GUIDE,
        KeyEvent.KEYCODE_INFO to ShortcutAction.INFO,
        KeyEvent.KEYCODE_PROG_RED to ShortcutAction.FAVORITE,
        KeyEvent.KEYCODE_PROG_GREEN to ShortcutAction.GO_LIVE,
        KeyEvent.KEYCODE_PROG_YELLOW to ShortcutAction.SUBTITLES,
        KeyEvent.KEYCODE_PROG_BLUE to ShortcutAction.AUDIO_TRACK
    )

    private const val SHORTCUT_PREFS_KEY = "tv_remote_map"

    /** The current map: the stored JSON, or the defaults. */
    fun currentShortcutMap(): Map<Int, String> {
        return try {
            val raw = com.zenoplayer.app.Prefs.getRawString(SHORTCUT_PREFS_KEY)
            if (raw.isNullOrBlank()) return defaultShortcutMap()
            val obj = org.json.JSONObject(raw)
            val out = HashMap<Int, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val code = k.toIntOrNull() ?: continue
                val action = obj.optString(k, "")
                if (action.isNotBlank()) out[code] = action
            }
            if (out.isEmpty()) defaultShortcutMap() else out
        } catch (_: Exception) {
            defaultShortcutMap()
        }
    }

    /** Store a new map (key code → action name). */
    fun saveShortcutMap(map: Map<Int, String>) {
        try {
            val obj = org.json.JSONObject()
            for ((code, action) in map) obj.put(code.toString(), action)
            com.zenoplayer.app.Prefs.setRawString(SHORTCUT_PREFS_KEY, obj.toString())
        } catch (_: Exception) {
        }
    }

    /** The action assigned to [keyCode], or null (unassigned). */
    fun shortcutActionFor(keyCode: Int): String? = currentShortcutMap()[keyCode]

    /**
     * Dispatch a key event to its assigned action. Returns the
     * action name when the key is assigned (the caller executes
     * it), null when it is not (the caller handles the key
     * normally). Only KEY_DOWN events are dispatched.
     */
    fun dispatchShortcut(event: KeyEvent): String? {
        if (event.action != KeyEvent.ACTION_DOWN) return null
        return shortcutActionFor(event.keyCode)
    }
}
