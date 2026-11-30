package com.zenoplayer.app.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update

/** Content kind — the three separate interfaces (prototype hub). */
enum class ContentKind { VIDEO, CHANNEL, FILM, SERIES, EPISODE }

@Entity(tableName = "library_items")
data class LibraryItemEntity(
    @PrimaryKey val id: String,
    val title: String,
    val kind: String,
    val uri: String,
    val category: String?,
    val posterUrl: String?,
    val posterPath: String?,
    val durationMs: Long,
    val year: Int?,
    val synopsis: String?,
    val sourceId: String?,
    val seriesId: String?,
    val season: Int?,
    val episode: Int?,
    val resumePositionMs: Long = 0L,
    val watched: Boolean = false,
    val favorite: Boolean = false,
    /** Per-entry HTTP headers as a JSON object string (v1.0.2, P3:
     *  User-Agent / Referer / … from the playlist) — never a URL. */
    val headersJson: String? = null,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "playlist_sources")
data class PlaylistSourceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val kind: String, // M3U_URL, M3U_FILE, M3U8_URL, STALKER
    val url: String,
    val mac: String?,
    val username: String?,
    val password: String?,
    val enabled: Boolean = true,
    /** Discovered counts from the last complete import — the exact
     *  numbers shown to the user; loaded totals must match them. */
    val channelCount: Int = 0,
    val filmCount: Int = 0,
    val seriesCount: Int = 0,
    val epgProgramCount: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "watch_history")
data class WatchHistoryEntity(
    @PrimaryKey val itemId: String,
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val watchedAt: Long = System.currentTimeMillis()
)

/**
 * EPG programme, stored COMPLETE (no truncation): every programme of
 * every channel, full available time range. Loaded by SourceImporter
 * from the list's XMLTV feed (x-tvg-url) or from the Stalker portal.
 */
@Entity(
    tableName = "epg_programs",
    indices = [androidx.room.Index(value = ["sourceId", "channelId", "startMs"])]
)
data class EpgProgramEntity(
    @PrimaryKey(autoGenerate = true) val uid: Long = 0,
    val sourceId: String,
    val channelId: String,
    val title: String,
    val startMs: Long,
    val stopMs: Long
)

@Dao
interface LibraryDao {
    @Query("SELECT * FROM library_items ORDER BY updatedAt DESC")
    suspend fun all(): List<LibraryItemEntity>

    // H14: paged / COUNT reads — the old UI called dao.all() on
    // every onResume (the same unbounded-load pattern that OOM'd
    // Zeno TV on a 150k list). Counts and targeted queries replace
    // it wherever the full list is not needed; MainActivity loads
    // the library in pages.
    @Query("SELECT COUNT(*) FROM library_items")
    suspend fun countAll(): Int

    @Query("SELECT * FROM library_items ORDER BY updatedAt DESC LIMIT :limit OFFSET :offset")
    suspend fun paged(limit: Int, offset: Int): List<LibraryItemEntity>

    @Query("SELECT COUNT(*) FROM library_items WHERE kind = :kind")
    suspend fun countByKind(kind: String): Int

    @Query("SELECT DISTINCT seriesId FROM library_items WHERE (kind = 'SERIES' OR kind = 'EPISODE') AND seriesId IS NOT NULL")
    suspend fun seriesIds(): List<String>

    @Query("SELECT * FROM library_items WHERE seriesId = :seriesId ORDER BY episode")
    suspend fun bySeries(seriesId: String): List<LibraryItemEntity>

    @Query("SELECT * FROM library_items WHERE kind = :kind ORDER BY title")
    suspend fun byKind(kind: String): List<LibraryItemEntity>

    @Query("SELECT * FROM library_items WHERE favorite = 1 ORDER BY title")
    suspend fun favorites(): List<LibraryItemEntity>

    @Query("SELECT * FROM library_items WHERE title LIKE '%' || :q || '%' OR category LIKE '%' || :q || '%'")
    suspend fun search(q: String): List<LibraryItemEntity>

    @Query("SELECT * FROM library_items WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): LibraryItemEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: LibraryItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<LibraryItemEntity>)
    // NOTE (P3/T12 pattern — REPLACE warning): the item upserts
    // stay REPLACE only because library_items has NO foreign-key
    // children today (no FK at all in this database). If a child
    // table ever references library_items.id, REPLACE (= delete +
    // insert) will wipe the children — switch to IGNORE + Update
    // first, like upsertSource below.

    @Update
    suspend fun update(item: LibraryItemEntity)

    @Query("UPDATE library_items SET resumePositionMs = :pos, watched = :watched WHERE id = :id")
    suspend fun setResume(id: String, pos: Long, watched: Boolean)

    @Query("UPDATE library_items SET favorite = :fav WHERE id = :id")
    suspend fun setFavorite(id: String, fav: Boolean)

    @Query("DELETE FROM library_items WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)

    @Query("SELECT COUNT(*) FROM library_items WHERE sourceId = :sourceId AND kind = :kind")
    suspend fun countBySourceAndKind(sourceId: String, kind: String): Int

    @Query("SELECT COUNT(*) FROM library_items WHERE sourceId = :sourceId")
    suspend fun countBySource(sourceId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEpgAll(programs: List<EpgProgramEntity>)
    // NOTE (P3/T12 pattern): EPG upsert stays REPLACE only because
    // epg_programs has NO foreign-key children. Same rule as the
    // item upserts above — never add a child table without
    // switching this to IGNORE + Update first.

    @Query("SELECT COUNT(*) FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun countEpg(sourceId: String): Int

    @Query("SELECT * FROM epg_programs WHERE sourceId = :sourceId AND channelId = :channelId ORDER BY startMs")
    suspend fun epgForChannel(sourceId: String, channelId: String): List<EpgProgramEntity>

    @Query("DELETE FROM epg_programs WHERE sourceId = :sourceId")
    suspend fun deleteEpgBySource(sourceId: String)

    @Query("UPDATE playlist_sources SET channelCount = :ch, filmCount = :f, seriesCount = :s, epgProgramCount = :epg WHERE id = :id")
    suspend fun setSourceCounts(id: String, ch: Int, f: Int, s: Int, epg: Int)

    @Query("SELECT * FROM playlist_sources ORDER BY name")
    suspend fun sources(): List<PlaylistSourceEntity>

    // P3 (Prysm + OwnTV): NO REPLACE on the source row — REPLACE in
    // SQLite is delete + insert, and a delete on a row with
    // dependents wipes them (the Zeno TV R-00A pattern). The row is
    // inserted with IGNORE (returns -1 on conflict) and updated
    // separately; callers run both inside one transaction (see
    // SourceImporter.upsertSourceSafe). New rows insert normally.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSourceIgnore(source: PlaylistSourceEntity): Long

    @Update
    suspend fun updateSource(source: PlaylistSourceEntity)

    /** P1/P12: a source by id, or null (never throws / never !!). */
    @Query("SELECT * FROM playlist_sources WHERE id = :id LIMIT 1")
    suspend fun sourceById(id: String): PlaylistSourceEntity?

    /** P1: the source that already imports this URL (reimport). */
    @Query("SELECT * FROM playlist_sources WHERE url = :url LIMIT 1")
    suspend fun sourceByUrl(url: String): PlaylistSourceEntity?

    /** P1 (Stalker): same portal URL + same MAC = same source. */
    @Query(
        "SELECT * FROM playlist_sources WHERE url = :url AND mac = :mac LIMIT 1"
    )
    suspend fun sourceByPortal(url: String, mac: String): PlaylistSourceEntity?

    /** P9: reimport into a disabled source re-enables it. */
    @Query("UPDATE playlist_sources SET enabled = :enabled WHERE id = :id")
    suspend fun setSourceEnabled(id: String, enabled: Boolean)

    /**
     * P5: orphan candidates for the boot sweep — a source whose
     * import never completed (all counts still 0). A genuinely
     * empty list is swept too: it has nothing to show, and the
     * sweep only runs at app start, never during an import.
     */
    @Query(
        "SELECT * FROM playlist_sources WHERE channelCount = 0 " +
            "AND filmCount = 0 AND seriesCount = 0 AND epgProgramCount = 0"
    )
    suspend fun orphanSources(): List<PlaylistSourceEntity>

    /**
     * P2: user state (favorites / resume / watched) of ONE source,
     * for the reimport snapshot + relink. Only rows that actually
     * carry user state are read — never the whole source.
     */
    @Query(
        "SELECT id, favorite, resumePositionMs, watched " +
            "FROM library_items WHERE sourceId = :sourceId " +
            "AND (favorite = 1 OR resumePositionMs > 0 OR watched = 1)"
    )
    suspend fun userStateBySource(sourceId: String): List<UserStateRow>

    /** P8: watch history of one source's items (history has no
     *  sourceId of its own — joined through the item ids). */
    @Query(
        "DELETE FROM watch_history WHERE itemId IN " +
            "(SELECT id FROM library_items WHERE sourceId = :sourceId)"
    )
    suspend fun deleteHistoryBySource(sourceId: String)

    @Query("DELETE FROM playlist_sources WHERE id = :id")
    suspend fun deleteSource(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHistory(entry: WatchHistoryEntity)

    @Query("SELECT * FROM watch_history ORDER BY watchedAt DESC LIMIT 50")
    suspend fun history(): List<WatchHistoryEntity>

    @Query("DELETE FROM watch_history")
    suspend fun clearHistory()
}

/** P2: user state of one library row (favorites / resume /
 *  watched), read for the reimport snapshot + relink. Plain row
 *  class for the subset query — not an entity. */
data class UserStateRow(
    val id: String,
    val favorite: Boolean,
    val resumePositionMs: Long,
    val watched: Boolean
)

@Database(
    entities = [
        LibraryItemEntity::class, PlaylistSourceEntity::class,
        WatchHistoryEntity::class, EpgProgramEntity::class
    ],
    version = 3,
    // P6 (OwnTV + Easy Xtream): the schema is EXPORTED (generated
    // into app/schemas at build time) and every version bump gets
    // a real Migration. fallbackToDestructiveMigration() is gone
    // for good — a failed migration must surface as an error to
    // fix, never as a silently wiped library.
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun libraryDao(): LibraryDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /** v1.0.2 (M10): a REAL migration, not
         *  fallbackToDestructiveMigration() — the old fallback wiped
         *  the whole library on a schema bump. v2 → v3 only adds
         *  the nullable headers_json column. */
        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE library_items ADD COLUMN headers_json TEXT"
                )
            }
        }

        fun get(context: android.content.Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: androidx.room.Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "zeno-player.db"
                ).addMigrations(MIGRATION_2_3).build().also { INSTANCE = it }
            }
        }
    }
}
