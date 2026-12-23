package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {
    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE status = 'COMPLETED' ORDER BY completedAt DESC, createdAt DESC")
    fun observeCompleted(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE status != 'COMPLETED' ORDER BY createdAt ASC")
    fun observeRunning(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE status = 'QUEUED' ORDER BY createdAt ASC LIMIT 1")
    suspend fun getNextQueued(): DownloadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DownloadEntity)

    @Query("UPDATE downloads SET status = :status, errorMessage = :errorMessage WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, errorMessage: String? = null)

    @Query(
        "UPDATE downloads SET status = :status, progressPercent = :percent, speedText = :speed, etaText = :eta, errorMessage = NULL WHERE id = :id"
    )
    suspend fun updateProgress(
        id: String,
        status: String,
        percent: Float?,
        speed: String?,
        eta: String?
    )

    @Query(
        "UPDATE downloads SET status = 'COMPLETED', progressPercent = 100.0, speedText = NULL, etaText = NULL, errorMessage = NULL, fileName = :fileName, contentUri = :contentUri, savedSizeBytes = :savedSizeBytes, completedAt = :completedAt WHERE id = :id"
    )
    suspend fun markCompleted(
        id: String,
        fileName: String,
        contentUri: String,
        savedSizeBytes: Long,
        completedAt: Long = System.currentTimeMillis()
    )

    @Query(
        "UPDATE downloads SET status = 'PAUSED', speedText = NULL, etaText = NULL WHERE status IN ('RUNNING', 'MERGING', 'EXPORTING')"
    )
    suspend fun pauseActiveOnRestart()

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Database(entities = [DownloadEntity::class], version = 1, exportSchema = false)
abstract class DownloadDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao

    companion object {
        @Volatile
        private var instance: DownloadDatabase? = null

        fun getInstance(context: Context): DownloadDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    DownloadDatabase::class.java,
                    "video_downloader_pro.db"
                )
                    .fallbackToDestructiveMigration(true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
