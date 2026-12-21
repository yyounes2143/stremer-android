package com.streamer.android.data.probe.subtitle

import com.streamer.android.data.model.EmbeddedTrackInfo
import com.streamer.android.data.torrent.EpisodeFilenameParser
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure-Kotlin, zero-dependency Bencode decoder & `.torrent` / BEP-9 `info` metainfo parser.
 *
 * Completely isolated from libtorrent4j and Embedded TorrServer.
 * Extracts:
 * - `pieceLength`, `totalLength`, and every file's exact `(fileIdx, path, byteOffset, length)`
 * - Target video file selection (by explicit `fileIdx`, filename hint, SxxExx match, or largest video)
 * - Sidecar subtitle files inside the torrent (`Subs/Arabic.srt`, `*.ass`, `*.vtt`, etc.)
 */
object BencodeTorrentParser {

    data class TorrentFileEntry(
        val fileIdx: Int,
        val path: String,
        val fileName: String,
        val byteOffset: Long,
        val length: Long
    )

    data class ParsedTorrentMeta(
        val pieceLength: Long,
        val totalLength: Long,
        val files: List<TorrentFileEntry>,
        val trackerUrls: List<String> = emptyList()
    ) {
        val pieceCount: Int
            get() = if (pieceLength <= 0L) 0 else ((totalLength + pieceLength - 1L) / pieceLength).toInt()
    }

    sealed interface BValue {
        data class BInt(val value: Long) : BValue
        data class BBytes(val value: ByteArray) : BValue {
            fun asUtf8(): String = String(value, StandardCharsets.UTF_8)
        }
        data class BList(val items: List<BValue>) : BValue
        data class BDict(val entries: Map<String, BValue>, val rawStart: Int, val rawEnd: Int) : BValue {
            fun getInt(key: String): Long? = (entries[key] as? BInt)?.value
            fun getString(key: String): String? = (entries[key] as? BBytes)?.asUtf8()
            fun getBytes(key: String): ByteArray? = (entries[key] as? BBytes)?.value
            fun getList(key: String): List<BValue>? = (entries[key] as? BList)?.items
            fun getDict(key: String): BDict? = entries[key] as? BDict
        }
    }

    private val VIDEO_EXTENSIONS = setOf(
        "mkv", "mp4", "m4v", "mov", "webm", "avi", "ts", "m2ts", "mpg", "mpeg", "wmv", "flv"
    )

    private val SUBTITLE_EXTENSIONS = setOf(
        "srt", "ass", "ssa", "vtt", "sub", "sup"
    )

    /**
     * Decodes a bencoded value starting at [startOffset] and returns `(value, nextOffset)`.
     */
    fun decodeWithOffset(data: ByteArray, startOffset: Int = 0): Pair<BValue, Int>? {
        if (startOffset < 0 || startOffset >= data.size) return null
        val c = data[startOffset].toInt().toChar()
        return when {
            c == 'i' -> {
                var pos = startOffset + 1
                while (pos < data.size && data[pos].toInt().toChar() != 'e') pos++
                if (pos >= data.size) return null
                val numStr = String(data, startOffset + 1, pos - (startOffset + 1), StandardCharsets.US_ASCII)
                val v = numStr.toLongOrNull() ?: return null
                BValue.BInt(v) to (pos + 1)
            }
            c == 'l' -> {
                val items = ArrayList<BValue>()
                var pos = startOffset + 1
                while (pos < data.size && data[pos].toInt().toChar() != 'e') {
                    val (elem, next) = decodeWithOffset(data, pos) ?: return null
                    items.add(elem)
                    pos = next
                }
                if (pos >= data.size) return null
                BValue.BList(items) to (pos + 1)
            }
            c == 'd' -> {
                val map = LinkedHashMap<String, BValue>()
                var pos = startOffset + 1
                while (pos < data.size && data[pos].toInt().toChar() != 'e') {
                    val (keyVal, afterKey) = decodeWithOffset(data, pos) ?: return null
                    val key = (keyVal as? BValue.BBytes)?.asUtf8() ?: return null
                    val (v, afterVal) = decodeWithOffset(data, afterKey) ?: return null
                    map[key] = v
                    pos = afterVal
                }
                if (pos >= data.size) return null
                BValue.BDict(map, startOffset, pos + 1) to (pos + 1)
            }
            c in '0'..'9' -> {
                var colon = startOffset
                while (colon < data.size && data[colon].toInt().toChar() != ':') colon++
                if (colon >= data.size) return null
                val len = String(data, startOffset, colon - startOffset, StandardCharsets.US_ASCII).toIntOrNull()
                    ?: return null
                if (len < 0 || colon + 1 + len > data.size) return null
                val bytes = data.copyOfRange(colon + 1, colon + 1 + len)
                BValue.BBytes(bytes) to (colon + 1 + len)
            }
            else -> null
        }
    }

    /**
     * Parses a complete `.torrent` file (root dictionary containing `info`).
     * Optionally verifies the `info` dictionary SHA-1 matches [expectedInfoHashHex].
     */
    fun parseFullTorrentFile(
        torrentBytes: ByteArray,
        expectedInfoHashHex: String? = null
    ): ParsedTorrentMeta? {
        val root = (decodeWithOffset(torrentBytes, 0)?.first as? BValue.BDict) ?: return null
        val infoDict = root.getDict("info") ?: return null
        if (!expectedInfoHashHex.isNullOrBlank()) {
            val actualHash = sha1Hex(torrentBytes, infoDict.rawStart, infoDict.rawEnd - infoDict.rawStart)
            if (!actualHash.equals(expectedInfoHashHex.trim(), ignoreCase = true)) {
                return null
            }
        }
        val trackers = ArrayList<String>()
        root.getString("announce")?.takeIf { it.isNotBlank() }?.let { trackers.add(it) }
        root.getList("announce-list")?.forEach { tier ->
            (tier as? BValue.BList)?.items?.forEach { urlVal ->
                (urlVal as? BValue.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }?.let { trackers.add(it) }
            }
        }
        return parseInfoDict(infoDict, trackers.distinct())
    }

    /**
     * Parses raw BEP-9 `ut_metadata` bytes (which is just the `info` dictionary itself).
     * Verifies SHA-1 equals [expectedInfoHashHex] when provided.
     */
    fun parseRawInfoDict(
        infoBytes: ByteArray,
        expectedInfoHashHex: String? = null
    ): ParsedTorrentMeta? {
        if (!expectedInfoHashHex.isNullOrBlank()) {
            val actualHash = sha1Hex(infoBytes, 0, infoBytes.size)
            if (!actualHash.equals(expectedInfoHashHex.trim(), ignoreCase = true)) {
                return null
            }
        }
        val infoDict = (decodeWithOffset(infoBytes, 0)?.first as? BValue.BDict) ?: return null
        return parseInfoDict(infoDict, emptyList())
    }

    private fun parseInfoDict(
        info: BValue.BDict,
        trackers: List<String>
    ): ParsedTorrentMeta? {
        val pieceLength = info.getInt("piece length") ?: return null
        if (pieceLength <= 0L) return null

        val rootName = info.getString("name.utf-8") ?: info.getString("name") ?: "video.mkv"
        val filesList = info.getList("files")

        val entries = ArrayList<TorrentFileEntry>()
        var runningOffset = 0L

        if (filesList != null && filesList.isNotEmpty()) {
            filesList.forEachIndexed { idx, elem ->
                val fDict = elem as? BValue.BDict ?: return@forEachIndexed
                val len = fDict.getInt("length") ?: 0L
                val pathParts = (fDict.getList("path.utf-8") ?: fDict.getList("path"))
                    ?.mapNotNull { (it as? BValue.BBytes)?.asUtf8() }
                    .orEmpty()
                val relPath = if (pathParts.isNotEmpty()) {
                    pathParts.joinToString("/")
                } else {
                    "file_$idx"
                }
                val fileName = pathParts.lastOrNull() ?: relPath
                entries.add(
                    TorrentFileEntry(
                        fileIdx = idx,
                        path = "$rootName/$relPath",
                        fileName = fileName,
                        byteOffset = runningOffset,
                        length = len
                    )
                )
                runningOffset += len
            }
        } else {
            val singleLen = info.getInt("length") ?: return null
            entries.add(
                TorrentFileEntry(
                    fileIdx = 0,
                    path = rootName,
                    fileName = rootName,
                    byteOffset = 0L,
                    length = singleLen
                )
            )
            runningOffset = singleLen
        }

        if (entries.isEmpty() || runningOffset <= 0L) return null
        return ParsedTorrentMeta(
            pieceLength = pieceLength,
            totalLength = runningOffset,
            files = entries,
            trackerUrls = trackers
        )
    }

    /**
     * Selects the exact video file inside [meta] corresponding to the requested stream.
     */
    fun selectTargetVideoFile(
        meta: ParsedTorrentMeta,
        preferredFileIdx: Int?,
        filenameHint: String?,
        targetSeason: Int? = null,
        targetEpisode: Int? = null
    ): TorrentFileEntry? {
        if (meta.files.isEmpty()) return null
        if (meta.files.size == 1) return meta.files.first()

        // 1) Exact Stremio fileIdx match
        if (preferredFileIdx != null && preferredFileIdx in meta.files.indices) {
            val direct = meta.files[preferredFileIdx]
            if (isVideoFileName(direct.fileName) && direct.length > 512_000L) {
                return direct
            }
        }

        val videoFiles = meta.files.filter { isVideoFileName(it.fileName) && !isSampleFile(it.path) }
        val candidates = videoFiles.ifEmpty { meta.files }

        // 2) Exact filename hint match
        if (!filenameHint.isNullOrBlank()) {
            val cleanHint = filenameHint.substringAfterLast('/').trim().lowercase(Locale.US)
            candidates.firstOrNull { it.fileName.lowercase(Locale.US) == cleanHint }?.let { return it }
            candidates.firstOrNull { it.fileName.lowercase(Locale.US).contains(cleanHint) }?.let { return it }
        }

        // 3) Season & Episode number match (for multi-episode season packs)
        if (targetEpisode != null) {
            candidates.firstOrNull { f ->
                val (parsedSeason, parsedEp) = EpisodeFilenameParser.parseSeasonEpisode(f.fileName, f.path)
                parsedEp != null &&
                    parsedEp == targetEpisode &&
                    (targetSeason == null || parsedSeason == null || parsedSeason == targetSeason)
            }?.let { return it }
        }

        // 4) Fallback: largest video file
        return candidates.maxByOrNull { it.length }
    }

    /**
     * Detects any sidecar subtitle files (`.srt`, `.ass`, `.vtt`, `.sub`) bundled alongside the video
     * inside the torrent's `.torrent` file list — instant 0-byte discovery!
     */
    fun extractSidecarSubtitles(
        meta: ParsedTorrentMeta,
        targetVideo: TorrentFileEntry?
    ): List<EmbeddedTrackInfo> {
        val targetBase = targetVideo?.fileName?.substringBeforeLast('.')?.lowercase(Locale.US)
        val subFiles = meta.files.filter { f ->
            val ext = f.fileName.substringAfterLast('.', "").lowercase(Locale.US)
            ext in SUBTITLE_EXTENSIONS && f.length in 100L..(25L * 1024L * 1024L)
        }
        if (subFiles.isEmpty()) return emptyList()

        // In multi-episode season packs, only keep sidecars related to the target video (or generic Subs/ folder for single-video torrents)
        val isMultiVideoPack = meta.files.count { isVideoFileName(it.fileName) && !isSampleFile(it.path) } > 1
        val relevantSubs = if (isMultiVideoPack && !targetBase.isNullOrBlank()) {
            val matched = subFiles.filter { f ->
                val lowPath = f.path.lowercase(Locale.US)
                lowPath.contains(targetBase)
            }
            matched
        } else {
            subFiles
        }

        return relevantSubs.map { sub ->
            val ext = sub.fileName.substringAfterLast('.', "").uppercase(Locale.US)
            val lang = ContainerTrackHeaderParser.inferLanguageFromText(sub.path)
            val isForced = sub.fileName.lowercase(Locale.US).let {
                "forced" in it || "signs" in it || "songs" in it
            }
            ContainerTrackHeaderParser.buildTrackInfo(
                rawLangCode = lang,
                trackName = sub.fileName,
                codec = ext,
                isForced = isForced,
                isSidecarFile = true
            )
        }.distinctBy { "${it.languageCode}:${it.isForced}:${it.trackName}" }
    }

    fun isVideoFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in VIDEO_EXTENSIONS
    }

    private fun isSampleFile(path: String): Boolean {
        val low = path.lowercase(Locale.US)
        return low.contains("/sample/") || low.contains("sample.") || low.startsWith("sample")
    }

    fun sha1Hex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(bytes, offset, length)
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
