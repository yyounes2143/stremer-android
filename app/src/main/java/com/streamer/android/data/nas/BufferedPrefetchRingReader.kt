package com.streamer.android.data.nas

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Ultra-High-Speed Zero-Delay Sliding Ring Buffer Prefetch Engine for LAN Router HDD Streaming.
 *
 * Key VLC-grade instant-start & anti-stutter optimizations:
 * 1. Progressive startup block sizing: reads 64 KB -> 128 KB -> 512 KB after open/seek so the
 *    very first MKV/MP4 header & video frames reach libmpv/ExoPlayer in < 10 ms instead of
 *    blocking behind a full 1 MB network read.
 * 2. Consumer-priority yield: when the player requests an urgent metadata/tail probe, the
 *    background prefetch loop yields immediately so SMB/FTP sockets never starve behind bulk reads.
 * 3. Non-destructive Tail Probe Fast-Path (last 4 MB) + 256 KB sliding probe cache: satisfies
 *    MKV Cues & MP4 `moov` probes directly via [RouterRandomAccessFile.readDirectProbe] without
 *    tearing down or resetting the hot sequential playback window at offset 0.
 * 4. Dedicated 2 MB Header Cache + 4 MB behind-cursor back-buffer + 16–64 MB circular RAM window.
 */
class BufferedPrefetchRingReader(
    private val source: RouterRandomAccessFile,
    bufferSizeMb: Int = 32,
    private val turboPrefetch: Boolean = true
) : Closeable {

    val fileSize: Long = source.fileSize
    val fileName: String = source.fileName
    val protocol: RouterProtocol = source.protocol

    val capacityBytes: Int = (minOf(bufferSizeMb.coerceIn(8, 64), maxSafeBufferMb()) * 1024 * 1024)
        .let { cap -> if (fileSize in 1L until cap.toLong()) fileSize.toInt().coerceAtLeast(MIN_BUFFER_BYTES) else cap }

    private val backBufferBytes: Int = minOf(4 * 1024 * 1024, capacityBytes / 4)
    private val ringBuffer = ByteArray(capacityBytes)

    // Instant metadata cache for first 2 MB (EBML / MP4 ftyp / initial clusters)
    private val headerCacheSize = minOf(HEADER_CACHE_BYTES.toLong(), fileSize.coerceAtLeast(0L)).toInt()
    private val headerCache = if (headerCacheSize > 0) ByteArray(headerCacheSize) else ByteArray(0)
    @Volatile
    private var headerFilledBytes: Int = 0

    // Non-destructive sliding mini-cache for MKV Cues / MP4 moov tail probes (last 4 MB window)
    private val tailProbeWindowStart: Long = if (fileSize > HEADER_CACHE_BYTES) {
        (fileSize - TAIL_PROBE_WINDOW_BYTES).coerceAtLeast(HEADER_CACHE_BYTES.toLong())
    } else {
        Long.MAX_VALUE
    }
    private val probeCacheLock = Any()
    @Volatile
    private var probeCacheStart: Long = -1L
    @Volatile
    private var probeCacheBytes: ByteArray? = null

    // Consumer priority counter: >0 pauses background bulk prefetch so urgent probes never starve
    private val urgentConsumerReads = AtomicInteger(0)
    private val probeWaitLock = Object()

    private val lock = ReentrantLock()
    private val dataAvailable = lock.newCondition()
    private val spaceAvailable = lock.newCondition()

    private var windowStart: Long = 0L
    private var windowEnd: Long = 0L
    private var consumerPos: Long = 0L
    private var seekGeneration: Long = 0L
    private var bytesSinceWindowReset: Long = 0L
    private var fatalError: IOException? = null

    private val closed = AtomicBoolean(false)
    private val cacheHits = AtomicLong(0L)
    private val seekCount = AtomicInteger(0)

    // Rolling throughput telemetry (updated every 350ms window)
    private val windowBytesAccum = AtomicLong(0L)
    private val windowStartNs = AtomicLong(System.nanoTime())
    private val smoothedSpeedBps = AtomicLong(0L)

    private val prefetchThread: Thread = Thread(::prefetchLoop, "NAS-Prefetch-${fileName.take(24)}").apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY + 1
        start()
    }

    /**
     * Reads up to [length] bytes starting at [position] into [dest] at [destOffset].
     * Returns number of bytes copied, or -1 at EOF.
     */
    @Throws(IOException::class)
    fun read(position: Long, dest: ByteArray, destOffset: Int, length: Int): Int {
        if (closed.get()) return -1
        if (fileSize <= 0L || position >= fileSize) return -1
        val clampedLen = minOf(length.toLong(), fileSize - position).toInt()
        if (clampedLen <= 0) return -1

        // 1) Fast-path RAM hit: Header metadata cache (0 lock contention!)
        if (position < headerFilledBytes) {
            val avail = (headerFilledBytes - position.toInt()).coerceAtMost(clampedLen)
            if (avail > 0) {
                System.arraycopy(headerCache, position.toInt(), dest, destOffset, avail)
                cacheHits.incrementAndGet()
                return avail
            }
        }

        // 2) Fast-path non-destructive tail probe (MKV Cues / MP4 moov near EOF):
        // Avoids resetting the hot sequential ring buffer at offset 0 during container probing!
        if (position >= tailProbeWindowStart) {
            val shouldUseDirectProbe = lock.withLock {
                // If the main ring buffer is already reading the tail region, serve from ring buffer.
                val insideRing = position >= windowStart && position < windowEnd
                !insideRing && windowEnd < tailProbeWindowStart
            }
            if (shouldUseDirectProbe) {
                val probeHit = readFromTailProbeCache(position, dest, destOffset, clampedLen)
                if (probeHit > 0) {
                    cacheHits.incrementAndGet()
                    return probeHit
                }
            }
        }

        // 3) Main sliding-window ring buffer read
        lock.withLock {
            while (!closed.get()) {
                // Check if requested position is already buffered in RAM
                if (position >= windowStart && position < windowEnd) {
                    val avail = minOf(clampedLen.toLong(), windowEnd - position).toInt()
                    copyFromRing(position, dest, destOffset, avail)
                    val newConsumer = position + avail
                    if (newConsumer > consumerPos) {
                        consumerPos = newConsumer
                    }
                    cacheHits.incrementAndGet()
                    spaceAvailable.signalAll()
                    return avail
                }

                fatalError?.let { throw it }
                if (position >= fileSize) return -1

                // If position is slightly ahead of the active prefetch cursor (within 1 MB),
                // wait briefly for the in-flight read instead of discarding the hot TCP stream!
                val aheadGap = position - windowEnd
                val canWaitForPrefetch = aheadGap in 0L..FORWARD_WAIT_THRESHOLD_BYTES &&
                    (position - windowStart) < (capacityBytes - MIN_READ_CHUNK_BYTES)

                if (!canWaitForPrefetch) {
                    // True out-of-window seek: reposition sliding window immediately with fast progressive ramp-up
                    seekGeneration++
                    windowStart = position
                    windowEnd = position
                    consumerPos = position
                    bytesSinceWindowReset = 0L
                    fatalError = null
                    seekCount.incrementAndGet()
                    spaceAvailable.signalAll()
                }

                dataAvailable.await(50, TimeUnit.MILLISECONDS)
            }
            return -1
        }
    }

    private fun readFromTailProbeCache(position: Long, dest: ByteArray, destOffset: Int, length: Int): Int {
        // Fast lock-free check against cached 256 KB tail probe window
        val cached = probeCacheBytes
        val cachedStart = probeCacheStart
        if (cached != null && position >= cachedStart && position < cachedStart + cached.size) {
            val rel = (position - cachedStart).toInt()
            val avail = (cached.size - rel).coerceAtMost(length)
            if (avail > 0) {
                System.arraycopy(cached, rel, dest, destOffset, avail)
                return avail
            }
        }

        // Fetch a 256 KB window around `position` directly so subsequent small 16-64 KB moov/Cues reads hit RAM!
        synchronized(probeCacheLock) {
            val cached2 = probeCacheBytes
            val cachedStart2 = probeCacheStart
            if (cached2 != null && position >= cachedStart2 && position < cachedStart2 + cached2.size) {
                val rel = (position - cachedStart2).toInt()
                val avail = (cached2.size - rel).coerceAtMost(length)
                if (avail > 0) {
                    System.arraycopy(cached2, rel, dest, destOffset, avail)
                    return avail
                }
            }

            if (closed.get()) return -1
            val fetchLen = minOf(
                maxOf(length, TAIL_PROBE_SLICE_BYTES).toLong(),
                fileSize - position
            ).toInt()
            if (fetchLen <= 0) return -1

            urgentConsumerReads.incrementAndGet()
            val fetched = try {
                source.readDirectProbe(position, fetchLen)
            } finally {
                if (urgentConsumerReads.decrementAndGet() == 0) {
                    synchronized(probeWaitLock) { probeWaitLock.notifyAll() }
                }
            } ?: return -1

            probeCacheStart = position
            probeCacheBytes = fetched
            val avail = fetched.size.coerceAtMost(length)
            if (avail > 0) {
                System.arraycopy(fetched, 0, dest, destOffset, avail)
            }
            return avail
        }
    }

    private fun prefetchLoop() {
        val maxSteadyChunk = if (turboPrefetch) TURBO_READ_BLOCK_BYTES else STANDARD_READ_BLOCK_BYTES
        val tempBuf = ByteArray(maxSteadyChunk)

        while (!closed.get()) {
            // Yield immediately if the player is executing an urgent direct probe read
            if (urgentConsumerReads.get() > 0) {
                synchronized(probeWaitLock) {
                    if (urgentConsumerReads.get() > 0 && !closed.get()) {
                        runCatching { probeWaitLock.wait(5L) }
                    }
                }
                continue
            }

            var readOffset: Long
            var maxToRead: Int
            var currentGen: Long

            lock.withLock {
                while (!closed.get()) {
                    // Trim behind-cursor bytes beyond backBufferBytes so prefetch can advance
                    val keepFrom = (consumerPos - backBufferBytes).coerceAtLeast(0L)
                    if (keepFrom > windowStart) {
                        windowStart = minOf(keepFrom, windowEnd)
                    }

                    val bufferedBytes = (windowEnd - windowStart).toInt().coerceIn(0, capacityBytes)
                    val freeSpace = capacityBytes - bufferedBytes
                    val remainingFile = (fileSize - windowEnd).coerceAtLeast(0L)

                    val maxAheadAllowed = if (turboPrefetch) {
                        capacityBytes
                    } else {
                        minOf(capacityBytes, 8 * 1024 * 1024)
                    }
                    val currentAhead = (windowEnd - consumerPos).coerceAtLeast(0L)

                    if (remainingFile > 0L && freeSpace >= MIN_READ_CHUNK_BYTES && currentAhead < maxAheadAllowed) {
                        break
                    }

                    // Buffer is full or EOF reached; park cleanly until consumer reads or seeks
                    spaceAvailable.await(150, TimeUnit.MILLISECONDS)
                }
                if (closed.get()) return

                currentGen = seekGeneration
                readOffset = windowEnd
                val freeSpace = (capacityBytes - (windowEnd - windowStart).toInt()).coerceAtLeast(0)
                val remaining = (fileSize - readOffset).coerceAtLeast(0L)

                // Progressive startup chunk sizing: ultra-snappy 64 KB -> 128 KB -> 512 KB
                val targetChunk = when {
                    bytesSinceWindowReset < STARTUP_FAST_PHASE_BYTES -> STARTUP_INITIAL_BLOCK_BYTES
                    bytesSinceWindowReset < STARTUP_RAMP_PHASE_BYTES -> STARTUP_RAMP_BLOCK_BYTES
                    else -> maxSteadyChunk
                }
                maxToRead = minOf(targetChunk.toLong(), tempBuf.size.toLong(), freeSpace.toLong(), remaining).toInt()
            }

            if (maxToRead <= 0) continue

            // Perform blocking network SMB/FTP read COMPLETELY OUTSIDE the lock!
            val bytesRead = try {
                source.readAt(readOffset, tempBuf, 0, maxToRead)
            } catch (ioe: IOException) {
                if (closed.get()) return
                lock.withLock {
                    if (seekGeneration == currentGen) {
                        fatalError = ioe
                        dataAvailable.signalAll()
                    }
                }
                // Brief backoff before retrying if a seek clears fatalError
                runCatching { Thread.sleep(120) }
                continue
            }

            if (bytesRead <= 0) {
                if (closed.get()) return
                lock.withLock {
                    if (seekGeneration == currentGen) {
                        // Reached EOF cleanly
                        dataAvailable.signalAll()
                        spaceAvailable.await(200, TimeUnit.MILLISECONDS)
                    }
                }
                continue
            }

            recordThroughputSample(bytesRead)

            // Populate Header Cache opportunistically when reading the start of the file
            if (headerCacheSize > 0 && readOffset < headerCacheSize) {
                val startIdx = readOffset.toInt()
                val copyLen = minOf(bytesRead, headerCacheSize - startIdx)
                if (copyLen > 0) {
                    System.arraycopy(tempBuf, 0, headerCache, startIdx, copyLen)
                    if (startIdx <= headerFilledBytes && startIdx + copyLen > headerFilledBytes) {
                        headerFilledBytes = startIdx + copyLen
                    }
                }
            }

            // Commit freshly downloaded block into circular ring buffer under lock
            lock.withLock {
                if (closed.get()) return
                if (seekGeneration != currentGen) {
                    // Consumer seeked while we were reading; discard stale block immediately
                    continue
                }
                writeToRing(readOffset, tempBuf, bytesRead)
                windowEnd = readOffset + bytesRead
                bytesSinceWindowReset += bytesRead
                fatalError = null
                dataAvailable.signalAll()
            }
        }
    }

    private fun writeToRing(fileOffset: Long, src: ByteArray, length: Int) {
        val ringPos = (fileOffset % capacityBytes).toInt()
        val firstPart = minOf(length, capacityBytes - ringPos)
        System.arraycopy(src, 0, ringBuffer, ringPos, firstPart)
        val secondPart = length - firstPart
        if (secondPart > 0) {
            System.arraycopy(src, firstPart, ringBuffer, 0, secondPart)
        }
    }

    private fun copyFromRing(fileOffset: Long, dest: ByteArray, destOffset: Int, length: Int) {
        val ringPos = (fileOffset % capacityBytes).toInt()
        val firstPart = minOf(length, capacityBytes - ringPos)
        System.arraycopy(ringBuffer, ringPos, dest, destOffset, firstPart)
        val secondPart = length - firstPart
        if (secondPart > 0) {
            System.arraycopy(ringBuffer, 0, dest, destOffset + firstPart, secondPart)
        }
    }

    private fun recordThroughputSample(bytes: Int) {
        val accum = windowBytesAccum.addAndGet(bytes.toLong())
        val now = System.nanoTime()
        val prev = windowStartNs.get()
        val elapsedNs = now - prev
        if (elapsedNs >= 350_000_000L && windowStartNs.compareAndSet(prev, now)) {
            windowBytesAccum.set(0L)
            val instantBps = (accum * 1_000_000_000L) / elapsedNs.coerceAtLeast(1L)
            val oldSmooth = smoothedSpeedBps.get()
            val blended = if (oldSmooth <= 0L) instantBps else ((oldSmooth * 6L + instantBps * 4L) / 10L)
            smoothedSpeedBps.set(blended)
        }
    }

    fun snapshotStats(): RouterStreamStats {
        val fill = lock.withLock {
            (windowEnd - consumerPos).coerceIn(0L, capacityBytes.toLong())
        }
        val currentBps = smoothedSpeedBps.get()
        return RouterStreamStats(
            isActive = !closed.get(),
            fileName = fileName,
            protocol = protocol,
            currentReadSpeedBps = currentBps,
            bufferFillBytes = fill,
            bufferCapacityBytes = capacityBytes.toLong(),
            cacheHitCount = cacheHits.get(),
            seekCount = seekCount.get()
        )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        lock.withLock {
            dataAvailable.signalAll()
            spaceAvailable.signalAll()
        }
        synchronized(probeWaitLock) {
            probeWaitLock.notifyAll()
        }
        runCatching { source.close() }
        runCatching { prefetchThread.interrupt() }
    }

    companion object {
        private const val MIN_BUFFER_BYTES = 2 * 1024 * 1024
        private const val MIN_READ_CHUNK_BYTES = 64 * 1024
        private const val STARTUP_INITIAL_BLOCK_BYTES = 64 * 1024   // First 256 KB delivered in 64 KB bursts (< 5 ms!)
        private const val STARTUP_RAMP_BLOCK_BYTES = 128 * 1024     // Next 768 KB delivered in 128 KB bursts
        private const val STARTUP_FAST_PHASE_BYTES = 256L * 1024L
        private const val STARTUP_RAMP_PHASE_BYTES = 1024L * 1024L
        private const val TURBO_READ_BLOCK_BYTES = 512 * 1024       // 512 KB steady-state: full LAN throughput + < 10 ms seek interrupt
        private const val STANDARD_READ_BLOCK_BYTES = 256 * 1024
        private const val HEADER_CACHE_BYTES = 2 * 1024 * 1024      // 2 MB header cache for instant container start
        private const val TAIL_PROBE_WINDOW_BYTES = 4L * 1024L * 1024L // Last 4 MB eligible for non-destructive MKV Cues / MP4 moov probes
        private const val TAIL_PROBE_SLICE_BYTES = 256 * 1024       // 256 KB mini-cache per tail probe hit
        private const val FORWARD_WAIT_THRESHOLD_BYTES = 1024L * 1024L

        private fun maxSafeBufferMb(): Int {
            val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
            return when {
                maxHeapMb <= 192L -> 12
                maxHeapMb <= 256L -> 16
                maxHeapMb <= 384L -> 24
                else -> 32
            }
        }
    }
}
