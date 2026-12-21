package com.streamer.android.data.subtitle

import android.content.Context
import android.net.Uri
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.EpisodeMatchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

private data class DownloadedSubtitlePayload(
    val bytes: ByteArray,
    val responseFileName: String?
)

class SubtitleParserEngine(
    private val okHttpClient: OkHttpClient
) {
    suspend fun fetchAndParseUrl(
        url: String,
        extraHeaders: Map<String, String> = emptyMap(),
        targetSeason: Int? = null,
        targetEpisode: Int? = null,
        videoFileName: String? = null
    ): Result<List<SubtitleCue>> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = downloadRawPayload(url, extraHeaders)
            val extracted = extractAndValidatePayload(
                payload = payload,
                sourceUrl = url,
                targetSeason = targetSeason,
                targetEpisode = targetEpisode,
                videoFileName = videoFileName
            )
            val decoded = decodeSmartArabicAware(extracted)
            val cues = parseSubtitles(decoded)
            if (cues.isEmpty()) error("No readable subtitle cues found")
            cues
        }
    }

    suspend fun loadAndParseLocalUri(
        context: Context,
        uri: Uri,
        targetSeason: Int? = null,
        targetEpisode: Int? = null,
        videoFileName: String? = null
    ): Result<List<SubtitleCue>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Could not read subtitle file")
                val extracted = extractArchiveForEpisode(
                    bytes = rawBytes,
                    targetSeason = targetSeason,
                    targetEpisode = targetEpisode,
                    videoFileName = videoFileName
                )
                val decoded = decodeSmartArabicAware(extracted)
                val cues = parseSubtitles(decoded)
                if (cues.isEmpty()) error("No readable subtitle cues in selected file")
                cues
            }
        }

    /**
     * Downloads a subtitle (including multi-episode .zip season packs, .gz archives, or Windows-1256
     * Arabic encoding), validates that it matches `(targetSeason, targetEpisode)` when provided,
     * and returns normalized UTF-8 text ready to save as a standard `.srt` file beside the video.
     */
    suspend fun fetchSubtitleAsCleanUtf8Srt(
        url: String,
        extraHeaders: Map<String, String> = emptyMap(),
        targetSeason: Int? = null,
        targetEpisode: Int? = null,
        videoFileName: String? = null
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = downloadRawPayload(url, extraHeaders)
            val extracted = extractAndValidatePayload(
                payload = payload,
                sourceUrl = url,
                targetSeason = targetSeason,
                targetEpisode = targetEpisode,
                videoFileName = videoFileName
            )
            val decoded = decodeSmartArabicAware(extracted)
            val cues = parseSubtitles(decoded)
            if (cues.isEmpty()) error("No readable subtitle cues found")
            encodeCleanUtf8SrtWithBom(cues, decoded.length)
        }
    }

    /**
     * Normalizes raw subtitle bytes (SRT, VTT, ASS, SSA — including Windows-1256 Arabic)
     * directly into clean UTF-8 BOM SRT bytes (useful for sidecar subtitles inside torrent packs).
     */
    fun normalizeSubtitleBytesToCleanUtf8Srt(rawBytes: ByteArray): Result<ByteArray> = runCatching {
        val decoded = decodeSmartArabicAware(rawBytes)
        val cues = parseSubtitles(decoded)
        if (cues.isEmpty()) error("No readable subtitle cues found")
        encodeCleanUtf8SrtWithBom(cues, decoded.length)
    }

    private fun encodeCleanUtf8SrtWithBom(cues: List<SubtitleCue>, capacityHint: Int): ByteArray {
        val srtBuilder = StringBuilder(capacityHint + 256)
        cues.forEachIndexed { idx, cue ->
            srtBuilder.append(idx + 1).append("\r\n")
            srtBuilder.append(formatSrtTimestamp(cue.startMs))
                .append(" --> ")
                .append(formatSrtTimestamp(cue.endMs))
                .append("\r\n")
            srtBuilder.append(cue.text.trim()).append("\r\n\r\n")
        }
        // Prefix UTF-8 BOM so VLC/MX/Windows players always detect Arabic UTF-8 cleanly
        return byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            srtBuilder.toString().toByteArray(Charsets.UTF_8)
    }

    private fun downloadRawPayload(url: String, extraHeaders: Map<String, String>): DownloadedSubtitlePayload {
        val reqBuilder = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            )
            .header("Accept", "*/*")
        extraHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
        }

        return okHttpClient.newCall(reqBuilder.get().build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} downloading subtitle")
            val bodyBytes = resp.body?.bytes() ?: error("Empty subtitle body")
            val dispName = parseContentDispositionFilename(resp.header("Content-Disposition"))
            DownloadedSubtitlePayload(bytes = bodyBytes, responseFileName = dispName)
        }
    }

    private fun extractAndValidatePayload(
        payload: DownloadedSubtitlePayload,
        sourceUrl: String,
        targetSeason: Int?,
        targetEpisode: Int?,
        videoFileName: String?
    ): ByteArray {
        val isZip = isZipArchive(payload.bytes)
        if (!isZip && targetEpisode != null) {
            // Validate single-file subtitle filename from Content-Disposition or URL so we NEVER
            // accept Episode 1's standalone SRT when downloading Episode 2+.
            val nameCandidates = listOfNotNull(
                payload.responseFileName,
                extractUrlFileName(sourceUrl)
            )
            for (candidateName in nameCandidates) {
                val match = EpisodeFilenameParser.evaluateEpisodeMatch(
                    text = candidateName,
                    targetSeason = targetSeason,
                    targetEpisode = targetEpisode
                )
                if (match == EpisodeMatchResult.MISMATCH) {
                    val code = EpisodeFilenameParser.formatEpisodeCode(targetSeason, targetEpisode) ?: "E$targetEpisode"
                    error("Subtitle file '$candidateName' belongs to a different episode than $code")
                }
            }
        }
        return extractArchiveForEpisode(
            bytes = payload.bytes,
            targetSeason = targetSeason,
            targetEpisode = targetEpisode,
            videoFileName = videoFileName
        )
    }

    private fun formatSrtTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }

    fun findActiveText(cues: List<SubtitleCue>, positionMs: Long, delayMs: Long): String {
        if (cues.isEmpty()) return ""
        // Positive delayMs makes subtitles appear later (we look up earlier in the cue timeline)
        val lookupMs = positionMs - delayMs
        if (lookupMs < 0L) return ""

        // Binary search for the rightmost cue with startMs <= lookupMs
        var lo = 0
        var hi = cues.lastIndex
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= lookupMs) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (idx < 0) return ""

        // Check a small window backwards in case overlapping cues exist
        val active = mutableListOf<String>()
        val scanStart = (idx - 4).coerceAtLeast(0)
        for (i in scanStart..idx) {
            val c = cues[i]
            if (lookupMs in c.startMs..c.endMs) {
                active.add(c.text)
            }
        }
        return active.joinToString("\n")
    }

    private fun isZipArchive(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
    }

    /**
     * Extracts the exact matching episode subtitle from a `.zip` (including full-season subtitle packs)
     * or `.gz` archive. When [targetEpisode] is specified, NEVER silently falls back to Episode 1 if
     * the archive contains different episodes!
     */
    internal fun extractArchiveForEpisode(
        bytes: ByteArray,
        targetSeason: Int? = null,
        targetEpisode: Int? = null,
        videoFileName: String? = null
    ): ByteArray {
        // 1) ZIP archive (PK\x03\x04 — used by SubSource, SubDL, OpenSubtitles season packs)
        if (isZipArchive(bytes)) {
            val entries = mutableListOf<Pair<String, ByteArray>>()
            var fallbackEntry: ByteArray? = null

            runCatching {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val rawName = entry.name
                            val content = zis.readBytes()
                            if (content.isNotEmpty()) {
                                if (EpisodeFilenameParser.isSubtitleFile(rawName)) {
                                    entries.add(rawName to content)
                                } else if (fallbackEntry == null && !rawName.contains("__MACOSX")) {
                                    fallbackEntry = content
                                }
                            }
                        }
                        entry = zis.nextEntry
                    }
                }
            }

            if (entries.isNotEmpty()) {
                val chosen = selectBestZipSubtitleEntry(
                    entries = entries,
                    targetSeason = targetSeason,
                    targetEpisode = targetEpisode,
                    videoFileName = videoFileName
                )
                return chosen
            }

            if (fallbackEntry != null && targetEpisode == null) {
                return fallbackEntry!!
            }
            if (targetEpisode != null) {
                val code = EpisodeFilenameParser.formatEpisodeCode(targetSeason, targetEpisode) ?: "E$targetEpisode"
                error("No matching subtitle entry found in ZIP archive for $code")
            }
        }

        // 2) GZIP stream
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return runCatching {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            }.getOrDefault(bytes)
        }
        return bytes
    }

    private fun selectBestZipSubtitleEntry(
        entries: List<Pair<String, ByteArray>>,
        targetSeason: Int?,
        targetEpisode: Int?,
        videoFileName: String?
    ): ByteArray {
        val videoTokens = tokenizeReleaseName(videoFileName)

        if (targetEpisode != null) {
            val evaluated = entries.map { (path, content) ->
                val fileName = path.substringAfterLast('/')
                val parentPath = path.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
                val match = EpisodeFilenameParser.evaluateEpisodeMatch(
                    text = fileName,
                    targetSeason = targetSeason,
                    targetEpisode = targetEpisode,
                    parentPath = parentPath
                )
                Triple(path, content, match)
            }

            // Tier 1: Exact matching episode inside the ZIP!
            val exactMatches = evaluated.filter { it.third == EpisodeMatchResult.EXACT_MATCH }
            if (exactMatches.isNotEmpty()) {
                return exactMatches
                    .maxByOrNull { (path, content, _) ->
                        scoreSubtitleCandidateFilename(path, content.size, videoTokens)
                    }!!.second
            }

            // Tier 2: Only allow an UNKNOWN single-file ZIP (e.g., an episode-specific download
            // containing one generic "arabic.srt" without SxxEyy in its name).
            // NEVER accept an archive that contains mismatched episodes (e.g. Ep 1 when we need Ep 2+)
            // or a multi-file pack where none matched our episode!
            val hasMismatch = evaluated.any { it.third == EpisodeMatchResult.MISMATCH }
            if (!hasMismatch && evaluated.size == 1 && evaluated.first().third == EpisodeMatchResult.UNKNOWN) {
                return evaluated.first().second
            }

            val code = EpisodeFilenameParser.formatEpisodeCode(targetSeason, targetEpisode) ?: "E$targetEpisode"
            error("ZIP archive (${entries.size} files) does not contain episode $code")
        }

        // Movie / non-episodic ZIP: pick highest-scoring subtitle entry
        return entries
            .maxByOrNull { (path, content) ->
                scoreSubtitleCandidateFilename(path, content.size, videoTokens)
            }!!.second
    }

    private fun scoreSubtitleCandidateFilename(
        path: String,
        sizeBytes: Int,
        videoTokens: Set<String>
    ): Int {
        val lower = path.lowercase(Locale.US)
        var score = 0
        // Prefer standard SRT slightly over VTT/ASS for clean UTF-8 export, though all parse cleanly
        if (lower.endsWith(".srt")) score += 25
        else if (lower.endsWith(".ass") || lower.endsWith(".ssa")) score += 15
        else if (lower.endsWith(".vtt")) score += 10

        // Prefer Arabic-tagged files when ZIP contains multiple languages
        if (lower.contains(".ar.") || lower.contains(".ara.") || lower.contains("arabic") || lower.contains("عرب")) {
            score += 40
        }
        // Penalize forced / commentary / signs-only tracks
        if (lower.contains("forced") || lower.contains("signs") || lower.contains("commentary")) {
            score -= 60
        }
        if (lower.contains("sdh") || lower.contains("hi.")) {
            score -= 8
        }
        // Reward release-group / source similarity with the video filename (e.g. WEB-DL, NTb, FLUX)
        if (videoTokens.isNotEmpty()) {
            val entryTokens = tokenizeReleaseName(lower)
            val overlap = entryTokens.intersect(videoTokens).size
            score += overlap * 12
        }
        // Slight preference for substantive subtitle files (> 2 KB)
        if (sizeBytes > 2_048) score += 5
        return score
    }

    private fun tokenizeReleaseName(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        val ignored = setOf(
            "mkv", "mp4", "avi", "srt", "ass", "vtt", "the", "and", "sub", "subs",
            "subtitle", "subtitles", "ar", "ara", "en", "eng", "arabic", "english"
        )
        return raw.lowercase(Locale.US)
            .split(Regex("""[^a-z0-9]+"""))
            .filter { it.length >= 3 && it !in ignored }
            .toSet()
    }

    private fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val utf8Match = Regex("""filename\*\s*=\s*UTF-8''([^;]+)""", RegexOption.IGNORE_CASE).find(header)
        if (utf8Match != null) {
            return runCatching {
                java.net.URLDecoder.decode(utf8Match.groupValues[1].trim().trim('"'), "UTF-8")
            }.getOrNull()
        }
        val plainMatch = Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE).find(header)
        return plainMatch?.groupValues?.getOrNull(1)?.trim()
    }

    private fun extractUrlFileName(url: String): String? {
        val pathPart = url.substringBefore('?').substringBefore('#')
        val lastSeg = pathPart.substringAfterLast('/', "")
        if (lastSeg.isBlank() || lastSeg.equals("download", ignoreCase = true)) return null
        return runCatching { java.net.URLDecoder.decode(lastSeg, "UTF-8") }.getOrDefault(lastSeg)
    }

    private fun decodeSmartArabicAware(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // Handle UTF-8 BOM
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        // Handle UTF-16 BOM
        if (bytes.size >= 2 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
        ) {
            return String(bytes, Charsets.UTF_16)
        }

        // Try strict UTF-8 decoding first
        val utf8Result = runCatching {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()

        if (utf8Result != null) {
            return utf8Result
        }

        // Fallback to Windows-1256 (standard legacy Arabic SRT encoding)
        return runCatching {
            String(bytes, Charset.forName("windows-1256"))
        }.getOrElse {
            String(bytes, Charsets.UTF_8)
        }
    }

    private fun parseSubtitles(raw: String): List<SubtitleCue> {
        val normalized = raw
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()

        if (normalized.contains("[Events]") && normalized.contains("Dialogue:")) {
            return parseAss(normalized)
        }
        return parseSrtOrVtt(normalized)
    }

    private fun parseSrtOrVtt(text: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        val blocks = text.split(Regex("\n\\s*\n"))
        val timeRegex = Regex(
            """(\d{1,2}:)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(\d{1,2}:)?(\d{2}):(\d{2})[.,](\d{1,3})"""
        )

        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (lines.first().startsWith("WEBVTT", ignoreCase = true) ||
                lines.first().startsWith("NOTE", ignoreCase = true)
            ) {
                continue
            }

            val timeLineIdx = lines.indexOfFirst { timeRegex.containsMatchIn(it) }
            if (timeLineIdx < 0) continue

            val match = timeRegex.find(lines[timeLineIdx]) ?: continue
            val startMs = parseTimeGroup(
                hours = match.groupValues[1],
                minutes = match.groupValues[2],
                seconds = match.groupValues[3],
                millis = match.groupValues[4]
            )
            val endMs = parseTimeGroup(
                hours = match.groupValues[5],
                minutes = match.groupValues[6],
                seconds = match.groupValues[7],
                millis = match.groupValues[8]
            )

            val contentLines = lines.drop(timeLineIdx + 1)
                .map(::cleanFormattingTags)
                .filter { it.isNotBlank() }

            if (contentLines.isNotEmpty() && endMs > startMs) {
                cues.add(
                    SubtitleCue(
                        startMs = startMs,
                        endMs = endMs,
                        text = contentLines.joinToString("\n")
                    )
                )
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseAss(text: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        val dialogueRegex = Regex("""^Dialogue:\s*[^,]*,(\d+):(\d{2}):(\d{2})\.(\d{2}),(\d+):(\d{2}):(\d{2})\.(\d{2}),[^,]*,[^,]*,[^,]*,[^,]*,[^,]*,[^,]*,(.*)$""")
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("Dialogue:")) continue
            val m = dialogueRegex.find(trimmed) ?: continue
            val startMs = parseAssTime(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val endMs = parseAssTime(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            val content = m.groupValues[9]
                .replace(Regex("""\{[^}]*\}"""), "")
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .trim()
            if (content.isNotBlank() && endMs > startMs) {
                cues.add(SubtitleCue(startMs, endMs, content))
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseTimeGroup(hours: String, minutes: String, seconds: String, millis: String): Long {
        val h = hours.removeSuffix(":").toLongOrNull() ?: 0L
        val m = minutes.toLongOrNull() ?: 0L
        val s = seconds.toLongOrNull() ?: 0L
        val msStr = millis.padEnd(3, '0').take(3)
        val ms = msStr.toLongOrNull() ?: 0L
        return ((h * 3600L) + (m * 60L) + s) * 1000L + ms
    }

    private fun parseAssTime(h: String, m: String, s: String, cs: String): Long {
        val hours = h.toLongOrNull() ?: 0L
        val mins = m.toLongOrNull() ?: 0L
        val secs = s.toLongOrNull() ?: 0L
        val centis = cs.toLongOrNull() ?: 0L
        return ((hours * 3600L) + (mins * 60L) + secs) * 1000L + (centis * 10L)
    }

    private fun cleanFormattingTags(line: String): String {
        return line
            .replace(Regex("""<[^>]+>"""), "")
            .replace(Regex("""\{\\[^}]*\}"""), "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .trim()
    }
}
