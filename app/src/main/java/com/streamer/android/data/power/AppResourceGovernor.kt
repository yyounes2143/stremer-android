package com.streamer.android.data.power

import android.content.ComponentCallbacks2
import android.util.Log
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.model.DownloadStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe bounded insertion helper for in-memory [ConcurrentHashMap] caches.
 * Prevents unbounded RAM growth during long browsing sessions without adding lock contention.
 */
fun <K : Any, V : Any> ConcurrentHashMap<K, V>.putBounded(
    key: K,
    value: V,
    maxSize: Int
) {
    if (maxSize <= 0) return
    if (size >= maxSize && !containsKey(key)) {
        val targetSize = (maxSize * 3) / 4
        val toRemove = (size - targetSize).coerceAtLeast(1)
        val iter = keys.iterator()
        var removed = 0
        while (iter.hasNext() && removed < toRemove) {
            val candidate = iter.next()
            if (candidate != key) {
                remove(candidate)
                removed++
            }
        }
    }
    this[key] = value
}

/**
 * Safe post-streaming & orphan staging cache cleaner.
 *
 * Guarantees:
 * - Only cleans temporary streaming/subtitle caches (`torrent_fallback`, `mpv_subs`).
 * - When sweeping `downloads_staging`, strictly preserves EVERY file/folder belonging to
 *   `DOWNLOADING`, `QUEUED`, `PAUSED`, `EXPORTING`, or `FAILED` database entries (so resumed
 *   or retried downloads never lose progress!).
 * - Never touches completed visible user downloads in `Downloads/Streamer` or custom SAF folders.
 */
object StorageCacheCleaner {
    private const val TAG = "StorageCacheCleaner"

    fun sweepDirectoryContents(dir: File?): Int {
        if (dir == null || !dir.exists() || !dir.isDirectory) return 0
        var removed = 0
        dir.listFiles()?.forEach { child ->
            val ok = runCatching {
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }.getOrDefault(false)
            if (ok) removed++
        }
        return removed
    }

    /**
     * Sweeps orphaned files/folders inside `filesDir/downloads_staging` that no longer correspond
     * to any resumable download in Room DB.
     *
     * Protected statuses: `DOWNLOADING`, `QUEUED`, `PAUSED`, `EXPORTING`, `FAILED`.
     * `COMPLETED` entries have already been exported to visible storage, so any leftover staging
     * copy from an abrupt crash/kill is safely reclaimed.
     */
    fun sweepOrphanDownloadStaging(
        stagingRoot: File?,
        allDownloads: List<DownloadItemEntity>
    ): Int {
        if (stagingRoot == null || !stagingRoot.exists() || !stagingRoot.isDirectory) return 0

        val protectedStatuses = setOf(
            DownloadStatus.DOWNLOADING,
            DownloadStatus.QUEUED,
            DownloadStatus.PAUSED,
            DownloadStatus.EXPORTING,
            DownloadStatus.FAILED
        )

        val protectedPaths = HashSet<String>()
        val protectedIdPrefixes = HashSet<String>()
        val protectedHashDirNames = HashSet<String>()

        for (item in allDownloads) {
            if (item.status !in protectedStatuses) continue

            val idPrefix = item.id.take(16).lowercase(Locale.US)
            if (idPrefix.isNotBlank()) {
                protectedIdPrefixes.add(idPrefix)
            }

            item.infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }?.let { hash ->
                protectedHashDirNames.add("ghost_bt_${hash.take(16)}")
            }

            item.stagingPath?.trim()?.takeIf { it.isNotBlank() }?.let { rawPath ->
                val f = File(rawPath)
                val canonical = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                protectedPaths.add(canonical)
                protectedPaths.add("$canonical.ranges")
                // Also protect parent ghost_bt_* folder if stagingPath points inside one
                var parent = f.parentFile
                while (parent != null && parent != stagingRoot) {
                    if (parent.name.startsWith("ghost_bt_", ignoreCase = true)) {
                        protectedHashDirNames.add(parent.name.lowercase(Locale.US))
                    }
                    parent = parent.parentFile
                }
            }
        }

        var deletedCount = 0

        stagingRoot.listFiles()?.forEach { entry ->
            val nameLower = entry.name.lowercase(Locale.US)
            when {
                entry.isDirectory && nameLower.startsWith("ghost_bt_") -> {
                    if (nameLower !in protectedHashDirNames) {
                        val ok = runCatching { entry.deleteRecursively() }.getOrDefault(false)
                        if (ok) {
                            deletedCount++
                            Log.i(TAG, "Swept orphan ghost_bt staging dir: ${entry.name}")
                        }
                    }
                }

                entry.isDirectory && (nameLower == "http" || nameLower == "torrserve_dl") -> {
                    entry.listFiles()?.forEach { child ->
                        val canonical = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                        val childNameLower = child.name.lowercase(Locale.US)
                        val matchesProtectedPath = canonical in protectedPaths
                        val matchesProtectedId = protectedIdPrefixes.any { prefix ->
                            childNameLower.startsWith(prefix)
                        }
                        if (!matchesProtectedPath && !matchesProtectedId) {
                            val ok = runCatching {
                                if (child.isDirectory) child.deleteRecursively() else child.delete()
                            }.getOrDefault(false)
                            if (ok) {
                                deletedCount++
                                Log.i(TAG, "Swept orphan $nameLower staging file: ${child.name}")
                            }
                        }
                    }
                }
            }
        }

        return deletedCount
    }
}

/**
 * Coordinates battery, RAM, and engine lifecycle optimizations without EVER weakening
 * online playback speed or interrupting active downloads:
 *
 * 1. **Offline Downloaded Playback / Downloads-Zone Eco Mode**:
 *    - When watching downloaded local videos (or browsing the Downloads section with no active
 *      downloads), puts idle torrent engines (`EmbeddedTorrServer` / `Webtor-Core` Go runtime,
 *      `TorrentStreamingEngine` libtorrent4j session, and idle `ghostBtSession`) to sleep,
 *      evicts idle HTTP sockets, and trims non-essential RAM caches during offline playback.
 *    - Strictly guarded by `hasActiveDownloads()` and `hasActiveOnlineStream()` so active
 *      downloads or online streams are NEVER interrupted.
 *    - The instant the user exits the Downloaded zone back to Home/Discover/Streams, immediately
 *      pre-warms the preferred streaming engine (~150 ms) so online playback starts at 100%
 *      full speed!
 *
 * 2. **Background Idle Sleep (60 s)**:
 *    - When all activities go to background, waits 60 s (so quick app switches have 0 ms warm
 *      penalty), then puts idle torrent engines to sleep if no downloads/streams are active.
 *    - On returning to foreground, cancels the timer and re-warms immediately (unless in the
 *      offline downloads zone).
 *
 * 3. **System `onTrimMemory` Response**:
 *    - Releases non-essential in-memory caches and idle HTTP connections under OS memory pressure.
 */
class AppResourceGovernor(
    private val hasActiveDownloads: () -> Boolean,
    private val hasActiveOnlineStream: () -> Boolean,
    private val stopEmbeddedTorrServer: suspend () -> Unit,
    private val shutdownIdleBuiltinTorrent: () -> Unit,
    private val shutdownIdleDownloadBt: () -> Unit,
    private val cancelSubtitleProbes: () -> Unit,
    private val evictIdleHttpConnections: (includeDownloadPool: Boolean) -> Unit,
    private val trimMemoryCaches: (clearImageMemoryCache: Boolean) -> Unit,
    private val prewarmStreamingEngine: suspend () -> Unit,
    private val backgroundSleepDelayMs: Long = DEFAULT_BACKGROUND_SLEEP_DELAY_MS,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val offlineZoneSleepDelayMs: Long = DEFAULT_OFFLINE_ZONE_SLEEP_DELAY_MS
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val transitionMutex = Mutex()

    private val appInForeground = AtomicBoolean(true)
    private val inOfflineDownloadsZone = AtomicBoolean(false)
    private val inOfflinePlayback = AtomicBoolean(false)
    private val enginesCurrentlySleeping = AtomicBoolean(false)

    @Volatile private var backgroundIdleJob: Job? = null
    @Volatile private var offlineZoneSleepJob: Job? = null
    @Volatile private var transitionJob: Job? = null

    fun isInOfflineEcoMode(): Boolean = inOfflineDownloadsZone.get() || inOfflinePlayback.get()

    fun isEnginesSleeping(): Boolean = enginesCurrentlySleeping.get()

    /**
     * Called when navigating into or out of the Downloaded zone (`DownloadsRoute`,
     * `DownloadedSeriesRoute`, or `PlayerRoute` playing an offline file).
     */
    fun setOfflineDownloadsZone(inZone: Boolean) {
        val changed = inOfflineDownloadsZone.getAndSet(inZone) != inZone
        if (!changed) return

        if (inZone) {
            offlineZoneSleepJob?.cancel()
            if (inOfflinePlayback.get()) {
                scheduleTransition {
                    enterEcoSleepInternal(trimCaches = true)
                }
            } else {
                // Debounce brief visits to the Downloads tab so torrent engines aren't thrashed
                offlineZoneSleepJob = scope.launch {
                    delay(offlineZoneSleepDelayMs)
                    if (inOfflineDownloadsZone.get() && !inOfflinePlayback.get()) {
                        transitionMutex.withLock {
                            if (inOfflineDownloadsZone.get()) {
                                enterEcoSleepLocked(trimCaches = inOfflinePlayback.get())
                            }
                        }
                    }
                }
            }
        } else {
            offlineZoneSleepJob?.cancel()
            offlineZoneSleepJob = null
            if (!inOfflinePlayback.get() && appInForeground.get()) {
                scheduleTransition {
                    wakeAndPrewarmInternal()
                }
            }
        }
    }

    /**
     * Called when `PlayerScreen` enters or exits local offline video playback (`isLocalOfflineStream`).
     * Entering triggers aggressive RAM cache trimming + engine sleep (when downloads are idle).
     * Exiting restores the streaming engine if the user is also outside the Downloads zone.
     */
    fun setOfflinePlaybackActive(active: Boolean) {
        val changed = inOfflinePlayback.getAndSet(active) != active
        if (!changed && !active) return

        if (active) {
            offlineZoneSleepJob?.cancel()
            offlineZoneSleepJob = null
            scheduleTransition {
                enterEcoSleepInternal(trimCaches = true)
            }
        } else if (!inOfflineDownloadsZone.get() && appInForeground.get()) {
            scheduleTransition {
                wakeAndPrewarmInternal()
            }
        }
    }

    /**
     * Called by `DownloadManagerEngine` when all downloads finish/pause and the queue becomes empty.
     * If the user is currently watching a downloaded episode or the app is backgrounded, puts the
     * now-idle engines to sleep immediately!
     */
    fun onDownloadsBecameIdle() {
        if (isInOfflineEcoMode() || !appInForeground.get()) {
            scheduleTransition {
                if (isInOfflineEcoMode() || !appInForeground.get()) {
                    enterEcoSleepInternal(trimCaches = inOfflinePlayback.get())
                }
            }
        }
    }

    fun onAppBackgrounded() {
        appInForeground.set(false)
        backgroundIdleJob?.cancel()
        backgroundIdleJob = scope.launch {
            delay(backgroundSleepDelayMs)
            if (!appInForeground.get()) {
                transitionMutex.withLock {
                    if (!appInForeground.get()) {
                        enterEcoSleepLocked(trimCaches = true)
                    }
                }
            }
        }
    }

    fun onAppForegrounded() {
        appInForeground.set(true)
        backgroundIdleJob?.cancel()
        backgroundIdleJob = null

        if (!isInOfflineEcoMode() && enginesCurrentlySleeping.get()) {
            scheduleTransition {
                if (appInForeground.get() && !isInOfflineEcoMode()) {
                    wakeAndPrewarmInternal()
                }
            }
        }
    }

    fun onSystemTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        // Exclude TRIM_MEMORY_UI_HIDDEN (20) so quick app switches retain warm memory caches.
        val shouldTrim = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        if (!shouldTrim) return

        scope.launch {
            runCatching {
                trimMemoryCaches(true)
                evictIdleHttpConnections(!hasActiveDownloads())
            }
        }
    }

    private fun scheduleTransition(block: suspend () -> Unit) {
        val prev = transitionJob
        transitionJob = scope.launch {
            prev?.cancel()
            transitionMutex.withLock {
                block()
            }
        }
    }

    private suspend fun enterEcoSleepInternal(trimCaches: Boolean) {
        enterEcoSleepLocked(trimCaches)
    }

    private suspend fun enterEcoSleepLocked(trimCaches: Boolean) {
        // Keep engine teardown + sleeping flag atomic so cancellation can never leave
        // enginesCurrentlySleeping=false after stopping EmbeddedTorrServer.
        withContext(NonCancellable) {
            // Always cancel lingering manual subtitle probes (never affects playback or downloads)
            runCatching { cancelSubtitleProbes() }

            val activeStream = runCatching { hasActiveOnlineStream() }.getOrDefault(false)
            val activeDownloads = runCatching { hasActiveDownloads() }.getOrDefault(false)

            if (!activeStream) {
                // Built-in libtorrent streaming engine is completely independent from DownloadManagerEngine!
                runCatching { shutdownIdleBuiltinTorrent() }
            }

            if (!activeStream && !activeDownloads) {
                runCatching { stopEmbeddedTorrServer() }
                runCatching { shutdownIdleDownloadBt() }
                enginesCurrentlySleeping.set(true)
                Log.i(TAG, "Eco sleep active: idle torrent engines stopped (0% background DHT/RAM)")
            }

            runCatching { evictIdleHttpConnections(!activeDownloads) }
            if (trimCaches) {
                runCatching { trimMemoryCaches(true) }
            }
        }
    }

    private suspend fun wakeAndPrewarmInternal() {
        withContext(NonCancellable) {
            val wasSleeping = enginesCurrentlySleeping.getAndSet(false)
            if (!wasSleeping) return@withContext
            Log.i(TAG, "Exiting Eco sleep: pre-warming preferred streaming engine for instant playback")
            runCatching { prewarmStreamingEngine() }
        }
    }

    companion object {
        private const val TAG = "AppResourceGovernor"
        const val DEFAULT_BACKGROUND_SLEEP_DELAY_MS: Long = 60_000L
        const val DEFAULT_OFFLINE_ZONE_SLEEP_DELAY_MS: Long = 5_000L
    }
}
