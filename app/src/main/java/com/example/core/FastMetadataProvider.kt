package com.example.core

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

data class PageMetaHint(
    val canonicalKey: String,
    val rawUrl: String,
    val title: String?,
    val thumbnailUrl: String?,
    val durationSeconds: Long?,
    val uploader: String? = null
)

data class DirectMediaStream(
    val pageCanonicalKey: String,
    val mediaUrl: String,
    val extension: String,
    val mimeType: String,
    val isAudioOnly: Boolean,
    val sizeBytes: Long? = null
)

/**
 * Lightweight, zero-Python metadata helper used for Stage 1 instant bottom-sheet previews
 * (Browser DOM metadata, YouTube oEmbed JSON, direct HTML5 MP4/M3U8 stream detection, and
 * async HTTP HEAD content-length lookup).
 */
object FastMetadataProvider {
    private const val TAG = "FastMeta"
    private const val HTTP_TIMEOUT_MS = 3000

    private val DIRECT_MEDIA_REGEX = Regex(
        """\.(mp4|m3u8|webm|m4a)(?:$|[?#])""",
        RegexOption.IGNORE_CASE
    )

    private val EXCLUDED_SNIFF_SUBSTRINGS = listOf(
        "googlevideo.com",
        "/videoplayback",
        ".ts?",
        ".m4s",
        ".mpd",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "/ads/",
        "/analytics",
        "pixel"
    )

    fun isYouTubeUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("youtube.com/watch") ||
            lower.contains("youtube.com/shorts/") ||
            lower.contains("youtu.be/")
    }

    /** Fast string-only predicate safe to call inside WebViewClient.shouldInterceptRequest. */
    fun isDirectMediaUrl(rawUrl: String): Boolean {
        if (rawUrl.length < 12) return false
        val lower = rawUrl.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (EXCLUDED_SNIFF_SUBSTRINGS.any { lower.contains(it) }) return false
        return DIRECT_MEDIA_REGEX.containsMatchIn(lower)
    }

    fun buildDirectMediaStream(pageUrl: String, mediaUrl: String): DirectMediaStream? {
        if (!isDirectMediaUrl(mediaUrl)) return null
        val pageKey = MediaPrefetchCoordinator.canonicalizeUrl(pageUrl)
        if (pageKey.isEmpty()) return null
        val ext = DIRECT_MEDIA_REGEX.find(mediaUrl.lowercase(Locale.ROOT))
            ?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT) ?: return null
        val (mimeType, isAudioOnly) = when (ext) {
            "m3u8" -> "application/x-mpegURL" to false
            "webm" -> "video/webm" to false
            "m4a" -> "audio/mp4" to true
            else -> "video/mp4" to false
        }
        return DirectMediaStream(
            pageCanonicalKey = pageKey,
            mediaUrl = mediaUrl,
            extension = ext,
            mimeType = mimeType,
            isAudioOnly = isAudioOnly
        )
    }

    fun buildDirectStreamMedia(
        stream: DirectMediaStream,
        hint: PageMetaHint?,
        defaultTitle: String
    ): FetchedMedia {
        val outputExt = if (stream.extension == "m3u8") "mp4" else stream.extension
        val outputMime = if (stream.extension == "m3u8") "video/mp4" else stream.mimeType
        return FetchedMedia(
            url = stream.mediaUrl,
            title = hint?.title?.takeIf { it.isNotBlank() } ?: defaultTitle,
            thumbnailUrl = hint?.thumbnailUrl?.takeIf { it.isNotBlank() },
            durationSeconds = hint?.durationSeconds,
            uploader = hint?.uploader,
            formats = listOf(
                AvailableFormat(
                    id = "direct_${stream.extension}",
                    formatSelector = "best",
                    extension = outputExt,
                    mimeType = outputMime,
                    height = null,
                    fileSizeBytes = stream.sizeBytes,
                    isAudioOnly = stream.isAudioOnly,
                    sourceExt = stream.extension,
                    isDirectStream = true
                )
            )
        )
    }

    /**
     * Honest Stage 1 quick preset selector list (zero guessed file sizes).
     * Replaced live once yt-dlp finishes real extraction.
     */
    fun buildQuickPresetFormats(): List<AvailableFormat> = listOf(
        AvailableFormat(
            id = "preset_1080",
            formatSelector = "bestvideo[height<=1080]+bestaudio[ext=m4a]/bestvideo[height<=1080]+bestaudio/best[height<=1080]/best",
            extension = "mp4",
            mimeType = "video/mp4",
            height = 1080,
            fileSizeBytes = null,
            isAudioOnly = false,
            needsMerge = true,
            isPreset = true
        ),
        AvailableFormat(
            id = "preset_720",
            formatSelector = "bestvideo[height<=720]+bestaudio[ext=m4a]/bestvideo[height<=720]+bestaudio/best[height<=720]/best",
            extension = "mp4",
            mimeType = "video/mp4",
            height = 720,
            fileSizeBytes = null,
            isAudioOnly = false,
            needsMerge = true,
            isPreset = true
        ),
        AvailableFormat(
            id = "preset_480",
            formatSelector = "bestvideo[height<=480]+bestaudio[ext=m4a]/bestvideo[height<=480]+bestaudio/best[height<=480]/best",
            extension = "mp4",
            mimeType = "video/mp4",
            height = 480,
            fileSizeBytes = null,
            isAudioOnly = false,
            needsMerge = true,
            isPreset = true
        ),
        AvailableFormat(
            id = "preset_audio_m4a",
            formatSelector = "bestaudio[ext=m4a]/bestaudio/best",
            extension = "m4a",
            mimeType = "audio/mp4",
            height = null,
            fileSizeBytes = null,
            isAudioOnly = true,
            isPreset = true
        )
    )

    fun buildPreviewMedia(
        rawUrl: String,
        hint: PageMetaHint?,
        defaultTitle: String
    ): FetchedMedia {
        val fallbackTitle = hint?.title?.takeIf { it.isNotBlank() }
            ?: runCatching { Uri.parse(rawUrl).host?.removePrefix("www.")?.removePrefix("m.") }.getOrNull()
                ?.takeIf { it.isNotBlank() }
            ?: defaultTitle
        return FetchedMedia(
            url = rawUrl,
            title = fallbackTitle,
            thumbnailUrl = hint?.thumbnailUrl?.takeIf { it.isNotBlank() },
            durationSeconds = hint?.durationSeconds,
            uploader = hint?.uploader,
            formats = buildQuickPresetFormats()
        )
    }

    /** Lightweight YouTube oEmbed lookup (~150–300ms HTTP, zero Python startup). */
    suspend fun fetchYouTubeOEmbed(rawUrl: String): PageMetaHint? = withContext(Dispatchers.IO) {
        if (!isYouTubeUrl(rawUrl)) return@withContext null
        val canonical = MediaPrefetchCoordinator.canonicalizeUrl(rawUrl)
        if (canonical.isEmpty()) return@withContext null
        var conn: HttpURLConnection? = null
        try {
            val encoded = URLEncoder.encode(canonical, "UTF-8")
            val endpoint = URL("https://www.youtube.com/oembed?url=$encoded&format=json")
            conn = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val title = json.optString("title").takeIf { it.isNotBlank() && it != "null" }
            val thumb = json.optString("thumbnail_url").takeIf { it.isNotBlank() && it != "null" }
            val author = json.optString("author_name").takeIf { it.isNotBlank() && it != "null" }
            DiagnosticLogger.info(TAG, "oEmbed fast hit: title=\"${title ?: "?"}\"")
            PageMetaHint(
                canonicalKey = canonical,
                rawUrl = rawUrl,
                title = title,
                thumbnailUrl = thumb,
                durationSeconds = null,
                uploader = author
            )
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Lightweight HTTP HEAD probe for real direct MP4/WebM/M4A file size (skipped for HLS .m3u8). */
    suspend fun probeContentLength(stream: DirectMediaStream): Long? = withContext(Dispatchers.IO) {
        if (stream.extension == "m3u8") return@withContext null
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(stream.mediaUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val len = conn.contentLengthLong
            if (len > 0L) len else null
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
