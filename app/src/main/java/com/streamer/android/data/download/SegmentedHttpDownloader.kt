package com.streamer.android.data.download

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
 * Ghost-Downloader-3 Inspired Zero-Merge Dynamic Multi-Segment HTTP Downloader:
 * 1. Zero-Merge Sparse Positional I/O (`FileChannel.write(buf, pos)` = OS-level `pwrite`):
 *    All parallel workers write directly to exact byte offsets inside a single pre-allocated
 *    target file — ZERO `seek()` lock contention and ZERO 99% merge freeze.
 * 2. `_autoSpeedUp` Dynamic Concurrency Ramp:
 *    Starts fast with 8 initial workers for instant first-byte flow, profiles live aggregate
 *    throughput every 550ms, and dynamically ramps up workers (up to 16 on Wi-Fi / 6 on cellular)
 *    while throughput keeps growing, automatically capping if the server throttles (429/503).
 * 3. Fine-Grained Dynamic Work-Stealing (512 KB threshold) & Slow-Worker Stall Eviction:
 *    Fast workers immediately steal upper halves from remaining or stalled/slow segments so
 *    bandwidth stays 100% saturated right down to the final 512 KB.
 * 4. Mid-Transfer URL Hot-Swap:
 *    If a CDN/Debrid link expires mid-transfer (401/403/410), seamlessly swaps to a refreshed
 *    URL without losing a single downloaded byte.
 * 5. Exact v2 sidecar offset persistence for instant pause/resume/crash recovery.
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
        @Volatile var bufferedEnd: Long = cursor,
        @Volatile var assignedWorker: Int = -1,
        @Volatile var startedAtMs: Long = System.currentTimeMillis(),
        @Volatile var lastByteAtMs: Long = System.currentTimeMillis(),
        @Volatile var recentSpeedBps: Long = 0L
    ) {
        fun remaining(): Long = (end - cursor + 1L).coerceAtLeast(0L)
        fun stealableRemaining(): Long = (end - max(cursor, bufferedEnd) + 1L).coerceAtLeast(0L)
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
        isYieldingToBoost: () -> Boolean = { false },
        prioritizeHeadForWatch: () -> Boolean = { false },
        onWrittenRangesProviderReady: ((() -> List<Pair<Long, Long>>) -> Unit)? = null,
        onRefreshUrl: (suspend () -> String?)? = null,
        onProgress: suspend (SegmentProgressSnapshot) -> Unit
    ) = coroutineScope {
        val maxWorkers = requestedSegments.coerceIn(2, 16)
        val initialWorkers = minOf(maxWorkers, INITIAL_FAST_START_WORKERS)
        val workerCeilingFlow = MutableStateFlow(initialWorkers)
        val hardServerThrottle = AtomicInteger(0) // Locked ONLY on genuine HTTP 429 / 503
        val activeUrlRef = AtomicReference(url)
        val urlRefreshLock = Any()
        var lastUrlRefreshMs = 0L

        val poolLock = Any()
        val nextId = AtomicInteger(0)

        // Restore resumable segments if present, otherwise partition into initialWorkers ranges
        // (additional workers dynamically steal halves via _autoSpeedUp!)
        val loaded = loadSegmentsSidecar(sidecarFile, totalBytes)
        val segments: MutableList<ByteSegment> = if (!loaded.isNullOrEmpty()) {
            nextId.set(loaded.size)
            loaded.toMutableList()
        } else {
            val chunkCount = initialWorkers.coerceAtLeast(2)
            val chunkSize = totalBytes / chunkCount
            MutableList(chunkCount) { i ->
                val start = i * chunkSize
                val end = if (i == chunkCount - 1) totalBytes - 1L else ((i + 1) * chunkSize) - 1L
                ByteSegment(
                    id = nextId.getAndIncrement(),
                    start = start,
                    end = end,
                    cursor = start
                )
            }
        }

        // Pre-allocate full sparse file once & open ONE shared FileChannel for thread-safe positional pwrite
        RandomAccessFile(stagingFile, "rw").use { sharedRaf ->
            if (sharedRaf.length() != totalBytes) {
                sharedRaf.setLength(totalBytes)
            }
            val fileChannel: FileChannel = sharedRaf.channel

            val initialDownloaded = synchronized(poolLock) {
                segments.sumOf { (it.cursor - it.start).coerceAtLeast(0L) }
            }
            val totalDownloadedAtomic = AtomicLong(initialDownloaded)
            val activeWorkersAtomic = AtomicInteger(0)
            val activeCalls = ConcurrentHashMap<Int, Call>()
            val workerSegments = ConcurrentHashMap<Int, ByteSegment>()

            // Expose live written byte intervals [start, cursor) so ProgressiveDownloadProxyServer
            // can stream downloaded portions safely while download continues in parallel!
            onWrittenRangesProviderReady?.invoke {
                synchronized(poolLock) {
                    segments
                        .filter { it.cursor > it.start }
                        .map { it.start to it.cursor }
                        .sortedBy { it.first }
                }
            }

            fun acquireNextSegment(workerIdx: Int): ByteSegment? = synchronized(poolLock) {
                // 1) Pick any unassigned incomplete segment first — if watching live, always pick lowest offset!
                val unassigned = if (prioritizeHeadForWatch()) {
                    segments.filter { !it.isDone() && it.assignedWorker == -1 }.minByOrNull { it.start }
                } else {
                    segments.firstOrNull { !it.isDone() && it.assignedWorker == -1 }
                }
                if (unassigned != null) {
                    val now = System.currentTimeMillis()
                    unassigned.assignedWorker = workerIdx
                    unassigned.bufferedEnd = unassigned.cursor
                    unassigned.startedAtMs = now
                    unassigned.lastByteAtMs = now
                    unassigned.recentSpeedBps = 0L
                    return unassigned
                }

                // 2) Ghost-Downloader-3 Dynamic Work-Stealing:
                // Prefer splitting stalled/slowest active segment first, otherwise largest stealable span!
                // Always split strictly past max(cursor, bufferedEnd) so unflushed coalesced bytes are never discarded.
                val now = System.currentTimeMillis()
                val candidates = segments.filter { !it.isDone() && it.stealableRemaining() >= MIN_STEAL_SPLIT_BYTES }
                if (candidates.isEmpty()) return null

                val speeds = candidates.map { it.recentSpeedBps }.filter { it > 0L }.sorted()
                val medianSpeed = if (speeds.isNotEmpty()) speeds[speeds.size / 2] else 0L

                val victim = candidates
                    .maxByOrNull { seg ->
                        val stalledBonus = if (now - seg.lastByteAtMs > SLOW_WORKER_STALL_MS) 4.0 else 1.0
                        val slowBonus = if (medianSpeed > 32_768L && seg.recentSpeedBps in 1L..(medianSpeed / 4L)) 2.2 else 1.0
                        seg.stealableRemaining().toDouble() * stalledBonus * slowBonus
                    }
                    ?: return null

                val protectedCursor = max(victim.cursor, victim.bufferedEnd).coerceAtMost(victim.end + 1L)
                val rem = (victim.end - protectedCursor + 1L).coerceAtLeast(0L)
                val oldEnd = victim.end
                val splitMid = protectedCursor + (rem / 2L)
                if (splitMid <= protectedCursor || splitMid > oldEnd) return null

                victim.end = splitMid - 1L
                val stolen = ByteSegment(
                    id = nextId.getAndIncrement(),
                    start = splitMid,
                    end = oldEnd,
                    cursor = splitMid,
                    bufferedEnd = splitMid,
                    assignedWorker = workerIdx,
                    startedAtMs = now,
                    lastByteAtMs = now
                )
                segments.add(stolen)
                stolen
            }

            fun releaseSegment(seg: ByteSegment, workerIdx: Int) = synchronized(poolLock) {
                if (seg.assignedWorker == workerIdx) {
                    seg.bufferedEnd = seg.cursor
                    seg.assignedWorker = -1
                }
            }

            fun snapshotSegments(): Pair<Int, List<Float>> = synchronized(poolLock) {
                val sorted = segments.sortedBy { it.start }
                sorted.size to sorted.map { it.fraction() }
            }

            fun totalRemainingBytes(): Long = synchronized(poolLock) {
                segments.sumOf { it.remaining() }
            }

            fun persistSidecarNow() {
                val copy = synchronized(poolLock) {
                    segments.map { Triple(it.start, it.cursor, it.end) }
                }
                saveSegmentsSidecar(sidecarFile, totalBytes, copy)
            }

            suspend fun tryHotSwapUrl(): Boolean {
                val refresher = onRefreshUrl ?: return false
                val now = System.currentTimeMillis()
                synchronized(urlRefreshLock) {
                    if (now - lastUrlRefreshMs < 4_000L) return true
                    lastUrlRefreshMs = now
                }
                val newUrl = runCatching { refresher() }.getOrNull()
                if (!newUrl.isNullOrBlank() && newUrl != activeUrlRef.get()) {
                    activeUrlRef.set(newUrl)
                    Log.i(TAG, "Mid-transfer URL hot-swap succeeded!")
                    return true
                }
                return false
            }

            // Monitor + Accelerated `_autoSpeedUp` Adaptive Concurrency Controller
            val monitorJob = launch {
                var prevBytes = totalDownloadedAtomic.get()
                var prevTime = System.currentTimeMillis()
                var lastSidecarFlush = 0L
                var lastAutoScaleMs = prevTime
                var prevStageSpeedBps = 0L
                var consecutiveDips = 0
                var dipCooldownUntilMs = 0L

                while (isActive) {
                    delay(400L)
                    val now = System.currentTimeMillis()
                    val cur = totalDownloadedAtomic.get().coerceAtMost(totalBytes)
                    val dtMs = (now - prevTime).coerceAtLeast(1L)
                    val speedBps = ((cur - prevBytes).coerceAtLeast(0L) * 1000L) / dtMs
                    prevBytes = cur
                    prevTime = now

                    // `_autoSpeedUp`: faster ramp-up (+4 initially, +2 thereafter) with instant Flow wakeup.
                    // Never freezes permanently on a single transient network dip — only HTTP 429/503 locks!
                    val curCeiling = workerCeilingFlow.value
                    if (!isYieldingToBoost() &&
                        now >= dipCooldownUntilMs &&
                        now - lastAutoScaleMs >= AUTO_SPEEDUP_INTERVAL_MS &&
                        curCeiling < maxWorkers &&
                        hardServerThrottle.get() == 0 &&
                        isNetworkAvailable() &&
                        totalRemainingBytes() >= MIN_STEAL_SPLIT_BYTES * 2L
                    ) {
                        lastAutoScaleMs = now
                        val shouldScaleUp = when {
                            prevStageSpeedBps <= 0L && speedBps > 0L -> true
                            curCeiling < 10 && speedBps > 0L -> true
                            speedBps >= (prevStageSpeedBps * 1.03).toLong() -> true
                            else -> false
                        }
                        if (shouldScaleUp) {
                            consecutiveDips = 0
                            val rampStep = if (curCeiling < 12) 4 else 2
                            val nextCeiling = (curCeiling + rampStep).coerceAtMost(maxWorkers)
                            workerCeilingFlow.value = nextCeiling
                            prevStageSpeedBps = max(prevStageSpeedBps, speedBps)
                        } else if (prevStageSpeedBps > 0L && speedBps < (prevStageSpeedBps * 0.72).toLong()) {
                            consecutiveDips++
                            if (consecutiveDips >= 3) {
                                // Temporary 2.5s cooldown instead of permanent lock!
                                dipCooldownUntilMs = now + 2_500L
                                consecutiveDips = 0
                                prevStageSpeedBps = speedBps
                            }
                        } else {
                            consecutiveDips = 0
                        }
                    }

                    if (totalRemainingBytes() < MIN_STEAL_SPLIT_BYTES) {
                        workerCeilingFlow.value = Int.MAX_VALUE
                    }

                    // Active Stall Watchdog: abort dead or zombie-slow sockets immediately via Call.cancel()
                    // so they reconnect cleanly instead of blocking until the 25s readTimeout expires!
                    if (isNetworkAvailable() && !isYieldingToBoost() && workerSegments.isNotEmpty()) {
                        val activeSegs = workerSegments.entries.toList()
                        val speeds = activeSegs.map { it.value.recentSpeedBps }.filter { it > 0L }.sorted()
                        val medianSpeed = if (speeds.isNotEmpty()) speeds[speeds.size / 2] else 0L
                        for ((wIdx, seg) in activeSegs) {
                            if (seg.isDone() || seg.assignedWorker != wIdx || seg.remaining() < 64L * 1024L) continue
                            val silentMs = now - seg.lastByteAtMs
                            val runningMs = now - seg.startedAtMs
                            val isHardStalled = silentMs >= STALL_EVICT_MS
                            val isZombieSlow = medianSpeed >= ZOMBIE_MEDIAN_MIN_BPS &&
                                seg.recentSpeedBps in 1L..ZOMBIE_SLOW_THRESHOLD_BPS &&
                                runningMs >= SLOW_ZOMBIE_GRACE_MS
                            if (isHardStalled || isZombieSlow) {
                                val victimCall = activeCalls.remove(wIdx)
                                if (victimCall != null) {
                                    seg.lastByteAtMs = now
                                    seg.startedAtMs = now
                                    Log.w(
                                        TAG,
                                        "Evicting stalled/slow worker #$wIdx (seg #${seg.id}, silent=${silentMs}ms, speed=${seg.recentSpeedBps}B/s, median=${medianSpeed}B/s)"
                                    )
                                    runCatching { victimCall.cancel() }
                                }
                            }
                        }
                    }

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

                    if (now - lastSidecarFlush >= 1_600L) {
                        lastSidecarFlush = now
                        persistSidecarNow()
                    }
                }
            }

            try {
                val workers = (0 until maxWorkers).map { workerIdx ->
                    async(Dispatchers.IO) {
                        // Zero-delay instant wake-up via StateFlow as soon as `_autoSpeedUp` unlocks this slot!
                        if (workerIdx >= workerCeilingFlow.value) {
                            workerCeilingFlow.first { ceiling ->
                                workerIdx < ceiling || totalRemainingBytes() < MIN_STEAL_SPLIT_BYTES
                            }
                            if (totalRemainingBytes() < MIN_STEAL_SPLIT_BYTES) return@async
                        }

                        val readBuffer = ByteArray(IO_BUFFER_BYTES)
                        val coalesceBuffer = ByteArray(WRITE_COALESCE_BYTES)
                        while (isActive) {
                            // If another download is Boosted, pause extra workers (keep worker 0 alive at gentle pace)
                            if (workerIdx > 0 && isYieldingToBoost()) {
                                delay(350L)
                                continue
                            }
                            val segment = acquireNextSegment(workerIdx) ?: run {
                                workerCeilingFlow.value = Int.MAX_VALUE
                                break
                            }
                            activeWorkersAtomic.incrementAndGet()
                            workerSegments[workerIdx] = segment
                            try {
                                downloadSingleSegmentPositional(
                                    activeUrlRef = activeUrlRef,
                                    segment = segment,
                                    poolLock = poolLock,
                                    fileChannel = fileChannel,
                                    readBuffer = readBuffer,
                                    coalesceBuffer = coalesceBuffer,
                                    activeCalls = activeCalls,
                                    totalDownloadedAtomic = totalDownloadedAtomic,
                                    throttledFlag = hardServerThrottle,
                                    isNetworkAvailable = isNetworkAvailable,
                                    isYieldingToBoost = isYieldingToBoost,
                                    workerIdx = workerIdx,
                                    tryHotSwapUrl = ::tryHotSwapUrl
                                )
                            } finally {
                                workerSegments.remove(workerIdx, segment)
                                activeCalls.remove(workerIdx)
                                releaseSegment(segment, workerIdx)
                                activeWorkersAtomic.decrementAndGet()
                            }
                        }
                    }
                }
                workers.awaitAll()
                fileChannel.force(false)
                persistSidecarNow()

                val allComplete = synchronized(poolLock) { segments.all { it.isDone() } }
                if (!allComplete) {
                    error("لم تكتمل جميع أجزاء الملف — يرجى إعادة المحاولة.")
                }
            } finally {
                monitorJob.cancel()
                runCatching { fileChannel.force(false) }
                persistSidecarNow()
            }
        }
    }

    private suspend fun downloadSingleSegmentPositional(
        activeUrlRef: AtomicReference<String>,
        segment: ByteSegment,
        poolLock: Any,
        fileChannel: FileChannel,
        readBuffer: ByteArray,
        coalesceBuffer: ByteArray,
        activeCalls: ConcurrentHashMap<Int, Call>,
        totalDownloadedAtomic: AtomicLong,
        throttledFlag: AtomicInteger,
        isNetworkAvailable: () -> Boolean,
        isYieldingToBoost: () -> Boolean,
        workerIdx: Int,
        tryHotSwapUrl: suspend () -> Boolean
    ) {
        var attempt = 0
        var lastError: Throwable? = null

        while (!segment.isDone() && attempt <= MAX_SEGMENT_RETRIES) {
            if (!isNetworkAvailable()) {
                waitForNetwork(isNetworkAvailable)
                continue
            }

            var call: Call? = null
            try {
                val rangeStart: Long
                val rangeEnd: Long
                synchronized(poolLock) {
                    rangeStart = segment.cursor
                    rangeEnd = segment.end
                    segment.bufferedEnd = rangeStart
                }
                if (rangeStart > rangeEnd) return

                val nowStart = System.currentTimeMillis()
                segment.startedAtMs = nowStart
                segment.lastByteAtMs = nowStart
                segment.recentSpeedBps = 0L

                val currentUrl = activeUrlRef.get()
                val req = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", userAgent)
                    .header("Accept", "*/*")
                    .header("Accept-Language", "en-US,en;q=0.9,ar;q=0.8")
                    .header("Range", "bytes=$rangeStart-$rangeEnd")
                    .header("Accept-Encoding", "identity")
                    .build()

                val createdCall = okHttpClient.newCall(req)
                call = createdCall
                activeCalls[workerIdx] = createdCall

                createdCall.execute().use { resp ->
                    if (resp.code == 416) {
                        if (segment.cursor > segment.end) return
                        error("HTTP 416 على الجزء #${segment.id}")
                    }
                    if (resp.code == 429 || resp.code == 503) {
                        throttledFlag.set(1)
                        error("HTTP ${resp.code} (تقييد مؤقت من الخادم) على الجزء #${segment.id}")
                    }
                    if (resp.code == 401 || resp.code == 403 || resp.code == 410) {
                        if (tryHotSwapUrl()) {
                            return@use
                        }
                        error("HTTP ${resp.code} انتهت صلاحية رابط التحميل على الجزء #${segment.id}")
                    }
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code} على الجزء #${segment.id}")
                    }
                    if (resp.code == 200 && rangeStart > 0L) {
                        error("الخادم رفض استكمال النطاق (HTTP 200) للجزء #${segment.id}")
                    }

                    val body = resp.body ?: error("استجابة فارغة للجزء #${segment.id}")
                    var bytesThisAttempt = 0L
                    var windowBytes = 0L
                    var windowStartMs = System.currentTimeMillis()
                    var lastFlushMs = windowStartMs
                    segment.lastByteAtMs = windowStartMs

                    // 256 KB Write Coalescing accumulator: batches dozens of 8–16 KB TLS packets into
                    // a single sequential OS pwrite(). bufferedEnd is reserved under poolLock BEFORE
                    // buffering so concurrent work-stealers never shrink segment.end below buffered
                    // bytes; pwrite() itself always runs outside poolLock.
                    var pendingLen = 0
                    var pendingFilePos = rangeStart
                    var writeFailed = false

                    fun flushCoalesced() {
                        if (pendingLen <= 0) return
                        val flushPos = pendingFilePos
                        val flushLen = synchronized(poolLock) {
                            val safeEnd = segment.end
                            minOf(
                                pendingLen.toLong(),
                                (safeEnd - flushPos + 1L).coerceAtLeast(0L)
                            ).toInt()
                        }
                        if (flushLen > 0) {
                            try {
                                writeFullyPositional(fileChannel, coalesceBuffer, flushLen, flushPos)
                            } catch (e: Throwable) {
                                writeFailed = true
                                pendingLen = 0
                                throw e
                            }
                            val newCursor = flushPos + flushLen
                            synchronized(poolLock) {
                                if (newCursor > segment.cursor) {
                                    segment.cursor = newCursor
                                }
                                if (newCursor > segment.bufferedEnd) {
                                    segment.bufferedEnd = newCursor
                                }
                            }
                            totalDownloadedAtomic.addAndGet(flushLen.toLong())
                            bytesThisAttempt += flushLen
                            pendingFilePos = newCursor
                        }
                        pendingLen = 0
                        lastFlushMs = System.currentTimeMillis()
                    }

                    body.byteStream().use { input ->
                        try {
                            while (true) {
                                val currentEnd = segment.end
                                val logicalPos = pendingFilePos + pendingLen
                                if (logicalPos > currentEnd) {
                                    flushCoalesced()
                                    break
                                }
                                val remainingInSeg = currentEnd - logicalPos + 1L
                                val maxRead = minOf(readBuffer.size.toLong(), remainingInSeg).toInt()
                                val read = input.read(readBuffer, 0, maxRead)
                                if (read <= 0) break

                                // Reserve byte range under poolLock so a thief splits strictly past bufferedEnd
                                val allowed = synchronized(poolLock) {
                                    val safeEnd = segment.end
                                    val take = minOf(read.toLong(), (safeEnd - logicalPos + 1L).coerceAtLeast(0L)).toInt()
                                    if (take > 0) {
                                        val nextBufferedEnd = logicalPos + take
                                        if (nextBufferedEnd > segment.bufferedEnd) {
                                            segment.bufferedEnd = nextBufferedEnd
                                        }
                                    }
                                    take
                                }
                                if (allowed <= 0) {
                                    flushCoalesced()
                                    break
                                }

                                // Copy into coalescing buffer, flushing in clean 256 KB sequential blocks
                                var srcOffset = 0
                                var left = allowed
                                while (left > 0) {
                                    val space = coalesceBuffer.size - pendingLen
                                    val copyLen = minOf(space, left)
                                    System.arraycopy(readBuffer, srcOffset, coalesceBuffer, pendingLen, copyLen)
                                    pendingLen += copyLen
                                    srcOffset += copyLen
                                    left -= copyLen
                                    if (pendingLen >= coalesceBuffer.size) {
                                        flushCoalesced()
                                    }
                                }

                                windowBytes += allowed
                                val now = System.currentTimeMillis()
                                segment.lastByteAtMs = now
                                // Also flush at least every 350ms so Watch-While-Downloading stays super smooth
                                if (pendingLen > 0 && now - lastFlushMs >= COALESCE_MAX_HOLD_MS) {
                                    flushCoalesced()
                                }
                                val dt = now - windowStartMs
                                if (dt >= 500L) {
                                    segment.recentSpeedBps = (windowBytes * 1000L) / dt
                                    windowBytes = 0L
                                    windowStartMs = now
                                }

                                // When another download has Boost Focus ON, yield bandwidth gracefully
                                if (isYieldingToBoost()) {
                                    flushCoalesced()
                                    if (workerIdx > 0) break // Release extra worker immediately
                                    delay(180L)
                                }
                            }
                        } finally {
                            try {
                                if (!writeFailed && pendingLen > 0) {
                                    flushCoalesced()
                                }
                            } finally {
                                pendingLen = 0
                                synchronized(poolLock) {
                                    segment.bufferedEnd = segment.cursor
                                }
                            }
                        }
                    }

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
                val backoffMs = (900L * (1L shl (attempt - 1).coerceAtMost(4))).coerceAtMost(12_000L)
                Log.w(TAG, "Segment #${segment.id} transient error (retry $attempt/$MAX_SEGMENT_RETRIES in ${backoffMs}ms): ${t.message}")
                delay(backoffMs)
            } finally {
                call?.let { activeCalls.remove(workerIdx, it) }
            }
        }

        if (!segment.isDone()) {
            throw lastError ?: IllegalStateException("تعذر إكمال الجزء #${segment.id} بعد عدة محاولات.")
        }
    }

    private fun writeFullyPositional(
        channel: FileChannel,
        bytes: ByteArray,
        length: Int,
        filePosition: Long
    ) {
        val bb = ByteBuffer.wrap(bytes, 0, length)
        var pos = filePosition
        while (bb.hasRemaining()) {
            val written = channel.write(bb, pos)
            if (written <= 0) break
            pos += written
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
                    .header("Accept", "*/*")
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
                    val coalesceBuffer = ByteArray(WRITE_COALESCE_BYTES)
                    var lastTickTime = System.currentTimeMillis()
                    var lastFlushMs = lastTickTime
                    var lastTickBytes = downloaded
                    var progressed = false

                    RandomAccessFile(stagingFile, "rw").use { raf ->
                        val ch = raf.channel
                        var writePos = if (isResumed) existingLen else {
                            raf.setLength(0L)
                            0L
                        }
                        var pendingLen = 0
                        var writeFailed = false

                        fun flushSingleCoalesced() {
                            if (pendingLen <= 0) return
                            try {
                                writeFullyPositional(ch, coalesceBuffer, pendingLen, writePos)
                            } catch (e: Throwable) {
                                writeFailed = true
                                pendingLen = 0
                                throw e
                            }
                            writePos += pendingLen
                            downloaded += pendingLen
                            pendingLen = 0
                            lastFlushMs = System.currentTimeMillis()
                            progressed = true
                        }

                        body.byteStream().use { input ->
                            try {
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break

                                    var srcOffset = 0
                                    var left = read
                                    while (left > 0) {
                                        val space = coalesceBuffer.size - pendingLen
                                        val copyLen = minOf(space, left)
                                        System.arraycopy(buffer, srcOffset, coalesceBuffer, pendingLen, copyLen)
                                        pendingLen += copyLen
                                        srcOffset += copyLen
                                        left -= copyLen
                                        if (pendingLen >= coalesceBuffer.size) {
                                            flushSingleCoalesced()
                                        }
                                    }

                                    val now = System.currentTimeMillis()
                                    if (pendingLen > 0 && now - lastFlushMs >= COALESCE_MAX_HOLD_MS) {
                                        flushSingleCoalesced()
                                    }
                                    if (now - lastTickTime >= 500L) {
                                        flushSingleCoalesced()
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
                            } finally {
                                if (!writeFailed && pendingLen > 0) {
                                    flushSingleCoalesced()
                                }
                                pendingLen = 0
                            }
                        }
                    }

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
                val backoffMs = (1_200L * (1L shl (attempt - 1).coerceAtMost(4))).coerceAtMost(12_000L)
                Log.w(TAG, "Single-stream retry $attempt/$MAX_SEGMENT_RETRIES in ${backoffMs}ms: ${t.message}")
                delay(backoffMs)
            }
        }
    }

    private suspend fun waitForNetwork(isNetworkAvailable: () -> Boolean) {
        while (!isNetworkAvailable()) {
            delay(1_500L)
        }
        delay(600L)
    }

    private fun saveSegmentsSidecar(
        file: File,
        totalBytes: Long,
        segments: List<Triple<Long, Long, Long>>
    ) {
        runCatching {
            val body = segments.joinToString(";") { (s, c, e) -> "$s:$c:$e" }
            val payload = "v2|$totalBytes|$body"
            val parent = file.parentFile
            if (parent != null) {
                val tmp = File(parent, "${file.name}.tmp")
                tmp.writeText(payload)
                if (!tmp.renameTo(file)) {
                    file.writeText(payload)
                    runCatching { tmp.delete() }
                }
            } else {
                file.writeText(payload)
            }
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
        private const val IO_BUFFER_BYTES = 64 * 1024
        internal const val WRITE_COALESCE_BYTES = 256 * 1024
        private const val COALESCE_MAX_HOLD_MS = 350L
        internal const val INITIAL_FAST_START_WORKERS = 8
        internal const val AUTO_SPEEDUP_INTERVAL_MS = 550L
        private const val SLOW_WORKER_STALL_MS = 2_000L
        internal const val STALL_EVICT_MS = 6_500L
        private const val SLOW_ZOMBIE_GRACE_MS = 8_500L
        private const val ZOMBIE_SLOW_THRESHOLD_BPS = 12L * 1024L
        private const val ZOMBIE_MEDIAN_MIN_BPS = 150L * 1024L
        internal const val MIN_STEAL_SPLIT_BYTES = 512L * 1024L // 512 KB fine dynamic work-stealing
        private const val MAX_SEGMENT_RETRIES = 8

        /**
         * Pure helper computing contiguous available bytes starting at [offset] given sorted
         * live written intervals `[start, cursor)`. Used for Watch-While-Downloading!
         */
        fun computeContiguousAvailableBytes(
            writtenIntervals: List<Pair<Long, Long>>,
            offset: Long
        ): Long {
            if (offset < 0L || writtenIntervals.isEmpty()) return 0L
            var isSorted = true
            for (i in 1 until writtenIntervals.size) {
                if (writtenIntervals[i].first < writtenIntervals[i - 1].first) {
                    isSorted = false
                    break
                }
            }
            val sorted = if (isSorted) writtenIntervals else writtenIntervals.sortedBy { it.first }
            var cursor = offset
            for ((s, e) in sorted) {
                if (e <= cursor) continue
                if (s > cursor) break
                cursor = max(cursor, e)
            }
            return (cursor - offset).coerceAtLeast(0L)
        }
    }
}
