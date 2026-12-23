package com.example.core

import android.content.Context
import androidx.core.content.ContextCompat
import com.example.R
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

sealed interface EngineUpdateResult {
    data class Updated(val version: String?) : EngineUpdateResult
    data class AlreadyUpToDate(val version: String?) : EngineUpdateResult
}

/**
 * Thin wrapper around io.github.junkfood02.youtubedl-android (library + ffmpeg).
 * All operations execute off the main thread and log real outputs/errors to DiagnosticLogger.
 */
class YoutubeDlCoreEngine(context: Context) {
    private val appContext = context.applicationContext

    companion object {
        private const val TAG = "YoutubeDL"
        private const val STAGING_ROOT_DIR = "active_downloads"
        private val speedRegex = Regex("""at\s+([~0-9.]+\s*[KMGTP]?i?B/s)""", RegexOption.IGNORE_CASE)
        private val etaRegex = Regex("""ETA\s+([0-9:]+)""", RegexOption.IGNORE_CASE)
        private val percentRegex = Regex("""(\d{1,3}(?:\.\d+)?)%""")

        @Volatile
        private var initialized = false

        @Volatile
        private var cachedInstance: YoutubeDlCoreEngine? = null

        fun getInstance(context: Context): YoutubeDlCoreEngine {
            return cachedInstance ?: synchronized(this) {
                cachedInstance ?: YoutubeDlCoreEngine(context.applicationContext).also {
                    cachedInstance = it
                }
            }
        }
    }

    fun isReady(): Boolean = initialized

    suspend fun initialize(): Result<String?> = withContext(Dispatchers.IO) {
        if (initialized) {
            val ver = runCatching { YoutubeDL.getInstance().version(appContext) }.getOrNull()
            return@withContext Result.success(ver)
        }
        DiagnosticLogger.info(TAG, "Initializing YoutubeDL and FFmpeg on IO thread…")
        try {
            YoutubeDL.getInstance().init(appContext)
            DiagnosticLogger.info(TAG, "YoutubeDL initialized.")
            FFmpeg.getInstance().init(appContext)
            DiagnosticLogger.info(TAG, "FFmpeg initialized.")
            val version = runCatching { YoutubeDL.getInstance().version(appContext) }
                .onFailure { DiagnosticLogger.warn(TAG, "Could not read yt-dlp version: ${it.message}") }
                .getOrNull()
            DiagnosticLogger.info(TAG, "Engine ready. yt-dlp version=${version ?: "unknown"}")
            initialized = true
            Result.success(version)
        } catch (t: Throwable) {
            DiagnosticLogger.error(TAG, "Engine initialization failed", t)
            Result.failure(t)
        }
    }

    suspend fun updateEngine(): Result<EngineUpdateResult> = withContext(Dispatchers.IO) {
        if (!initialized) {
            val initResult = initialize()
            if (initResult.isFailure) {
                return@withContext Result.failure(
                    initResult.exceptionOrNull() ?: IllegalStateException("Engine is not initialized yet.")
                )
            }
        }
        DiagnosticLogger.info(TAG, "Checking yt-dlp update (STABLE channel)…")
        try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(
                appContext,
                YoutubeDL.UpdateChannel.STABLE
            )
            val newVersion = runCatching { YoutubeDL.getInstance().version(appContext) }.getOrNull()
            DiagnosticLogger.info(TAG, "updateYoutubeDL result=$status version=${newVersion ?: "unknown"}")
            when (status) {
                YoutubeDL.UpdateStatus.DONE -> Result.success(EngineUpdateResult.Updated(newVersion))
                else -> Result.success(EngineUpdateResult.AlreadyUpToDate(newVersion))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            DiagnosticLogger.error(TAG, "Engine update failed", t)
            Result.failure(t)
        }
    }

    suspend fun fetchInfo(rawUrl: String): Result<FetchedMedia> {
        return fetchInfoCancellable(
            rawUrl = rawUrl,
            processId = "fetch_${UUID.randomUUID()}",
            isCancelled = { false }
        )
    }

    /**
     * Fetches real video metadata via `yt-dlp --dump-single-json` with an explicit `processId`
     * so superseded background pre-fetches can be terminated cleanly via `destroyProcessById`.
     */
    suspend fun fetchInfoCancellable(
        rawUrl: String,
        processId: String,
        isCancelled: () -> Boolean
    ): Result<FetchedMedia> = withContext(Dispatchers.IO) {
        if (!initialized) {
            return@withContext Result.failure(IllegalStateException("Engine is not initialized yet."))
        }
        val url = rawUrl.trim()
        DiagnosticLogger.info(TAG, "Fetching info (processId=$processId): $url")
        try {
            val request = YoutubeDLRequest(url).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                applyFastNetworkAndCacheOptions(
                    request = this,
                    socketTimeoutSec = 10,
                    includeMetadataSkips = true
                )
            }
            val response = YoutubeDL.getInstance().execute(
                request = request,
                processId = processId
            )

            if (isCancelled()) {
                DiagnosticLogger.info(TAG, "Info fetch cancelled (processId=$processId)")
                return@withContext Result.failure(CancellationException("Prefetch cancelled"))
            }

            if (response.exitCode != 0) {
                val errDetail = response.err.orEmpty().trim().take(500)
                val msg = if (errDetail.isNotBlank()) errDetail else "yt-dlp exited with code ${response.exitCode}"
                throw IllegalStateException(msg)
            }

            val jsonText = extractJsonObjectString(response.out.orEmpty())
                ?: throw IllegalStateException("Empty or invalid JSON metadata returned by yt-dlp.")

            val parsedRoot = JSONObject(jsonText)
            val entry = if (
                (!parsedRoot.has("formats") || parsedRoot.isNull("formats") ||
                    (parsedRoot.optJSONArray("formats")?.length() ?: 0) == 0) &&
                (parsedRoot.optJSONArray("entries")?.length() ?: 0) > 0
            ) {
                parsedRoot.optJSONArray("entries")?.optJSONObject(0) ?: parsedRoot
            } else {
                parsedRoot
            }

            val defaultTitle = ContextCompat.getContextForLanguage(appContext)
                .getString(R.string.default_video_title)
            val title = entry.optNonNullString("title") ?: defaultTitle
            val duration = entry.optPositiveLong("duration")
            val thumbnail = entry.optNonNullString("thumbnail")
                ?: entry.optJSONArray("thumbnails")?.let { arr ->
                    if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optNonNullString("url") else null
                }
            val uploader = entry.optNonNullString("uploader") ?: entry.optNonNullString("channel")
            val parsedFormats = parseJsonFormats(entry.optJSONArray("formats"))
            val (formats, usedFallback) = buildRealFormats(parsedFormats)

            DiagnosticLogger.info(
                TAG,
                "Fetched OK (processId=$processId, ${response.elapsedTime}ms): title=\"$title\", duration=${duration ?: "?"}s, formats=${formats.size}, fallback=$usedFallback"
            )
            Result.success(
                FetchedMedia(
                    url = url,
                    title = title,
                    thumbnailUrl = thumbnail,
                    durationSeconds = duration,
                    uploader = uploader,
                    formats = formats,
                    usedFallbackFormats = usedFallback
                )
            )
        } catch (ce: CancellationException) {
            DiagnosticLogger.info(TAG, "Info fetch cancelled (processId=$processId)")
            throw ce
        } catch (t: Throwable) {
            if (isCancelled()) {
                DiagnosticLogger.info(TAG, "Info fetch terminated after cancel (processId=$processId)")
                return@withContext Result.failure(CancellationException("Prefetch cancelled"))
            }
            DiagnosticLogger.error(TAG, "Fetch failed for $url (processId=$processId)", t)
            Result.failure(t)
        }
    }

    /** Terminates any running yt-dlp subprocess (prefetch or info fetch) by processId. */
    fun cancelProcessById(processId: String) {
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
        }.onFailure {
            DiagnosticLogger.warn(TAG, "destroyProcessById ($processId): ${it.message}")
        }
    }

    private data class ParsedFormat(
        val formatId: String?,
        val ext: String?,
        val height: Int,
        val fileSize: Long,
        val fileSizeApproximate: Long,
        val vcodec: String?,
        val acodec: String?,
        val tbr: Double
    )

    private fun extractJsonObjectString(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }

    private fun parseJsonFormats(array: JSONArray?): List<ParsedFormat> {
        if (array == null || array.length() == 0) return emptyList()
        val list = ArrayList<ParsedFormat>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            list.add(
                ParsedFormat(
                    formatId = obj.optNonNullString("format_id"),
                    ext = obj.optNonNullString("ext"),
                    height = obj.optPositiveInt("height"),
                    fileSize = obj.optPositiveLong("filesize") ?: 0L,
                    fileSizeApproximate = obj.optPositiveLong("filesize_approx") ?: 0L,
                    vcodec = obj.optNonNullString("vcodec"),
                    acodec = obj.optNonNullString("acodec"),
                    tbr = obj.optNonNegDouble("tbr")
                )
            )
        }
        return list
    }

    private fun JSONObject.optNonNullString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() && it != "null" }
    }

    private fun JSONObject.optPositiveLong(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        val value = optLong(key, -1L)
        return if (value > 0L) value else null
    }

    private fun JSONObject.optPositiveInt(key: String): Int {
        if (!has(key) || isNull(key)) return 0
        val value = optInt(key, 0)
        return if (value > 0) value else 0
    }

    private fun JSONObject.optNonNegDouble(key: String): Double {
        if (!has(key) || isNull(key)) return 0.0
        val value = optDouble(key, 0.0)
        return if (value.isFinite() && value > 0.0) value else 0.0
    }

    private fun buildRealFormats(rawFormats: List<ParsedFormat>): Pair<List<AvailableFormat>, Boolean> {
        if (rawFormats.isEmpty()) {
            return fallbackFormats() to true
        }

        val audioStreams = rawFormats.filter { fmt ->
            val vcodec = fmt.vcodec.orEmpty().lowercase()
            val acodec = fmt.acodec.orEmpty().lowercase()
            (vcodec == "none" || vcodec.isBlank()) && acodec != "none" && acodec.isNotBlank()
        }
        val bestM4aAudio = audioStreams
            .filter { it.ext.equals("m4a", ignoreCase = true) }
            .maxByOrNull { it.tbr }
            ?: audioStreams.maxByOrNull { it.tbr }

        val bestAudioSize = bestM4aAudio?.let { effectiveSize(it) }

        val videoStreams = rawFormats.filter { fmt ->
            val vcodec = fmt.vcodec.orEmpty().lowercase()
            fmt.height > 0 && vcodec != "none" && vcodec.isNotBlank()
        }

        val byHeight = videoStreams
            .groupBy { it.height }
            .toSortedMap(compareByDescending { it })

        val result = mutableListOf<AvailableFormat>()
        for ((height, candidates) in byHeight) {
            val progressive = candidates
                .filter {
                    val acodec = it.acodec.orEmpty().lowercase()
                    acodec != "none" && acodec.isNotBlank()
                }
                .maxByOrNull { scoreFormat(it) }

            val bestVideoOnly = candidates
                .filter {
                    val acodec = it.acodec.orEmpty().lowercase()
                    acodec == "none" || acodec.isBlank()
                }
                .maxByOrNull { scoreFormat(it) }

            val chosen = bestVideoOnly ?: progressive ?: continue
            val videoSize = effectiveSize(chosen)
            val totalEstimatedSize = when {
                chosen == progressive -> videoSize
                videoSize != null && bestAudioSize != null -> videoSize + bestAudioSize
                else -> videoSize
            }

            val selector = if (bestVideoOnly != null && !bestVideoOnly.formatId.isNullOrBlank()) {
                val audioSelector = bestM4aAudio?.formatId?.takeIf { it.isNotBlank() }
                    ?.let { "$it/bestaudio[ext=m4a]/bestaudio" }
                    ?: "bestaudio[ext=m4a]/bestaudio"
                "${bestVideoOnly.formatId}+$audioSelector/best[height<=$height]/best"
            } else if (!progressive?.formatId.isNullOrBlank()) {
                "${progressive.formatId}/best[height<=$height]/best"
            } else {
                "bestvideo[height<=$height]+bestaudio[ext=m4a]/bestvideo[height<=$height]+bestaudio/best[height<=$height]/best"
            }

            result.add(
                AvailableFormat(
                    id = "video_${height}_${chosen.formatId ?: "auto"}",
                    formatSelector = selector,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    height = height,
                    fileSizeBytes = totalEstimatedSize,
                    isAudioOnly = false,
                    sourceExt = chosen.ext,
                    needsMerge = chosen == bestVideoOnly,
                    isFallbackBestVideo = false
                )
            )
        }

        val audioSelector = bestM4aAudio?.formatId?.takeIf { it.isNotBlank() }
            ?.let { "$it/bestaudio[ext=m4a]/bestaudio/best" }
            ?: "bestaudio[ext=m4a]/bestaudio/best"

        result.add(
            AvailableFormat(
                id = "audio_m4a",
                formatSelector = audioSelector,
                extension = "m4a",
                mimeType = "audio/mp4",
                height = null,
                fileSizeBytes = bestAudioSize,
                isAudioOnly = true
            )
        )

        if (result.size == 1 && videoStreams.isEmpty()) {
            return fallbackFormats() to true
        }
        return result to false
    }

    private fun fallbackFormats(): List<AvailableFormat> = listOf(
        AvailableFormat(
            id = "video_best_mp4",
            formatSelector = "bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio/best",
            extension = "mp4",
            mimeType = "video/mp4",
            height = null,
            fileSizeBytes = null,
            isAudioOnly = false,
            isFallbackBestVideo = true
        ),
        AvailableFormat(
            id = "audio_m4a",
            formatSelector = "bestaudio[ext=m4a]/bestaudio/best",
            extension = "m4a",
            mimeType = "audio/mp4",
            height = null,
            fileSizeBytes = null,
            isAudioOnly = true
        )
    )

    private fun effectiveSize(format: ParsedFormat): Long? {
        return when {
            format.fileSize > 0L -> format.fileSize
            format.fileSizeApproximate > 0L -> format.fileSizeApproximate
            else -> null
        }
    }

    private fun scoreFormat(format: ParsedFormat): Int {
        val extBonus = if (format.ext.equals("mp4", ignoreCase = true)) 1000 else 0
        val h264Bonus = if (format.vcodec?.startsWith("avc", ignoreCase = true) == true) 500 else 0
        return extBonus + h264Bonus + format.tbr.toInt()
    }

    suspend fun downloadAndExport(
        url: String,
        title: String,
        formatLabel: String,
        formatSelector: String,
        extension: String,
        mimeType: String,
        isAudioOnly: Boolean,
        taskId: String = UUID.randomUUID().toString(),
        onPhaseChanged: (DownloadPhase) -> Unit,
        onProgress: (percent: Float?, speedText: String?, etaText: String?) -> Unit
    ): Result<ExportResult> = withContext(Dispatchers.IO) {
        if (!initialized) {
            val initResult = initialize()
            if (initResult.isFailure) {
                return@withContext Result.failure(
                    initResult.exceptionOrNull() ?: IllegalStateException("Engine is not initialized yet.")
                )
            }
        }

        val stagingDir = File(File(appContext.filesDir, STAGING_ROOT_DIR), taskId)
        if (!stagingDir.exists()) stagingDir.mkdirs()

        val outputTemplate = File(stagingDir, "%(title).80B [%(id)s].%(ext)s").absolutePath
        DiagnosticLogger.info(
            TAG,
            "Start/resume task=$taskId format=$formatLabel selector=\"$formatSelector\" staging=${stagingDir.absolutePath}"
        )

        val request = YoutubeDLRequest(url).apply {
            addOption("--continue")
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--newline")
            addOption("--progress")
            applyFastNetworkAndCacheOptions(
                request = this,
                socketTimeoutSec = 15,
                includeMetadataSkips = false
            )
            addOption("-f", formatSelector)
            if (isAudioOnly) {
                addOption("-x")
                addOption("--audio-format", "m4a")
                addOption("--audio-quality", "0")
            } else {
                addOption("--merge-output-format", "mp4")
            }
            addOption("-o", outputTemplate)
        }

        var lastSpeed: String? = null
        var lastEta: String? = null
        var lastPercent: Float? = null

        try {
            onPhaseChanged(DownloadPhase.DOWNLOADING)
            val response = YoutubeDL.getInstance().execute(
                request = request,
                processId = taskId
            ) { progress, etaInSeconds, line ->
                val rawLine = line.orEmpty()
                if (rawLine.isNotBlank()) {
                    DiagnosticLogger.output("yt-dlp", rawLine)
                    val lower = rawLine.lowercase()
                    if (lower.contains("[merger]") ||
                        lower.contains("[extractaudio]") ||
                        lower.contains("[ffmpeg]") ||
                        lower.contains("merging formats")
                    ) {
                        onPhaseChanged(DownloadPhase.MERGING)
                    }
                    speedRegex.find(rawLine)?.groupValues?.getOrNull(1)?.let { lastSpeed = it }
                    etaRegex.find(rawLine)?.groupValues?.getOrNull(1)?.let { lastEta = it }
                    percentRegex.find(rawLine)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let {
                        if (it in 0f..100f) lastPercent = it
                    }
                }

                val reportedPercent = when {
                    progress in 0f..100f -> progress
                    else -> lastPercent
                }
                val etaDisplay = when {
                    etaInSeconds > 0L -> MediaFormatters.formatDuration(etaInSeconds)
                    else -> lastEta
                }
                onProgress(reportedPercent, lastSpeed, etaDisplay)
            }

            DiagnosticLogger.info(
                TAG,
                "yt-dlp finished exitCode=${response.exitCode}, elapsed=${response.elapsedTime}ms"
            )
            if (response.err.isNotBlank()) {
                DiagnosticLogger.warn("stderr", response.err.take(2000))
            }
            if (response.exitCode != 0) {
                throw IllegalStateException("Download engine exited with code ${response.exitCode}.")
            }

            val outputFile = findFinalOutputFile(stagingDir, extension)
                ?: throw IllegalStateException(
                    "Output file missing after download. staging=${stagingDir.listFiles()?.joinToString { "${it.name}(${it.length()})" }}"
                )

            DiagnosticLogger.info(
                TAG,
                "Final staged file: ${outputFile.name} (${outputFile.length()} bytes)"
            )

            onPhaseChanged(DownloadPhase.EXPORTING)
            onProgress(100f, null, null)

            val displayName = MediaFormatters.sanitizeFileName(title, outputFile.extension)
            val exportResult = PublicDownloadsExporter.exportToPublicDownloads(
                context = appContext,
                sourceFile = outputFile,
                desiredDisplayName = displayName,
                mimeType = mimeType
            )

            runCatching { stagingDir.deleteRecursively() }
            Result.success(exportResult)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val remaining = stagingDir.listFiles()
                ?.joinToString { "${it.name} (${it.length()}B)" }
                ?.ifBlank { "none" } ?: "none"
            DiagnosticLogger.error(TAG, "Download interrupted/failed (staging=$remaining)", t)
            Result.failure(t)
        }
    }

    /** Stops the running yt-dlp process while preserving partial files for --continue resume. */
    fun pauseDownloadKeepPartials(taskId: String) {
        DiagnosticLogger.info(TAG, "Pausing processId=$taskId (keeping partial files for --continue)")
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(taskId)
        }.onFailure {
            DiagnosticLogger.warn(TAG, "destroyProcessById on pause: ${it.message}")
        }
    }

    /** Stops the running yt-dlp process and removes its staged partial files. */
    fun cancelDownloadAndDeletePartials(taskId: String) {
        DiagnosticLogger.warn(TAG, "Cancelling processId=$taskId (removing partial files)")
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(taskId)
        }.onFailure {
            DiagnosticLogger.warn(TAG, "destroyProcessById on cancel: ${it.message}")
        }
        deleteStagingFolder(taskId)
    }

    fun deleteStagingFolder(taskId: String) {
        runCatching {
            val stagingDir = File(File(appContext.filesDir, STAGING_ROOT_DIR), taskId)
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    private fun findFinalOutputFile(dir: File, preferredExtension: String): File? {
        val ignoredSuffixes = listOf(".part", ".ytdl", ".temp", ".aria2")
        val candidates = dir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 0L &&
                    ignoredSuffixes.none { suffix -> file.name.endsWith(suffix, ignoreCase = true) }
            }
            .orEmpty()

        return candidates.firstOrNull { it.extension.equals(preferredExtension, ignoreCase = true) }
            ?: candidates.maxByOrNull { it.lastModified() }
    }

    /**
     * Shared speed flags: persistent player-JS cache dir, forced IPv4 (avoids mobile IPv6 hangs),
     * bounded socket timeout, config skip, and non-quality metadata skips on info fetches.
     */
    private fun applyFastNetworkAndCacheOptions(
        request: YoutubeDLRequest,
        socketTimeoutSec: Int,
        includeMetadataSkips: Boolean
    ) {
        val cacheDir = File(appContext.cacheDir, "ytdlp_cache").apply {
            if (!exists()) mkdirs()
        }
        request.addOption("--cache-dir", cacheDir.absolutePath)
        request.addOption("--force-ipv4")
        request.addOption("--socket-timeout", socketTimeoutSec.toString())
        request.addOption("--ignore-config")
        request.addOption("--no-warnings")
        if (includeMetadataSkips) {
            request.addOption("--skip-download")
            request.addOption("--no-write-thumbnail")
            request.addOption("--no-write-auto-subs")
            request.addOption("--no-write-subs")
            request.addOption("--no-write-info-json")
            // Preserves all real video resolutions (including DASH 1080p/720p) while skipping slow extras.
            request.addOption("--extractor-args", "youtube:skip=translated_subs,comments")
        }
    }
}
