package com.example.core

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.coroutines.resume

data class ExportResult(
    val contentUri: Uri,
    val fileName: String,
    val sizeBytes: Long
)

/**
 * Copies a completed merged MP4/M4A file from app-private staging into the
 * public Downloads/VideoDownloaderPro directory using MediaStore.Downloads
 * on Android 10+ (API 29+) and legacy external storage + MediaScanner on API <= 28.
 */
object PublicDownloadsExporter {
    private const val TAG = "Exporter"
    const val SUB_DIRECTORY = "VideoDownloaderPro"

    suspend fun exportToPublicDownloads(
        context: Context,
        sourceFile: File,
        desiredDisplayName: String,
        mimeType: String
    ): ExportResult = withContext(Dispatchers.IO) {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            throw IllegalStateException("Staged output file missing or empty: ${sourceFile.name}")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportViaMediaStore(context, sourceFile, desiredDisplayName, mimeType)
        } else {
            exportLegacy(context, sourceFile, desiredDisplayName, mimeType)
        }
    }

    private fun exportViaMediaStore(
        context: Context,
        sourceFile: File,
        desiredDisplayName: String,
        mimeType: String
    ): ExportResult {
        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$SUB_DIRECTORY/"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, desiredDisplayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore.Downloads entry.")

        DiagnosticLogger.info(TAG, "MediaStore entry created: $itemUri ($relativePath$desiredDisplayName)")

        try {
            val out = resolver.openOutputStream(itemUri)
                ?: throw IllegalStateException("Failed to open Downloads output stream.")
            var copiedBytes = 0L
            out.use { outputStream ->
                FileInputStream(sourceFile).use { inputStream ->
                    copiedBytes = inputStream.copyTo(outputStream, bufferSize = 64 * 1024)
                }
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, publishValues, null, null)

            val finalName = resolver.query(
                itemUri,
                arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: desiredDisplayName

            DiagnosticLogger.info(
                TAG,
                "Saved to Downloads/$SUB_DIRECTORY/$finalName ($copiedBytes bytes)"
            )
            return ExportResult(
                contentUri = itemUri,
                fileName = finalName,
                sizeBytes = copiedBytes
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun exportLegacy(
        context: Context,
        sourceFile: File,
        desiredDisplayName: String,
        mimeType: String
    ): ExportResult {
        val downloadsRoot = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        )
        val targetDir = File(downloadsRoot, SUB_DIRECTORY)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IllegalStateException("Failed to create folder: ${targetDir.absolutePath}")
        }

        val targetFile = uniqueTargetFile(targetDir, desiredDisplayName)
        var copiedBytes = 0L
        FileInputStream(sourceFile).use { input ->
            FileOutputStream(targetFile).use { output ->
                copiedBytes = input.copyTo(output, bufferSize = 64 * 1024)
            }
        }

        val scannedUri = scanMediaFile(context, targetFile.absolutePath, mimeType)
            ?: Uri.fromFile(targetFile)

        DiagnosticLogger.info(
            TAG,
            "Legacy save complete: ${targetFile.absolutePath} ($copiedBytes bytes) uri=$scannedUri"
        )
        return ExportResult(
            contentUri = scannedUri,
            fileName = targetFile.name,
            sizeBytes = copiedBytes
        )
    }

    private fun uniqueTargetFile(directory: File, desiredName: String): File {
        var candidate = File(directory, desiredName)
        if (!candidate.exists()) return candidate
        val dotIndex = desiredName.lastIndexOf('.')
        val base = if (dotIndex > 0) desiredName.substring(0, dotIndex) else desiredName
        val ext = if (dotIndex > 0) desiredName.substring(dotIndex) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(directory, "$base ($counter)$ext")
            counter++
        }
        return candidate
    }

    private suspend fun scanMediaFile(
        context: Context,
        path: String,
        mimeType: String
    ): Uri? = suspendCancellableCoroutine { continuation ->
        MediaScannerConnection.scanFile(
            context.applicationContext,
            arrayOf(path),
            arrayOf(mimeType)
        ) { _, uri ->
            if (continuation.isActive) {
                continuation.resume(uri)
            }
        }
    }
}
