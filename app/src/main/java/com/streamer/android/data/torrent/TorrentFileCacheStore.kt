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
    private const val MAX_SINGLE_TORRENT_BYTES = 12 * 1024 * 1024

    @Volatile
    private var cacheDir: File? = null

    private val diskIndex = ConcurrentHashMap.newKeySet<String>()
    private val summaryCache = ConcurrentHashMap<String, CachedTorrentRecord>()
    private val ramBytesCache = object : LinkedHashMap<String, ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean {
            return size > MAX_RAM_PAYLOADS
        }
    }
    private val ramLock = Any()
    private val diskLock = Any()

    fun initialize(rootCacheDir: File) {
        val dir = File(rootCacheDir, CACHE_SUBDIR).apply { mkdirs() }
        cacheDir = dir
        refreshDiskIndex(dir)
    }

    internal fun resetForTesting(tempDir: File? = null) {
        synchronized(ramLock) { ramBytesCache.clear() }
        summaryCache.clear()
        diskIndex.clear()
        if (tempDir != null) {
            initialize(tempDir)
        } else {
            cacheDir = null
        }
    }

    private fun refreshDiskIndex(dir: File) {
        runCatching {
            diskIndex.clear()
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".torrent") && f.length() in 32L..MAX_SINGLE_TORRENT_BYTES.toLong()) {
                    val h = f.name.removeSuffix(".torrent").lowercase(Locale.US)
                    if (isValidHexHash(h)) {
                        diskIndex.add(h)
                    }
                }
            }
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
        if (summaryCache.containsKey(h)) return true
        synchronized(ramLock) {
            if (ramBytesCache.containsKey(h)) return true
        }
        if (diskIndex.contains(h)) {
            val f = fileForHash(h)
            if (f != null && f.exists() && f.length() >= 32L) return true
            diskIndex.remove(h)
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
        val f = getCachedFile(h) ?: return null
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 32 || bytes.size > MAX_SINGLE_TORRENT_BYTES) {
            runCatching { f.delete() }
            diskIndex.remove(h)
            return null
        }
        // Touch mtime for LRU ordering
        runCatching { f.setLastModified(System.currentTimeMillis()) }
        synchronized(ramLock) {
            ramBytesCache[h] = bytes
        }
        return bytes
    }

    fun getCachedSummary(infoHash: String?): CachedTorrentRecord? {
        val h = normalizeHash(infoHash) ?: return null
        summaryCache[h]?.let { return it }
        val bytes = getCachedBytes(h) ?: return null
        val parsed = BencodeTorrentParser.parseFullTorrentFile(bytes, expectedInfoHashHex = h) ?: return null
        val record = buildRecord(
            infoHash = h,
            parsed = parsed,
            sourceTier = TorrentFetchTier.CACHE,
            cachedAtMs = getCachedFile(h)?.lastModified()?.takeIf { it > 0L } ?: System.currentTimeMillis()
        )
        summaryCache[h] = record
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

        synchronized(ramLock) {
            ramBytesCache[h] = rawBytes
        }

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
                    target.setLastModified(System.currentTimeMillis())
                    diskIndex.add(h)
                    evictLruIfNeededLocked(dir)
                }.onFailure { err ->
                    Log.w(TAG, "Failed persisting .torrent cache for $h: ${err.message}")
                }
            }
        }

        val record = buildRecord(
            infoHash = h,
            parsed = parsed,
            sourceTier = sourceTier,
            cachedAtMs = System.currentTimeMillis()
        )
        summaryCache[h] = record
        return record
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
     */
    fun saveFromLibtorrentInfo(
        infoHash: String,
        torrentInfo: org.libtorrent4j.TorrentInfo,
        extraTrackers: List<String> = emptyList(),
        sourceTier: TorrentFetchTier = TorrentFetchTier.PEER_UT_METADATA
    ): CachedTorrentRecord? {
        val h = normalizeHash(infoHash) ?: return null
        if (!torrentInfo.isValid) return null
        return runCatching {
            val span = torrentInfo.swig().get_info_section()
            val spanSize = span.size()
            if (spanSize in 32L..MAX_SINGLE_TORRENT_BYTES.toLong()) {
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
        val out = HashSet<String>(diskIndex.size + summaryCache.size)
        out.addAll(diskIndex)
        out.addAll(summaryCache.keys)
        return out
    }

    fun clearMemoryIndex() {
        synchronized(ramLock) { ramBytesCache.clear() }
        summaryCache.clear()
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

    private fun evictLruIfNeededLocked(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".torrent") } ?: return
        var totalBytes = files.sumOf { it.length() }
        var totalCount = files.size
        if (totalCount <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) return

        val oldestFirst = files.sortedBy { it.lastModified() }
        for (f in oldestFirst) {
            if (totalCount <= MAX_DISK_FILES - 20 && totalBytes <= (MAX_DISK_BYTES * 80 / 100)) break
            val len = f.length()
            val h = f.name.removeSuffix(".torrent").lowercase(Locale.US)
            if (f.delete()) {
                diskIndex.remove(h)
                summaryCache.remove(h)
                totalCount--
                totalBytes -= len
            }
        }
    }
}
