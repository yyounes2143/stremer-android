package com.streamer.android.data.probe

import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Zero-dependency, sub-millisecond Tier 2 Subtitle Content Language Sniffer.
 *
 * Recovers undetermined (`und`) or implicit Matroska default (`eng`) text subtitle tracks
 * by extracting real dialogue cues from an MKV Cluster (SimpleBlock 0xA3 / Block 0xA1)
 * and classifying their language via Unicode script ranges, Arabic/Persian/Urdu distinguishing
 * letters, and high-frequency stopword scoring.
 */
object SubtitleContentLanguageSniffer {

    data class SniffResult(
        val languageCode: String,
        val confidence: Float
    )

    private val ASS_STYLE_TAGS = Regex("""\{[^}]*\}""")
    private val HTML_TAGS = Regex("""<[^>]*>""")
    private val ASS_PREFIX_COMMAS = Regex("""^(?:[^,]*,){8}""")

    // Distinguishing letters inside the shared Arabic script block
    private val PERSIAN_UNIQUE_CHARS = setOf('پ', 'چ', 'ژ', 'گ', 'ک', 'ی')
    private val URDU_UNIQUE_CHARS = setOf('ٹ', 'ڈ', 'ڑ', 'ے', 'ں', 'ہ', 'ھ', 'ق')
    private val ARABIC_STRONG_MARKERS = setOf('ة', 'ى', 'أ', 'إ', 'آ', 'ئ', 'ؤ', 'ي', 'ك')

    private val ARABIC_STOPWORDS = setOf(
        "في", "من", "على", "إلى", "الى", "هذا", "هذه", "ذلك", "التي", "الذي",
        "كان", "كانت", "ليس", "لا", "ما", "هل", "أنت", "انت", "أنا", "انا",
        "نحن", "هم", "هي", "هو", "مع", "عن", "كل", "بعد", "قبل", "هنا", "هناك",
        "لماذا", "كيف", "أين", "اين", "نعم", "حسناً", "حسنا", "يا", "لقد", "سوف"
    )
    private val PERSIAN_STOPWORDS = setOf(
        "است", "این", "آن", "های", "برای", "با", "که", "را", "می", "شود", "بود", "من", "تو", "شما"
    )
    private val URDU_STOPWORDS = setOf(
        "ہے", "ہیں", "تھا", "تھی", "میں", "کے", "کی", "کو", "سے", "نہیں", "کیا", "اور", "یہ", "وہ"
    )

    private val LATIN_STOPWORDS: Map<String, Set<String>> = mapOf(
        "eng" to setOf("the", "and", "you", "that", "have", "for", "not", "with", "this", "what", "are", "was", "don't", "just", "know"),
        "fre" to setOf("les", "des", "est", "que", "pas", "vous", "nous", "dans", "pour", "qui", "mais", "avec", "tout", "une", "c'est", "suis"),
        "spa" to setOf("que", "los", "las", "por", "para", "con", "una", "pero", "como", "más", "está", "esto", "todo", "bien", "aquí", "eres"),
        "ger" to setOf("der", "die", "das", "und", "ist", "nicht", "ich", "sie", "wir", "ein", "eine", "mit", "auf", "für", "was", "aber"),
        "ita" to setOf("che", "non", "per", "una", "sono", "con", "questo", "come", "tutto", "bene", "cosa", "hai", "qui", "della", "siamo"),
        "por" to setOf("que", "não", "nao", "com", "uma", "para", "por", "você", "voce", "está", "isso", "mais", "como", "tudo", "bem", "aqui"),
        "tur" to setOf("bir", "ve", "bu", "için", "icin", "ama", "değil", "degil", "ben", "sen", "var", "yok", "gibi", "neden", "şimdi", "evet"),
        "dut" to setOf("het", "een", "van", "dat", "niet", "met", "voor", "zijn", "maar", "wat", "hier", "goed", "naar", "ik", "wij"),
        "pol" to setOf("nie", "się", "sie", "jest", "tak", "ale", "czy", "jak", "tylko", "mnie", "tutaj", "dobrze", "gdzie", "wszystko"),
        "ind" to setOf("yang", "dan", "tidak", "ini", "itu", "untuk", "dengan", "saya", "kamu", "aku", "bisa", "dari", "ada", "akan")
    )

    /**
     * Scans raw MKV Cluster bytes for SimpleBlock (0xA3) / Block (0xA1) payloads belonging to
     * any of [targetTrackNumbers] and collects up to 24 cleaned dialogue text lines per track.
     */
    fun extractMkvClusterDialogueSamples(
        clusterBytes: ByteArray,
        targetTrackNumbers: Set<Int>
    ): Map<Int, String> {
        if (clusterBytes.size < 32 || targetTrackNumbers.isEmpty()) return emptyMap()

        val collected = HashMap<Int, StringBuilder>()
        val lineCounts = HashMap<Int, Int>()

        // Locate Cluster elements (0x1F43B675) or walk from offset 0 if already inside a Cluster
        var pos = findClusterStart(clusterBytes)
        if (pos < 0) pos = 0

        val limit = clusterBytes.size - 6
        while (pos < limit) {
            val (elemId, idLen) = readEbmlId(clusterBytes, pos) ?: run {
                pos++
                continue
            }
            val (elemSize, szLen) = readEbmlSize(clusterBytes, pos + idLen) ?: run {
                pos++
                continue
            }
            val payloadStart = pos + idLen + szLen
            if (payloadStart >= clusterBytes.size) break

            when (elemId) {
                0x1F43B675L, // Cluster master -> step inside
                0xA0L -> {   // BlockGroup master -> step inside
                    pos = payloadStart
                    continue
                }
                0xA3L, 0xA1L -> { // SimpleBlock or Block!
                    if (elemSize in 5L..16_384L) {
                        val payloadEnd = minOf(clusterBytes.size, payloadStart + elemSize.toInt())
                        val (trackNum, trackLen) = readEbmlSize(clusterBytes, payloadStart) ?: (null to 0)
                        val tNum = trackNum?.toInt()
                        if (tNum != null && tNum in targetTrackNumbers && (lineCounts[tNum] ?: 0) < 24) {
                            // Block header: trackNumber (VINT) + 2-byte relative timecode + 1-byte flags
                            val textStart = payloadStart + trackLen + 3
                            if (textStart < payloadEnd) {
                                val rawText = String(clusterBytes, textStart, payloadEnd - textStart, StandardCharsets.UTF_8)
                                val cleaned = cleanSubtitleCueText(rawText)
                                if (cleaned.length >= 4) {
                                    val sb = collected.getOrPut(tNum) { StringBuilder(512) }
                                    sb.append(' ').append(cleaned)
                                    lineCounts[tNum] = (lineCounts[tNum] ?: 0) + 1
                                }
                            }
                        }
                        pos = payloadEnd
                        continue
                    }
                }
            }

            if (elemSize < 0L) {
                pos = payloadStart
            } else {
                val next = payloadStart.toLong() + elemSize
                if (next <= pos || next >= clusterBytes.size) break
                pos = next.toInt()
            }
        }

        return collected.mapValues { it.value.toString().trim() }.filterValues { it.length >= 12 }
    }

    /**
     * Classifies a concatenated sample of subtitle dialogue cues into a normalized ISO 639-2 code.
     * Returns null if confidence is too low (e.g., sound effects, numbers, or non-text binary garbage).
     */
    fun detectLanguageFromText(sample: String): SniffResult? {
        val cleaned = cleanSubtitleCueText(sample)
        if (cleaned.length < 10) return null

        var arabicCount = 0
        var persianUnique = 0
        var urduUnique = 0
        var arabicUnique = 0
        var cyrillicCount = 0
        var greekCount = 0
        var hebrewCount = 0
        var hangulCount = 0
        var hiraganaKatakanaCount = 0
        var hanCount = 0
        var thaiCount = 0
        var devanagariCount = 0
        var latinCount = 0
        var totalLetters = 0

        for (ch in cleaned) {
            val cp = ch.code
            when {
                cp in 0x0600..0x06FF || cp in 0x0750..0x077F || cp in 0xFB50..0xFDFF || cp in 0xFE70..0xFEFF -> {
                    arabicCount++
                    totalLetters++
                    if (ch in PERSIAN_UNIQUE_CHARS) persianUnique++
                    if (ch in URDU_UNIQUE_CHARS) urduUnique++
                    if (ch in ARABIC_STRONG_MARKERS) arabicUnique++
                }
                cp in 0x0400..0x04FF -> { cyrillicCount++; totalLetters++ }
                cp in 0x0370..0x03FF -> { greekCount++; totalLetters++ }
                cp in 0x0590..0x05FF -> { hebrewCount++; totalLetters++ }
                cp in 0xAC00..0xD7AF || cp in 0x1100..0x11FF -> { hangulCount++; totalLetters++ }
                cp in 0x3040..0x30FF -> { hiraganaKatakanaCount++; totalLetters++ }
                cp in 0x4E00..0x9FFF -> { hanCount++; totalLetters++ }
                cp in 0x0E00..0x0E7F -> { thaiCount++; totalLetters++ }
                cp in 0x0900..0x097F -> { devanagariCount++; totalLetters++ }
                ch.isLetter() -> { latinCount++; totalLetters++ }
            }
        }

        if (totalLetters < 8) return null
        val totalF = totalLetters.toFloat()

        // 1) Arabic / Persian / Urdu script disambiguation
        if (arabicCount / totalF >= 0.45f) {
            val words = cleaned.split(Regex("""[\s،.؟!:"'()\[\]\-]+""")).filter { it.length >= 2 }
            val arHits = words.count { it in ARABIC_STOPWORDS }
            val faHits = words.count { it in PERSIAN_STOPWORDS }
            val urHits = words.count { it in URDU_STOPWORDS }

            val urScore = urHits * 3 + urduUnique * 2
            val faScore = faHits * 3 + persianUnique * 2
            val arScore = arHits * 3 + arabicUnique * 2

            val code = when {
                urScore > arScore && urScore >= faScore && urduUnique >= 2 -> "urd"
                faScore > arScore && faScore > urScore && persianUnique >= 2 -> "per"
                else -> "ara"
            }
            return SniffResult(code, (arabicCount / totalF).coerceIn(0.65f, 0.99f))
        }

        // 2) Unambiguous non-Latin scripts
        if (hiraganaKatakanaCount >= 3 || (hiraganaKatakanaCount + hanCount) / totalF >= 0.45f && hiraganaKatakanaCount >= 1) {
            return SniffResult("jpn", 0.95f)
        }
        if (hangulCount / totalF >= 0.45f) return SniffResult("kor", 0.96f)
        if (hanCount / totalF >= 0.45f) return SniffResult("chi", 0.92f)
        if (cyrillicCount / totalF >= 0.45f) {
            val hasUkr = cleaned.any { it == 'ї' || it == 'є' || it == 'і' || it == 'ґ' }
            return SniffResult(if (hasUkr) "ukr" else "rus", 0.92f)
        }
        if (greekCount / totalF >= 0.45f) return SniffResult("gre", 0.95f)
        if (hebrewCount / totalF >= 0.45f) return SniffResult("heb", 0.95f)
        if (thaiCount / totalF >= 0.45f) return SniffResult("tha", 0.95f)
        if (devanagariCount / totalF >= 0.45f) return SniffResult("hin", 0.95f)

        // 3) Latin-script stopword scoring
        if (latinCount / totalF >= 0.55f) {
            val words = cleaned.lowercase(Locale.US)
                .split(Regex("""[^a-zà-öø-ÿçğışüö']+"""))
                .filter { it.length >= 2 }
            if (words.size < 4) return null

            var bestLang: String? = null
            var bestScore = 0
            var secondScore = 0
            for ((lang, stops) in LATIN_STOPWORDS) {
                val hits = words.count { it in stops }
                if (hits > bestScore) {
                    secondScore = bestScore
                    bestScore = hits
                    bestLang = lang
                } else if (hits > secondScore) {
                    secondScore = hits
                }
            }
            if (bestLang != null && bestScore >= 2 && bestScore > secondScore) {
                val conf = (0.55f + (bestScore - secondScore) * 0.08f).coerceAtMost(0.94f)
                return SniffResult(bestLang, conf)
            }
        }

        return null
    }

    private fun cleanSubtitleCueText(raw: String): String {
        var text = raw.replace("\\N", " ").replace("\\n", " ")
        // Strip ASS event fields (ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text)
        if (text.count { it == ',' } >= 8) {
            text = ASS_PREFIX_COMMAS.replaceFirst(text, "")
        }
        text = ASS_STYLE_TAGS.replace(text, " ")
        text = HTML_TAGS.replace(text, " ")
        return text.replace(Regex("""\s+"""), " ").trim()
    }

    private fun findClusterStart(data: ByteArray): Int {
        val limit = data.size - 4
        for (i in 0..limit) {
            if ((data[i].toInt() and 0xFF) == 0x1F &&
                (data[i + 1].toInt() and 0xFF) == 0x43 &&
                (data[i + 2].toInt() and 0xFF) == 0xB6 &&
                (data[i + 3].toInt() and 0xFF) == 0x75
            ) {
                return i
            }
        }
        return -1
    }

    private fun readEbmlId(data: ByteArray, offset: Int): Pair<Long, Int>? {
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

    private fun readEbmlSize(data: ByteArray, offset: Int): Pair<Long, Int>? {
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
}
