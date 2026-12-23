package com.example.data

import android.content.Context
import kotlinx.coroutines.flow.Flow

class DownloadRepository(context: Context) {
    private val dao = DownloadDatabase.getInstance(context).downloadDao()

    val allDownloads: Flow<List<DownloadEntity>> = dao.observeAll()
    val runningDownloads: Flow<List<DownloadEntity>> = dao.observeRunning()
    val completedDownloads: Flow<List<DownloadEntity>> = dao.observeCompleted()

    suspend fun getById(id: String): DownloadEntity? = dao.getById(id)

    suspend fun getNextQueued(): DownloadEntity? = dao.getNextQueued()

    suspend fun upsert(entity: DownloadEntity) = dao.upsert(entity)

    suspend fun updateStatus(id: String, status: String, errorMessage: String? = null) =
        dao.updateStatus(id, status, errorMessage)

    suspend fun updateProgress(
        id: String,
        status: String,
        percent: Float?,
        speed: String?,
        eta: String?
    ) = dao.updateProgress(id, status, percent, speed, eta)

    suspend fun markCompleted(
        id: String,
        fileName: String,
        contentUri: String,
        savedSizeBytes: Long
    ) = dao.markCompleted(id, fileName, contentUri, savedSizeBytes)

    suspend fun pauseActiveOnRestart() = dao.pauseActiveOnRestart()

    suspend fun deleteById(id: String) = dao.deleteById(id)
}
