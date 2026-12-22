package com.streamer.android.data.torrent

import android.util.Log
import com.streamer.android.data.probe.subtitle.BencodeTorrentParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class TorrentFetchTier {
    CACHE,
    HTTPS_MIRROR,
    DIRECT_URL,
    PEER_UT_METADATA
}

enum class TorrentFetchStage {
    CHECKING_CACHE,
    RACING_MIRRORS,
    PEER_METADATA_RESCUE
}

data class CachedTorrentRecord(
    val infoHash: String,
    val fileCount: Int,
    val videoFileCount: Int,
    val totalSizeBytes: Long,
    val pieceLength: Long,
    val trackerUrls: List<String>,
    val files: List<BencodeTorrentParser.TorrentFileEntry>,
    val sourceTier: TorrentFetchTier,
    val cachedAtMs: Long
) {
    fun selectTargetVideo(
        preferredFileIdx: Int?,
        filenameHint: String?,
        targetSeason: Int? = null,
        targetEpisode: Int? = null
    ): BencodeTorrentParser.TorrentFileEntry? {
        val meta = BencodeTorrentParser.ParsedTorrentMeta(
            pieceLength = pieceLength,
            totalLength = totalSizeBytes,
            files = files,
            trackerUrls = trackerUrls
        )
        return BencodeTorrentParser.selectTargetVideoFile(
            meta = meta,
            preferredFileIdx = preferredFileIdx,
            filenameHint = filenameHint,
            targetSeason = targetSeason,
            targetEpisode = targetEpisode
        )
    }
}

/**
 * Unified persistent + L1-RAM `.torrent` file store shared across:
 * - StreamsScreen (instant `.torrent جاهز ⚡` badge & filter on open)
 * - Webtor-Core / TorrServer (`/torrent/upload` + zero-poll file/tracker enrichment)
 * - Built-in `libtorrent4j` Streaming Engine (0ms `TorrentInfo.bdecode` start!)
 * - Download Engines (`Ghost-BT`, `TorrServerStreamDownloader`, `RouterDirectDownloadEngine`)
 * - Season Pack Inspector & Embedded Subtitle Prober
 *
 * Every stored payload is cryptographically verified via SHA-1 against its `infoHash`.
 */
object TorrentFileCacheStore {
    private const val TAG = "TorrentFileCacheStore"
    private const val CACHE_SUBDIR = "torrent_files_v1"
    private const val MAX_DISK_FILES = 500
    private const val MAX_DISK_BYTES = 32L * 1024L * 1024L
    private const val MAX_RAM_PAYLOADS = 28
    private const val MAX_RAM_BYTES = 16L * 1024L * 1024L
    private const val MAX_SUMMARY_ENTRIES = 128
    private const val MAX_SINGLE_TORRENT_BYTES = 12 * 1024 * 1024
    private const val MTIME_TOUCH_INTERVAL_MS = 5L * 60L * 1000L

    private data class DiskEntryMeta(
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    @Volatile
    private var cacheDir: File? = null
    @Volatile
    private var initializedDirPath: String? = null

    private val initLock = Any()
    private val diskIndex = ConcurrentHashMap.newKeySet<String>()
    private val summaryLock = Any()
    private val summaryCache = object : LinkedHashMap<String, CachedTorrentRecord>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedTorrentRecord>?): Boolean {
            return size > MAX_SUMMARY_ENTRIES
        }
    }
    private val ramLock = Any()
    private var currentRamBytes: Long = 0L
    private val ramBytesCache = LinkedHashMap<String, ByteArray>(32, 0.75f, true)
    private val diskLock = Any()
    private val diskMeta = HashMap<String, DiskEntryMeta>()
    private var trackedDiskBytes: Long = 0L

    fun initialize(rootCacheDir: File) {
        val dir = File(rootCacheDir, CACHE_SUBDIR)
        val path = dir.absolutePath
        if (initializedDirPath == path && cacheDir != null) return
        synchronized(initLock) {
            if (initializedDirPath == path && cacheDir != null) return
            dir.mkdirs()
            cacheDir = dir
            refreshDiskIndex(dir)
            initializedDirPath = path
        }
    }

    internal fun resetForTesting(tempDir: File? = null) {
        synchronized(initLock) {
            synchronized(ramLock) {
                ramBytesCache.clear()
                currentRamBytes = 0L
            }
            synchronized(summaryLock) { summaryCache.clear() }
            synchronized(diskLock) {
                diskMeta.clear()
                trackedDiskBytes = 0L
            }
            diskIndex.clear()
            initializedDirPath = null
            cacheDir = null
            if (tempDir != null) {
                val dir = File(tempDir, CACHE_SUBDIR).apply { mkdirs() }
                cacheDir = dir
                refreshDiskIndex(dir)
                initializedDirPath = dir.absolutePath
            }
        }
    }

    private fun refreshDiskIndex(dir: File) {
        runCatching {
            val files = dir.listFiles().orEmpty()
            synchronized(diskLock) {
                diskIndex.clear()
                diskMeta.clear()
                var total = 0L
                for (f in files) {
                    if (f.isFile && f.name.endsWith(".torrent")) {
                        val len = f.length()
                        if (len in 32L..MAX_SINGLE_TORRENT_BYTES.toLong()) {
                            val h = f.name.removeSuffix(".torrent").lowercase(Locale.US)
                            if (isValidHexHash(h)) {
                                diskIndex.add(h)
                                diskMeta[h] = DiskEntryMeta(sizeBytes = len, lastModifiedMs = f.lastModified())
                                total += len
                            }
                        }
                    }
                }
                trackedDiskBytes = total
            }
        }
    }

    private fun putRamBytesLocked(hash: String, bytes: ByteArray) {
        val prev = ramBytesCache.remove(hash)
        if (prev != null) {
            currentRamBytes -= prev.size.toLong()
        }
        val incoming = bytes.size.toLong()
        if (incoming > MAX_RAM_BYTES) return
        val it = ramBytesCache.entries.iterator()
        while (it.hasNext() && (currentRamBytes + incoming > MAX_RAM_BYTES || ramBytesCache.size >= MAX_RAM_PAYLOADS)) {
            val entry = it.next()
            currentRamBytes -= entry.value.size.toLong()
            it.remove()
        }
        if (currentRamBytes + incoming <= MAX_RAM_BYTES) {
            ramBytesCache[hash] = bytes
            currentRamBytes += incoming
        }
    }

    private fun removeRamBytesLocked(hash: String) {
        val prev = ramBytesCache.remove(hash)
        if (prev != null) {
            currentRamBytes -= prev.size.toLong()
        }
    }

    fun isValidHexHash(raw: String?): Boolean {
        val clean = raw?.trim()?.lowercase(Locale.US) ?: return false
        return clean.length == 40 && clean.all { it in '0'..'9' || it in 'a'..'f' }
    }

    fun normalizeHash(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US) ?: return null
        return if (isValidHexHash(clean)) clean else null
    }

    fun hasCachedTorrent(infoHash: String?): Boolean {
        val h = normalizeHash(infoHash) ?: return false
        synchronized(summaryLock) {
            if (summaryCache.containsKey(h)) return true
        }
        synchronized(ramLock) {
            if (ramBytesCache.containsKey(h)) return true
        }
        if (diskIndex.contains(h)) {
            val f = fileForHash(h)
            if (f != null && f.exists() && f.length() >= 32L) return true
            diskIndex.remove(h)
            synchronized(diskLock) {
                diskMeta.remove(h)?.let { trackedDiskBytes = (trackedDiskBytes - it.sizeBytes).coerceAtLeast(0L) }
            }
        }
        return false
    }

    fun getCachedFile(infoHash: String?): File? {
        val h = normalizeHash(infoHash) ?: return null
        val f = fileForHash(h) ?: return null
        return if (f.exists() && f.length() in 32L..MAX_SINGLE_TORRENT_BYTES.toLong()) {
            diskIndex.add(h)
            f
        } else {
            null
        }
    }

    fun getCachedBytes(infoHash: String?): ByteArray? {
        val h = normalizeHash(infoHash) ?: return null
        synchronized(ramLock) {
            ramBytesCache[h]?.let { return it }
        }
        val f = fileForHash(h) ?: return null
        if (!f.exists()) {
            diskIndex.remove(h)
            synchronized(diskLock) {
                diskMeta.remove(h)?.let { trackedDiskBytes = (trackedDiskBytes - it.sizeBytes).coerceAtLeast(0L) }
            }
            return null
        }
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 32 || bytes.size > MAX_SINGLE_TORRENT_BYTES) {
            runCatching { f.delete() }
            diskIndex.remove(h)
            synchronized(diskLock) {
                diskMeta.remove(h)?.let { trackedDiskBytes = (trackedDiskBytes - it.sizeBytes).coerceAtLeast(0L) }
            }
            return null
        }
        diskIndex.add(h)
        // Throttle mtime touch so repeated cold-RAM reads don't thrash inode writes
        val now = System.currentTimeMillis()
        val prevMtime = synchronized(diskLock) { diskMeta[h]?.lastModifiedMs ?: f.lastModified() }
        if (now - prevMtime > MTIME_TOUCH_INTERVAL_MS) {
            runCatching { f.setLastModified(now) }
            synchronized(diskLock) {
                val prev = diskMeta[h]
                val oldSize = prev?.sizeBytes ?: 0L
                diskMeta[h] = DiskEntryMeta(sizeBytes = bytes.size.toLong(), lastModifiedMs = now)
                if (prev == null) trackedDiskBytes += bytes.size.toLong()
                else trackedDiskBytes += (bytes.size.toLong() - oldSize)
            }
        }
        synchronized(ramLock) {
            putRamBytesLocked(h, bytes)
        }
        return bytes
    }

    fun getCachedSummary(infoHash: String?): CachedTorrentRecord? {
        val h = normalizeHash(infoHash) ?: return null
        synchronized(summaryLock) {
            summaryCache[h]?.let { return it }
        }
        val bytes = getCachedBytes(h) ?: return null
        val parsed = BencodeTorrentParser.parseFullTorrentFile(bytes, expectedInfoHashHex = h) ?: return null
        val cachedAt = synchronized(diskLock) { diskMeta[h]?.lastModifiedMs }
            ?.takeIf { it > 0L }
            ?: System.currentTimeMillis()
        val record = buildRecord(
            infoHash = h,
            parsed = parsed,
            sourceTier = TorrentFetchTier.CACHE,
            cachedAtMs = cachedAt
        )
        synchronized(summaryLock) {
            summaryCache[h] = record
        }
        return record
    }

    /**
     * Persists bytes that have ALREADY been parsed & cryptographically verified against [infoHash],
     * avoiding a duplicate `BencodeTorrentParser.parseFullTorrentFile` + SHA-1 pass.
     */
    fun putPreVerifiedTorrentBytes(
        infoHash: String,
        rawBytes: ByteArray,
        parsedMeta: BencodeTorrentParser.ParsedTorrentMeta,
        sourceTier: TorrentFetchTier
    ): CachedTorrentRecord? {
        val h = normalizeHash(infoHash) ?: return null
        if (rawBytes.size < 32 || rawBytes.size > MAX_SINGLE_TORRENT_BYTES) return null

        synchronized(ramLock) {
            putRamBytesLocked(h, rawBytes)
        }

        val now = System.currentTimeMillis()
        val dir = cacheDir
        if (dir != null) {
            synchronized(diskLock) {
                runCatching {
                    if (!dir.exists()) dir.mkdirs()
                    val target = File(dir, "$h.torrent")
                    val tmp = File(dir, "$h.torrent.tmp")
                    tmp.writeBytes(rawBytes)
                    if (!tmp.renameTo(target)) {
                        target.writeBytes(rawBytes)
                        tmp.delete()
                    }
                    target.setLastModified(now)
                    diskIndex.add(h)
                    val prev = diskMeta.put(h, DiskEntryMeta(sizeBytes = rawBytes.size.toLong(), lastModifiedMs = now))
                    trackedDiskBytes += rawBytes.size.toLong() - (prev?.sizeBytes ?: 0L)
                    evictLruIfNeededLocked()
                }.onFailure { err ->
                    Log.w(TAG, "Failed persisting .torrent cache for $h: ${err.message}")
                }
            }
        }

        val record = buildRecord(
            infoHash = h,
            parsed = parsedMeta,
            sourceTier = sourceTier,
            cachedAtMs = now
        )
        synchronized(summaryLock) {
            summaryCache[h] = record
        }
        return record
    }

    /**
     * Validates that [rawBytes] is a genuine `.torrent` payload whose `info` dictionary SHA-1
     * matches [infoHash], caches it in L1 RAM + L2 Disk LRU, and returns its parsed summary.
     */
    fun putVerifiedTorrentBytes(
        infoHash: String,
        rawBytes: ByteArray,
        sourceTier: TorrentFetchTier
    ): CachedTorrentRecord? {
        val h = normalizeHash(infoHash) ?: return null
        if (rawBytes.size < 32 || rawBytes.size > MAX_SINGLE_TORRENT_BYTES) return null

        val parsed = BencodeTorrentParser.parseFullTorrentFile(rawBytes, expectedInfoHashHex = h)
            ?: return null
        return putPreVerifiedTorrentBytes(h, rawBytes, parsed, sourceTier)
    }

    /**
     * Wraps raw BEP-9 `info` dictionary bytes + verified trackers into a standard `.torrent` file
     * and stores it in the persistent cache.
     */
    fun wrapInfoDictBytesAsTorrent(
        infoDictBytes: ByteArray,
        trackers: List<String> = emptyList()
    ): ByteArray {
        val effectiveTrackers = VerifiedPublicTrackers.filterHealthyTrackers(trackers).take(24)
        val out = ByteArrayOutputStream(infoDictBytes.size + 1024)
        out.write('d'.code)
        val primary = effectiveTrackers.firstOrNull()
        if (!primary.isNullOrBlank()) {
            writeBencodeString(out, "announce")
            writeBencodeString(out, primary)
        }
        if (effectiveTrackers.size > 1) {
            writeBencodeString(out, "announce-list")
            out.write('l'.code)
            effectiveTrackers.forEach { tr ->
                out.write('l'.code)
                writeBencodeString(out, tr)
                out.write('e'.code)
            }
            out.write('e'.code)
        }
        writeBencodeString(out, "info")
        out.write(infoDictBytes)
        out.write('e'.code)
        return out.toByteArray()
    }

    /**
     * Extracts and persists a standard `.torrent` file from a live `libtorrent4j` `TorrentInfo`
     * once peer `ut_metadata` finishes, so every subsequent play/download/pack inspect starts at 0ms.
     * Uses a single bulk C++ -> JVM copy (`create_torrent` + `Vectors.byte_vector2bytes`) instead of
     * millions of byte-by-byte SWIG JNI calls.
     */
    fun saveFromLibtorrentInfo(
        infoHash: String,
        torrentInfo: org.libtorrent4j.TorrentInfo,
        extraTrackers: List<String> = emptyList(),
        sourceTier: TorrentFetchTier = TorrentFetchTier.PEER_UT_METADATA
    ): CachedTorrentRecord? {
        val h = normalizeHash(infoHash) ?: return null
        if (!torrentInfo.isValid) return null

        // Primary fast path: single bulk C++ -> JVM copy via verified libtorrent4j 2.1.0-39 SWIG API
        val bulkBytes = runCatching {
            val atp = org.libtorrent4j.swig.add_torrent_params()
            atp.set_ti(torrentInfo.swig())
            val healthyTrackers = VerifiedPublicTrackers.filterHealthyTrackers(extraTrackers).take(24)
            if (healthyTrackers.isNotEmpty()) {
                atp.setTrackers(org.libtorrent4j.swig.string_vector(healthyTrackers))
            }
            val vec = org.libtorrent4j.swig.libtorrent.write_torrent_file_buf_ex(atp)
            val raw = org.libtorrent4j.Vectors.byte_vector2bytes(vec)
            if (raw != null && raw.size in 32..MAX_SINGLE_TORRENT_BYTES) raw else null
        }.getOrNull()

        if (bulkBytes != null) {
            putVerifiedTorrentBytes(h, bulkBytes, sourceTier)?.let { return it }
        }

        // Bounded fallback only for tiny info sections (< 256 KB) if write_torrent_file_buf_ex fails
        return runCatching {
            val span = torrentInfo.swig().get_info_section()
            val spanSize = span.size()
            if (spanSize in 32L..(256L * 1024L)) {
                val len = spanSize.toInt()
                val infoBytes = ByteArray(len)
                for (i in 0 until len) {
                    infoBytes[i] = span.at(i.toLong())
                }
                val wrapped = wrapInfoDictBytesAsTorrent(infoBytes, extraTrackers)
                putVerifiedTorrentBytes(h, wrapped, sourceTier)
            } else {
                null
            }
        }.getOrNull()
    }

    fun getAllCachedHashes(): Set<String> {
        val out = HashSet<String>(diskIndex.size + 16)
        out.addAll(diskIndex)
        synchronized(summaryLock) { out.addAll(summaryCache.keys) }
        return out
    }

    fun clearMemoryIndex() {
        synchronized(ramLock) {
            ramBytesCache.clear()
            currentRamBytes = 0L
        }
        synchronized(summaryLock) { summaryCache.clear() }
    }

    private fun buildRecord(
        infoHash: String,
        parsed: BencodeTorrentParser.ParsedTorrentMeta,
        sourceTier: TorrentFetchTier,
        cachedAtMs: Long
    ): CachedTorrentRecord {
        val videoCount = parsed.files.count { f ->
            BencodeTorrentParser.isVideoFileName(f.fileName) &&
                !f.path.lowercase(Locale.US).contains("sample")
        }
        return CachedTorrentRecord(
            infoHash = infoHash,
            fileCount = parsed.files.size,
            videoFileCount = videoCount,
            totalSizeBytes = parsed.totalLength,
            pieceLength = parsed.pieceLength,
            trackerUrls = parsed.trackerUrls,
            files = parsed.files,
            sourceTier = sourceTier,
            cachedAtMs = cachedAtMs
        )
    }

    private fun fileForHash(cleanHash: String): File? {
        val dir = cacheDir ?: return null
        return File(dir, "$cleanHash.torrent")
    }

    private fun writeBencodeString(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        out.write("${bytes.size}:".toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
    }

    private fun evictLruIfNeededLocked() {
        val dir = cacheDir ?: return
        var totalCount = diskMeta.size
        var totalBytes = trackedDiskBytes
        if (totalCount <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) return

        val oldestFirst = diskMeta.entries.sortedBy { it.value.lastModifiedMs }
        for ((h, meta) in oldestFirst) {
            if (totalCount <= MAX_DISK_FILES - 20 && totalBytes <= (MAX_DISK_BYTES * 80 / 100)) break
            val f = File(dir, "$h.torrent")
            if (!f.exists() || f.delete()) {
                diskMeta.remove(h)
                diskIndex.remove(h)
                synchronized(summaryLock) { summaryCache.remove(h) }
                synchronized(ramLock) { removeRamBytesLocked(h) }
                totalCount--
                totalBytes = (totalBytes - meta.sizeBytes).coerceAtLeast(0L)
            }
        }
        trackedDiskBytes = totalBytes
    }
}
