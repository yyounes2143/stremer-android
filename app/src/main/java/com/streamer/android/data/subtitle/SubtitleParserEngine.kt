package com.streamer.android.data.subtitle

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.GZIPInputStream

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

class SubtitleParserEngine(
    private val okHttpClient: OkHttpClient
) {
    suspend fun fetchAndParseUrl(url: String): Result<List<SubtitleCue>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
                .header("Accept", "*/*")
                .get()
                .build()

            val rawBytes = okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code} downloading subtitle")
                resp.body?.bytes() ?: error("Empty subtitle body")
            }

            val unzipped = maybeDecompressGzip(rawBytes)
            val decoded = decodeSmartArabicAware(unzipped)
            val cues = parseSubtitles(decoded)
            if (cues.isEmpty()) error("No readable subtitle cues found")
            cues
        }
    }

    suspend fun loadAndParseLocalUri(context: Context, uri: Uri): Result<List<SubtitleCue>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Could not read subtitle file")
                val unzipped = maybeDecompressGzip(rawBytes)
                val decoded = decodeSmartArabicAware(unzipped)
                val cues = parseSubtitles(decoded)
                if (cues.isEmpty()) error("No readable subtitle cues in selected file")
                cues
            }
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

    private fun maybeDecompressGzip(bytes: ByteArray): ByteArray {
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return runCatching {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            }.getOrDefault(bytes)
        }
        return bytes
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
