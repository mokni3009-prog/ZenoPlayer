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

@Dao
interface LibraryDao {
    @Query("SELECT * FROM library_items ORDER BY updatedAt DESC")
    suspend fun all(): List<LibraryItemEntity>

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
    entities = [LibraryItemEntity::class, PlaylistSourceEntity::class, WatchHistoryEntity::class],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun libraryDao(): LibraryDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun get(context: android.content.Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: androidx.room.Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "zeno-player.db"
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
        }
    }
}
