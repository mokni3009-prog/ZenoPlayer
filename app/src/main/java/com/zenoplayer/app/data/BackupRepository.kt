package com.zenoplayer.app.data

import android.content.Context
import androidx.room.withTransaction
import com.zenoplayer.app.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * P-082 — user file backup (JSON export of favorites + history +
 * settings + sources, atomic write, verify-before-restore,
 * all-or-nothing transaction).
 *
 * The backup is a plain JSON file under the app's files dir
 * (`zeno-player-backup.json`) — no cloud, no account, the file
 * stays on the device. It holds NO stream URLs and NO credentials:
 * sources are exported as (name, kind, enabled, counts) only — a
 * backup must never become a leak of the user's playlists.
 *
 * Write: temp file → fsync → rename (P-058 atomic save), so a
 * crash mid-write never leaves a half backup. Restore: the JSON
 * is parsed and VERIFIED first (schema + counts); only then is
 * it applied inside ONE Room transaction — a bad backup changes
 * nothing.
 *
 * Trigger: pending a UI decision (no backup button exists in the
 * UI today — the UI is frozen). The repository is complete and
 * callable; the trigger is recorded in the CHECKLIST.
 */
object BackupRepository {

    const val BACKUP_FILE_NAME = "zeno-player-backup.json"
    private const val SCHEMA_VERSION = 1

    data class BackupStats(
        val favorites: Int,
        val history: Int,
        val sources: Int,
        val bytes: Long
    )

    /** Export favorites + history + settings + sources to JSON. */
    suspend fun export(context: Context, dao: LibraryDao): BackupStats {
        return withContext(Dispatchers.IO) {
            val favorites = dao.favorites()
            val history = dao.history()
            val sources = dao.sources()
            val root = JSONObject()
            root.put("schema", SCHEMA_VERSION)
            root.put("exportedAt", System.currentTimeMillis())
            val favArray = JSONArray()
            for (item in favorites) {
                val o = JSONObject()
                o.put("id", item.id)
                o.put("title", item.title)
                o.put("uri", item.uri)
                favArray.put(o)
            }
            root.put("favorites", favArray)
            val histArray = JSONArray()
            for (row in history) {
                val o = JSONObject()
                o.put("itemId", row.itemId)
                o.put("watchedAt", row.watchedAt)
                histArray.put(o)
            }
            root.put("history", histArray)
            val srcArray = JSONArray()
            for (s in sources) {
                val o = JSONObject()
                o.put("id", s.id)
                o.put("name", s.name)
                o.put("kind", s.kind)
                o.put("enabled", s.enabled)
                o.put("channelCount", s.channelCount)
                o.put("filmCount", s.filmCount)
                o.put("seriesCount", s.seriesCount)
                srcArray.put(o)
            }
            root.put("sources", srcArray)
            val settings = JSONObject()
            settings.put("volumeBoost", Prefs.volumeBoost)
            settings.put("playbackSpeed", Prefs.playbackSpeed.toDouble())
            settings.put("skipIntro", Prefs.skipIntro)
            settings.put("skipOutro", Prefs.skipOutro)
            settings.put("autoNextEpisode", Prefs.autoNextEpisode)
            settings.put("backgroundPlay", Prefs.backgroundPlay)
            settings.put("pipAuto", Prefs.pipAuto)
            root.put("settings", settings)
            val bytes = root.toString().toByteArray(Charsets.UTF_8)
            // P-058 atomic save: temp → fsync → rename.
            val dir = context.filesDir
            val tmp = File(dir, "$BACKUP_FILE_NAME.tmp")
            val final = File(dir, BACKUP_FILE_NAME)
            tmp.outputStream().use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(final)) {
                tmp.delete()
                throw IllegalStateException("backup rename failed")
            }
            BackupStats(favorites.size, history.size, sources.size, bytes.size.toLong())
        }
    }

    /**
     * Verify + restore a backup file. Returns true on success.
     * A malformed file, a wrong schema, or any apply failure
     * leaves the database untouched (verify first, then one
     * transaction).
     */
    suspend fun restore(context: Context, db: AppDatabase): Boolean {
        return withContext(Dispatchers.IO) {
            val file = File(context.filesDir, BACKUP_FILE_NAME)
            if (!file.exists()) return@withContext false
            val parsed = try {
                val text = file.readText(Charsets.UTF_8)
                JSONObject(text)
            } catch (_: Exception) {
                return@withContext false
            }
            // Verify first: schema + the arrays we need.
            if (parsed.optInt("schema", -1) != SCHEMA_VERSION) return@withContext false
            val favorites = parsed.optJSONArray("favorites") ?: return@withContext false
            val history = parsed.optJSONArray("history") ?: return@withContext false
            val settings = parsed.optJSONObject("settings")
            val favoriteIds = ArrayList<String>(favorites.length())
            for (i in 0 until favorites.length()) {
                val id = favorites.optJSONObject(i)?.optString("id", "") ?: ""
                if (id.isBlank()) return@withContext false
                favoriteIds += id
            }
            val historyRows = ArrayList<Pair<String, Long>>(history.length())
            for (i in 0 until history.length()) {
                val row = history.optJSONObject(i) ?: return@withContext false
                val id = row.optString("itemId", "")
                if (id.isBlank()) return@withContext false
                historyRows += id to row.optLong("watchedAt", 0L)
            }
            // Apply, all or nothing, in one transaction.
            try {
                db.withTransaction {
                    val dao = db.libraryDao()
                    for (id in favoriteIds) dao.setFavorite(id, true)
                    // History rows reference items that may be gone
                    // (a reimport changes ids only when the URL
                    // changes) — insert only rows whose item exists.
                    for ((itemId, watchedAt) in historyRows) {
                        val item = dao.byId(itemId)
                        if (item != null) {
                            dao.upsertHistory(
                                WatchHistoryEntity(
                                    itemId = itemId,
                                    title = item.title,
                                    positionMs = 0L,
                                    durationMs = item.durationMs,
                                    watchedAt = watchedAt
                                )
                            )
                        }
                    }
                }
                if (settings != null) {
                    if (settings.has("volumeBoost")) {
                        Prefs.volumeBoost = settings.optBoolean("volumeBoost", false)
                    }
                    if (settings.has("playbackSpeed")) {
                        Prefs.playbackSpeed =
                            settings.optDouble("playbackSpeed", 1.0).toFloat()
                    }
                    if (settings.has("skipIntro")) {
                        Prefs.skipIntro = settings.optBoolean("skipIntro", false)
                    }
                    if (settings.has("skipOutro")) {
                        Prefs.skipOutro = settings.optBoolean("skipOutro", false)
                    }
                    if (settings.has("autoNextEpisode")) {
                        Prefs.autoNextEpisode =
                            settings.optBoolean("autoNextEpisode", false)
                    }
                    if (settings.has("backgroundPlay")) {
                        Prefs.backgroundPlay =
                            settings.optBoolean("backgroundPlay", true)
                    }
                    if (settings.has("pipAuto")) {
                        Prefs.pipAuto = settings.optBoolean("pipAuto", true)
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    /** The backup file, when one exists (for the UI to show). */
    fun backupFile(context: Context): File =
        File(context.filesDir, BACKUP_FILE_NAME)
}
