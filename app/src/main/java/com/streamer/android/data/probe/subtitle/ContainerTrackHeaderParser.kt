package com.streamer.android.data.probe.subtitle

import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.EmbeddedTrackInfo
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure-Kotlin, zero-allocation-friendly Matroska/WebM EBML & MP4/MOV `moov` header parser.
 *
 * Parses embedded subtitle and audio tracks directly from the first 64 KB (or targeted remote range)
 * of an MKV/WebM/MP4 stream without opening any media player or touching libtorrent/TorrServer.
 */
object ContainerTrackHeaderParser {

    sealed interface HeaderParseResult {
        /** Successfully extracted tracks (may have 0 subtitle tracks if the container genuinely has none). */
        data class Complete(val tracks: EmbeddedMediaTracks) : HeaderParseResult

        /**
         * Container header recognized, but the track metadata table (`Tracks` in MKV or `moov` in MP4)
         * lies at another byte offset inside the file. Caller should fetch `[offset, offset + length)`.
         */
        data class NeedRemoteRange(
            val containerFormat: String,
            val fileOffset: Long,
            val length: Int,
            val isExactTracksElement: Boolean = false,
            val isChainedSeekHead: Boolean = false,
            val segmentDataStart: Long = 0L
        ) : HeaderParseResult

        /** Recognized container format that does not carry parseable MKV/MP4 header tables (e.g. MPEG-TS, FLV, WMV). */
        data class UnsupportedContainer(val formatName: String, val reason: String) : HeaderParseResult

        /** Buffer did not match MKV/WebM/MP4 magic or was too small/corrupt. */
        data class Unrecognized(val reason: String) : HeaderParseResult
    }

    /** Outcome of multi-hop random-access header extraction across HTTP, libtorrent4j, or Webtor loopback. */
    sealed interface ContainerReadOutcome {
        data class Success(val tracks: EmbeddedMediaTracks) : ContainerReadOutcome
        data class Unsupported(val formatName: String, val reason: String) : ContainerReadOutcome
        data class IoIncomplete(val reason: String) : ContainerReadOutcome
    }

    // Matroska / EBML Element IDs
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_INFO = 0x1549A966L
    private const val ID_TIMESTAMP_SCALE = 0x2AD7B1L
    private const val ID_DURATION = 0x4489L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_FLAG_FORCED = 0x55AAL
    private const val ID_NAME = 0x536EL
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_LANGUAGE_BCP47 = 0x22B59DL
    private const val ID_CODEC_ID = 0x86L

    private const val MAX_MKV_ATTACHMENT_SCAN_BYTES = 2_097_152 // 2 MB cap for font/attachment-heavy MKVs
    private const val MAX_MKV_REMOTE_TRACKS_BYTES = 524_288     // 512 KB cap for huge Tracks elements

    /**
     * Inspects the leading bytes of a video file (typically 64 KB) and parses embedded tracks,
     * or returns [HeaderParseResult.NeedRemoteRange] with the exact offset where `Tracks` or `moov` lives.
     */
    fun parseLeadingBytes(
        headBytes: ByteArray,
        totalFileSize: Long = -1L
    ): HeaderParseResult {
        if (headBytes.size < 16) return HeaderParseResult.Unrecognized("Header too short")

        // 1) Matroska / WebM EBML magic: 0x1A 0x45 0xDF 0xA3
        if (headBytes[0] == 0x1A.toByte() &&
            headBytes[1] == 0x45.toByte() &&
            headBytes[2] == 0xDF.toByte() &&
            headBytes[3] == 0xA3.toByte()
        ) {
            return parseMkvLeadingBytes(headBytes, totalFileSize)
        }

        // 2) ISO Base Media / MP4 / M4V / MOV (`ftyp`, `moov`, `mdat`, `free`, `wide`, `skip`)
        val boxType = readFourCc(headBytes, 4)
        if (boxType == "ftyp" || boxType == "moov" || boxType == "mdat" || boxType == "free" || boxType == "wide") {
            return parseMp4LeadingBytes(headBytes, totalFileSize)
        }

        // 3) AVI (`RIFF....AVI `) — rarely contains embedded soft subs
        if (headBytes.size >= 12 &&
            readFourCc(headBytes, 0) == "RIFF" &&
            readFourCc(headBytes, 8) == "AVI "
        ) {
            return HeaderParseResult.Complete(
                EmbeddedMediaTracks(
                    containerFormat = "AVI",
                    subtitleTracks = emptyList(),
                    audioTracks = emptyList(),
                    isVerifiedFromHeader = true,
                    detectionSource = "HEADER"
                )
            )
        }

        // 4) Explicitly recognize unsupported containers so we never blame peers/network!
        detectUnsupportedContainer(headBytes)?.let { return it }

        return HeaderParseResult.Unrecognized("Unknown container magic")
    }

    /**
     * Unified multi-hop random-access container parser (used by Native libtorrent4j, HTTP/Debrid, and Webtor).
     * Supports:
     * - MKV/WebM direct `Tracks`, 1-hop `SeekHead`, 2-hop chained `SeekHead`, and font/attachment skipping up to 2 MB.
     * - MP4/MOV faststart & tail `moov`, including Smart `trak` Box-Skipping for 1–8 MB `moov` atoms using ~80 KB I/O!
     * - Explicit classification of unsupported containers (MPEG-TS, M2TS, FLV, WMV/ASF, RAR/ZIP).
     */
    suspend fun parseContainerWithRangeReader(
        totalFileSize: Long,
        readRange: suspend (offset: Long, length: Int) -> ByteArray?
    ): ContainerReadOutcome {
        val headLen = if (totalFileSize > 0L) minOf(65_536L, totalFileSize).toInt() else 65_536
        if (headLen < 16) return ContainerReadOutcome.IoIncomplete("File too small")
        val headBytes = readRange(0L, headLen)
            ?: return ContainerReadOutcome.IoIncomplete("Could not read initial 64 KB header")

        when (val initial = parseLeadingBytes(headBytes, totalFileSize)) {
            is HeaderParseResult.Complete -> return ContainerReadOutcome.Success(initial.tracks)
            is HeaderParseResult.UnsupportedContainer -> {
                return ContainerReadOutcome.Unsupported(initial.formatName, initial.reason)
            }
            is HeaderParseResult.Unrecognized -> {
                return ContainerReadOutcome.IoIncomplete(initial.reason)
            }
            is HeaderParseResult.NeedRemoteRange -> {
                return when (initial.containerFormat.uppercase(Locale.US)) {
                    "MKV", "WEBM" -> resolveMkvRemoteHops(initial, totalFileSize, readRange)
                    "MP4", "MOV" -> resolveMp4SmartMoov(headBytes, initial, totalFileSize, readRange)
                    else -> ContainerReadOutcome.Unsupported(initial.containerFormat, "Unsupported container")
                }
            }
        }
    }

    private suspend fun resolveMkvRemoteHops(
        initialReq: HeaderParseResult.NeedRemoteRange,
        totalFileSize: Long,
        readRange: suspend (offset: Long, length: Int) -> ByteArray?
    ): ContainerReadOutcome {
        var req = initialReq
        repeat(4) { hop ->
            val maxAllowed = if (req.fileOffset == 0L) MAX_MKV_ATTACHMENT_SCAN_BYTES else MAX_MKV_REMOTE_TRACKS_BYTES
            val clampedOffset = req.fileOffset.coerceAtLeast(0L)
            if (totalFileSize > 0L && clampedOffset >= totalFileSize) {
                return ContainerReadOutcome.IoIncomplete("MKV SeekHead offset beyond EOF")
            }
            val clampedLen = if (totalFileSize > 0L) {
                minOf(req.length.toLong(), maxAllowed.toLong(), (totalFileSize - clampedOffset).coerceAtLeast(0L)).toInt()
            } else {
                req.length.coerceIn(4_096, maxAllowed)
            }
            if (clampedLen < 16) return ContainerReadOutcome.IoIncomplete("MKV remote slice too small")

            val slice = readRange(clampedOffset, clampedLen)
                ?: return ContainerReadOutcome.IoIncomplete("Failed reading MKV range at $clampedOffset")

            if (req.isChainedSeekHead) {
                val nextReq = parseChainedSeekHeadSlice(
                    slice = slice,
                    containerFormat = req.containerFormat,
                    segmentDataStart = req.segmentDataStart,
                    totalFileSize = totalFileSize
                )
                if (nextReq != null) {
                    req = nextReq
                    return@repeat
                }
                // Secondary SeekHead didn't yield Tracks; try direct Tracks scan inside this slice just in case
                parseMkvTracksFromSlice(slice, req.containerFormat, isExactTracksElement = false)?.let {
                    return ContainerReadOutcome.Success(it)
                }
                return ContainerReadOutcome.IoIncomplete("Chained SeekHead did not locate Tracks")
            }

            if (clampedOffset == 0L) {
                when (val reParsed = parseLeadingBytes(slice, totalFileSize)) {
                    is HeaderParseResult.Complete -> return ContainerReadOutcome.Success(reParsed.tracks)
                    is HeaderParseResult.NeedRemoteRange -> {
                        if (reParsed.fileOffset == clampedOffset && reParsed.length <= clampedLen) {
                            // Escalate leading attachment scan (384 KB -> 1.5 MB -> 2 MB) if Cluster not hit
                            val escalated = when {
                                clampedLen < 1_048_576 -> 1_048_576
                                clampedLen < MAX_MKV_ATTACHMENT_SCAN_BYTES -> MAX_MKV_ATTACHMENT_SCAN_BYTES
                                else -> return ContainerReadOutcome.IoIncomplete("MKV Tracks beyond 2 MB attachment cap")
                            }
                            req = reParsed.copy(length = escalated)
                        } else {
                            req = reParsed
                        }
                        return@repeat
                    }
                    is HeaderParseResult.UnsupportedContainer -> {
                        return ContainerReadOutcome.Unsupported(reParsed.formatName, reParsed.reason)
                    }
                    is HeaderParseResult.Unrecognized -> {
                        parseMkvTracksFromSlice(slice, req.containerFormat, isExactTracksElement = false)?.let {
                            return ContainerReadOutcome.Success(it)
                        }
                        return ContainerReadOutcome.IoIncomplete(reParsed.reason)
                    }
                }
            } else {
                // Exact remote Tracks slice: verify if Tracks header itself exceeds slice length!
                val exactTracksStart = if (req.isExactTracksElement && matchesTracksMagic(slice, 0)) 0 else findTracksMagic(slice)
                if (exactTracksStart >= 0) {
                    val id = readEbmlId(slice, exactTracksStart, slice.size)
                    val sz = id?.let { readEbmlSize(slice, it.nextPos, slice.size) }
                    if (id != null && id.value == ID_TRACKS && sz != null && !sz.isUnknown) {
                        val neededTotal = (sz.nextPos - exactTracksStart).toLong() + sz.value
                        if (neededTotal > slice.size.toLong() && neededTotal <= MAX_MKV_REMOTE_TRACKS_BYTES && hop < 3) {
                            req = req.copy(
                                fileOffset = clampedOffset + exactTracksStart.toLong(),
                                length = neededTotal.toInt(),
                                isExactTracksElement = true
                            )
                            return@repeat
                        }
                    }
                }
                parseMkvTracksFromSlice(slice, req.containerFormat, req.isExactTracksElement)?.let {
                    return ContainerReadOutcome.Success(it)
                }
                return ContainerReadOutcome.IoIncomplete("Tracks element not found in MKV remote slice")
            }
        }
        return ContainerReadOutcome.IoIncomplete("Exceeded MKV header resolution hops")
    }

    /**
     * Smart MP4/MOV `moov` resolver:
     * - For `moov` <= 512 KB, reads the full `moov` box in one range call.
     * - For large 1–8 MB `moov` boxes (common in 2-hour 1080p/4K MP4s), walks child boxes inside `moov`
     *   using tiny 48 KB probes per `trak`, SKIPPING multi-MB video `stbl`/`stsz` tables completely!
     */
    private suspend fun resolveMp4SmartMoov(
        headBytes: ByteArray,
        initialReq: HeaderParseResult.NeedRemoteRange,
        totalFileSize: Long,
        readRange: suspend (offset: Long, length: Int) -> ByteArray?
    ): ContainerReadOutcome {
        // Locate exact `moov` box offset & total size first
        var moovOffset = initialReq.fileOffset.coerceAtLeast(0L)
        var moovSize = -1L
        var moovHeaderLen = 8

        // Check if `moov` started right inside headBytes (faststart MP4 with large moov > 64 KB)
        if (moovOffset < headBytes.size.toLong() - 8L) {
            val box = readMp4BoxHeader(headBytes, moovOffset.toInt())
            if (box != null && box.type == "moov" && box.size >= box.headerSize.toLong()) {
                moovSize = box.size
                moovHeaderLen = box.headerSize
            }
        }

        // Otherwise peek 32 KB at moovOffset (or tail window) to read the `moov` header!
        if (moovSize < 0L) {
            val peekLen = if (totalFileSize > 0L) {
                minOf(65_536L, (totalFileSize - moovOffset).coerceAtLeast(0L)).toInt()
            } else {
                65_536
            }
            if (peekLen < 16) return ContainerReadOutcome.IoIncomplete("MP4 moov offset invalid")
            val peek = readRange(moovOffset, peekLen)
                ?: return ContainerReadOutcome.IoIncomplete("Failed reading MP4 moov header")

            val found = findMoovBoxHeaderInSlice(peek)
            if (found != null) {
                moovOffset += found.first.toLong()
                moovSize = found.second.size
                moovHeaderLen = found.second.headerSize
                // Fast-path: if entire moov already fit inside our 64 KB peek!
                val localEnd = found.first.toLong() + moovSize
                if (localEnd <= peek.size.toLong()) {
                    val (subs, audios) = parseMp4MoovBody(peek, found.first + moovHeaderLen, localEnd.toInt())
                    return ContainerReadOutcome.Success(
                        EmbeddedMediaTracks(
                            containerFormat = "MP4",
                            subtitleTracks = subs,
                            audioTracks = audios,
                            isVerifiedFromHeader = true,
                            detectionSource = "HEADER"
                        )
                    )
                }
            } else if (totalFileSize > 1_048_576L && moovOffset > totalFileSize - 524_288L) {
                // Non-faststart MP4 where `mdat` had 0/unknown size and `moov` is > 256 KB from EOF -> scan tail 2 MB
                val tailStart = (totalFileSize - 2_097_152L).coerceAtLeast(0L)
                val tailSlice = readRange(tailStart, (totalFileSize - tailStart).toInt())
                    ?: return ContainerReadOutcome.IoIncomplete("Failed reading MP4 tail window")
                val tailFound = findMoovBoxHeaderInSlice(tailSlice)
                    ?: return ContainerReadOutcome.IoIncomplete("MP4 moov box not found in tail")
                moovOffset = tailStart + tailFound.first.toLong()
                moovSize = tailFound.second.size
                moovHeaderLen = tailFound.second.headerSize
                val localEnd = tailFound.first.toLong() + moovSize
                if (localEnd <= tailSlice.size.toLong()) {
                    val (subs, audios) = parseMp4MoovBody(tailSlice, tailFound.first + moovHeaderLen, localEnd.toInt())
                    return ContainerReadOutcome.Success(
                        EmbeddedMediaTracks(
                            containerFormat = "MP4",
                            subtitleTracks = subs,
                            audioTracks = audios,
                            isVerifiedFromHeader = true,
                            detectionSource = "HEADER"
                        )
                    )
                }
            } else {
                parseMp4MoovFromSlice(peek, "MP4")?.let { return ContainerReadOutcome.Success(it) }
                return ContainerReadOutcome.IoIncomplete("MP4 moov header not found")
            }
        }

        val effectiveMoovEnd = if (totalFileSize > 0L) {
            minOf(moovOffset + moovSize, totalFileSize)
        } else {
            moovOffset + moovSize
        }
        val effectiveMoovLen = (effectiveMoovEnd - moovOffset).coerceAtLeast(0L)
        if (effectiveMoovLen < 16L) return ContainerReadOutcome.IoIncomplete("Empty MP4 moov box")

        // Case A: Compact moov (<= 512 KB) -> read whole box in 1 shot!
        if (effectiveMoovLen <= 524_288L) {
            val fullMoov = readRange(moovOffset, effectiveMoovLen.toInt())
                ?: return ContainerReadOutcome.IoIncomplete("Failed reading MP4 moov box")
            val parsed = parseMp4MoovFromSlice(fullMoov, "MP4")
                ?: return ContainerReadOutcome.IoIncomplete("Failed parsing MP4 moov box")
            return ContainerReadOutcome.Success(parsed)
        }

        // Case B: Large multi-MB moov (up to 16 MB!) -> Smart `trak` Box-Skipping!
        // Reads only 48 KB at the start of each child box, skipping multi-MB video `stbl`/`stsz` tables completely!
        val subtitles = ArrayList<EmbeddedTrackInfo>()
        val audios = ArrayList<EmbeddedTrackInfo>()
        var cursor = moovOffset + moovHeaderLen.toLong()
        var trackIndex = 0
        var boxesVisited = 0

        while (cursor + 8L <= effectiveMoovEnd && boxesVisited < 64) {
            boxesVisited++
            val remainingInMoov = (effectiveMoovEnd - cursor).coerceAtLeast(0L)
            val probeLen = minOf(49_152L, remainingInMoov).toInt()
            if (probeLen < 8) break
            val probeBuf = readRange(cursor, probeLen) ?: break

            // Consume as many consecutive child boxes as fit cleanly inside `probeBuf`!
            var localPos = 0
            var advancedFileCursor = false
            while (localPos + 8 <= probeBuf.size && boxesVisited <= 64) {
                val child = readMp4BoxHeader(probeBuf, localPos) ?: break
                if (child.size < child.headerSize.toLong()) break
                val childEndLocalLong = localPos.toLong() + child.size

                if (child.type == "trak") {
                    trackIndex++
                    val parseEnd = childEndLocalLong.coerceAtMost(probeBuf.size.toLong()).toInt()
                    parseMp4TrakPartialSafe(
                        data = probeBuf,
                        start = localPos + child.headerSize,
                        end = parseEnd,
                        trackNum = trackIndex
                    )?.let { (kind, info) ->
                        if (kind == "sub") subtitles.add(info) else if (kind == "aud") audios.add(info)
                    }
                }

                if (childEndLocalLong <= probeBuf.size.toLong()) {
                    localPos = childEndLocalLong.toInt()
                    boxesVisited++
                } else {
                    // Box extends past our 48 KB window (e.g., 3 MB video `trak`!) -> JUMP straight past it!
                    cursor += childEndLocalLong
                    advancedFileCursor = true
                    break
                }
            }
            if (!advancedFileCursor) {
                if (localPos <= 0) break
                cursor += localPos.toLong()
            }
        }

        return ContainerReadOutcome.Success(
            EmbeddedMediaTracks(
                containerFormat = "MP4",
                subtitleTracks = subtitles,
                audioTracks = audios,
                isVerifiedFromHeader = true,
                detectionSource = "HEADER"
            )
        )
    }

    private fun detectUnsupportedContainer(headBytes: ByteArray): HeaderParseResult.UnsupportedContainer? {
        // MPEG-TS (188-byte packets starting with 0x47)
        if (headBytes.size >= 377 &&
            headBytes[0] == 0x47.toByte() &&
            headBytes[188] == 0x47.toByte() &&
            headBytes[376] == 0x47.toByte()
        ) {
            return HeaderParseResult.UnsupportedContainer("TS", "MPEG-TS transport stream")
        }
        // Blu-ray M2TS (192-byte packets with 4-byte timestamp + 0x47)
        if (headBytes.size >= 389 &&
            headBytes[4] == 0x47.toByte() &&
            headBytes[196] == 0x47.toByte() &&
            headBytes[388] == 0x47.toByte()
        ) {
            return HeaderParseResult.UnsupportedContainer("M2TS", "Blu-ray M2TS stream")
        }
        // FLV (`FLV\x01`)
        if (headBytes.size >= 4 &&
            headBytes[0] == 'F'.code.toByte() &&
            headBytes[1] == 'L'.code.toByte() &&
            headBytes[2] == 'V'.code.toByte()
        ) {
            return HeaderParseResult.UnsupportedContainer("FLV", "Flash Video container")
        }
        // ASF / WMV (`30 26 B2 75 8E 66 CF 11`)
        if (headBytes.size >= 8 &&
            headBytes[0] == 0x30.toByte() &&
            headBytes[1] == 0x26.toByte() &&
            headBytes[2] == 0xB2.toByte() &&
            headBytes[3] == 0x75.toByte()
        ) {
            return HeaderParseResult.UnsupportedContainer("WMV", "ASF/WMV container")
        }
        // RAR / ZIP archive (non-playable packed release)
        if (headBytes.size >= 4 &&
            ((headBytes[0] == 'R'.code.toByte() && headBytes[1] == 'a'.code.toByte() && headBytes[2] == 'r'.code.toByte() && headBytes[3] == '!'.code.toByte()) ||
                (headBytes[0] == 'P'.code.toByte() && headBytes[1] == 'K'.code.toByte() && headBytes[2] == 0x03.toByte() && headBytes[3] == 0x04.toByte()))
        ) {
            return HeaderParseResult.UnsupportedContainer("ARCHIVE", "Compressed archive instead of media container")
        }
        return null
    }

    /**
     * Parses a remote byte slice fetched from [HeaderParseResult.NeedRemoteRange].
     */
    fun parseRemoteRange(
        containerFormat: String,
        rangeBytes: ByteArray,
        isExactTracksElement: Boolean
    ): EmbeddedMediaTracks? {
        if (rangeBytes.size < 8) return null
        return when (containerFormat.uppercase(Locale.US)) {
            "MKV", "WEBM" -> parseMkvTracksFromSlice(rangeBytes, containerFormat, isExactTracksElement)
            "MP4", "MOV" -> parseMp4MoovFromSlice(rangeBytes, containerFormat)
            else -> null
        }
    }

    // ==================== MKV / EBML PARSER ====================

    private fun parseMkvLeadingBytes(
        data: ByteArray,
        totalFileSize: Long
    ): HeaderParseResult {
        var pos = 0
        val limit = data.size
        var containerFormat = "MKV"

        // Read EBML header element
        val ebmlId = readEbmlId(data, pos, limit) ?: return HeaderParseResult.Unrecognized("Bad EBML ID")
        if (ebmlId.value != ID_EBML) return HeaderParseResult.Unrecognized("Not EBML")
        pos = ebmlId.nextPos
        val ebmlSize = readEbmlSize(data, pos, limit) ?: return HeaderParseResult.Unrecognized("Bad EBML size")
        pos = ebmlSize.nextPos
        val ebmlEnd = (pos + ebmlSize.value).toInt().coerceAtMost(limit)
        val ebmlSnippet = String(data, pos, (ebmlEnd - pos).coerceAtLeast(0), StandardCharsets.ISO_8859_1)
        if (ebmlSnippet.contains("webm", ignoreCase = true)) {
            containerFormat = "WEBM"
        }
        pos = ebmlEnd

        // Locate Segment element
        var segmentDataStart = -1
        while (pos < limit - 2) {
            val elemId = readEbmlId(data, pos, limit) ?: break
            val elemSize = readEbmlSize(data, elemId.nextPos, limit) ?: break
            if (elemId.value == ID_SEGMENT) {
                segmentDataStart = elemSize.nextPos
                pos = segmentDataStart
                break
            }
            if (elemSize.isUnknown || elemSize.value < 0) break
            val next = elemSize.nextPos + elemSize.value
            if (next >= limit || next <= pos) break
            pos = next.toInt()
        }

        if (segmentDataStart < 0) {
            return HeaderParseResult.NeedRemoteRange(containerFormat, 0L, 393_216)
        }

        var seekTracksPosRel: Long? = null
        var secondarySeekHeadPosRel: Long? = null
        var durationSeconds: Double? = null
        var timestampScaleNs = 1_000_000L
        var rawDurationFloat: Double? = null

        // Scan top-level children of Segment
        while (pos < limit - 2) {
            val elemId = readEbmlId(data, pos, limit) ?: break
            val elemSize = readEbmlSize(data, elemId.nextPos, limit) ?: break
            val bodyStart = elemSize.nextPos
            val bodyLen = if (elemSize.isUnknown) (limit - bodyStart).toLong() else elemSize.value

            when (elemId.value) {
                ID_SEEK_HEAD -> {
                    val bodyEnd = (bodyStart + bodyLen).coerceAtMost(limit.toLong()).toInt()
                    val (foundTracks, foundNextSeek) = parseSeekHeadEntries(data, bodyStart, bodyEnd)
                    if (foundTracks != null && seekTracksPosRel == null) {
                        seekTracksPosRel = foundTracks
                    }
                    if (foundNextSeek != null && secondarySeekHeadPosRel == null) {
                        secondarySeekHeadPosRel = foundNextSeek
                    }
                }
                ID_INFO -> {
                    val bodyEnd = (bodyStart + bodyLen).coerceAtMost(limit.toLong()).toInt()
                    val (scale, dur) = parseInfoElement(data, bodyStart, bodyEnd)
                    if (scale != null) timestampScaleNs = scale
                    if (dur != null) rawDurationFloat = dur
                }
                ID_TRACKS -> {
                    val fullTracksEnd = bodyStart.toLong() + bodyLen
                    if (fullTracksEnd <= limit.toLong()) {
                        // Complete Tracks element is right here in our buffer!
                        val (subs, audios) = parseTracksBody(data, bodyStart, fullTracksEnd.toInt())
                        durationSeconds = computeDurationSeconds(rawDurationFloat, timestampScaleNs)
                        return HeaderParseResult.Complete(
                            EmbeddedMediaTracks(
                                containerFormat = containerFormat,
                                subtitleTracks = subs,
                                audioTracks = audios,
                                isVerifiedFromHeader = true,
                                durationSeconds = durationSeconds,
                                detectionSource = "HEADER"
                            )
                        )
                    } else {
                        // Tracks started inside headBytes but extends beyond buffer (e.g. many ASS tracks)
                        val neededLen = (bodyLen + 16L).coerceIn(32_768L, MAX_MKV_REMOTE_TRACKS_BYTES.toLong()).toInt()
                        return HeaderParseResult.NeedRemoteRange(
                            containerFormat = containerFormat,
                            fileOffset = pos.toLong(),
                            length = neededLen,
                            isExactTracksElement = true,
                            segmentDataStart = segmentDataStart.toLong()
                        )
                    }
                }
                ID_CLUSTER -> {
                    // Reached media clusters without seeing Tracks yet — check SeekHead!
                    break
                }
            }

            if (elemSize.isUnknown || bodyLen < 0) break
            val nextLong = bodyStart.toLong() + bodyLen
            if (nextLong >= limit.toLong() || nextLong <= pos.toLong()) {
                // Element extends past headBytes (e.g., huge Attachments / fonts before Tracks!)
                break
            }
            pos = nextLong.toInt()
        }

        // 1) If SeekHead gave us the exact byte offset of Tracks inside the Segment, request ONLY that range!
        if (seekTracksPosRel != null && seekTracksPosRel >= 0L) {
            val absTracksOffset = segmentDataStart.toLong() + seekTracksPosRel
            if (totalFileSize <= 0L || absTracksOffset < totalFileSize) {
                val readLen = if (totalFileSize > 0L) {
                    minOf(131_072L, (totalFileSize - absTracksOffset).coerceAtLeast(4096L)).toInt()
                } else {
                    131_072
                }
                return HeaderParseResult.NeedRemoteRange(
                    containerFormat = containerFormat,
                    fileOffset = absTracksOffset,
                    length = readLen,
                    isExactTracksElement = true,
                    segmentDataStart = segmentDataStart.toLong()
                )
            }
        }

        // 2) Chained MetaSeek: SeekHead #1 pointed to SeekHead #2 (commonly placed at EOF by mkvmerge)
        if (secondarySeekHeadPosRel != null && secondarySeekHeadPosRel > 0L) {
            val absSecondSeek = segmentDataStart.toLong() + secondarySeekHeadPosRel
            if (totalFileSize <= 0L || absSecondSeek < totalFileSize) {
                val readLen = if (totalFileSize > 0L) {
                    minOf(32_768L, (totalFileSize - absSecondSeek).coerceAtLeast(4096L)).toInt()
                } else {
                    32_768
                }
                return HeaderParseResult.NeedRemoteRange(
                    containerFormat = containerFormat,
                    fileOffset = absSecondSeek,
                    length = readLen,
                    isExactTracksElement = false,
                    isChainedSeekHead = true,
                    segmentDataStart = segmentDataStart.toLong()
                )
            }
        }

        // 3) Fallback: if we only checked <= 384 KB and didn't hit Cluster yet, Tracks might sit behind embedded ASS fonts
        if (data.size <= 65_536 && (totalFileSize <= 0L || totalFileSize > 65_536L)) {
            return HeaderParseResult.NeedRemoteRange(
                containerFormat = containerFormat,
                fileOffset = 0L,
                length = 393_216,
                isExactTracksElement = false,
                segmentDataStart = segmentDataStart.toLong()
            )
        }
        if (data.size < MAX_MKV_ATTACHMENT_SCAN_BYTES && (totalFileSize <= 0L || totalFileSize > data.size.toLong())) {
            val nextLen = minOf(MAX_MKV_ATTACHMENT_SCAN_BYTES.toLong(), maxOf(1_048_576L, data.size.toLong() * 2L)).toInt()
            return HeaderParseResult.NeedRemoteRange(
                containerFormat = containerFormat,
                fileOffset = 0L,
                length = nextLen,
                isExactTracksElement = false,
                segmentDataStart = segmentDataStart.toLong()
            )
        }

        return HeaderParseResult.Unrecognized("Tracks element not found in MKV header")
    }

    private fun parseMkvTracksFromSlice(
        slice: ByteArray,
        containerFormat: String,
        isExactTracksElement: Boolean
    ): EmbeddedMediaTracks? {
        // Case 1: Slice begins directly with EBML magic (extended leading read)
        if (slice.size >= 4 &&
            slice[0] == 0x1A.toByte() &&
            slice[1] == 0x45.toByte() &&
            slice[2] == 0xDF.toByte() &&
            slice[3] == 0xA3.toByte()
        ) {
            val res = parseMkvLeadingBytes(slice, -1L)
            if (res is HeaderParseResult.Complete) return res.tracks
        }

        // Case 2: Slice begins directly at Tracks element (0x16 0x54 0xAE 0x6B) or contains it near start
        val tracksStart = if (isExactTracksElement && matchesTracksMagic(slice, 0)) {
            0
        } else {
            findTracksMagic(slice)
        }
        if (tracksStart < 0) return null

        val id = readEbmlId(slice, tracksStart, slice.size) ?: return null
        if (id.value != ID_TRACKS) return null
        val size = readEbmlSize(slice, id.nextPos, slice.size) ?: return null
        val bodyStart = size.nextPos
        val bodyEnd = if (size.isUnknown) {
            slice.size
        } else {
            (bodyStart.toLong() + size.value).coerceAtMost(slice.size.toLong()).toInt()
        }
        val (subs, audios) = parseTracksBody(slice, bodyStart, bodyEnd)
        return EmbeddedMediaTracks(
            containerFormat = containerFormat,
            subtitleTracks = subs,
            audioTracks = audios,
            isVerifiedFromHeader = true,
            detectionSource = "HEADER"
        )
    }

    private fun matchesTracksMagic(buf: ByteArray, off: Int): Boolean {
        return off + 4 <= buf.size &&
            buf[off] == 0x16.toByte() &&
            buf[off + 1] == 0x54.toByte() &&
            buf[off + 2] == 0xAE.toByte() &&
            buf[off + 3] == 0x6B.toByte()
    }

    private fun findTracksMagic(buf: ByteArray): Int {
        val end = buf.size - 4
        for (i in 0..end) {
            if (matchesTracksMagic(buf, i)) return i
        }
        return -1
    }

    /**
     * Parses a secondary chained `SeekHead` slice and returns a [HeaderParseResult.NeedRemoteRange]
     * pointing directly at `Tracks` if found.
     */
    internal fun parseChainedSeekHeadSlice(
        slice: ByteArray,
        containerFormat: String,
        segmentDataStart: Long,
        totalFileSize: Long
    ): HeaderParseResult.NeedRemoteRange? {
        if (slice.size < 8) return null
        val id = readEbmlId(slice, 0, slice.size) ?: return null
        if (id.value != ID_SEEK_HEAD) return null
        val sz = readEbmlSize(slice, id.nextPos, slice.size) ?: return null
        val bodyStart = sz.nextPos
        val bodyEnd = if (sz.isUnknown) slice.size else (bodyStart.toLong() + sz.value).coerceAtMost(slice.size.toLong()).toInt()
        val (tracksRel, _) = parseSeekHeadEntries(slice, bodyStart, bodyEnd)
        if (tracksRel != null && tracksRel >= 0L) {
            val absTracksOffset = segmentDataStart + tracksRel
            if (totalFileSize <= 0L || absTracksOffset < totalFileSize) {
                val readLen = if (totalFileSize > 0L) {
                    minOf(131_072L, (totalFileSize - absTracksOffset).coerceAtLeast(4096L)).toInt()
                } else {
                    131_072
                }
                return HeaderParseResult.NeedRemoteRange(
                    containerFormat = containerFormat,
                    fileOffset = absTracksOffset,
                    length = readLen,
                    isExactTracksElement = true,
                    isChainedSeekHead = false,
                    segmentDataStart = segmentDataStart
                )
            }
        }
        return null
    }

    private fun parseSeekHeadEntries(data: ByteArray, start: Int, end: Int): Pair<Long?, Long?> {
        var tracksPos: Long? = null
        var nextSeekHeadPos: Long? = null
        var pos = start
        while (pos < end - 2) {
            val id = readEbmlId(data, pos, end) ?: break
            val sz = readEbmlSize(data, id.nextPos, end) ?: break
            val bodyStart = sz.nextPos
            val bodyEnd = if (sz.isUnknown) end else (bodyStart.toLong() + sz.value).coerceAtMost(end.toLong()).toInt()
            if (id.value == ID_SEEK) {
                var sPos = bodyStart
                var seekTargetId: Long? = null
                var seekTargetPos: Long? = null
                while (sPos < bodyEnd - 2) {
                    val cId = readEbmlId(data, sPos, bodyEnd) ?: break
                    val cSz = readEbmlSize(data, cId.nextPos, bodyEnd) ?: break
                    val cBodyStart = cSz.nextPos
                    val cBodyEnd = (cBodyStart.toLong() + cSz.value).coerceAtMost(bodyEnd.toLong()).toInt()
                    when (cId.value) {
                        ID_SEEK_ID -> seekTargetId = readUnsignedInt(data, cBodyStart, cBodyEnd - cBodyStart)
                        ID_SEEK_POSITION -> seekTargetPos = readUnsignedInt(data, cBodyStart, cBodyEnd - cBodyStart)
                    }
                    if (cBodyEnd <= sPos) break
                    sPos = cBodyEnd
                }
                if (seekTargetPos != null) {
                    when (seekTargetId) {
                        ID_TRACKS -> if (tracksPos == null) tracksPos = seekTargetPos
                        ID_SEEK_HEAD -> if (nextSeekHeadPos == null) nextSeekHeadPos = seekTargetPos
                    }
                }
            }
            if (bodyEnd <= pos) break
            pos = bodyEnd
        }
        return tracksPos to nextSeekHeadPos
    }

    private fun parseInfoElement(data: ByteArray, start: Int, end: Int): Pair<Long?, Double?> {
        var pos = start
        var scale: Long? = null
        var dur: Double? = null
        while (pos < end - 2) {
            val id = readEbmlId(data, pos, end) ?: break
            val sz = readEbmlSize(data, id.nextPos, end) ?: break
            val bodyStart = sz.nextPos
            val bodyEnd = (bodyStart.toLong() + sz.value).coerceAtMost(end.toLong()).toInt()
            when (id.value) {
                ID_TIMESTAMP_SCALE -> scale = readUnsignedInt(data, bodyStart, bodyEnd - bodyStart)
                ID_DURATION -> dur = readEbmlFloat(data, bodyStart, bodyEnd - bodyStart)
            }
            if (bodyEnd <= pos) break
            pos = bodyEnd
        }
        return scale to dur
    }

    private fun computeDurationSeconds(rawDur: Double?, scaleNs: Long): Double? {
        if (rawDur == null || rawDur <= 0.0 || scaleNs <= 0L) return null
        val secs = (rawDur * scaleNs.toDouble()) / 1_000_000_000.0
        return secs.takeIf { it in 1.0..86400.0 }
    }

    private fun parseTracksBody(
        data: ByteArray,
        start: Int,
        end: Int
    ): Pair<List<EmbeddedTrackInfo>, List<EmbeddedTrackInfo>> {
        val subtitles = ArrayList<EmbeddedTrackInfo>()
        val audios = ArrayList<EmbeddedTrackInfo>()

        var pos = start
        while (pos < end - 2) {
            val id = readEbmlId(data, pos, end) ?: break
            val sz = readEbmlSize(data, id.nextPos, end) ?: break
            val bodyStart = sz.nextPos
            val bodyEnd = if (sz.isUnknown) end else (bodyStart.toLong() + sz.value).coerceAtMost(end.toLong()).toInt()

            if (id.value == ID_TRACK_ENTRY) {
                parseTrackEntry(data, bodyStart, bodyEnd)?.let { (trackType, info) ->
                    when (trackType) {
                        17 -> subtitles.add(info) // Matroska subtitle track
                        2 -> audios.add(info)     // Matroska audio track
                    }
                }
            }

            if (bodyEnd <= pos) break
            pos = bodyEnd
        }
        return subtitles to audios
    }

    private fun parseTrackEntry(data: ByteArray, start: Int, end: Int): Pair<Int, EmbeddedTrackInfo>? {
        var pos = start
        var trackNumber: Int? = null
        var trackType = -1
        var isForced = false
        var name: String? = null
        var language: String? = null
        var languageBcp47: String? = null
        var codecId = ""

        while (pos < end - 1) {
            val id = readEbmlId(data, pos, end) ?: break
            val sz = readEbmlSize(data, id.nextPos, end) ?: break
            val bodyStart = sz.nextPos
            val bodyEnd = if (sz.isUnknown) end else (bodyStart.toLong() + sz.value).coerceAtMost(end.toLong()).toInt()
            val len = (bodyEnd - bodyStart).coerceAtLeast(0)

            when (id.value) {
                ID_TRACK_NUMBER -> trackNumber = readUnsignedInt(data, bodyStart, len).toInt()
                ID_TRACK_TYPE -> trackType = readUnsignedInt(data, bodyStart, len).toInt()
                ID_FLAG_FORCED -> isForced = readUnsignedInt(data, bodyStart, len) == 1L
                ID_NAME -> name = readUtf8String(data, bodyStart, len)
                ID_LANGUAGE -> language = readUtf8String(data, bodyStart, len)
                ID_LANGUAGE_BCP47 -> languageBcp47 = readUtf8String(data, bodyStart, len)
                ID_CODEC_ID -> codecId = readUtf8String(data, bodyStart, len)
            }
            if (bodyEnd <= pos) break
            pos = bodyEnd
        }

        if (trackType != 17 && trackType != 2) return null

        // BCP-47 takes precedence in Matroska v4; fallback to ISO-639-2; fallback to track Name; default "eng" per spec
        val explicitLang = languageBcp47?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
            ?: language?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
        val inferredFromName = name?.let { inferLanguageFromText(it) }?.takeIf { it != "und" }
        val effectiveLang = when {
            explicitLang != null -> explicitLang
            inferredFromName != null -> inferredFromName
            language.equals("und", ignoreCase = true) -> "und"
            else -> "eng" // Matroska specification default when Language element is omitted
        }

        val nameLow = name.orEmpty().lowercase(Locale.US)
        val forcedFinal = isForced ||
            "forced" in nameLow ||
            "signs" in nameLow ||
            "songs" in nameLow ||
            "إجباري" in nameLow ||
            "مؤثرات" in nameLow

        val isHi = "sdh" in nameLow || "hearing" in nameLow || "impaired" in nameLow || " cc" in nameLow || "(cc)" in nameLow

        val info = buildTrackInfo(
            rawLangCode = effectiveLang,
            trackName = name,
            codec = formatMkvCodec(codecId),
            isForced = forcedFinal,
            trackNumber = trackNumber,
            isHearingImpaired = isHi,
            isLanguageExplicit = explicitLang != null,
            isSidecarFile = false
        )
        return trackType to info
    }

    private fun formatMkvCodec(codecId: String): String {
        val up = codecId.uppercase(Locale.US)
        return when {
            "UTF8" in up || "SRT" in up -> "SRT"
            "ASS" in up -> "ASS"
            "SSA" in up -> "SSA"
            "PGS" in up -> "PGS"
            "VOBSUB" in up -> "VobSub"
            "WEBVTT" in up || "VTT" in up -> "VTT"
            "EAC3" in up -> "EAC3"
            "AC3" in up -> "AC3"
            "AAC" in up -> "AAC"
            "DTS" in up -> "DTS"
            "TRUEHD" in up -> "TrueHD"
            "OPUS" in up -> "Opus"
            "FLAC" in up -> "FLAC"
            else -> codecId.substringAfter('/').substringAfter('_').take(8)
        }
    }

    // ==================== MP4 / ISOBMFF PARSER ====================

    private fun parseMp4LeadingBytes(
        data: ByteArray,
        totalFileSize: Long
    ): HeaderParseResult {
        var pos = 0L
        val limit = data.size.toLong()
        var sawMdatBeforeMoov = false
        var mdatEndOffset = -1L

        while (pos + 8L <= limit) {
            val box = readMp4BoxHeader(data, pos.toInt()) ?: break
            val boxSize = box.size
            val headerLen = box.headerSize
            if (boxSize < headerLen.toLong()) break

            when (box.type) {
                "moov" -> {
                    val moovEnd = pos + boxSize
                    if (moovEnd <= limit) {
                        val (subs, audios) = parseMp4MoovBody(data, (pos + headerLen).toInt(), moovEnd.toInt())
                        return HeaderParseResult.Complete(
                            EmbeddedMediaTracks(
                                containerFormat = "MP4",
                                subtitleTracks = subs,
                                audioTracks = audios,
                                isVerifiedFromHeader = true,
                                detectionSource = "HEADER"
                            )
                        )
                    } else {
                        // Faststart MP4, but `moov` is larger than our initial 64 KB buffer
                        val needLen = boxSize.coerceIn(65_536L, 524_288L).toInt()
                        return HeaderParseResult.NeedRemoteRange(
                            containerFormat = "MP4",
                            fileOffset = pos,
                            length = needLen,
                            isExactTracksElement = true
                        )
                    }
                }
                "mdat" -> {
                    sawMdatBeforeMoov = true
                    if (boxSize > 8L) {
                        mdatEndOffset = pos + boxSize
                    }
                }
            }

            if (pos + boxSize > limit) break
            pos += boxSize
        }

        // Non-faststart MP4: `moov` is located right after `mdat` (near EOF)
        if (sawMdatBeforeMoov) {
            if (mdatEndOffset > 0L && (totalFileSize <= 0L || mdatEndOffset < totalFileSize)) {
                val len = if (totalFileSize > 0L) {
                    (totalFileSize - mdatEndOffset).coerceIn(16_384L, 393_216L).toInt()
                } else {
                    262_144
                }
                return HeaderParseResult.NeedRemoteRange(
                    containerFormat = "MP4",
                    fileOffset = mdatEndOffset,
                    length = len,
                    isExactTracksElement = true
                )
            } else if (totalFileSize > 262_144L) {
                return HeaderParseResult.NeedRemoteRange(
                    containerFormat = "MP4",
                    fileOffset = totalFileSize - 262_144L,
                    length = 262_144,
                    isExactTracksElement = false
                )
            }
        }

        return HeaderParseResult.Unrecognized("MP4 moov box not found")
    }

    private fun parseMp4MoovFromSlice(
        slice: ByteArray,
        containerFormat: String
    ): EmbeddedMediaTracks? {
        // Locate `moov` box anywhere inside slice
        var moovBodyStart = -1
        var moovBodyEnd = -1

        // 1) Try box-walking from offset 0
        var pos = 0
        while (pos + 8 <= slice.size) {
            val box = readMp4BoxHeader(slice, pos) ?: break
            if (box.type == "moov") {
                moovBodyStart = pos + box.headerSize
                moovBodyEnd = (pos.toLong() + box.size).coerceAtMost(slice.size.toLong()).toInt()
                break
            }
            val next = pos.toLong() + box.size
            if (next <= pos.toLong() || next >= slice.size.toLong()) break
            pos = next.toInt()
        }

        // 2) Fallback: scan for ASCII `moov` signature when reading tail window
        if (moovBodyStart < 0) {
            for (i in 4 until slice.size - 4) {
                if (slice[i] == 'm'.code.toByte() &&
                    slice[i + 1] == 'o'.code.toByte() &&
                    slice[i + 2] == 'o'.code.toByte() &&
                    slice[i + 3] == 'v'.code.toByte()
                ) {
                    val size32 = readUInt32Be(slice, i - 4)
                    if (size32 >= 16L && size32 <= 50_000_000L) {
                        moovBodyStart = i + 4
                        moovBodyEnd = ((i - 4).toLong() + size32).coerceAtMost(slice.size.toLong()).toInt()
                        break
                    }
                }
            }
        }

        if (moovBodyStart < 0 || moovBodyEnd <= moovBodyStart) return null
        val (subs, audios) = parseMp4MoovBody(slice, moovBodyStart, moovBodyEnd)
        return EmbeddedMediaTracks(
            containerFormat = containerFormat,
            subtitleTracks = subs,
            audioTracks = audios,
            isVerifiedFromHeader = true,
            detectionSource = "HEADER"
        )
    }

    private fun parseMp4MoovBody(
        data: ByteArray,
        start: Int,
        end: Int
    ): Pair<List<EmbeddedTrackInfo>, List<EmbeddedTrackInfo>> {
        val subtitles = ArrayList<EmbeddedTrackInfo>()
        val audios = ArrayList<EmbeddedTrackInfo>()
        var trackIndex = 0
        var pos = start
        while (pos + 8 <= end) {
            val box = readMp4BoxHeader(data, pos) ?: break
            val boxEnd = (pos.toLong() + box.size).coerceAtMost(end.toLong()).toInt()
            if (box.type == "trak") {
                trackIndex++
                parseMp4Trak(data, pos + box.headerSize, boxEnd, trackIndex)?.let { (kind, info) ->
                    if (kind == "sub") subtitles.add(info) else if (kind == "aud") audios.add(info)
                }
            }
            if (boxEnd <= pos) break
            pos = boxEnd
        }
        return subtitles to audios
    }

    private fun findMoovBoxHeaderInSlice(slice: ByteArray): Pair<Int, Mp4BoxHeader>? {
        var pos = 0
        while (pos + 8 <= slice.size) {
            val box = readMp4BoxHeader(slice, pos) ?: break
            if (box.type == "moov") return pos to box
            val next = pos.toLong() + box.size
            if (next <= pos.toLong() || next >= slice.size.toLong()) break
            pos = next.toInt()
        }
        for (i in 4 until slice.size - 4) {
            if (slice[i] == 'm'.code.toByte() &&
                slice[i + 1] == 'o'.code.toByte() &&
                slice[i + 2] == 'o'.code.toByte() &&
                slice[i + 3] == 'v'.code.toByte()
            ) {
                val box = readMp4BoxHeader(slice, i - 4)
                if (box != null && box.type == "moov" && box.size in 16L..64_000_000L) {
                    return (i - 4) to box
                }
            }
        }
        return null
    }

    /**
     * Partial-buffer-safe MP4 `trak` parser used by Smart `trak` Box-Skipping:
     * parses `mdia` -> `mdhd` & `hdlr` (and `stsd` when available inside the 48 KB window)
     * even when the `trak`'s `stbl`/`stsz` extends megabytes beyond `end`!
     */
    private fun parseMp4TrakPartialSafe(
        data: ByteArray,
        start: Int,
        end: Int,
        trackNum: Int
    ): Pair<String, EmbeddedTrackInfo>? {
        var pos = start
        while (pos + 8 <= end) {
            val box = readMp4BoxHeader(data, pos) ?: break
            val bodyStart = pos + box.headerSize
            val boxEnd = (pos.toLong() + box.size).coerceAtMost(end.toLong()).toInt()
            if (box.type == "mdia") {
                return parseMp4Mdia(data, bodyStart, boxEnd, trackNum)
            }
            if (boxEnd <= pos || pos.toLong() + box.size > end.toLong()) break
            pos = boxEnd
        }
        return null
    }

    private fun parseMp4Trak(
        data: ByteArray,
        start: Int,
        end: Int,
        trackNum: Int
    ): Pair<String, EmbeddedTrackInfo>? {
        var pos = start
        while (pos + 8 <= end) {
            val box = readMp4BoxHeader(data, pos) ?: break
            val boxEnd = (pos.toLong() + box.size).coerceAtMost(end.toLong()).toInt()
            if (box.type == "mdia") {
                return parseMp4Mdia(data, pos + box.headerSize, boxEnd, trackNum)
            }
            if (boxEnd <= pos) break
            pos = boxEnd
        }
        return null
    }

    private fun parseMp4Mdia(
        data: ByteArray,
        start: Int,
        end: Int,
        trackNum: Int
    ): Pair<String, EmbeddedTrackInfo>? {
        var handlerType = ""
        var handlerName: String? = null
        var langCode = "und"
        var codec4cc = ""

        var pos = start
        while (pos + 8 <= end) {
            val box = readMp4BoxHeader(data, pos) ?: break
            val bodyStart = pos + box.headerSize
            val boxEnd = (pos.toLong() + box.size).coerceAtMost(end.toLong()).toInt()

            when (box.type) {
                "mdhd" -> {
                    if (bodyStart + 22 <= boxEnd) {
                        val version = data[bodyStart].toInt() and 0xFF
                        val langOff = if (version == 1) bodyStart + 32 else bodyStart + 20
                        if (langOff + 2 <= boxEnd) {
                            val packed = ((data[langOff].toInt() and 0xFF) shl 8) or (data[langOff + 1].toInt() and 0xFF)
                            langCode = unpackMp4Language(packed)
                        }
                    }
                }
                "hdlr" -> {
                    if (bodyStart + 12 <= boxEnd) {
                        handlerType = readFourCc(data, bodyStart + 8)
                        val nameStart = bodyStart + 24
                        if (nameStart < boxEnd) {
                            val rawName = readMp4HandlerName(data, nameStart, boxEnd)
                            if (rawName.isNotBlank() &&
                                !rawName.equals("SubtitleHandler", ignoreCase = true) &&
                                !rawName.equals("SoundHandler", ignoreCase = true) &&
                                !rawName.equals("VideoHandler", ignoreCase = true)
                            ) {
                                handlerName = rawName
                            }
                        }
                    }
                }
                "minf" -> {
                    codec4cc = findMp4StsdCodec(data, bodyStart, boxEnd) ?: codec4cc
                }
            }

            if (boxEnd <= pos) break
            pos = boxEnd
        }

        val kind = when (handlerType) {
            "subt", "sbtl", "text", "clcp" -> "sub"
            "soun" -> "aud"
            else -> return null
        }

        val effectiveLang = if (langCode == "und" && !handlerName.isNullOrBlank()) {
            inferLanguageFromText(handlerName)
        } else {
            langCode
        }

        val isForced = handlerName.orEmpty().lowercase(Locale.US).let { "forced" in it || "signs" in it }
        val info = buildTrackInfo(
            rawLangCode = effectiveLang,
            trackName = handlerName,
            codec = codec4cc.uppercase(Locale.US).ifBlank { if (kind == "sub") "TX3G" else "AAC" },
            isForced = isForced,
            trackNumber = trackNum,
            isLanguageExplicit = langCode != "und",
            isSidecarFile = false
        )
        return kind to info
    }

    private fun findMp4StsdCodec(data: ByteArray, start: Int, end: Int): String? {
        var pos = start
        while (pos + 8 <= end) {
            val box = readMp4BoxHeader(data, pos) ?: break
            val bodyStart = pos + box.headerSize
            val boxEnd = (pos.toLong() + box.size).coerceAtMost(end.toLong()).toInt()
            if (box.type == "stbl") {
                return findMp4StsdCodec(data, bodyStart, boxEnd)
            }
            if (box.type == "stsd" && bodyStart + 16 <= boxEnd) {
                // version(1)+flags(3)+entryCount(4)+entrySize(4)+format(4)
                return readFourCc(data, bodyStart + 12)
            }
            if (boxEnd <= pos) break
            pos = boxEnd
        }
        return null
    }

    private fun unpackMp4Language(packed: Int): String {
        val c1 = ((packed shr 10) and 0x1F) + 0x60
        val c2 = ((packed shr 5) and 0x1F) + 0x60
        val c3 = (packed and 0x1F) + 0x60
        if (c1 in 'a'.code..'z'.code && c2 in 'a'.code..'z'.code && c3 in 'a'.code..'z'.code) {
            return String(charArrayOf(c1.toChar(), c2.toChar(), c3.toChar()))
        }
        return "und"
    }

    private fun readMp4HandlerName(data: ByteArray, start: Int, end: Int): String {
        var s = start
        var e = end
        // Handle QuickTime Pascal-style length prefix if first byte equals remaining length - 1
        val first = data[s].toInt() and 0xFF
        if (first > 0 && first == (e - s - 1)) {
            s++
        }
        while (e > s && data[e - 1] == 0.toByte()) e--
        if (e <= s) return ""
        return String(data, s, e - s, StandardCharsets.UTF_8).trim()
    }

    private data class Mp4BoxHeader(val type: String, val size: Long, val headerSize: Int)

    private fun readMp4BoxHeader(data: ByteArray, offset: Int): Mp4BoxHeader? {
        if (offset + 8 > data.size) return null
        val size32 = readUInt32Be(data, offset)
        val type = readFourCc(data, offset + 4)
        return when {
            size32 == 1L -> {
                if (offset + 16 > data.size) return null
                val size64 = readUInt64Be(data, offset + 8)
                Mp4BoxHeader(type, size64, 16)
            }
            size32 == 0L -> Mp4BoxHeader(type, (data.size - offset).toLong(), 8)
            size32 < 8L -> null
            else -> Mp4BoxHeader(type, size32, 8)
        }
    }

    private fun readFourCc(data: ByteArray, offset: Int): String {
        if (offset + 4 > data.size) return ""
        return String(data, offset, 4, StandardCharsets.ISO_8859_1)
    }

    private fun readUInt32Be(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }

    private fun readUInt64Be(data: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return v
    }

    // ==================== EBML VINT HELPERS ====================

    private data class EbmlVint(val value: Long, val nextPos: Int, val isUnknown: Boolean = false)

    private fun readEbmlId(data: ByteArray, offset: Int, limit: Int): EbmlVint? {
        if (offset >= limit) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var length = 1
        while (length <= 4 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 4 || offset + length > limit) return null
        var value = first.toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return EbmlVint(value, offset + length)
    }

    private fun readEbmlSize(data: ByteArray, offset: Int, limit: Int): EbmlVint? {
        if (offset >= limit) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var length = 1
        while (length <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 8 || offset + length > limit) return null
        val strippedFirst = first and (mask - 1)
        var value = strippedFirst.toLong()
        var allOnes = strippedFirst == (mask - 1)
        for (i in 1 until length) {
            val b = data[offset + i].toInt() and 0xFF
            if (b != 0xFF) allOnes = false
            value = (value shl 8) or b.toLong()
        }
        return EbmlVint(value, offset + length, isUnknown = allOnes)
    }

    private fun readUnsignedInt(data: ByteArray, offset: Int, length: Int): Long {
        if (length <= 0 || offset + length > data.size) return 0L
        var result = 0L
        for (i in 0 until minOf(length, 8)) {
            result = (result shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return result
    }

    private fun readEbmlFloat(data: ByteArray, offset: Int, length: Int): Double? {
        if (offset + length > data.size) return null
        return when (length) {
            4 -> java.lang.Float.intBitsToFloat(readUnsignedInt(data, offset, 4).toInt()).toDouble()
            8 -> java.lang.Double.longBitsToDouble(readUnsignedInt(data, offset, 8))
            else -> null
        }
    }

    private fun readUtf8String(data: ByteArray, offset: Int, length: Int): String {
        if (length <= 0 || offset + length > data.size) return ""
        var actualLen = length
        while (actualLen > 0 && data[offset + actualLen - 1] == 0.toByte()) actualLen--
        return String(data, offset, actualLen, StandardCharsets.UTF_8).trim()
    }

    // ==================== LANGUAGE NORMALIZATION ====================

    fun buildTrackInfo(
        rawLangCode: String,
        trackName: String? = null,
        codec: String = "",
        isForced: Boolean = false,
        trackNumber: Int? = null,
        isHearingImpaired: Boolean = false,
        isLanguageExplicit: Boolean = true,
        isSidecarFile: Boolean = false
    ): EmbeddedTrackInfo {
        val primary = rawLangCode.trim().lowercase(Locale.US).substringBefore('-').substringBefore('_')
        val normalized = normalizeToIso3(primary)
        val (arName, enName) = LANGUAGE_NAMES[normalized] ?: run {
            val fallback = normalized.uppercase(Locale.US)
            fallback to fallback
        }
        val isArabic = normalized == "ara" ||
            trackName.orEmpty().let { n ->
                n.contains("arab", ignoreCase = true) ||
                    n.contains("عرب") ||
                    n.contains("العربية")
            }
        val finalCode = if (isArabic) "ara" else normalized
        val (finalAr, finalEn) = if (isArabic) "العربية" to "Arabic" else (arName to enName)

        return EmbeddedTrackInfo(
            languageCode = finalCode,
            languageNameAr = finalAr,
            languageNameEn = finalEn,
            trackName = trackName?.takeIf { it.isNotBlank() },
            codec = codec,
            isForced = isForced,
            isArabic = isArabic,
            trackNumber = trackNumber,
            isHearingImpaired = isHearingImpaired,
            isLanguageExplicit = isLanguageExplicit,
            isSidecarFile = isSidecarFile
        )
    }

    fun inferLanguageFromText(text: String): String {
        val low = text.lowercase(Locale.US)
        return when {
            "arabic" in low || "العربية" in low || "عربي" in low || "عربية" in low ||
                Regex("""(?:^|[.\-_\s/(\[])(ara|arb|ar)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "ara"
            "english" in low || Regex("""(?:^|[.\-_\s/(\[])(eng|en)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "eng"
            "french" in low || "français" in low || Regex("""(?:^|[.\-_\s/(\[])(fre|fra|fr)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "fre"
            "spanish" in low || "español" in low || Regex("""(?:^|[.\-_\s/(\[])(spa|es)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "spa"
            "german" in low || "deutsch" in low || Regex("""(?:^|[.\-_\s/(\[])(ger|deu|de)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "ger"
            "turkish" in low || "türkçe" in low || Regex("""(?:^|[.\-_\s/(\[])(tur|tr)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "tur"
            "korean" in low || Regex("""(?:^|[.\-_\s/(\[])(kor|ko)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "kor"
            "japanese" in low || Regex("""(?:^|[.\-_\s/(\[])(jpn|ja)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "jpn"
            "italian" in low || Regex("""(?:^|[.\-_\s/(\[])(ita|it)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "ita"
            "portuguese" in low || Regex("""(?:^|[.\-_\s/(\[])(por|pt)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "por"
            "russian" in low || Regex("""(?:^|[.\-_\s/(\[])(rus|ru)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "rus"
            "chinese" in low || Regex("""(?:^|[.\-_\s/(\[])(chi|zho|zh)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "chi"
            "hindi" in low || Regex("""(?:^|[.\-_\s/(\[])(hin|hi)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "hin"
            "persian" in low || "farsi" in low || Regex("""(?:^|[.\-_\s/(\[])(per|fas|fa)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "per"
            "indonesian" in low || Regex("""(?:^|[.\-_\s/(\[])(ind|id)(?:$|[.\-_\s/)\]])""").containsMatchIn(low) -> "ind"
            else -> "und"
        }
    }

    private fun normalizeToIso3(code: String): String = when (code) {
        "ar", "ara", "arb", "arz", "ars" -> "ara"
        "en", "eng" -> "eng"
        "fr", "fra", "fre" -> "fre"
        "es", "spa" -> "spa"
        "de", "deu", "ger" -> "ger"
        "it", "ita" -> "ita"
        "pt", "por" -> "por"
        "tr", "tur" -> "tur"
        "ko", "kor" -> "kor"
        "ja", "jpn" -> "jpn"
        "zh", "zho", "chi" -> "chi"
        "ru", "rus" -> "rus"
        "hi", "hin" -> "hin"
        "fa", "fas", "per" -> "per"
        "ur", "urd" -> "urd"
        "id", "ind" -> "ind"
        "ms", "msa", "may" -> "may"
        "nl", "nld", "dut" -> "dut"
        "pl", "pol" -> "pol"
        "sv", "swe" -> "swe"
        "no", "nor", "nob", "nb" -> "nor"
        "da", "dan" -> "dan"
        "fi", "fin" -> "fin"
        "el", "ell", "gre" -> "gre"
        "cs", "ces", "cze" -> "cze"
        "hu", "hun" -> "hun"
        "ro", "ron", "rum" -> "rum"
        "uk", "ukr" -> "ukr"
        "he", "heb", "iw" -> "heb"
        "vi", "vie" -> "vie"
        "th", "tha" -> "tha"
        "bg", "bul" -> "bul"
        "hr", "hrv" -> "hrv"
        "sr", "srp" -> "srp"
        "sk", "slk", "slo" -> "slo"
        "sl", "slv" -> "slv"
        "fil", "tl", "tgl" -> "fil"
        "", "und", "unk" -> "und"
        else -> code.take(3)
    }

    private val LANGUAGE_NAMES: Map<String, Pair<String, String>> = mapOf(
        "ara" to ("العربية" to "Arabic"),
        "eng" to ("الإنجليزية" to "English"),
        "fre" to ("الفرنسية" to "French"),
        "spa" to ("الإسبانية" to "Spanish"),
        "ger" to ("الألمانية" to "German"),
        "ita" to ("الإيطالية" to "Italian"),
        "por" to ("البرتغالية" to "Portuguese"),
        "tur" to ("التركية" to "Turkish"),
        "kor" to ("الكورية" to "Korean"),
        "jpn" to ("اليابانية" to "Japanese"),
        "chi" to ("الصينية" to "Chinese"),
        "rus" to ("الروسية" to "Russian"),
        "hin" to ("الهندية" to "Hindi"),
        "per" to ("الفارسية" to "Persian"),
        "urd" to ("الأردية" to "Urdu"),
        "ind" to ("الإندونيسية" to "Indonesian"),
        "may" to ("الماليزية" to "Malay"),
        "dut" to ("الهولندية" to "Dutch"),
        "pol" to ("البولندية" to "Polish"),
        "swe" to ("السويدية" to "Swedish"),
        "nor" to ("النرويجية" to "Norwegian"),
        "dan" to ("الدنماركية" to "Danish"),
        "fin" to ("الفنلندية" to "Finnish"),
        "gre" to ("اليونانية" to "Greek"),
        "cze" to ("التشيكية" to "Czech"),
        "hun" to ("المجرية" to "Hungarian"),
        "rum" to ("الرومانية" to "Romanian"),
        "ukr" to ("الأوكرانية" to "Ukrainian"),
        "heb" to ("العبرية" to "Hebrew"),
        "vie" to ("الفيتنامية" to "Vietnamese"),
        "tha" to ("التايلاندية" to "Thai"),
        "bul" to ("البلغارية" to "Bulgarian"),
        "hrv" to ("الكرواتية" to "Croatian"),
        "srp" to ("الصربية" to "Serbian"),
        "slo" to ("السلوفاكية" to "Slovak"),
        "slv" to ("السلوفينية" to "Slovenian"),
        "fil" to ("الفلبينية" to "Filipino"),
        "und" to ("غير محددة" to "Unknown")
    )
}
