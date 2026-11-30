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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSource(source: PlaylistSourceEntity)

    @Query("DELETE FROM playlist_sources WHERE id = :id")
    suspend fun deleteSource(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHistory(entry: WatchHistoryEntity)

    @Query("SELECT * FROM watch_history ORDER BY watchedAt DESC LIMIT 50")
    suspend fun history(): List<WatchHistoryEntity>

    @Query("DELETE FROM watch_history")
    suspend fun clearHistory()
}

@Database(
    entities = [
        LibraryItemEntity::class, PlaylistSourceEntity::class,
        WatchHistoryEntity::class, EpgProgramEntity::class
    ],
    version = 3,
    exportSchema = false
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
