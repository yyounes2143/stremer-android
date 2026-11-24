package com.streamer.android.data.download

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

data class SegmentProgressSnapshot(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val activeWorkers: Int,
    val totalSegments: Int,
    val segmentFractions: List<Float>,
    val isWaitingForNetwork: Boolean
)

/**
 * High-speed IDM/1DM-style Dynamic Work-Stealing Multi-Segment HTTP Downloader:
 * - Splits files into N parallel byte ranges (default 8, configurable 2..16).
 * - Whenever any worker finishes early, it dynamically steals the upper half of the largest
 *   remaining active segment so ALL workers stay saturated until the final megabyte.
 * - Per-segment automatic retry with exponential backoff + network-drop waiting so transient
 *   Wi-Fi/cellular drops never fail an episode or lose downloaded bytes.
 * - Saves exact v2 dynamic segment offsets to a sidecar file for instant pause/resume/crash recovery.
 */
class SegmentedHttpDownloader(
    private val okHttpClient: OkHttpClient,
    private val userAgent: String
) {
    private class ByteSegment(
        val id: Int,
        val start: Long,
        @Volatile var end: Long,
        @Volatile var cursor: Long,
        @Volatile var assignedWorker: Int = -1
    ) {
        fun remaining(): Long = (end - cursor + 1L).coerceAtLeast(0L)
        fun isDone(): Boolean = cursor > end
        fun totalSpan(): Long = (end - start + 1L).coerceAtLeast(1L)
        fun fraction(): Float {
            val done = (cursor - start).coerceAtLeast(0L)
            return (done.toFloat() / totalSpan().toFloat()).coerceIn(0f, 1f)
        }
    }

    fun isStagingAlreadyComplete(
        stagingFile: File,
        sidecarFile: File,
        expectedTotalBytes: Long
    ): Boolean {
        if (expectedTotalBytes <= 0L || !stagingFile.exists()) return false
        if (stagingFile.length() != expectedTotalBytes) return false
        val saved = loadSegmentsSidecar(sidecarFile, expectedTotalBytes) ?: return false
        return saved.isNotEmpty() && saved.all { it.isDone() }
    }

    suspend fun downloadMultiSegment(
        url: String,
        stagingFile: File,
        sidecarFile: File,
        totalBytes: Long,
        requestedSegments: Int,
        isNetworkAvailable: () -> Boolean,
        onProgress: suspend (SegmentProgressSnapshot) -> Unit
    ) = coroutineScope {
        val maxWorkers = requestedSegments.coerceIn(2, 16)
        val poolLock = Any()
        val nextId = AtomicInteger(0)

        // Restore resumable segments if present, otherwise partition evenly into maxWorkers segments
        val loaded = loadSegmentsSidecar(sidecarFile, totalBytes)
        val segments: MutableList<ByteSegment> = if (!loaded.isNullOrEmpty()) {
            nextId.set(loaded.size)
            loaded.toMutableList()
        } else {
            val chunkSize = totalBytes / maxWorkers
            MutableList(maxWorkers) { i ->
                val start = i * chunkSize
                val end = if (i == maxWorkers - 1) totalBytes - 1L else ((i + 1) * chunkSize) - 1L
                ByteSegment(
                    id = nextId.getAndIncrement(),
                    start = start,
                    end = end,
                    cursor = start
                )
            }
        }

        // Pre-allocate full file once so parallel RandomAccessFile writes are fast and contiguous
        RandomAccessFile(stagingFile, "rw").use { raf ->
            if (raf.length() != totalBytes) {
                raf.setLength(totalBytes)
            }
        }

        val initialDownloaded = synchronized(poolLock) {
            segments.sumOf { (it.cursor - it.start).coerceAtLeast(0L) }
        }
        val totalDownloadedAtomic = AtomicLong(initialDownloaded)
        val activeWorkersAtomic = AtomicInteger(0)

        fun acquireNextSegment(workerIdx: Int): ByteSegment? = synchronized(poolLock) {
            // 1) Pick any unassigned incomplete segment first
            val unassigned = segments.firstOrNull { !it.isDone() && it.assignedWorker == -1 }
            if (unassigned != null) {
                unassigned.assignedWorker = workerIdx
                return unassigned
            }
            // 2) Dynamic Work-Stealing: split the active segment with the largest remaining span
            val victim = segments
                .filter { !it.isDone() && it.remaining() >= MIN_STEAL_SPLIT_BYTES }
                .maxByOrNull { it.remaining() }
                ?: return null

            val rem = victim.remaining()
            val oldEnd = victim.end
            val splitMid = victim.cursor + (rem / 2L)
            if (splitMid <= victim.cursor || splitMid > oldEnd) return null

            victim.end = splitMid - 1L
            val stolen = ByteSegment(
                id = nextId.getAndIncrement(),
                start = splitMid,
                end = oldEnd,
                cursor = splitMid,
                assignedWorker = workerIdx
            )
            segments.add(stolen)
            stolen
        }

        fun releaseSegment(seg: ByteSegment, workerIdx: Int) = synchronized(poolLock) {
            if (seg.assignedWorker == workerIdx) {
                seg.assignedWorker = -1
            }
        }

        fun snapshotSegments(): Pair<Int, List<Float>> = synchronized(poolLock) {
            val sorted = segments.sortedBy { it.start }
            sorted.size to sorted.map { it.fraction() }
        }

        fun persistSidecarNow() {
            val copy = synchronized(poolLock) {
                segments.map { Triple(it.start, it.cursor, it.end) }
            }
            saveSegmentsSidecar(sidecarFile, totalBytes, copy)
        }

        val monitorJob = launch {
            var prevBytes = totalDownloadedAtomic.get()
            var prevTime = System.currentTimeMillis()
            var lastSidecarFlush = 0L
            while (isActive) {
                delay(500L)
                val now = System.currentTimeMillis()
                val cur = totalDownloadedAtomic.get().coerceAtMost(totalBytes)
                val dtMs = (now - prevTime).coerceAtLeast(1L)
                val speedBps = ((cur - prevBytes).coerceAtLeast(0L) * 1000L) / dtMs
                prevBytes = cur
                prevTime = now

                val (segCount, fractions) = snapshotSegments()
                val waitingNet = !isNetworkAvailable()
                onProgress(
                    SegmentProgressSnapshot(
                        downloadedBytes = cur,
                        totalBytes = totalBytes,
                        speedBps = if (waitingNet) 0L else speedBps,
                        activeWorkers = activeWorkersAtomic.get().coerceAtLeast(0),
                        totalSegments = segCount,
                        segmentFractions = fractions,
                        isWaitingForNetwork = waitingNet
                    )
                )

                if (now - lastSidecarFlush >= 1_800L) {
                    lastSidecarFlush = now
                    persistSidecarNow()
                }
            }
        }

        try {
            val workers = (0 until maxWorkers).map { workerIdx ->
                async(Dispatchers.IO) {
                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    RandomAccessFile(stagingFile, "rw").use { raf ->
                        while (isActive) {
                            val segment = acquireNextSegment(workerIdx) ?: break
                            activeWorkersAtomic.incrementAndGet()
                            try {
                                downloadSingleSegmentWithRetry(
                                    url = url,
                                    segment = segment,
                                    raf = raf,
                                    buffer = buffer,
                                    totalDownloadedAtomic = totalDownloadedAtomic,
                                    isNetworkAvailable = isNetworkAvailable
                                )
                            } finally {
                                releaseSegment(segment, workerIdx)
                                activeWorkersAtomic.decrementAndGet()
                            }
                        }
                    }
                }
            }
            workers.awaitAll()
            persistSidecarNow()

            // Verify every single segment finished cleanly
            val allComplete = synchronized(poolLock) { segments.all { it.isDone() } }
            if (!allComplete) {
                error("لم تكتمل جميع أجزاء الملف — يرجى إعادة المحاولة.")
            }
        } finally {
            monitorJob.cancel()
            persistSidecarNow()
        }
    }

    private suspend fun downloadSingleSegmentWithRetry(
        url: String,
        segment: ByteSegment,
        raf: RandomAccessFile,
        buffer: ByteArray,
        totalDownloadedAtomic: AtomicLong,
        isNetworkAvailable: () -> Boolean
    ) {
        var attempt = 0
        var lastError: Throwable? = null

        while (!segment.isDone() && attempt <= MAX_SEGMENT_RETRIES) {
            if (!isNetworkAvailable()) {
                waitForNetwork(isNetworkAvailable)
                continue
            }

            try {
                val rangeStart = segment.cursor
                val rangeEnd = segment.end
                if (rangeStart > rangeEnd) return

                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", userAgent)
                    .header("Range", "bytes=$rangeStart-$rangeEnd")
                    .header("Accept-Encoding", "identity")
                    .build()

                okHttpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 416) {
                        // Requested range not satisfiable -> check if already done
                        if (segment.cursor > segment.end) return
                        error("HTTP 416 على الجزء #${segment.id}")
                    }
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code} على الجزء #${segment.id}")
                    }
                    // Guard against servers ignoring Range and returning 200 for non-zero offset
                    if (resp.code == 200 && rangeStart > 0L) {
                        error("الخادم رفض استكمال النطاق (HTTP 200) للجزء #${segment.id}")
                    }
                    val body = resp.body ?: error("استجابة فارغة للجزء #${segment.id}")
                    raf.seek(rangeStart)
                    var bytesThisAttempt = 0L
                    body.byteStream().use { input ->
                        while (true) {
                            val currentEnd = segment.end
                            val cur = segment.cursor
                            if (cur > currentEnd) break
                            val maxRead = minOf(buffer.size.toLong(), currentEnd - cur + 1L).toInt()
                            val read = input.read(buffer, 0, maxRead)
                            if (read <= 0) break
                            // Re-check end right before writing in case a work-stealer shrank our end during read()
                            val safeEnd = segment.end
                            val allowed = minOf(read.toLong(), (safeEnd - cur + 1L).coerceAtLeast(0L)).toInt()
                            if (allowed <= 0) break
                            raf.write(buffer, 0, allowed)
                            segment.cursor = cur + allowed
                            totalDownloadedAtomic.addAndGet(allowed.toLong())
                            bytesThisAttempt += allowed
                        }
                    }
                    // Reset retry counter whenever meaningful progress was made
                    if (bytesThisAttempt > 0L) {
                        attempt = 0
                    } else if (!segment.isDone()) {
                        attempt++
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                if (!isNetworkAvailable()) {
                    waitForNetwork(isNetworkAvailable)
                    continue
                }
                attempt++
                if (attempt > MAX_SEGMENT_RETRIES) break
                val backoffMs = (1_200L * (1L shl (attempt - 1).coerceAtMost(4))).coerceAtMost(15_000L)
                Log.w(TAG, "Segment #${segment.id} transient error (retry $attempt/$MAX_SEGMENT_RETRIES in ${backoffMs}ms): ${t.message}")
                delay(backoffMs)
            }
        }

        if (!segment.isDone()) {
            throw lastError ?: IllegalStateException("تعذر إكمال الجزء #${segment.id} بعد عدة محاولات.")
        }
    }

    suspend fun downloadSingleStreamResilient(
        url: String,
        stagingFile: File,
        initialTotalBytes: Long,
        supportsRange: Boolean,
        isNetworkAvailable: () -> Boolean,
        onProgress: suspend (SegmentProgressSnapshot) -> Unit
    ) {
        var attempt = 0
        var totalBytes = initialTotalBytes
        var downloaded = if (supportsRange && stagingFile.exists()) stagingFile.length() else 0L

        while (attempt <= MAX_SEGMENT_RETRIES) {
            if (!isNetworkAvailable()) {
                onProgress(
                    SegmentProgressSnapshot(
                        downloadedBytes = downloaded,
                        totalBytes = totalBytes,
                        speedBps = 0L,
                        activeWorkers = 0,
                        totalSegments = 1,
                        segmentFractions = listOf(
                            if (totalBytes > 0L) (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                        ),
                        isWaitingForNetwork = true
                    )
                )
                waitForNetwork(isNetworkAvailable)
                continue
            }

            try {
                val existingLen = if (supportsRange && stagingFile.exists()) stagingFile.length() else 0L
                val reqBuilder = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", userAgent)
                    .header("Accept-Encoding", "identity")
                if (existingLen > 0L) {
                    reqBuilder.header("Range", "bytes=$existingLen-")
                }

                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val isResumed = resp.code == 206 && existingLen > 0L
                    val contentLen = resp.body?.contentLength()?.takeIf { it > 0L } ?: 0L
                    totalBytes = max(totalBytes, if (isResumed) existingLen + contentLen else contentLen)
                    downloaded = if (isResumed) existingLen else 0L

                    val body = resp.body ?: error("استجابة تنزيل فارغة")
                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    var lastTickTime = System.currentTimeMillis()
                    var lastTickBytes = downloaded
                    var progressed = false

                    RandomAccessFile(stagingFile, "rw").use { raf ->
                        if (isResumed) {
                            raf.seek(existingLen)
                        } else {
                            raf.setLength(0L)
                            raf.seek(0L)
                        }
                        body.byteStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                raf.write(buffer, 0, read)
                                downloaded += read
                                progressed = true

                                val now = System.currentTimeMillis()
                                if (now - lastTickTime >= 500L) {
                                    val speed = ((downloaded - lastTickBytes).coerceAtLeast(0L) * 1000L) /
                                        (now - lastTickTime).coerceAtLeast(1L)
                                    lastTickTime = now
                                    lastTickBytes = downloaded
                                    val frac = if (totalBytes > 0L) (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                                    onProgress(
                                        SegmentProgressSnapshot(
                                            downloadedBytes = downloaded,
                                            totalBytes = totalBytes,
                                            speedBps = speed,
                                            activeWorkers = 1,
                                            totalSegments = 1,
                                            segmentFractions = listOf(frac),
                                            isWaitingForNetwork = false
                                        )
                                    )
                                }
                            }
                        }
                    }

                    // Finished cleanly if unknown totalBytes or reached expected totalBytes
                    if (totalBytes <= 0L || downloaded >= totalBytes) {
                        return
                    }
                    if (progressed) {
                        attempt = 0
                    } else {
                        attempt++
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!isNetworkAvailable()) {
                    waitForNetwork(isNetworkAvailable)
                    continue
                }
                attempt++
                if (attempt > MAX_SEGMENT_RETRIES) throw t
                val backoffMs = (1_500L * (1L shl (attempt - 1).coerceAtMost(4))).coerceAtMost(15_000L)
                Log.w(TAG, "Single-stream retry $attempt/$MAX_SEGMENT_RETRIES in ${backoffMs}ms: ${t.message}")
                delay(backoffMs)
            }
        }
    }

    private suspend fun waitForNetwork(isNetworkAvailable: () -> Boolean) {
        while (!isNetworkAvailable()) {
            delay(1_500L)
        }
        // Brief settle window after link returns
        delay(800L)
    }

    private fun saveSegmentsSidecar(
        file: File,
        totalBytes: Long,
        segments: List<Triple<Long, Long, Long>>
    ) {
        runCatching {
            val body = segments.joinToString(";") { (s, c, e) -> "$s:$c:$e" }
            file.writeText("v2|$totalBytes|$body")
        }
    }

    private fun loadSegmentsSidecar(
        file: File,
        expectedTotalBytes: Long
    ): List<ByteSegment>? {
        return runCatching {
            if (!file.exists()) return@runCatching null
            val raw = file.readText().trim()
            if (!raw.startsWith("v2|")) return@runCatching null
            val parts = raw.split("|")
            if (parts.size != 3) return@runCatching null
            val savedTotal = parts[1].toLongOrNull() ?: return@runCatching null
            if (savedTotal != expectedTotalBytes) return@runCatching null
            val segTokens = parts[2].split(";").filter { it.isNotBlank() }
            if (segTokens.isEmpty()) return@runCatching null
            segTokens.mapIndexed { idx, token ->
                val nums = token.split(":").mapNotNull { it.toLongOrNull() }
                if (nums.size != 3) return@runCatching null
                val start = nums[0]
                val end = nums[2]
                val cursor = nums[1].coerceIn(start, end + 1L)
                ByteSegment(id = idx, start = start, end = end, cursor = cursor)
            }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "SegmentedHttpDownloader"
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val MIN_STEAL_SPLIT_BYTES = 2L * 1024L * 1024L
        private const val MAX_SEGMENT_RETRIES = 8
    }
}
