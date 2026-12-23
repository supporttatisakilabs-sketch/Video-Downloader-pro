package com.example.core

import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

sealed interface PrefetchStatus {
    data object Idle : PrefetchStatus
    data object Loading : PrefetchStatus
    data object Ready : PrefetchStatus
    data object Failed : PrefetchStatus
}

/**
 * Single-flight, cancellable background video info pre-fetcher with a strict
 * monotonic-clock LRU cache (max 10 videos, 10-minute TTL).
 */
class MediaPrefetchCoordinator(
    private val engine: YoutubeDlCoreEngine,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private data class CacheEntry(
        val media: FetchedMedia,
        val cachedAtMs: Long
    )

    private class InFlightRequest(
        val canonicalKey: String,
        val processId: String,
        @Volatile var isForeground: Boolean,
        val cancelled: AtomicBoolean = AtomicBoolean(false)
    ) {
        lateinit var deferred: Deferred<Result<FetchedMedia>>
    }

    private val lock = Any()
    private val lruCache = LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES + 1, 0.75f, true)
    private val failedAtMs = HashMap<String, Long>()
    private var inFlight: InFlightRequest? = null

    private val _statuses = MutableStateFlow<Map<String, PrefetchStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, PrefetchStatus>> = _statuses.asStateFlow()

    companion object {
        private const val TAG = "Prefetch"
        private const val MAX_CACHE_ENTRIES = 10
        private const val CACHE_TTL_MS = 10L * 60L * 1000L
        private const val FAILURE_COOLDOWN_MS = 15L * 1000L

        private val STRIPPED_QUERY_PARAMS = setOf(
            "fbclid",
            "si",
            "feature",
            "pp",
            "ref",
            "ref_src",
            "ref_url",
            "mibextid",
            "igsh"
        )

        /**
         * Normalizes URLs by lowercasing scheme/host, stripping tracking params and fragments,
         * and sorting remaining query params so duplicate navigations map to the same cache key.
         */
        fun canonicalizeUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            return runCatching {
                val uri = Uri.parse(trimmed)
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return trimmed
                val host = uri.host?.lowercase(Locale.ROOT) ?: return trimmed
                val port = uri.port
                val portPart = when {
                    port == -1 -> ""
                    scheme == "http" && port == 80 -> ""
                    scheme == "https" && port == 443 -> ""
                    else -> ":$port"
                }
                val rawPath = uri.encodedPath.orEmpty()
                val normalizedPath = if (rawPath.length > 1 && rawPath.endsWith("/")) {
                    rawPath.trimEnd('/')
                } else {
                    rawPath
                }

                val keptParams = uri.queryParameterNames
                    .filter { name ->
                        val lower = name.lowercase(Locale.ROOT)
                        !lower.startsWith("utm_") && lower !in STRIPPED_QUERY_PARAMS
                    }
                    .sorted()
                    .flatMap { name ->
                        uri.getQueryParameters(name).map { value ->
                            "${Uri.encode(name)}=${Uri.encode(value)}"
                        }
                    }

                buildString {
                    append(scheme).append("://").append(host).append(portPart).append(normalizedPath)
                    if (keptParams.isNotEmpty()) {
                        append('?').append(keptParams.joinToString("&"))
                    }
                }
            }.getOrElse { trimmed }
        }
    }

    /** Returns a valid cached entry in O(1), or null if absent/expired. */
    fun getCached(rawUrl: String): FetchedMedia? {
        val key = canonicalizeUrl(rawUrl)
        if (key.isEmpty()) return null
        val snapshot: Map<String, PrefetchStatus>?
        val result: FetchedMedia?
        synchronized(lock) {
            val now = clockMs()
            val expiredRemoved = pruneExpiredLocked(now)
            val entry = lruCache[key]
            result = entry?.media
            snapshot = if (expiredRemoved) buildStatusSnapshotLocked(now) else null
        }
        if (snapshot != null) {
            _statuses.value = snapshot
        }
        return result
    }

    /**
     * Starts a background pre-fetch unless:
     * - a valid cached entry already exists,
     * - the exact URL is already in flight,
     * - a user-triggered foreground fetch is currently active, or
     * - the URL failed automatically within the short 15s cooldown.
     */
    fun startBackgroundPrefetch(rawUrl: String) {
        val url = rawUrl.trim()
        val key = canonicalizeUrl(url)
        if (key.isEmpty()) return

        var toKill: InFlightRequest? = null
        val snapshot: Map<String, PrefetchStatus>?
        synchronized(lock) {
            val now = clockMs()
            val pruned = pruneExpiredLocked(now)

            if (lruCache.containsKey(key)) {
                snapshot = if (pruned) buildStatusSnapshotLocked(now) else null
                toKill = null
            } else if (inFlight?.canonicalKey == key) {
                return
            } else if (inFlight?.isForeground == true) {
                // Never interrupt an active user-initiated bottom sheet fetch.
                return
            } else if ((failedAtMs[key]?.let { now - it < FAILURE_COOLDOWN_MS }) == true) {
                snapshot = if (pruned) buildStatusSnapshotLocked(now) else null
                toKill = null
            } else {
                toKill = inFlight
                toKill?.cancelled?.set(true)
                val req = createAndLaunchLocked(url = url, key = key, isForeground = false)
                inFlight = req
                DiagnosticLogger.info(TAG, "Started background pre-fetch (${req.processId}): $key")
                snapshot = buildStatusSnapshotLocked(now)
            }
        }

        toKill?.let { cancelProcessAsync(it) }
        if (snapshot != null) {
            _statuses.value = snapshot
        }
    }

    /**
     * Returns an instant cache hit, joins an existing in-flight request (single-flight),
     * or starts a new cancellable foreground request. Ignores automatic failure cooldown.
     */
    suspend fun fetchOrJoin(rawUrl: String): Result<FetchedMedia> {
        val url = rawUrl.trim()
        val key = canonicalizeUrl(url)
        if (key.isEmpty()) {
            return Result.failure(IllegalArgumentException("Invalid URL"))
        }

        var toKill: InFlightRequest? = null
        val activeRequest: InFlightRequest?
        val cachedHit: FetchedMedia?
        val snapshot: Map<String, PrefetchStatus>?

        synchronized(lock) {
            val now = clockMs()
            pruneExpiredLocked(now)

            cachedHit = lruCache[key]?.media
            if (cachedHit != null) {
                snapshot = buildStatusSnapshotLocked(now)
                activeRequest = null
            } else {
                val existing = inFlight
                if (existing != null && existing.canonicalKey == key && !existing.cancelled.get()) {
                    existing.isForeground = true
                    DiagnosticLogger.info(TAG, "Single-flight join (${existing.processId}): $key")
                    activeRequest = existing
                    snapshot = buildStatusSnapshotLocked(now)
                } else {
                    toKill = existing
                    toKill?.cancelled?.set(true)
                    failedAtMs.remove(key)
                    val req = createAndLaunchLocked(url = url, key = key, isForeground = true)
                    inFlight = req
                    DiagnosticLogger.info(TAG, "Started foreground fetch (${req.processId}): $key")
                    activeRequest = req
                    snapshot = buildStatusSnapshotLocked(now)
                }
            }
        }

        toKill?.let { cancelProcessAsync(it) }
        if (snapshot != null) {
            _statuses.value = snapshot
        }
        if (cachedHit != null) {
            DiagnosticLogger.info(TAG, "Cache hit (0ms): $key")
            return Result.success(cachedHit)
        }

        val reqToAwait = activeRequest ?: return Result.failure(IllegalStateException("Missing fetch request"))
        return try {
            reqToAwait.deferred.await()
        } catch (ce: CancellationException) {
            Result.failure(ce)
        }
    }

    /** When the user dismisses the bottom sheet, downgrade the request to background rather than wasting progress. */
    fun demoteForegroundIfMatches(rawUrl: String) {
        val key = canonicalizeUrl(rawUrl)
        synchronized(lock) {
            val active = inFlight
            if (active != null && active.canonicalKey == key) {
                active.isForeground = false
            }
        }
    }

    /** Clears cached metadata and failure cooldowns (called after successful updateYoutubeDL). */
    fun clearCache() {
        val snapshot: Map<String, PrefetchStatus>
        synchronized(lock) {
            lruCache.clear()
            failedAtMs.clear()
            snapshot = buildStatusSnapshotLocked(clockMs())
        }
        _statuses.value = snapshot
        DiagnosticLogger.info(TAG, "Metadata LRU cache cleared.")
    }

    /** Terminates any running prefetch process without blocking the main thread. */
    fun cancelAll() {
        val active: InFlightRequest?
        val snapshot: Map<String, PrefetchStatus>
        synchronized(lock) {
            active = inFlight
            inFlight = null
            active?.cancelled?.set(true)
            snapshot = buildStatusSnapshotLocked(clockMs())
        }
        _statuses.value = snapshot
        active?.let {
            it.deferred.cancel()
            CoroutineScope(Dispatchers.IO).launch {
                engine.cancelProcessById(it.processId)
            }
        }
    }

    private fun createAndLaunchLocked(
        url: String,
        key: String,
        isForeground: Boolean
    ): InFlightRequest {
        val processId = "pf_${UUID.randomUUID().toString().take(8)}"
        val req = InFlightRequest(
            canonicalKey = key,
            processId = processId,
            isForeground = isForeground
        )
        req.deferred = scope.async(Dispatchers.IO) {
            val result = try {
                engine.fetchInfoCancellable(
                    rawUrl = url,
                    processId = processId,
                    isCancelled = { req.cancelled.get() }
                )
            } catch (ce: CancellationException) {
                Result.failure(ce)
            }

            val wasCancelled = req.cancelled.get()
            val updatedSnapshot: Map<String, PrefetchStatus>
            synchronized(lock) {
                val now = clockMs()
                pruneExpiredLocked(now)
                if (inFlight === req) {
                    inFlight = null
                }
                if (!wasCancelled) {
                    result.fold(
                        onSuccess = { media ->
                            failedAtMs.remove(key)
                            lruCache[key] = CacheEntry(media = media, cachedAtMs = now)
                            while (lruCache.size > MAX_CACHE_ENTRIES) {
                                val oldestKey = lruCache.entries.firstOrNull()?.key ?: break
                                lruCache.remove(oldestKey)
                            }
                        },
                        onFailure = { error ->
                            if (error !is CancellationException) {
                                failedAtMs[key] = now
                            }
                        }
                    )
                }
                updatedSnapshot = buildStatusSnapshotLocked(now)
            }
            _statuses.value = updatedSnapshot
            result
        }
        return req
    }

    private fun cancelProcessAsync(req: InFlightRequest) {
        req.deferred.cancel()
        scope.launch(Dispatchers.IO) {
            engine.cancelProcessById(req.processId)
        }
    }

    private fun pruneExpiredLocked(now: Long): Boolean {
        var changed = false
        val cacheIter = lruCache.entries.iterator()
        while (cacheIter.hasNext()) {
            val entry = cacheIter.next()
            if (now - entry.value.cachedAtMs >= CACHE_TTL_MS) {
                cacheIter.remove()
                changed = true
            }
        }
        val failIter = failedAtMs.entries.iterator()
        while (failIter.hasNext()) {
            val entry = failIter.next()
            if (now - entry.value >= FAILURE_COOLDOWN_MS) {
                failIter.remove()
                changed = true
            }
        }
        return changed
    }

    private fun buildStatusSnapshotLocked(now: Long): Map<String, PrefetchStatus> {
        val map = LinkedHashMap<String, PrefetchStatus>()
        for ((k, v) in failedAtMs) {
            if (now - v < FAILURE_COOLDOWN_MS) {
                map[k] = PrefetchStatus.Failed
            }
        }
        for ((k, v) in lruCache) {
            if (now - v.cachedAtMs < CACHE_TTL_MS) {
                map[k] = PrefetchStatus.Ready
            }
        }
        inFlight?.let { active ->
            if (!active.cancelled.get() && active.canonicalKey.isNotEmpty()) {
                map[active.canonicalKey] = PrefetchStatus.Loading
            }
        }
        return map
    }
}
