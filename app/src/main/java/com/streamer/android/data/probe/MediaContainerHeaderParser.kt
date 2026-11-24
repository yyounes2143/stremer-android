package com.streamer.android.data.probe

import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.EmbeddedTrackInfo
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Structural pure-Kotlin binary container parser for Matroska/WebM (EBML) and MP4/MOV (ISO BMFF)
 * video files, plus an instant 0ms metadata/description language extractor.
 *
 * Key guarantees:
 * 1) Properly walks EBML top-level Segment children (NEVER confuses SeekHead's SeekID=1654AE6B
 *    with the actual Tracks master element!).
 * 2) Extracts exact Tracks offset from SeekHead when Tracks appears after large Attachments/Void
 *    or at the end of an MKV file, enabling targeted 1-request Range / torrent-piece fetching.
 * 3) Properly walks MP4 top-level boxes including 64-bit largesize (>4GB files) and calculates
 *    the exact byte range of `moov` whether it's at start (faststart) or after `mdat`.
 * 4) NEVER returns a fake empty "verified" result if the Tracks/moov header was not actually parsed.
 */
object MediaContainerHeaderParser {

    data class ByteRangeRequest(
        val start: Long,
        val length: Int
    )

    data class ContainerParseOutcome(
        val tracks: EmbeddedMediaTracks? = null,
        val containerHint: String? = null,
        val durationSeconds: Double? = null,
        /** Exact byte offset + length to fetch if MKV Tracks lies outside the initial head buffer. */
        val mkvTracksRange: ByteRangeRequest? = null,
        /** Exact byte offset + length if a chained secondary MKV SeekHead lies outside head buffer. */
        val chainedSeekHeadRange: ByteRangeRequest? = null,
        /** Offset of first MKV Cluster if seen in head buffer (useful for Tier-2 `und` sniffing). */
        val firstClusterOffset: Long? = null,
        /** Exact byte offset + length to fetch if MP4 moov lies outside or is truncated in head buffer. */
        val mp4MoovRange: ByteRangeRequest? = null,
        /** True if MP4 has ftyp + mdat before moov and we should probe the tail when size is known. */
        val needsMp4TailMoov: Boolean = false
    )

    private val FLAG_TO_CODE: List<Pair<String, String>> = listOf(
        "🇸🇦" to "ara", "🇪🇬" to "ara", "🇦🇪" to "ara", "🇲🇦" to "ara", "🇩🇿" to "ara", "🇹🇳" to "ara", "🇮🇶" to "ara", "🇯🇴" to "ara", "🇱🇧" to "ara",
        "🇬🇧" to "eng", "🇺🇸" to "eng", "🇦🇺" to "eng", "🇨🇦" to "eng",
        "🇫🇷" to "fre", "🇧🇪" to "fre",
        "🇪🇸" to "spa", "🇲🇽" to "spa", "🇦🇷" to "spa",
        "🇩🇪" to "ger", "🇦🇹" to "ger",
        "🇹🇷" to "tur",
        "🇮🇹" to "ita",
        "🇵🇹" to "por", "🇧🇷" to "por",
        "🇷🇺" to "rus",
        "🇯🇵" to "jpn",
        "🇰🇷" to "kor",
        "🇨🇳" to "chi", "🇹🇼" to "chi", "🇭🇰" to "chi",
        "🇮🇳" to "hin",
        "🇮🇷" to "per",
        "🇳🇱" to "dut",
        "🇵🇱" to "pol",
        "🇸🇪" to "swe",
        "🇳🇴" to "nor",
        "🇩🇰" to "dan",
        "🇫🇮" to "fin",
        "🇬🇷" to "gre",
        "🇷🇴" to "rum",
        "🇨🇿" to "cze",
        "🇭🇺" to "hun",
        "🇺🇦" to "ukr",
        "🇻🇳" to "vie",
        "🇹🇭" to "tha",
        "🇮🇩" to "ind",
        "🇲🇾" to "may",
        "🇮🇱" to "heb"
    )

    private val LANG_NAMES_AR: Map<String, String> = mapOf(
        "ara" to "العربية",
        "eng" to "الإنجليزية",
        "fre" to "الفرنسية",
        "spa" to "الإسبانية",
        "ger" to "الألمانية",
        "tur" to "التركية",
        "ita" to "الإيطالية",
        "por" to "البرتغالية",
        "rus" to "الروسية",
        "jpn" to "اليابانية",
        "kor" to "الكورية",
        "chi" to "الصينية",
        "hin" to "الهندية",
        "per" to "الفارسية",
        "dut" to "الهولندية",
        "pol" to "البولندية",
        "swe" to "السويدية",
        "nor" to "النرويجية",
        "dan" to "الدنماركية",
        "fin" to "الفنلندية",
        "gre" to "اليونانية",
        "rum" to "الرومانية",
        "cze" to "التشيكية",
        "hun" to "المجرية",
        "ukr" to "الأوكرانية",
        "vie" to "الفيتنامية",
        "tha" to "التايلاندية",
        "ind" to "الإندونيسية",
        "may" to "الماليزية",
        "heb" to "العبرية",
        "hrv" to "الكرواتية",
        "srp" to "الصربية",
        "bul" to "البلغارية",
        "slo" to "السلوفاكية",
        "slv" to "السلوفينية",
        "fil" to "الفلبينية",
        "cat" to "الكتالونية",
        "baq" to "الباسكية",
        "glg" to "الجاليكية",
        "est" to "الإستونية",
        "lav" to "اللاتفية",
        "lit" to "الليتوانية",
        "ice" to "الأيسلندية",
        "tam" to "التاميلية",
        "tel" to "التيلجو",
        "ben" to "البنغالية",
        "urd" to "الأردية",
        "multi" to "متعدد اللغات",
        "und" to "غير محدد"
    )

    private val LANG_NAMES_EN: Map<String, String> = mapOf(
        "ara" to "Arabic",
        "eng" to "English",
        "fre" to "French",
        "spa" to "Spanish",
        "ger" to "German",
        "tur" to "Turkish",
        "ita" to "Italian",
        "por" to "Portuguese",
        "rus" to "Russian",
        "jpn" to "Japanese",
        "kor" to "Korean",
        "chi" to "Chinese",
        "hin" to "Hindi",
        "per" to "Persian",
        "dut" to "Dutch",
        "pol" to "Polish",
        "swe" to "Swedish",
        "nor" to "Norwegian",
        "dan" to "Danish",
        "fin" to "Finnish",
        "gre" to "Greek",
        "rum" to "Romanian",
        "cze" to "Czech",
        "hun" to "Hungarian",
        "ukr" to "Ukrainian",
        "vie" to "Vietnamese",
        "tha" to "Thai",
        "ind" to "Indonesian",
        "may" to "Malay",
        "heb" to "Hebrew",
        "hrv" to "Croatian",
        "srp" to "Serbian",
        "bul" to "Bulgarian",
        "slo" to "Slovak",
        "slv" to "Slovenian",
        "fil" to "Filipino",
        "cat" to "Catalan",
        "baq" to "Basque",
        "glg" to "Galician",
        "est" to "Estonian",
        "lav" to "Latvian",
        "lit" to "Lithuanian",
        "ice" to "Icelandic",
        "tam" to "Tamil",
        "tel" to "Telugu",
        "ben" to "Bengali",
        "urd" to "Urdu",
        "multi" to "Multi-Sub",
        "und" to "Unknown"
    )

    fun normalizeIsoCode(raw: String?): String {
        val cleaned = raw?.trim()?.lowercase(Locale.US)
            ?.substringBefore('-')
            ?.substringBefore('_')
            ?.takeIf { it.isNotBlank() } ?: return "und"
        return when (cleaned) {
            "ar", "ara", "arb", "arz", "ars", "ary", "arabic" -> "ara"
            "en", "eng", "english" -> "eng"
            "fr", "fre", "fra", "french" -> "fre"
            "es", "spa", "spanish", "lat", "latino" -> "spa"
            "de", "ger", "deu", "german" -> "ger"
            "tr", "tur", "turkish" -> "tur"
            "it", "ita", "italian" -> "ita"
            "pt", "por", "portuguese", "pob" -> "por"
            "ru", "rus", "russian" -> "rus"
            "ja", "jpn", "japanese" -> "jpn"
            "ko", "kor", "korean" -> "kor"
            "zh", "chi", "zho", "cmn", "yue", "chinese" -> "chi"
            "hi", "hin", "hindi" -> "hin"
            "fa", "per", "fas", "persian" -> "per"
            "nl", "dut", "nld", "dutch" -> "dut"
            "pl", "pol", "polish" -> "pol"
            "sv", "swe", "swedish" -> "swe"
            "no", "nor", "nb", "nn", "nob", "nno", "norwegian" -> "nor"
            "da", "dan", "danish" -> "dan"
            "fi", "fin", "finnish" -> "fin"
            "el", "gre", "ell", "greek" -> "gre"
            "ro", "rum", "ron", "romanian" -> "rum"
            "cs", "cze", "ces", "czech" -> "cze"
            "hu", "hun", "hungarian" -> "hun"
            "uk", "ukr", "ukrainian" -> "ukr"
            "vi", "vie", "vietnamese" -> "vie"
            "th", "tha", "thai" -> "tha"
            "id", "in", "ind", "indonesian" -> "ind"
            "ms", "may", "msa", "zsm", "malay" -> "may"
            "he", "iw", "heb", "hebrew" -> "heb"
            "hr", "hrv", "croatian" -> "hrv"
            "sr", "srp", "serbian" -> "srp"
            "bg", "bul", "bulgarian" -> "bul"
            "sk", "slo", "slk", "slovak" -> "slo"
            "sl", "slv", "slovenian" -> "slv"
            "fil", "tl", "tgl", "tagalog", "filipino" -> "fil"
            "ca", "cat", "catalan" -> "cat"
            "eu", "baq", "eus", "basque" -> "baq"
            "gl", "glg", "galician" -> "glg"
            "et", "est", "estonian" -> "est"
            "lv", "lav", "latvian" -> "lav"
            "lt", "lit", "lithuanian" -> "lit"
            "is", "ice", "isl", "icelandic" -> "ice"
            "ta", "tam", "tamil" -> "tam"
            "te", "tel", "telugu" -> "tel"
            "bn", "ben", "bengali" -> "ben"
            "ur", "urd", "urdu" -> "urd"
            "multi" -> "multi"
            else -> if (cleaned.length in 2..3 && cleaned.all { it.isLetter() }) cleaned else "und"
        }
    }

    fun displayNameAr(code: String): String = LANG_NAMES_AR[normalizeIsoCode(code)] ?: code.uppercase(Locale.US)
    fun displayNameEn(code: String): String = LANG_NAMES_EN[normalizeIsoCode(code)] ?: code.uppercase(Locale.US)

    /**
     * Layer 1 (0ms): Instantly extracts language / multi-subtitle hints from stream title,
     * Stremio description, flags, and filename without making any network requests.
     */
    fun extractHintedLanguagesFromText(
        title: String?,
        description: String?,
        filename: String?
    ): List<String> {
        val combined = listOfNotNull(title, description, filename).joinToString(" ")
        if (combined.isBlank()) return emptyList()
        val found = LinkedHashSet<String>()

        for ((flag, code) in FLAG_TO_CODE) {
            if (combined.contains(flag)) {
                found.add(code)
            }
        }

        val lower = combined.lowercase(Locale.US)

        if (Regex("""(?i)\b(arabic|ara|عربي|عربية|مترجم)\b""").containsMatchIn(combined) ||
            Regex("""(?i)\bar[\s._\-]?sub""").containsMatchIn(lower)
        ) {
            found.add("ara")
        }
        if (Regex("""(?i)\b(multi[\s._\-]?subs?|multisubs?|multi[\s._\-]?lang)\b""").containsMatchIn(lower) ||
            Regex("""(?i)\bmulti\b""").containsMatchIn(lower)
        ) {
            found.add("multi")
        }
        if (Regex("""(?i)\b(english|eng[\s._\-]?sub)\b""").containsMatchIn(lower)) found.add("eng")
        if (Regex("""(?i)\b(french|vff|vfq|truefrench)\b""").containsMatchIn(lower)) found.add("fre")
        if (Regex("""(?i)\b(spanish|espanol|castellano|latino)\b""").containsMatchIn(lower)) found.add("spa")
        if (Regex("""(?i)\b(german|deutsch)\b""").containsMatchIn(lower)) found.add("ger")
        if (Regex("""(?i)\b(turkish|turkce)\b""").containsMatchIn(lower)) found.add("tur")
        if (Regex("""(?i)\b(italian|ita)\b""").containsMatchIn(lower)) found.add("ita")
        if (Regex("""(?i)\b(portuguese|dublado|legendado)\b""").containsMatchIn(lower)) found.add("por")
        if (Regex("""(?i)\b(russian|rus)\b""").containsMatchIn(lower)) found.add("rus")
        if (Regex("""(?i)\b(japanese|jpn)\b""").containsMatchIn(lower)) found.add("jpn")
        if (Regex("""(?i)\b(korean|kor)\b""").containsMatchIn(lower)) found.add("kor")
        if (Regex("""(?i)\b(hindi)\b""").containsMatchIn(lower)) found.add("hin")

        if (found.isEmpty() && Regex("""(?i)(?:\.|\[|\s)(nf|amzn|dsnp|atvp|hmax|pcok)(?:\.|\]|\s)""").containsMatchIn(lower) &&
            ("web-dl" in lower || "webdl" in lower || "webrip" in lower)
        ) {
            found.add("multi")
        }

        return found.sortedWith(
            compareBy<String> {
                when (it) {
                    "ara" -> 0
                    "multi" -> 1
                    "eng" -> 2
                    else -> 3
                }
            }
        )
    }

    /**
     * Layer 2 (Structural Binary Container Parser):
     * Parses Matroska/WebM (EBML) or MP4/MOV (ISO BMFF) from head bytes.
     * If Tracks or moov is located further into the file, returns exact byte range to fetch!
     */
    fun parseContainerHeader(
        bytes: ByteArray,
        totalFileSize: Long = -1L,
        isTailChunk: Boolean = false
    ): ContainerParseOutcome {
        if (bytes.size < 16) return ContainerParseOutcome()

        // 1) Matroska / WebM EBML magic: 1A 45 DF A3
        if (!isTailChunk &&
            (bytes[0].toInt() and 0xFF) == 0x1A &&
            (bytes[1].toInt() and 0xFF) == 0x45 &&
            (bytes[2].toInt() and 0xFF) == 0xDF &&
            (bytes[3].toInt() and 0xFF) == 0xA3
        ) {
            return parseMatroskaFromHead(bytes, totalFileSize)
        }

        // 2) MP4 / MOV / M4V (top-level boxes: ftyp / free / wide / mdat / moov)
        val hasMp4TopBox = bytes.size >= 12 && readAscii4(bytes, 4) in MP4_TOP_BOXES
        if (hasMp4TopBox && !isTailChunk) {
            return parseMp4FromHead(bytes, totalFileSize)
        }

        // 3) Secondary chunk (either targeted MKV Tracks slice OR targeted/tail MP4 moov slice)
        if (isTailChunk) {
            val directMkv = parseStandaloneMkvTracksSlice(bytes)
            if (directMkv != null) {
                return ContainerParseOutcome(tracks = directMkv, containerHint = "MKV")
            }
            val directMp4 = parseMp4MoovAnywhere(bytes)
            if (directMp4 != null) {
                return ContainerParseOutcome(tracks = directMp4, containerHint = "MP4")
            }
            return ContainerParseOutcome()
        }

        // 4) Fallback: scan for standalone Tracks element (validating it is NOT inside SeekHead) or moov box
        val fallbackMkv = parseStandaloneMkvTracksSlice(bytes)
        if (fallbackMkv != null) {
            return ContainerParseOutcome(tracks = fallbackMkv, containerHint = "MKV")
        }
        val fallbackMp4 = parseMp4MoovAnywhere(bytes)
        if (fallbackMp4 != null) {
            return ContainerParseOutcome(tracks = fallbackMp4, containerHint = "MP4")
        }

        return ContainerParseOutcome()
    }

    /**
     * Parses a targeted byte slice fetched specifically at [mkvTracksRange] or [mp4MoovRange].
     */
    fun parseTargetedSlice(
        bytes: ByteArray,
        containerHint: String?,
        durationSeconds: Double? = null
    ): EmbeddedMediaTracks? {
        if (bytes.size < 12) return null
        val parsed = if (containerHint == "MP4") {
            parseMp4MoovAnywhere(bytes) ?: parseStandaloneMkvTracksSlice(bytes)
        } else {
            parseStandaloneMkvTracksSlice(bytes) ?: parseMp4MoovAnywhere(bytes)
        }
        return parsed?.let { t ->
            if (t.durationSeconds == null && durationSeconds != null) {
                t.copy(durationSeconds = durationSeconds)
            } else t
        }
    }

    /**
     * Tier-2 Recovery: Given parsed MKV tracks and bytes containing the first Cluster(s),
     * sniffs actual dialogue lines for any text subtitle track that was tagged `und` or
     * defaulted implicitly to `eng` without an explicit language tag.
     */
    fun enrichUndeterminedTracksWithClusterSample(
        tracks: EmbeddedMediaTracks,
        clusterBytes: ByteArray
    ): EmbeddedMediaTracks {
        if (clusterBytes.size < 64 || tracks.subtitleTracks.isEmpty()) return tracks
        val textCodecs = setOf("SRT", "ASS", "VTT", "")
        val candidates = tracks.subtitleTracks.filter { sub ->
            sub.trackNumber != null &&
                sub.codec.uppercase(Locale.US) in textCodecs &&
                (sub.languageCode == "und" || (!sub.isLanguageExplicit && sub.languageCode == "eng"))
        }
        if (candidates.isEmpty()) return tracks

        val targetNums = candidates.mapNotNull { it.trackNumber }.toSet()
        val samples = SubtitleContentLanguageSniffer.extractMkvClusterDialogueSamples(clusterBytes, targetNums)
        if (samples.isEmpty()) return tracks

        var changed = false
        val updatedSubs = tracks.subtitleTracks.map { sub ->
            val tNum = sub.trackNumber
            val sample = if (tNum != null) samples[tNum] else null
            val sniffed = sample?.let { SubtitleContentLanguageSniffer.detectLanguageFromText(it) }
            if (sniffed != null && sniffed.confidence >= 0.62f && sniffed.languageCode != sub.languageCode) {
                changed = true
                val norm = normalizeIsoCode(sniffed.languageCode)
                val isAr = norm == "ara"
                sub.copy(
                    languageCode = norm,
                    languageNameAr = displayNameAr(norm),
                    languageNameEn = displayNameEn(norm),
                    isArabic = isAr,
                    isLanguageExplicit = true,
                    inferredByContent = true
                )
            } else {
                sub
            }
        }

        return if (changed) {
            tracks.copy(
                subtitleTracks = sortSubtitleTracks(updatedSubs),
                detectionSource = "CONTENT_SNIFF"
            )
        } else tracks
    }

    /**
     * Tier-0B Sidecar Subtitle Parser: Converts a sidecar `.srt`/`.ass`/`.vtt` file found inside
     * a torrent's `TorrentInfo` file tree into a verified [EmbeddedTrackInfo] with 0 video bytes downloaded!
     */
    fun extractSidecarSubtitleTrack(relativePath: String): EmbeddedTrackInfo? {
        val ext = relativePath.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext !in setOf("srt", "ass", "ssa", "vtt", "sub", "idx")) return null
        val fileName = relativePath.substringAfterLast('/').substringAfterLast('\\')
        val lower = relativePath.lowercase(Locale.US)

        // Check language tokens right before extension or in folder/filename (e.g. ".ar.srt", "Arabic.srt", "Subs/Arabic/")
        val stem = fileName.substringBeforeLast('.')
        val tailToken = stem.substringAfterLast('.', "").takeIf { it.length in 2..6 }
        val inferred = tailToken?.let { normalizeIsoCode(it).takeIf { c -> c != "und" } }
            ?: inferLanguageFromTrackName(relativePath)
            ?: when {
                Regex("""(?i)(?:^|[\s._\-\[\(])(ar|ara|arb|arabic|عربي|عربية)(?:$|[\s._\-\]\)])""").containsMatchIn(lower) -> "ara"
                Regex("""(?i)(?:^|[\s._\-\[\(])(en|eng|english)(?:$|[\s._\-\]\)])""").containsMatchIn(lower) -> "eng"
                Regex("""(?i)(?:^|[\s._\-\[\(])(fr|fre|fra|french)(?:$|[\s._\-\]\)])""").containsMatchIn(lower) -> "fre"
                Regex("""(?i)(?:^|[\s._\-\[\(])(es|spa|spanish)(?:$|[\s._\-\]\)])""").containsMatchIn(lower) -> "spa"
                Regex("""(?i)(?:^|[\s._\-\[\(])(tr|tur|turkish)(?:$|[\s._\-\]\)])""").containsMatchIn(lower) -> "tur"
                else -> "und"
            }

        val isArabic = inferred == "ara"
        val isForced = "forced" in lower || "signs" in lower
        val isSdh = "sdh" in lower || "hi." in lower || ".hi" in lower || "hearing" in lower
        return EmbeddedTrackInfo(
            languageCode = inferred,
            languageNameAr = displayNameAr(inferred),
            languageNameEn = displayNameEn(inferred),
            trackName = fileName,
            codec = ext.uppercase(Locale.US),
            isForced = isForced,
            isArabic = isArabic,
            isHearingImpaired = isSdh,
            isLanguageExplicit = inferred != "und",
            isSidecarFile = true
        )
    }

    // ==================== MATROSKA / EBML STRUCTURAL PARSER ====================

    private fun parseMatroskaFromHead(data: ByteArray, totalFileSize: Long): ContainerParseOutcome {
        var pos = 0

        // Step 1: Parse EBML header (0x1A45DFA3) and skip past it
        val (ebmlId, ebmlIdLen) = readEbmlElementId(data, pos) ?: return ContainerParseOutcome(containerHint = "MKV")
        if (ebmlId != 0x1A45DFA3L) return ContainerParseOutcome(containerHint = "MKV")
        pos += ebmlIdLen
        val (ebmlSize, ebmlSzLen) = readEbmlDataSize(data, pos) ?: return ContainerParseOutcome(containerHint = "MKV")
        if (ebmlSize < 0L) return ContainerParseOutcome(containerHint = "MKV")
        pos += ebmlSzLen
        val nextAfterEbml = pos.toLong() + ebmlSize
        if (nextAfterEbml >= data.size) {
            return ContainerParseOutcome(
                containerHint = "MKV",
                mkvTracksRange = ByteRangeRequest(nextAfterEbml, 512 * 1024)
            )
        }
        pos = nextAfterEbml.toInt()

        // Step 2: Locate Segment master element (0x18538067)
        var segmentDataStart = -1L
        while (pos < data.size - 4) {
            val (id, idLen) = readEbmlElementId(data, pos) ?: break
            pos += idLen
            val (sz, szLen) = readEbmlDataSize(data, pos) ?: break
            pos += szLen
            if (id == 0x18538067L) {
                segmentDataStart = pos.toLong()
                break
            }
            if (sz < 0L) break
            val skipTo = pos.toLong() + sz
            if (skipTo >= data.size || skipTo <= pos) break
            pos = skipTo.toInt()
        }
        if (segmentDataStart < 0L) return ContainerParseOutcome(containerHint = "MKV")

        // Step 3: Walk Segment top-level children structurally!
        // Supports Chained SeekHead (depth 2, cycle-checked), Segment Info (Duration), Tracks, and Cluster offset.
        var seekHeadTracksAbsOffset: Long? = null
        var chainedSeekHeadAbsOffset: Long? = null
        var durationSeconds: Double? = null
        var firstClusterOffset: Long? = null
        val visitedSeekHeads = HashSet<Long>()
        var posLong = segmentDataStart

        while (posLong < data.size - 4) {
            val p = posLong.toInt()
            val (elemId, idLen) = readEbmlElementId(data, p) ?: break
            val sizePos = p + idLen
            val (elemSize, szLen) = readEbmlDataSize(data, sizePos) ?: break
            val payloadStart = (sizePos + szLen).toLong()

            when (elemId) {
                0x114D9B74L -> { // SeekHead (recursive depth 2 with cycle guard)
                    if (elemSize > 0L && visitedSeekHeads.add(posLong)) {
                        val shEnd = minOf(data.size.toLong(), payloadStart + elemSize).toInt()
                        val shRes = parseSeekHeadPositions(data, payloadStart.toInt(), shEnd)
                        if (shRes.tracksRelOffset != null && seekHeadTracksAbsOffset == null) {
                            seekHeadTracksAbsOffset = segmentDataStart + shRes.tracksRelOffset
                        }
                        val nextShRel = shRes.secondarySeekHeadRelOffset
                        if (nextShRel != null && seekHeadTracksAbsOffset == null) {
                            val nextShAbs = segmentDataStart + nextShRel
                            if (visitedSeekHeads.add(nextShAbs)) {
                                if (nextShAbs >= 0L && nextShAbs < data.size - 8) {
                                    val (sId, sIdLen) = readEbmlElementId(data, nextShAbs.toInt()) ?: (0L to 0)
                                    val (sSz, sSzLen) = readEbmlDataSize(data, nextShAbs.toInt() + sIdLen) ?: (-1L to 0)
                                    if (sId == 0x114D9B74L && sSz > 0L) {
                                        val sPayload = nextShAbs.toInt() + sIdLen + sSzLen
                                        val sEnd = minOf(data.size.toLong(), sPayload.toLong() + sSz).toInt()
                                        val depth2 = parseSeekHeadPositions(data, sPayload, sEnd)
                                        if (depth2.tracksRelOffset != null) {
                                            seekHeadTracksAbsOffset = segmentDataStart + depth2.tracksRelOffset
                                        }
                                    }
                                } else {
                                    chainedSeekHeadAbsOffset = nextShAbs
                                }
                            }
                        }
                    }
                }

                0x1549A966L -> { // Segment Info (TimestampScale + Duration for exact required bitrate!)
                    if (elemSize > 0L) {
                        val infoEnd = minOf(data.size.toLong(), payloadStart + elemSize).toInt()
                        durationSeconds = parseMkvSegmentInfoDuration(data, payloadStart.toInt(), infoEnd) ?: durationSeconds
                    }
                }

                0x1654AE6BL -> { // REAL Tracks master element!
                    val neededEnd = if (elemSize >= 0L) payloadStart + elemSize else data.size.toLong()
                    if (elemSize > 0L && neededEnd > data.size.toLong()) {
                        val fetchLen = (elemSize + idLen + szLen + 4096L).coerceIn(64 * 1024L, 2 * 1024 * 1024L).toInt()
                        val partial = parseTracksPayload(data, payloadStart.toInt(), data.size)
                        if (partial != null && partial.totalEntriesParsed > 0 && (data.size - payloadStart) > 4096) {
                            return ContainerParseOutcome(
                                tracks = partial.toEmbeddedTracks(durationSeconds),
                                containerHint = "MKV",
                                durationSeconds = durationSeconds,
                                mkvTracksRange = ByteRangeRequest(posLong, fetchLen),
                                firstClusterOffset = firstClusterOffset
                            )
                        }
                        return ContainerParseOutcome(
                            containerHint = "MKV",
                            durationSeconds = durationSeconds,
                            mkvTracksRange = ByteRangeRequest(posLong, fetchLen)
                        )
                    }

                    val tracksEnd = if (elemSize < 0L) data.size else minOf(data.size.toLong(), neededEnd).toInt()
                    val parsed = parseTracksPayload(data, payloadStart.toInt(), tracksEnd)
                    if (parsed != null && parsed.totalEntriesParsed > 0) {
                        var embedded = parsed.toEmbeddedTracks(durationSeconds)
                        // If a Cluster is also present in our head buffer, immediately attempt Tier-2 `und` sniffing!
                        if (tracksEnd < data.size - 128) {
                            embedded = enrichUndeterminedTracksWithClusterSample(embedded, data.copyOfRange(tracksEnd, data.size))
                        }
                        return ContainerParseOutcome(
                            tracks = embedded,
                            containerHint = "MKV",
                            durationSeconds = durationSeconds,
                            firstClusterOffset = firstClusterOffset ?: tracksEnd.toLong()
                        )
                    }
                }

                0x1F43B675L -> { // Cluster (actual video/subtitle frames reached!)
                    if (firstClusterOffset == null) firstClusterOffset = posLong
                    break
                }
            }

            if (elemSize < 0L) break
            val nextPosLong = payloadStart + elemSize
            if (nextPosLong <= posLong) break
            if (nextPosLong >= data.size.toLong()) {
                val targetStart = seekHeadTracksAbsOffset ?: nextPosLong
                val clampedStart = if (totalFileSize > 0L) targetStart.coerceIn(0L, (totalFileSize - 1024L).coerceAtLeast(0L)) else targetStart
                val chainedReq = chainedSeekHeadAbsOffset?.let { off ->
                    val safeOff = if (totalFileSize > 0L) off.coerceIn(0L, (totalFileSize - 1024L).coerceAtLeast(0L)) else off
                    ByteRangeRequest(safeOff, 64 * 1024)
                }
                return ContainerParseOutcome(
                    containerHint = "MKV",
                    durationSeconds = durationSeconds,
                    mkvTracksRange = ByteRangeRequest(clampedStart, 384 * 1024),
                    chainedSeekHeadRange = chainedReq
                )
            }
            posLong = nextPosLong
        }

        // If SeekHead pointed directly to Tracks offset inside our buffer or outside our buffer:
        if (seekHeadTracksAbsOffset != null) {
            if (seekHeadTracksAbsOffset >= 0L && seekHeadTracksAbsOffset < data.size - 8) {
                val parsedAtSeek = parseTracksElementAt(data, seekHeadTracksAbsOffset.toInt(), durationSeconds)
                if (parsedAtSeek != null) {
                    val enriched = enrichUndeterminedTracksWithClusterSample(parsedAtSeek, data)
                    return ContainerParseOutcome(
                        tracks = enriched,
                        containerHint = "MKV",
                        durationSeconds = durationSeconds,
                        firstClusterOffset = firstClusterOffset
                    )
                }
            }
            val safeOffset = if (totalFileSize > 0L) {
                seekHeadTracksAbsOffset.coerceIn(0L, (totalFileSize - 1024L).coerceAtLeast(0L))
            } else seekHeadTracksAbsOffset
            return ContainerParseOutcome(
                containerHint = "MKV",
                durationSeconds = durationSeconds,
                mkvTracksRange = ByteRangeRequest(safeOffset, 384 * 1024),
                firstClusterOffset = firstClusterOffset
            )
        }

        val scanned = parseStandaloneMkvTracksSlice(data, durationSeconds)
        if (scanned != null) {
            val enriched = enrichUndeterminedTracksWithClusterSample(scanned, data)
            return ContainerParseOutcome(
                tracks = enriched,
                containerHint = "MKV",
                durationSeconds = durationSeconds,
                firstClusterOffset = firstClusterOffset
            )
        }

        val chainedReq = chainedSeekHeadAbsOffset?.let { off ->
            val safeOff = if (totalFileSize > 0L) off.coerceIn(0L, (totalFileSize - 1024L).coerceAtLeast(0L)) else off
            ByteRangeRequest(safeOff, 64 * 1024)
        }
        return ContainerParseOutcome(
            containerHint = "MKV",
            durationSeconds = durationSeconds,
            chainedSeekHeadRange = chainedReq,
            firstClusterOffset = firstClusterOffset
        )
    }

    private data class SeekHeadTargets(
        val tracksRelOffset: Long? = null,
        val secondarySeekHeadRelOffset: Long? = null
    )

    /**
     * Parses Matroska SeekHead (0x114D9B74) children to find SeekPosition (relative to Segment payload)
     * for Tracks (0x1654AE6B) AND any chained secondary SeekHead (0x114D9B74).
     */
    private fun parseSeekHeadPositions(data: ByteArray, start: Int, end: Int): SeekHeadTargets {
        var pos = start
        var tracksRel: Long? = null
        var secondSeekHeadRel: Long? = null
        while (pos < end - 3) {
            val (id, idLen) = readEbmlElementId(data, pos) ?: break
            pos += idLen
            val (sz, szLen) = readEbmlDataSize(data, pos) ?: break
            pos += szLen
            if (sz < 0L) break
            val elemEnd = minOf(end.toLong(), pos.toLong() + sz).toInt()

            if (id == 0x4DBBL) { // Seek entry
                var sPos = pos
                var seekIdValue: Long? = null
                var seekPositionValue: Long? = null
                while (sPos < elemEnd - 2) {
                    val (childId, cIdLen) = readEbmlElementId(data, sPos) ?: break
                    sPos += cIdLen
                    val (cSz, cSzLen) = readEbmlDataSize(data, sPos) ?: break
                    sPos += cSzLen
                    if (cSz < 0L) break
                    val cEnd = minOf(elemEnd.toLong(), sPos.toLong() + cSz).toInt()
                    val len = (cEnd - sPos).coerceAtLeast(0)
                    when (childId) {
                        0x53ABL -> seekIdValue = readUnsignedInt(data, sPos, len)
                        0x53ACL -> seekPositionValue = readUnsignedInt(data, sPos, len)
                    }
                    if (cEnd < sPos) break
                    sPos = cEnd
                }
                if (seekIdValue == 0x1654AE6BL && seekPositionValue != null && tracksRel == null) {
                    tracksRel = seekPositionValue
                } else if (seekIdValue == 0x114D9B74L && seekPositionValue != null && secondSeekHeadRel == null) {
                    secondSeekHeadRel = seekPositionValue
                }
            }

            if (elemEnd < pos) break
            pos = elemEnd
        }
        return SeekHeadTargets(tracksRel, secondSeekHeadRel)
    }

    /**
     * Parses Matroska Info (0x1549A966) to extract TimestampScale (0x2AD7B1, default 1,000,000 ns)
     * and Duration (0x4489, IEEE-754 float32 or float64) -> duration in seconds.
     */
    private fun parseMkvSegmentInfoDuration(data: ByteArray, start: Int, end: Int): Double? {
        var pos = start
        var timestampScale = 1_000_000L
        var rawDuration: Double? = null

        while (pos < end - 2) {
            val (id, idLen) = readEbmlElementId(data, pos) ?: break
            pos += idLen
            val (sz, szLen) = readEbmlDataSize(data, pos) ?: break
            pos += szLen
            if (sz < 0L) break
            val elemEnd = minOf(end.toLong(), pos.toLong() + sz).toInt()
            val len = (elemEnd - pos).coerceAtLeast(0)

            when (id) {
                0x2AD7B1L -> {
                    val v = readUnsignedInt(data, pos, len)
                    if (v > 0L) timestampScale = v
                }
                0x4489L -> {
                    rawDuration = when (len) {
                        4 -> java.lang.Float.intBitsToFloat(readBigEndianUInt32(data, pos).toInt()).toDouble()
                        8 -> java.lang.Double.longBitsToDouble(readBigEndianUInt64(data, pos))
                        else -> null
                    }
                }
            }
            if (elemEnd < pos) break
            pos = elemEnd
        }

        val dur = rawDuration ?: return null
        val seconds = (dur * timestampScale.toDouble()) / 1_000_000_000.0
        return seconds.takeIf { it.isFinite() && it in 10.0..86_400.0 }
    }

    /**
     * Scans a byte buffer for EVERY occurrence of 16 54 AE 6B (skipping SeekID occurrences inside SeekHead!)
     * and parses the first genuine Tracks master element containing at least 1 valid TrackEntry.
     */
    private fun parseStandaloneMkvTracksSlice(
        data: ByteArray,
        durationSeconds: Double? = null
    ): EmbeddedMediaTracks? {
        val pattern = byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B)
        var searchFrom = 0
        while (searchFrom <= data.size - 8) {
            val idx = findBytesPattern(data, pattern, searchFrom)
            if (idx < 0) break

            // Guard against SeekID (53 AB 84 [16 54 AE 6B])!
            val precededBySeekId = idx >= 3 &&
                (data[idx - 3].toInt() and 0xFF) == 0x53 &&
                (data[idx - 2].toInt() and 0xFF) == 0xAB
            if (!precededBySeekId) {
                val parsed = parseTracksElementAt(data, idx, durationSeconds)
                if (parsed != null) return parsed
            }

            searchFrom = idx + 4
        }
        return null
    }

    private fun parseTracksElementAt(
        data: ByteArray,
        tracksStart: Int,
        durationSeconds: Double? = null
    ): EmbeddedMediaTracks? {
        if (tracksStart < 0 || tracksStart + 6 >= data.size) return null
        val (elemId, idLen) = readEbmlElementId(data, tracksStart) ?: return null
        if (elemId != 0x1654AE6BL) return null
        val sizePos = tracksStart + idLen
        val (tracksPayloadSize, sizeLen) = readEbmlDataSize(data, sizePos) ?: return null
        val contentStart = sizePos + sizeLen
        if (contentStart >= data.size) return null

        val contentEnd = if (tracksPayloadSize < 0L) {
            data.size
        } else {
            if (tracksPayloadSize < 4L || tracksPayloadSize > 16L * 1024L * 1024L) return null
            minOf(data.size.toLong(), contentStart.toLong() + tracksPayloadSize).toInt()
        }

        val parsed = parseTracksPayload(data, contentStart, contentEnd) ?: return null
        return if (parsed.totalEntriesParsed > 0) parsed.toEmbeddedTracks(durationSeconds) else null
    }

    private data class ParsedMkvTracks(
        val totalEntriesParsed: Int,
        val subtitleTracks: List<EmbeddedTrackInfo>,
        val audioTracks: List<EmbeddedTrackInfo>
    ) {
        fun toEmbeddedTracks(durationSeconds: Double? = null): EmbeddedMediaTracks = EmbeddedMediaTracks(
            containerFormat = "MKV",
            subtitleTracks = sortSubtitleTracks(subtitleTracks),
            audioTracks = deduplicateAudioTracks(audioTracks),
            isVerifiedFromHeader = true,
            durationSeconds = durationSeconds,
            detectionSource = "HEADER"
        )
    }

    private fun parseTracksPayload(data: ByteArray, contentStart: Int, contentEnd: Int): ParsedMkvTracks? {
        val subtitleTracks = mutableListOf<EmbeddedTrackInfo>()
        val audioTracks = mutableListOf<EmbeddedTrackInfo>()
        var totalEntries = 0

        var pos = contentStart
        while (pos < contentEnd - 2) {
            val (elemId, idLen) = readEbmlElementId(data, pos) ?: break
            pos += idLen
            val (elemSize, szLen) = readEbmlDataSize(data, pos) ?: break
            pos += szLen

            val elemEnd = if (elemSize < 0L) {
                contentEnd
            } else {
                minOf(contentEnd.toLong(), pos.toLong() + elemSize).toInt()
            }

            // TrackEntry = 0xAE
            if (elemId == 0xAEL && elemEnd > pos) {
                val parsed = parseMkvTrackEntry(data, pos, elemEnd)
                if (parsed != null) {
                    totalEntries++
                    val (trackType, info) = parsed
                    if (info != null) {
                        when (trackType) {
                            0x11 -> subtitleTracks.add(info)
                            0x02 -> audioTracks.add(info)
                        }
                    }
                }
            }

            if (elemEnd < pos) break
            pos = elemEnd
        }

        return if (totalEntries > 0) {
            ParsedMkvTracks(totalEntries, subtitleTracks, audioTracks)
        } else null
    }

    /**
     * Returns (trackType, EmbeddedTrackInfo?) where info is null for valid Video tracks (trackType == 1)
     * so we still count them toward `totalEntries` to confirm we genuinely parsed the Tracks container!
     */
    private fun parseMkvTrackEntry(data: ByteArray, start: Int, end: Int): Pair<Int, EmbeddedTrackInfo?>? {
        var pos = start
        var trackNumber: Int? = null
        var trackType = -1
        var flagEnabled = true // Matroska RFC 9559 default = 1
        var languageIso: String? = null
        var languageBcp47: String? = null
        var trackName: String? = null
        var codecId: String? = null
        var isForced = false
        var isHearingImpaired = false

        while (pos < end - 1) {
            val (id, idLen) = readEbmlElementId(data, pos) ?: break
            pos += idLen
            val (size, szLen) = readEbmlDataSize(data, pos) ?: break
            pos += szLen
            if (size < 0L) break
            val elemEnd = minOf(end.toLong(), pos.toLong() + size).toInt()
            val len = (elemEnd - pos).coerceAtLeast(0)

            when (id) {
                0xD7L -> trackNumber = readUnsignedInt(data, pos, len).toInt()
                0x83L -> trackType = readUnsignedInt(data, pos, len).toInt() // 1=Video, 2=Audio, 17(0x11)=Subtitle
                0xB9L -> flagEnabled = readUnsignedInt(data, pos, len) != 0L // Exclude disabled tracks!
                0x22B59CL -> languageIso = readUtf8String(data, pos, len)
                0x22B59DL -> languageBcp47 = readUtf8String(data, pos, len)
                0x536EL -> trackName = readUtf8String(data, pos, len)
                0x86L -> codecId = readUtf8String(data, pos, len)
                0x55AAL -> isForced = readUnsignedInt(data, pos, len) != 0L
                0x55ABL -> isHearingImpaired = readUnsignedInt(data, pos, len) != 0L
            }

            if (elemEnd < pos) break
            pos = elemEnd
        }

        val effectiveType = when {
            trackType in setOf(0x01, 0x02, 0x11) -> trackType
            codecId?.startsWith("S_", ignoreCase = true) == true -> 0x11
            codecId?.startsWith("A_", ignoreCase = true) == true -> 0x02
            codecId?.startsWith("V_", ignoreCase = true) == true -> 0x01
            else -> return null
        }

        if (effectiveType == 0x01) {
            return 0x01 to null // Valid video track — proves Tracks element is genuine!
        }

        // RFC 9559: Disabled tracks must not be advertised as available subtitles
        if (!flagEnabled) {
            return effectiveType to null
        }

        // Priority: explicit BCP-47 -> explicit ISO 639-2 -> TrackName inference -> implicit Matroska "eng"
        val explicitBcp = languageBcp47?.takeIf { it.isNotBlank() && !it.equals("und", true) }
        val explicitIso = languageIso?.takeIf { it.isNotBlank() && !it.equals("und", true) }
        val inferredFromName = inferLanguageFromTrackName(trackName)
        val isExplicit = explicitBcp != null || explicitIso != null || inferredFromName != null

        val rawLang = explicitBcp
            ?: explicitIso
            ?: inferredFromName
            ?: languageBcp47?.takeIf { it.isNotBlank() }
            ?: languageIso?.takeIf { it.isNotBlank() }
            ?: "eng"

        val code = normalizeIsoCode(rawLang)
        val prettyCodec = formatMkvCodec(codecId)
        val cleanName = trackName?.trim()?.takeIf { it.isNotBlank() }

        val isArabic = code == "ara" ||
            (cleanName?.contains("arab", ignoreCase = true) == true) ||
            (cleanName?.contains("عرب") == true)

        val finalCode = if (isArabic) "ara" else code
        val lowerName = cleanName?.lowercase(Locale.US).orEmpty()
        val forcedFinal = isForced ||
            "forced" in lowerName ||
            "signs" in lowerName ||
            "مُجبر" in lowerName ||
            "إجبار" in lowerName
        val sdhFinal = isHearingImpaired ||
            Regex("""\b(sdh|cc|hearing|deaf)\b""").containsMatchIn(lowerName)

        val info = EmbeddedTrackInfo(
            languageCode = finalCode,
            languageNameAr = displayNameAr(finalCode),
            languageNameEn = displayNameEn(finalCode),
            trackName = cleanName,
            codec = prettyCodec,
            isForced = forcedFinal,
            isArabic = isArabic,
            trackNumber = trackNumber,
            isHearingImpaired = sdhFinal,
            isLanguageExplicit = isExplicit
        )

        return effectiveType to info
    }

    private fun readEbmlElementId(data: ByteArray, offset: Int): Pair<Long, Int>? {
        if (offset < 0 || offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var length = 1
        while (length <= 4 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 4 || offset + length > data.size) return null
        var value = 0L
        for (i in 0 until length) {
            value = (value shl 8) or (data[offset + i].toInt() and 0xFF).toLong()
        }
        return value to length
    }

    private fun readEbmlDataSize(data: ByteArray, offset: Int): Pair<Long, Int>? {
        if (offset < 0 || offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var length = 1
        while (length <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 8 || offset + length > data.size) return null
        var value = (first and (mask - 1)).toLong()
        var allOnes = (first and (mask - 1)) == (mask - 1)
        for (i in 1 until length) {
            val b = data[offset + i].toInt() and 0xFF
            value = (value shl 8) or b.toLong()
            if (b != 0xFF) allOnes = false
        }
        return (if (allOnes) -1L else value) to length
    }

    private fun readUnsignedInt(data: ByteArray, offset: Int, length: Int): Long {
        var result = 0L
        val safeLen = length.coerceIn(0, 8)
        for (i in 0 until safeLen) {
            if (offset + i >= data.size) break
            result = (result shl 8) or (data[offset + i].toInt() and 0xFF).toLong()
        }
        return result
    }

    private fun readUtf8String(data: ByteArray, offset: Int, length: Int): String {
        if (length <= 0 || offset >= data.size) return ""
        val safeLen = minOf(length, data.size - offset)
        return String(data, offset, safeLen, StandardCharsets.UTF_8).trimEnd('\u0000').trim()
    }

    private fun formatMkvCodec(codecId: String?): String {
        val c = codecId?.uppercase(Locale.US).orEmpty()
        return when {
            "UTF8" in c || "SRT" in c -> "SRT"
            "ASS" in c || "SSA" in c -> "ASS"
            "PGS" in c -> "PGS"
            "VOBSUB" in c -> "VobSub"
            "WEBVTT" in c -> "VTT"
            "DVBSUB" in c -> "DVB"
            "EAC3" in c -> "DD+"
            "AC3" in c -> "AC3"
            "TRUEHD" in c -> "TrueHD"
            "DTS" in c -> "DTS"
            "AAC" in c -> "AAC"
            "OPUS" in c -> "Opus"
            "FLAC" in c -> "FLAC"
            else -> codecId?.substringAfter('/')?.take(8).orEmpty()
        }
    }

    // ==================== MP4 / ISO BMFF STRUCTURAL PARSER ====================

    private val MP4_TOP_BOXES = setOf("ftyp", "free", "wide", "skip", "mdat", "moov", "uuid", "meta", "pdin")

    private fun parseMp4FromHead(data: ByteArray, totalFileSize: Long): ContainerParseOutcome {
        var pos = 0L
        var sawMdatBeforeMoov = false
        var mdatEndOffset: Long? = null

        while (pos + 8L <= data.size.toLong()) {
            val p = pos.toInt()
            val rawSize = readBigEndianUInt32(data, p)
            val boxType = readAscii4(data, p + 4)
            var headerLen = 8L
            val boxSize: Long = when (rawSize) {
                0L -> if (totalFileSize > pos) totalFileSize - pos else data.size.toLong() - pos
                1L -> {
                    // 64-bit largesize box (essential for >4 GB MP4 files!)
                    if (p + 16 > data.size) break
                    headerLen = 16L
                    readBigEndianUInt64(data, p + 8)
                }
                else -> rawSize
            }
            if (boxSize < headerLen) break

            val boxEnd = pos + boxSize
            when (boxType) {
                "moov" -> {
                    if (boxEnd <= data.size.toLong()) {
                        val parsed = parseMp4MoovContent(data, (pos + headerLen).toInt(), boxEnd.toInt())
                        if (parsed != null) {
                            return ContainerParseOutcome(tracks = parsed, containerHint = "MP4")
                        }
                    } else {
                        // moov starts in head buffer, but is larger than our initial chunk!
                        val clampedLen = boxSize.coerceIn(64 * 1024L, 3 * 1024 * 1024L).toInt()
                        return ContainerParseOutcome(
                            containerHint = "MP4",
                            mp4MoovRange = ByteRangeRequest(pos, clampedLen)
                        )
                    }
                }
                "mdat" -> {
                    sawMdatBeforeMoov = true
                    if (boxEnd > data.size.toLong()) {
                        mdatEndOffset = boxEnd
                        break
                    }
                }
            }

            if (boxEnd <= pos || boxEnd >= data.size.toLong()) {
                if (boxEnd > data.size.toLong() && (totalFileSize <= 0L || boxEnd < totalFileSize)) {
                    mdatEndOffset = mdatEndOffset ?: boxEnd
                }
                break
            }
            pos = boxEnd
        }

        // If we know the exact offset right after mdat where moov lives, request that exact slice!
        if (mdatEndOffset != null && (totalFileSize <= 0L || mdatEndOffset < totalFileSize)) {
            val remaining = if (totalFileSize > mdatEndOffset) {
                (totalFileSize - mdatEndOffset).coerceIn(64 * 1024L, 3 * 1024 * 1024L).toInt()
            } else {
                2 * 1024 * 1024
            }
            return ContainerParseOutcome(
                containerHint = "MP4",
                mp4MoovRange = ByteRangeRequest(mdatEndOffset, remaining),
                needsMp4TailMoov = true
            )
        }

        return ContainerParseOutcome(
            containerHint = "MP4",
            needsMp4TailMoov = sawMdatBeforeMoov || true
        )
    }

    private fun parseMp4MoovAnywhere(data: ByteArray): EmbeddedMediaTracks? {
        val moovTag = byteArrayOf('m'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'v'.code.toByte())
        var searchFrom = 4
        while (searchFrom <= data.size - 4) {
            val idx = findBytesPattern(data, moovTag, searchFrom)
            if (idx < 4) break
            val boxStart = idx - 4
            val rawSize = readBigEndianUInt32(data, boxStart)
            val headerLen = if (rawSize == 1L && boxStart + 16 <= data.size) 16 else 8
            val moovSize = if (rawSize == 1L && boxStart + 16 <= data.size) {
                readBigEndianUInt64(data, boxStart + 8)
            } else rawSize

            val contentStart = boxStart + headerLen
            val moovEnd = if (moovSize > headerLen.toLong()) {
                minOf(data.size.toLong(), boxStart.toLong() + moovSize).toInt()
            } else {
                data.size
            }
            val parsed = parseMp4MoovContent(data, contentStart, moovEnd)
            if (parsed != null) return parsed
            searchFrom = idx + 4
        }
        return null
    }

    private fun parseMp4MoovContent(data: ByteArray, contentStart: Int, moovEnd: Int): EmbeddedMediaTracks? {
        val subtitleTracks = mutableListOf<EmbeddedTrackInfo>()
        val audioTracks = mutableListOf<EmbeddedTrackInfo>()
        var totalTraksParsed = 0
        var durationSeconds: Double? = null

        var pos = contentStart
        while (pos + 8 <= moovEnd) {
            val rawSize = readBigEndianUInt32(data, pos)
            val boxType = readAscii4(data, pos + 4)
            var headerLen = 8
            val boxSize: Long = when (rawSize) {
                0L -> (moovEnd - pos).toLong()
                1L -> {
                    if (pos + 16 > moovEnd) break
                    headerLen = 16
                    readBigEndianUInt64(data, pos + 8)
                }
                else -> rawSize
            }
            if (boxSize < headerLen.toLong()) break
            val nextPos = minOf(moovEnd.toLong(), pos.toLong() + boxSize).toInt()

            when (boxType) {
                "mvhd" -> {
                    durationSeconds = parseMp4MvhdDuration(data, pos + headerLen, nextPos) ?: durationSeconds
                }
                "trak" -> {
                    val parsedTrak = parseMp4Trak(data, pos + headerLen, nextPos)
                    if (parsedTrak != null) {
                        totalTraksParsed++
                        val (kind, info) = parsedTrak
                        if (info != null) {
                            when (kind) {
                                "sub" -> subtitleTracks.add(info)
                                "aud" -> audioTracks.add(info)
                            }
                        }
                    }
                }
            }

            if (nextPos <= pos) break
            pos = nextPos
        }

        if (totalTraksParsed == 0) return null

        return EmbeddedMediaTracks(
            containerFormat = "MP4",
            subtitleTracks = sortSubtitleTracks(subtitleTracks),
            audioTracks = deduplicateAudioTracks(audioTracks),
            isVerifiedFromHeader = true,
            durationSeconds = durationSeconds,
            detectionSource = "HEADER"
        )
    }

    private fun parseMp4MvhdDuration(data: ByteArray, start: Int, end: Int): Double? {
        if (start + 20 > end) return null
        val version = data[start].toInt() and 0xFF
        val timescale: Long
        val duration: Long
        if (version == 1) {
            if (start + 32 > end) return null
            timescale = readBigEndianUInt32(data, start + 20)
            duration = readBigEndianUInt64(data, start + 24)
        } else {
            if (start + 20 > end) return null
            timescale = readBigEndianUInt32(data, start + 12)
            duration = readBigEndianUInt32(data, start + 16)
        }
        if (timescale <= 0L || duration <= 0L) return null
        val sec = duration.toDouble() / timescale.toDouble()
        return sec.takeIf { it.isFinite() && it in 10.0..86_400.0 }
    }

    private fun parseMp4Trak(data: ByteArray, start: Int, end: Int): Pair<String, EmbeddedTrackInfo?>? {
        var pos = start
        var mdiaStart = -1
        var mdiaEnd = -1
        var udtaName: String? = null

        while (pos + 8 <= end) {
            val boxSize = readBigEndianUInt32(data, pos)
            val boxType = readAscii4(data, pos + 4)
            val nextPos = when {
                boxSize == 0L -> end
                boxSize < 8L -> break
                else -> minOf(end.toLong(), pos.toLong() + boxSize).toInt()
            }

            when (boxType) {
                "mdia" -> {
                    mdiaStart = pos + 8
                    mdiaEnd = nextPos
                }
                "udta" -> {
                    udtaName = parseMp4UdtaName(data, pos + 8, nextPos) ?: udtaName
                }
            }

            if (nextPos <= pos) break
            pos = nextPos
        }
        if (mdiaStart < 0 || mdiaEnd <= mdiaStart) return null
        return parseMp4Mdia(data, mdiaStart, mdiaEnd, udtaName)
    }

    private fun parseMp4UdtaName(data: ByteArray, start: Int, end: Int): String? {
        var pos = start
        while (pos + 8 <= end) {
            val boxSize = readBigEndianUInt32(data, pos)
            val boxType = readAscii4(data, pos + 4)
            val nextPos = when {
                boxSize == 0L -> end
                boxSize < 8L -> break
                else -> minOf(end.toLong(), pos.toLong() + boxSize).toInt()
            }
            if (boxType == "name" && pos + 8 < nextPos) {
                return readUtf8String(data, pos + 8, nextPos - (pos + 8)).takeIf { it.isNotBlank() }
            }
            if (nextPos <= pos) break
            pos = nextPos
        }
        return null
    }

    private fun parseMp4Mdia(
        data: ByteArray,
        start: Int,
        end: Int,
        udtaName: String?
    ): Pair<String, EmbeddedTrackInfo?>? {
        var pos = start
        var handlerType: String? = null
        var handlerName: String? = null
        var mdhdLangCode: String? = null
        var elngLangCode: String? = null
        var tx3gForced = false

        while (pos + 8 <= end) {
            val boxSize = readBigEndianUInt32(data, pos)
            val boxType = readAscii4(data, pos + 4)
            val nextPos = when {
                boxSize == 0L -> end
                boxSize < 8L -> break
                else -> minOf(end.toLong(), pos.toLong() + boxSize).toInt()
            }

            when (boxType) {
                "mdhd" -> {
                    if (pos + 12 < nextPos) {
                        val version = data[pos + 8].toInt() and 0xFF
                        val langOffset = if (version == 1) pos + 8 + 4 + 8 + 8 + 4 + 8 else pos + 8 + 4 + 4 + 4 + 4 + 4
                        if (langOffset + 2 <= nextPos) {
                            val packed = ((data[langOffset].toInt() and 0xFF) shl 8) or (data[langOffset + 1].toInt() and 0xFF)
                            val c1 = (((packed shr 10) and 0x1F) + 0x60).toChar()
                            val c2 = (((packed shr 5) and 0x1F) + 0x60).toChar()
                            val c3 = ((packed and 0x1F) + 0x60).toChar()
                            val str = "$c1$c2$c3"
                            if (str.all { it in 'a'..'z' }) {
                                mdhdLangCode = str
                            }
                        }
                    }
                }
                "elng" -> {
                    // ISO 14496-12 Extended Language Tag (BCP-47): 4 bytes version/flags + null-terminated UTF-8 string
                    if (pos + 13 <= nextPos) {
                        val rawElng = readUtf8String(data, pos + 12, nextPos - (pos + 12))
                        if (rawElng.isNotBlank()) {
                            elngLangCode = rawElng
                        }
                    }
                }
                "hdlr" -> {
                    if (pos + 24 <= nextPos) {
                        handlerType = readAscii4(data, pos + 16)
                        val nameStart = pos + 32
                        if (nameStart < nextPos) {
                            handlerName = readUtf8String(data, nameStart, nextPos - nameStart)
                                .trimStart { it.code < 32 }
                                .takeIf { it.isNotBlank() }
                        }
                    }
                }
                "minf" -> {
                    if (detectMp4Tx3gForcedFlag(data, pos + 8, nextPos)) {
                        tx3gForced = true
                    }
                }
            }

            if (nextPos <= pos) break
            pos = nextPos
        }

        if (handlerType == "vide") {
            return "vid" to null // Genuine video track proves moov box is valid!
        }

        val isSub = handlerType in setOf("sbtl", "subt", "text", "clcp", "tx3g")
        val isAudio = handlerType == "soun"
        if (!isSub && !isAudio) return null

        val effectiveName = udtaName ?: handlerName?.takeIf {
            !it.equals("SubtitleHandler", true) && !it.equals("SoundHandler", true)
        }

        // ISO 14496-12: Prioritize `elng` (BCP-47) BEFORE packed 15-bit `mdhd`!
        val explicitElng = elngLangCode?.takeIf { it.isNotBlank() && !it.equals("und", true) }
        val explicitMdhd = mdhdLangCode?.takeIf { it.isNotBlank() && !it.equals("und", true) }
        val nameInferred = inferLanguageFromTrackName(effectiveName)
        val isExplicit = explicitElng != null || explicitMdhd != null || nameInferred != null

        val rawLang = explicitElng
            ?: explicitMdhd
            ?: nameInferred
            ?: mdhdLangCode
            ?: "und"
        val norm = normalizeIsoCode(rawLang)
        val isArabic = norm == "ara" ||
            (effectiveName?.contains("arab", ignoreCase = true) == true) ||
            (effectiveName?.contains("عرب") == true)
        val finalCode = if (isArabic) "ara" else norm
        val lowerName = effectiveName?.lowercase(Locale.US).orEmpty()
        val isForced = tx3gForced || "forced" in lowerName || "signs" in lowerName
        val isSdh = handlerType == "clcp" || Regex("""\b(sdh|cc|hearing|deaf)\b""").containsMatchIn(lowerName)

        val info = EmbeddedTrackInfo(
            languageCode = finalCode,
            languageNameAr = displayNameAr(finalCode),
            languageNameEn = displayNameEn(finalCode),
            trackName = effectiveName,
            codec = if (isSub) "TX3G" else "AAC",
            isForced = isForced,
            isArabic = isArabic,
            isHearingImpaired = isSdh,
            isLanguageExplicit = isExplicit
        )
        return (if (isSub) "sub" else "aud") to info
    }

    /**
     * Checks `minf -> stbl -> stsd -> tx3g` displayFlags for Forced subtitle bits
     * (`0x40000000`, `0x80000000`, `0xC0000000`).
     */
    private fun detectMp4Tx3gForcedFlag(data: ByteArray, start: Int, end: Int): Boolean {
        val tx3gTag = byteArrayOf('t'.code.toByte(), 'x'.code.toByte(), '3'.code.toByte(), 'g'.code.toByte())
        val idx = findBytesPattern(data, tx3gTag, start)
        if (idx < start || idx + 16 > end) return false
        // In tx3g SampleEntry: 4-byte tag + 6 reserved + 2 data_ref_index + 4 displayFlags
        val flagsOffset = idx + 12
        if (flagsOffset + 4 > end) return false
        val displayFlags = readBigEndianUInt32(data, flagsOffset)
        return (displayFlags and 0xC0000000L) != 0L
    }

    private fun inferLanguageFromTrackName(name: String?): String? {
        val n = name?.lowercase(Locale.US) ?: return null
        return when {
            "arab" in n || "عرب" in n -> "ara"
            "engl" in n -> "eng"
            "fren" in n || "franç" in n || "franc" in n -> "fre"
            "span" in n || "españ" in n || "espan" in n || "castel" in n || "latino" in n -> "spa"
            "germ" in n || "deuts" in n -> "ger"
            "turk" in n || "türk" in n -> "tur"
            "ital" in n -> "ita"
            "port" in n || "braz" in n -> "por"
            "russ" in n -> "rus"
            "japa" in n -> "jpn"
            "kore" in n -> "kor"
            "chin" in n || "mandar" in n || "canton" in n -> "chi"
            "pers" in n || "farsi" in n -> "per"
            "hind" in n -> "hin"
            "dutc" in n || "nederl" in n -> "dut"
            "poli" in n || "polsk" in n -> "pol"
            "swed" in n || "svensk" in n -> "swe"
            "norw" in n || "norsk" in n -> "nor"
            "dani" in n || "dansk" in n -> "dan"
            "finn" in n || "suom" in n -> "fin"
            "gree" in n -> "gre"
            "roma" in n -> "rum"
            "czec" in n -> "cze"
            "hung" in n || "magyar" in n -> "hun"
            "ukra" in n -> "ukr"
            "viet" in n -> "vie"
            "thai" in n -> "tha"
            "indon" in n -> "ind"
            "malay" in n -> "may"
            "hebr" in n -> "heb"
            else -> null
        }
    }

    private fun sortSubtitleTracks(tracks: List<EmbeddedTrackInfo>): List<EmbeddedTrackInfo> {
        return tracks.sortedWith(
            compareByDescending<EmbeddedTrackInfo> { it.isArabic }
                .thenBy { if (it.languageCode == "eng") 0 else 1 }
                .thenBy { it.isForced }
                .thenBy { it.languageNameEn }
        )
    }

    private fun deduplicateAudioTracks(tracks: List<EmbeddedTrackInfo>): List<EmbeddedTrackInfo> {
        return tracks.distinctBy { "${it.languageCode}_${it.codec}" }
    }

    private fun readBigEndianUInt32(data: ByteArray, offset: Int): Long {
        if (offset + 4 > data.size) return 0L
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }

    private fun readBigEndianUInt64(data: ByteArray, offset: Int): Long {
        if (offset + 8 > data.size) return 0L
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun readAscii4(data: ByteArray, offset: Int): String {
        if (offset + 4 > data.size) return ""
        return String(data, offset, 4, StandardCharsets.US_ASCII)
    }

    private fun findBytesPattern(data: ByteArray, pattern: ByteArray, startIndex: Int = 0): Int {
        val limit = data.size - pattern.size
        if (limit < startIndex) return -1
        outer@ for (i in startIndex..limit) {
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
