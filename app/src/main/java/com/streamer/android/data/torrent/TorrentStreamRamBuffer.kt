package com.streamer.android.data.torrent

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded, thread-safe in-memory RAM LRU Ring Cache for completed, SHA-1 verified BitTorrent pieces.
 *
 * Mirrors Webtor / TorrServer's RAM ring-buffer architecture directly inside Kotlin on top of
 * `libtorrent4j`:
 * - Pins the target file's head piece (`firstPiece`, holding MKV EBML header / MP4 ftyp+moov)
 *   and tail piece (`lastPiece`, holding MKV Cues / MP4 tail moov) so demuxer probes, track
 *   switches, and keep-alive reconnects always resolve in 0ms from RAM!
 * - Evicts oldest unpinned pieces automatically once [maxBytes] (4–192 MB, heap-bounded) is reached so
 *   memory footprint stays strictly bounded even across 50+ GB 4K remuxes.
 */
class TorrentRamRingCache(
    maxBytes: Long = DEFAULT_MAX_BYTES
) {
    private val lock = Any()
    private var maxCapacityBytes: Long = maxBytes.coerceIn(MIN_CAPACITY_BYTES, MAX_CAPACITY_BYTES)
    private var currentBytes: Long = 0L
    private val pinnedPieces = HashSet<Int>(4)
    private val lru = LinkedHashMap<Int, ByteArray>(32, 0.75f, true)

    fun configure(maxBytes: Long, firstPiece: Int, lastPiece: Int) {
        synchronized(lock) {
            lru.clear()
            pinnedPieces.clear()
            currentBytes = 0L
            maxCapacityBytes = maxBytes.coerceIn(MIN_CAPACITY_BYTES, MAX_CAPACITY_BYTES)
            if (firstPiece >= 0) pinnedPieces.add(firstPiece)
            if (lastPiece >= 0) pinnedPieces.add(lastPiece)
        }
    }

    fun clear() {
        synchronized(lock) {
            lru.clear()
            pinnedPieces.clear()
            currentBytes = 0L
        }
    }

    fun capacityBytes(): Long = synchronized(lock) { maxCapacityBytes }

    fun cachedBytes(): Long = synchronized(lock) { currentBytes }

    fun cachedPieceCount(): Int = synchronized(lock) { lru.size }

    fun containsPiece(pieceIdx: Int): Boolean = synchronized(lock) { lru.containsKey(pieceIdx) }

    fun putVerifiedPiece(pieceIdx: Int, data: ByteArray): Boolean {
        if (data.isEmpty() || data.size.toLong() > MAX_SINGLE_PIECE_CACHE_BYTES) return false
        synchronized(lock) {
            val prev = lru.remove(pieceIdx)
            if (prev != null) {
                currentBytes -= prev.size.toLong()
            }
            val incomingSize = data.size.toLong()
            if (incomingSize > maxCapacityBytes) return false

            // Evict least-recently-used UNPINNED pieces first to make room
            evictIfNeededLocked(incomingSize, allowEvictPinned = false)
            // Only evict pinned pieces if capacity itself is too tight for an incoming pinned piece
            if (currentBytes + incomingSize > maxCapacityBytes && pieceIdx in pinnedPieces) {
                evictIfNeededLocked(incomingSize, allowEvictPinned = true)
            }
            if (currentBytes + incomingSize > maxCapacityBytes) {
                return false
            }

            lru[pieceIdx] = data
            currentBytes += incomingSize
            return true
        }
    }

    private fun evictIfNeededLocked(incomingSize: Long, allowEvictPinned: Boolean) {
        val it = lru.entries.iterator()
        while (it.hasNext() && (currentBytes + incomingSize) > maxCapacityBytes) {
            val entry = it.next()
            if (!allowEvictPinned && entry.key in pinnedPieces) continue
            currentBytes -= entry.value.size.toLong()
            it.remove()
        }
    }

    /**
     * Reads up to [maxLen] bytes from cached piece [pieceIdx] starting at [offsetInPiece].
     * Returns number of bytes copied into [dst], or `-1` on cache miss.
     */
    fun readFromPiece(
        pieceIdx: Int,
        offsetInPiece: Int,
        dst: ByteArray,
        dstOffset: Int = 0,
        maxLen: Int
    ): Int {
        if (offsetInPiece < 0 || maxLen <= 0) return -1
        val pieceBytes = synchronized(lock) { lru[pieceIdx] } ?: return -1
        if (offsetInPiece >= pieceBytes.size) return -1
        val toCopy = minOf(maxLen, pieceBytes.size - offsetInPiece, dst.size - dstOffset)
        if (toCopy <= 0) return -1
        System.arraycopy(pieceBytes, offsetInPiece, dst, dstOffset, toCopy)
        return toCopy
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 64L * 1024L * 1024L
        const val TURBO_MAX_BYTES: Long = 128L * 1024L * 1024L
        private const val MIN_CAPACITY_BYTES: Long = 4L * 1024L * 1024L
        private const val MAX_CAPACITY_BYTES: Long = 192L * 1024L * 1024L
        const val MAX_SINGLE_PIECE_CACHE_BYTES: Long = 16L * 1024L * 1024L
    }
}

/**
 * Lock-free tracker of completed 16 KB BitTorrent blocks (`BlockFinishedAlert`) for the active stream.
 *
 * Enables safe **Sub-Piece Progressive Streaming** on large 2–16 MB BitTorrent pieces:
 * instead of stalling 3–8 seconds waiting for ALL 1,024 blocks of a 16 MB piece to complete SHA-1
 * verification before sending byte 0 to MPV/ExoPlayer, the HTTP Range proxy can immediately serve
 * contiguous runs of already-received 16 KB blocks (after a brief mmap disk-flush settle) — slashing
 * time-to-first-frame and post-seek latency dramatically!
 */
class SubPieceBlockTracker {
    private val blocksByPiece = ConcurrentHashMap<Int, ConcurrentHashMap<Int, Long>>()
    private val pieceLastAccessMs = ConcurrentHashMap<Int, Long>()
    private val verifiedPieces = ConcurrentHashMap.newKeySet<Int>()
    private val trackedBlockCount = AtomicInteger(0)

    fun reset() {
        blocksByPiece.clear()
        pieceLastAccessMs.clear()
        verifiedPieces.clear()
        trackedBlockCount.set(0)
    }

    fun onBlockFinished(pieceIdx: Int, blockIdx: Int, nowMs: Long = System.currentTimeMillis()) {
        if (pieceIdx < 0 || blockIdx < 0) return
        if (verifiedPieces.contains(pieceIdx)) return
        // Safety cap against unbounded growth if alerts arrive for many pieces
        if (trackedBlockCount.get() > MAX_TRACKED_BLOCKS) {
            pruneOldestPiecesExcept(pieceIdx)
        }
        val pieceMap = blocksByPiece.computeIfAbsent(pieceIdx) { ConcurrentHashMap() }
        pieceLastAccessMs[pieceIdx] = nowMs
        if (pieceMap.putIfAbsent(blockIdx, nowMs) == null) {
            trackedBlockCount.incrementAndGet()
        }
    }

    fun onPieceFinished(pieceIdx: Int) {
        if (pieceIdx < 0) return
        verifiedPieces.add(pieceIdx)
        pieceLastAccessMs.remove(pieceIdx)
        val removed = blocksByPiece.remove(pieceIdx)
        if (removed != null) {
            trackedBlockCount.addAndGet(-removed.size)
        }
    }

    fun isPieceVerified(pieceIdx: Int): Boolean = verifiedPieces.contains(pieceIdx)

    /**
     * Computes how many **contiguous bytes** starting at [offsetInPiece] inside [pieceIdx] have
     * already arrived via `BlockFinishedAlert` AND passed the [settleMs] disk-flush grace window.
     *
     * Returns `0L` if the starting 16 KB block hasn't arrived or settled yet.
     */
    fun contiguousSettledBytesAvailable(
        pieceIdx: Int,
        offsetInPiece: Long,
        pieceLength: Long,
        nowMs: Long = System.currentTimeMillis(),
        settleMs: Long = BLOCK_FLUSH_SETTLE_MS
    ): Long {
        if (pieceLength <= 0L || offsetInPiece < 0L || offsetInPiece >= pieceLength) return 0L
        if (verifiedPieces.contains(pieceIdx)) {
            return pieceLength - offsetInPiece
        }
        val pieceMap = blocksByPiece[pieceIdx] ?: return 0L
        if (pieceMap.isEmpty()) return 0L
        pieceLastAccessMs[pieceIdx] = nowMs

        val startBlock = (offsetInPiece / BLOCK_SIZE_BYTES).toInt()
        val totalBlocksInPiece = ((pieceLength + BLOCK_SIZE_BYTES - 1L) / BLOCK_SIZE_BYTES).toInt()
        var contiguousEndByte = offsetInPiece
        var blk = startBlock
        while (blk < totalBlocksInPiece) {
            val arrivedAt = pieceMap[blk] ?: break
            if (nowMs - arrivedAt < settleMs) break
            val blockEnd = minOf((blk.toLong() + 1L) * BLOCK_SIZE_BYTES, pieceLength)
            contiguousEndByte = blockEnd
            blk++
        }
        return (contiguousEndByte - offsetInPiece).coerceAtLeast(0L)
    }

    private fun pruneOldestPiecesExcept(keepPiece: Int) {
        var removedCount = 0
        val oldestFirst = blocksByPiece.keys
            .asSequence()
            .filter { it != keepPiece && it != 0 }
            .sortedBy { pieceLastAccessMs[it] ?: 0L }
            .toList()
        for (p in oldestFirst) {
            val map = blocksByPiece.remove(p)
            pieceLastAccessMs.remove(p)
            if (map != null) {
                removedCount += map.size
                if (removedCount >= MAX_TRACKED_BLOCKS / 2) break
            }
        }
        if (removedCount > 0) {
            trackedBlockCount.addAndGet(-removedCount)
        }
    }

    companion object {
        const val BLOCK_SIZE_BYTES: Long = 16_384L
        const val BLOCK_FLUSH_SETTLE_MS: Long = 35L
        const val MIN_SUBPIECE_STREAM_PIECE_BYTES: Long = 1_048_576L // Enable sub-piece streaming for pieces >= 1 MB
        private const val MAX_TRACKED_BLOCKS: Int = 16_384

        /**
         * Sanity-checks bytes read during sub-piece early streaming so sparse/unflushed all-zero pages
         * are NEVER emitted to MPV/ExoPlayer as fake media data!
         */
        fun isSafeSubPiecePayload(
            buf: ByteArray,
            length: Int,
            fileByteOffset: Long
        ): Boolean {
            if (length <= 0 || length > buf.size) return false
            if (fileByteOffset == 0L && length >= 8) {
                // MKV / WebM EBML header: 1A 45 DF A3
                if (buf[0] == 0x1A.toByte() && buf[1] == 0x45.toByte() &&
                    buf[2] == 0xDF.toByte() && buf[3] == 0xA3.toByte()
                ) return true
                // MP4 / MOV / M4V box signature at offset 4: ftyp / moov / mdat / free / wide
                val box = String(buf, 4, 4, Charsets.ISO_8859_1)
                if (box == "ftyp" || box == "moov" || box == "mdat" || box == "free" || box == "wide") return true
                // AVI / RIFF
                if (buf[0] == 'R'.code.toByte() && buf[1] == 'I'.code.toByte() &&
                    buf[2] == 'F'.code.toByte() && buf[3] == 'F'.code.toByte()
                ) return true
                // MPEG-TS sync byte 0x47
                if (buf[0] == 0x47.toByte()) return true
                // Other container formats: require at least some non-zero bytes in the first 64 bytes
                val probe = minOf(length, 64)
                for (i in 0 until probe) {
                    if (buf[i] != 0.toByte()) return true
                }
                return false
            }
            // For mid-file sub-piece chunks, reject completely all-zero buffers (unflushed sparse pages)
            val step = (length / 64).coerceAtLeast(1)
            var i = 0
            while (i < length) {
                if (buf[i] != 0.toByte()) return true
                i += step
            }
            return false
        }
    }
}
