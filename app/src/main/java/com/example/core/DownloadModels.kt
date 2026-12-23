package com.example.core

import java.util.Locale

sealed interface EngineStatus {
    data object Initializing : EngineStatus
    data class Ready(val version: String?) : EngineStatus
    data class Failed(val errorText: UiText) : EngineStatus
}

data class AvailableFormat(
    val id: String,
    val formatSelector: String,
    val extension: String,
    val mimeType: String,
    val height: Int?,
    val fileSizeBytes: Long?,
    val isAudioOnly: Boolean,
    val sourceExt: String? = null,
    val needsMerge: Boolean = false,
    val isFallbackBestVideo: Boolean = false,
    val isPreset: Boolean = false,
    val isDirectStream: Boolean = false
) {
    fun storageLabelKey(): String = when {
        isAudioOnly -> "audio_m4a"
        height != null -> "${height}p MP4"
        isDirectStream -> "direct_${(sourceExt ?: extension).uppercase()}"
        else -> "best_mp4"
    }
}

data class FetchedMedia(
    val url: String,
    val title: String,
    val thumbnailUrl: String?,
    val durationSeconds: Long?,
    val uploader: String?,
    val formats: List<AvailableFormat>,
    val usedFallbackFormats: Boolean = false
)

enum class DownloadPhase {
    PREPARING,
    DOWNLOADING,
    MERGING,
    EXPORTING
}

object MediaFormatters {
    private val urlRegex = Regex("""https?://[^\s<>"'()]+""", RegexOption.IGNORE_CASE)

    fun extractFirstUrl(raw: String): String? {
        val candidate = raw.trim()
        if (candidate.isEmpty()) return null
        return urlRegex.find(candidate)?.value?.trimEnd('.', ',', ';', ')', ']')
    }

    fun isValidHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        return (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)) &&
            trimmed.length > 10 &&
            !trimmed.contains(" ")
    }

    fun isLikelyVideoPage(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return when {
            lower.contains("youtube.com/watch") -> true
            lower.contains("youtube.com/shorts/") -> true
            lower.contains("youtu.be/") -> true
            lower.contains("facebook.com/") && (
                lower.contains("/videos/") ||
                    lower.contains("/reel/") ||
                    lower.contains("/watch") ||
                    lower.contains("share/v/") ||
                    lower.contains("share/r/")
                ) -> true
            lower.contains("fb.watch/") -> true
            Regex("""vimeo\.com/\d+""").containsMatchIn(lower) -> true
            lower.contains("dailymotion.com/video/") -> true
            lower.contains("dai.ly/") -> true
            Regex("""\.(mp4|m3u8|webm|m4a)(\?|$)""").containsMatchIn(lower) -> true
            else -> false
        }
    }

    fun formatBytes(bytes: Long?): String? {
        if (bytes == null || bytes <= 0L) return null
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatDuration(seconds: Long?): String? {
        if (seconds == null || seconds <= 0L) return null
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    fun sanitizeFileName(rawTitle: String, extension: String): String {
        val cleaned = rawTitle
            .replace(Regex("""[\\/:*?"<>|\n\r\t]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(80)
            .ifBlank { "video_${System.currentTimeMillis()}" }
        return "$cleaned.$extension"
    }
}
