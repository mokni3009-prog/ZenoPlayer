package com.zenoplayer.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import com.zenoplayer.app.Prefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device storage (plan rule 12-د, user decision 2026-11-29).
 *
 * 1. ALL app data lives on the device — the local Room database
 *    holds everything worth saving (library, playlists, favorites,
 *    settings, watch history / resume, EPG, self-test results).
 *    Nothing is stored in the cloud, nothing leaves the device.
 *    (Error reports are the only exception, and only when the user
 *    (Error reports are the only exception: crash reports are
 *    sent automatically — on by default, opt-out in Settings —
 *    so a crash can be fixed. No listening/watching data is
 *    ever sent.)
 * 2. Once the user grants file access, the app creates a dedicated
 *    folder "Zeno Player" in shared storage
 *    (/storage/emulated/0/Zeno Player/) with subfolders Playlists,
 *    Covers, EPG, Backups, Logs — and saves the app's data files
 *    there, plus regular backups/exports of the database. Crash
 *    logs also land in Logs/ (local file first, always — even
 *    when crash reporting is turned off in Settings).
 * 3. The LIVE Room database itself stays in internal storage
 *    (standard, fast, safe); the folder holds the data files and
 *    the database backups/exports.
 *
 * TECHNICAL REALITY (Android 11+): creating a folder at the shared
 * storage root needs MANAGE_EXTERNAL_STORAGE (All files access),
 * granted in the system Settings page
 * (Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) — the app
 * explains first, then opens that page. If the user denies it, the
 * app falls back to its app-specific external directory (no
 * permission needed) and keeps working — never blocked, never losing
 * data because of a denial. The user can grant it later from
 * Settings ("Stockage").
 */
object DeviceStorage {

    const val FOLDER_NAME = "Zeno Player"

    val SUBFOLDERS = listOf("Playlists", "Covers", "EPG", "Backups", "Logs")

    private const val DB_NAME = "zeno-player.db"

    /** At most one automatic backup a day. */
    private const val BACKUP_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** All-files access granted? On Android 10 (API 29) scoped storage
     *  blocks the shared root, so the answer is always false there. */
    fun hasAllFilesAccess(context: Context): Boolean {
        return when {
            Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
            Build.VERSION.SDK_INT <= 28 -> ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            else -> false
        }
    }

    /**
     * The active root: the shared "Zeno Player" folder when all-files
     * access is granted, else the app-specific external directory
     * (Android/data/com.zenoplayer.app/files/Zeno Player) — no
     * permission needed, the app always keeps working.
     */
    fun root(context: Context): File {
        return if (hasAllFilesAccess(context)) {
            File(Environment.getExternalStorageDirectory(), FOLDER_NAME)
        } else {
            File(context.getExternalFilesDir(null), FOLDER_NAME)
        }
    }

    fun subfolder(context: Context, name: String): File = File(root(context), name)

    /** Create the root + all subfolders. Never throws; returns the root. */
    fun ensureFolders(context: Context): File {
        val r = root(context)
        try {
            r.mkdirs()
            for (sub in SUBFOLDERS) File(r, sub).mkdirs()
        } catch (_: Exception) {
        }
        return r
    }

    /**
     * Copy the live Room database (+ WAL sidecars, same base name) into
     * Backups/, plus a stable "zeno-player-latest.db" export overwritten
     * each time. Returns the timestamped backup file, or null on
     * failure. Never throws.
     */
    fun backupDatabase(context: Context): File? {
        return try {
            val backups = subfolder(context, "Backups").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dbFile = context.getDatabasePath(DB_NAME)
            if (!dbFile.exists()) return null
            val dest = File(backups, "zeno-player-$stamp.db")
            dbFile.copyTo(dest, overwrite = true)
            for (suffix in listOf("-wal", "-shm")) {
                val side = File(dbFile.path + suffix)
                if (side.exists()) side.copyTo(File(dest.path + suffix), overwrite = true)
            }
            dbFile.copyTo(File(backups, "zeno-player-latest.db"), overwrite = true)
            Prefs.lastDbBackupMs = System.currentTimeMillis()
            writeLog(context, "backup", "Base sauvegardée : ${dest.name}")
            dest
        } catch (_: Exception) {
            null
        }
    }

    /** Automatic backup on launch, at most once a day. */
    fun backupIfDue(context: Context) {
        if (System.currentTimeMillis() - Prefs.lastDbBackupMs >= BACKUP_INTERVAL_MS) {
            backupDatabase(context)
        }
    }

    /** Append one line to Logs/zeno-player.log. Never throws. */
    fun writeLog(context: Context, tag: String, message: String) {
        try {
            val logs = subfolder(context, "Logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            File(logs, "zeno-player.log").appendText("[$stamp] $tag: $message\n")
        } catch (_: Exception) {
        }
    }
}
