package com.zenoplayer.app

import android.content.Context
import android.content.SharedPreferences

/**
 * Single preferences store for Zeno Player (v1.0.0).
 * All defaults match the approved prototype: everything ON except the
 * optional network features, which are off by default (privacy first).
 */
object Prefs {

    private const val NAME = "zeno_player_prefs"
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    }

    /** Raw string access for JSON maps (P-086 remote shortcuts). */
    fun getRawString(key: String): String? = prefs.getString(key, null)
    fun setRawString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    private fun bool(key: String, def: Boolean) = prefs.getBoolean(key, def)
    private fun setBool(key: String, v: Boolean) = prefs.edit().putBoolean(key, v).apply()
    private fun str(key: String, def: String) = prefs.getString(key, def) ?: def
    private fun setStr(key: String, v: String) = prefs.edit().putString(key, v).apply()

    // --- Playback ---
    var defaultEngine: String
        get() = str("default_engine", "auto")
        set(v) = setStr("default_engine", v)

    var auraEnabled: Boolean
        get() = bool("aura", true)
        set(v) = setBool("aura", v)

    var gesturesEnabled: Boolean
        get() = bool("gestures", true)
        set(v) = setBool("gestures", v)

    var autoResume: Boolean
        get() = bool("auto_resume", true)
        set(v) = setBool("auto_resume", v)

    var skipIntro: Boolean
        get() = bool("skip_intro", true)
        set(v) = setBool("skip_intro", v)

    var skipOutro: Boolean
        get() = bool("skip_outro", true)
        set(v) = setBool("skip_outro", v)

    var autoNextEpisode: Boolean
        get() = bool("auto_next", true)
        set(v) = setBool("auto_next", v)

    // --- Network ---
    /** Selected DNS provider (plan 12-ج): "cloudflare" (default)
     *  or "google". Read at every lookup, so a switch in Settings
     *  applies to the next request without a restart. */
    var dnsProvider: String
        get() = str("dns_provider", "cloudflare")
        set(v) = setStr("dns_provider", v)

    /** First-launch storage onboarding shown (rule 12-د). */
    var storageOnboardingDone: Boolean
        get() = bool("storage_onboarding_done", false)
        set(v) = setBool("storage_onboarding_done", v)

    /** Last database backup time (ms since epoch). */
    var lastDbBackupMs: Long
        get() = prefs.getLong("last_db_backup_ms", 0L)
        set(v) = prefs.edit().putLong("last_db_backup_ms", v).apply()

    // --- Competitive features (P0/P1, all OFF by default where they
    //     touch the network; ON where they are purely local) ---
    var volumeBoost: Boolean
        get() = bool("volume_boost", false)
        set(v) = setBool("volume_boost", v)

    var nightMode: Boolean
        get() = bool("night_mode", false)
        set(v) = setBool("night_mode", v)

    var audioPassthrough: Boolean
        get() = bool("audio_passthrough", true)
        set(v) = setBool("audio_passthrough", v)

    var subtitlesAutoDownload: Boolean
        get() = bool("subs_autodownload", false)
        set(v) = setBool("subs_autodownload", v)

    /** Alias used by Settings (same key as subtitlesAutoDownload). */
    var subtitleDownload: Boolean
        get() = subtitlesAutoDownload
        set(v) { subtitlesAutoDownload = v }

    var equalizerEnabled: Boolean
        get() = bool("equalizer_enabled", false)
        set(v) = setBool("equalizer_enabled", v)

    var castEnabled: Boolean
        get() = bool("cast_enabled", false)
        set(v) = setBool("cast_enabled", v)

    /** Crash reports are ON by default (opt-out in Settings) — like
     *  Zeno Play: a crash must reach صحبوش or it can never be
     *  fixed. Only errors and self-test results are ever sent,
     *  never any listening/watching data. */
    var errorReporting: Boolean
        get() = bool("error_reporting", true)
        set(v) = setBool("error_reporting", v)

    var pipAuto: Boolean
        get() = bool("pip_auto", true)
        set(v) = setBool("pip_auto", v)

    var backgroundPlay: Boolean
        get() = bool("background_play", true)
        set(v) = setBool("background_play", v)

    var sleepTimerMinutes: Int
        get() = prefs.getInt("sleep_timer", 0)
        set(v) = prefs.edit().putInt("sleep_timer", v).apply()

    var kidsLock: Boolean
        get() = bool("kids_lock", false)
        set(v) = setBool("kids_lock", v)

    var playbackSpeed: Float
        get() = prefs.getFloat("playback_speed", 1f)
        set(v) = prefs.edit().putFloat("playback_speed", v).apply()

    /** 10-band equalizer levels in dB, stored as a comma-separated string. */
    var eqBands: FloatArray
        get() {
            val raw = prefs.getString("eq_bands", null) ?: return FloatArray(10)
            val parts = raw.split(',').mapNotNull { it.toFloatOrNull() }
            return if (parts.size == 10) parts.toFloatArray() else FloatArray(10)
        }
        set(v) = prefs.edit()
            .putString("eq_bands", v.joinToString(",")).apply()

    /** OpenSubtitles API key (empty = subtitle download off). */
    var openSubtitlesKey: String
        get() = prefs.getString("opensubtitles_key", "") ?: ""
        set(v) = prefs.edit().putString("opensubtitles_key", v).apply()

    /** TMDb API key (empty = posters/metadata lookup off). */
    var tmdbKey: String
        get() = prefs.getString("tmdb_key", "") ?: ""
        set(v) = prefs.edit().putString("tmdb_key", v).apply()

    /** P-070: audio delay in ms (applied in VLC; ExoPlayer has no
     *  public API for it — documented, not faked). */
    var audioDelayMs: Long
        get() = prefs.getLong("audio_delay_ms", 0L)
        set(v) = prefs.edit().putLong("audio_delay_ms", v).apply()

    /** P-070: extra Bluetooth audio delay in ms (added to the above). */
    var bluetoothDelayMs: Long
        get() = prefs.getLong("bluetooth_delay_ms", 0L)
        set(v) = prefs.edit().putLong("bluetooth_delay_ms", v).apply()

    /** P-070: show two subtitle tracks at once (needs a second
     *  subtitle view — UI-blocked; the pref exists for the future). */
    var dualSubtitles: Boolean
        get() = bool("dual_subtitles", false)
        set(v) = setBool("dual_subtitles", v)

    /** P-070: subtitle sync offset in ms (VLC :sub-delay). */
    var subtitleSyncMs: Long
        get() = prefs.getLong("subtitle_sync_ms", 0L)
        set(v) = prefs.edit().putLong("subtitle_sync_ms", v).apply()

    /** P-047: last measured bandwidth estimate (bps) + when. A cold
     *  start reuses it when fresh (< 1 h) instead of starting blind. */
    var abrEstimateBps: Long
        get() = prefs.getLong("abr_estimate_bps", 0L)
        set(v) = prefs.edit().putLong("abr_estimate_bps", v).apply()

    var abrEstimateAtMs: Long
        get() = prefs.getLong("abr_estimate_at_ms", 0L)
        set(v) = prefs.edit().putLong("abr_estimate_at_ms", v).apply()

    /** P-060: the selected source id (repair helper falls back to
     *  the first enabled source when the stored one is gone). */
    var selectedSourceId: String?
        get() = prefs.getString("selected_source_id", null)
        set(v) = prefs.edit().putString("selected_source_id", v).apply()

    /** P-074: last in-app update check (ms) — at most one per 24 h. */
    var lastUpdateCheckMs: Long
        get() = prefs.getLong("last_update_check_ms", 0L)
        set(v) = prefs.edit().putLong("last_update_check_ms", v).apply()

    var traktToken: String
        get() = str("trakt_token", "")
        set(v) = setStr("trakt_token", v)
}
