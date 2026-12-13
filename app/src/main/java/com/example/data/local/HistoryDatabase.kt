package com.example.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import kotlinx.coroutines.flow.Flow

enum class DownloadStatus {
    COMPLETED,
    FAILED,
}

@Entity(tableName = "download_history")
data class DownloadHistoryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val videoUrl: String,
    val title: String,
    val thumbnailUrl: String,
    val selectedQuality: String,
    val fileSizeBytes: Long,
    val createdAtMillis: Long,
    val filePath: String,
    val contentUri: String? = null,
    val status: DownloadStatus,
    val errorMessage: String? = null,
)

class HistoryConverters {
    @TypeConverter
    fun fromStatus(status: DownloadStatus): String = status.name

    @TypeConverter
    fun toStatus(value: String): DownloadStatus =
        runCatching { DownloadStatus.valueOf(value) }.getOrDefault(DownloadStatus.FAILED)
}

@Dao
interface HistoryDao {
    @Query("SELECT * FROM download_history ORDER BY createdAtMillis DESC")
    fun observeAll(): Flow<List<DownloadHistoryEntity>>

    @Query("SELECT * FROM download_history WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): DownloadHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: DownloadHistoryEntity): Long

    @Query("DELETE FROM download_history WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Database(
    entities = [DownloadHistoryEntity::class],
    version = 1,
    exportSchema = true,
)
@TypeConverters(HistoryConverters::class)
abstract class HistoryDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao

    companion object {
        private const val DB_NAME = "velo_history.db"

        @Volatile
        private var instance: HistoryDatabase? = null

        fun getInstance(context: Context): HistoryDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    HistoryDatabase::class.java,
                    DB_NAME,
                )
                    // Future schema migrations should be registered here via .addMigrations(...)
                    // to preserve user download history across app updates.
                    .build()
                    .also { instance = it }
            }
        }
    }
}
