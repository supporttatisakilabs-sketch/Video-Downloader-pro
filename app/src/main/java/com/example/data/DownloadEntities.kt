package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

object DownloadStatus {
    const val QUEUED = "QUEUED"
    const val RUNNING = "RUNNING"
    const val MERGING = "MERGING"
    const val EXPORTING = "EXPORTING"
    const val PAUSED = "PAUSED"
    const val COMPLETED = "COMPLETED"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"

    fun isRunningTab(status: String): Boolean = status != COMPLETED
}

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val id: String,
    val url: String,
    val title: String,
    val thumbnailUrl: String?,
    val durationSeconds: Long?,
    val formatId: String,
    val formatLabel: String,
    val formatSelector: String,
    val extension: String,
    val mimeType: String,
    val isAudioOnly: Boolean,
    val expectedSizeBytes: Long?,
    val status: String = DownloadStatus.QUEUED,
    val progressPercent: Float? = null,
    val speedText: String? = null,
    val etaText: String? = null,
    val errorMessage: String? = null,
    val fileName: String? = null,
    val contentUri: String? = null,
    val savedSizeBytes: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null
)
