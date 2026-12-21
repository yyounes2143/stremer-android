package com.streamer.android.data.torrent

import java.util.Locale

enum class EpisodeMatchResult {
    EXACT_MATCH,
    SEASON_PACK_CANDIDATE,
    MISMATCH,
    UNKNOWN
}

/**
 * Parses season numbers, episode numbers, release groups, and video eligibility
 * from torrent filenames, subtitle archive entries & relative folder paths across
 * TV series and Anime naming conventions.
 */
object EpisodeFilenameParser {

    private val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
    private val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")

    private val SXXEYY_REGEX = Regex("""(?i)(?:^|[^a-z0-9])S(\d{1,2})\s*[._\- ]?\s*E(\d{1,3})(?:[^0-9]|$)""")
    private val SXXEYY_RANGE_REGEX = Regex("""(?i)\bS(\d{1,2})\s*[._\- ]?\s*E(\d{1,3})\s*[-–~]\s*E?(\d{1,3})\b""")
    private val NXNN_REGEX = Regex("""(?i)(?:^|[^0-9])(\d{1,2})x(\d{1,3})(?:[^0-9]|$)""")
    private val SEASON_FOLDER_REGEX = Regex("""(?i)(?:season[\s._\-]*|(?<![a-z0-9])s)(\d{1,2})(?![0-9a-z])""")
    private val EPISODE_WORD_REGEX = Regex("""(?i)(?:^|[^a-z0-9])(?:ep(?:isode)?|e)[\s._\-]?(\d{1,3})(?:v\d)?(?:[^0-9]|$)""")
    // Anime fansub patterns like "[SubsPlease] Show - 05 (1080p).mkv" or "Show - 12v2 [1080p]"
    private val ANIME_DASH_EP_REGEX = Regex("""(?i)\s[-–]\s(\d{1,3})(?:v\d)?(?:\s|\.|\[|\(|$|_)""")
    // Bracketed / standalone episode numbering like "[05]", "(05)", "_05_", "05.srt"
    private val BRACKET_EP_REGEX = Regex("""[\[\(](\d{1,3})(?:v\d)?[\]\)]""")
    private val PURE_NUMBER_NAME_REGEX = Regex("""^(\d{1,3})(?:v\d)?(?:\.[a-z]{2,3})?$""", RegexOption.IGNORE_CASE)
    private val SEASON_DASH_EP_REGEX = Regex("""(?i)\bS(\d{1,2})\s*[-–]\s*(\d{1,3})(?:v\d)?\b""")
    private val SEASON_PACK_HINT_REGEX = Regex(
        """(?i)(?:complete|season[\s._\-]*\d{1,2}(?!\s*ep)|full[\s._\-]*season|all[\s._\-]*episodes|batch|pack|\bS\d{1,2}\s*(?:complete|pack|batch|1080p|720p|2160p|web|bluray|bdrip|dvdrip|hdtv)|\bE0?1\s*[-–~]\s*E?\d{2,3}\b)"""
    )
    private val ANIME_BRACKET_GROUP_REGEX = Regex("""^\[([^\]]{2,24})\]""")
    private val DASH_RELEASE_GROUP_REGEX = Regex("""-([A-Za-z0-9]{2,18})(?:\.[a-z0-9]{2,4})?$""")
    private val RESOLUTION_OR_CODEC_NUMBERS = setOf(240, 360, 480, 576, 720, 1080, 2160, 264, 265, 51, 71)

    fun isVideoFile(relativePath: String, sizeBytes: Long): Boolean {
        val lower = relativePath.lowercase(Locale.US)
        val ext = lower.substringAfterLast('.', "")
        if (ext !in VIDEO_EXTENSIONS) return false
        val nameOnly = lower.substringAfterLast('/')
        val isSample = ("sample" in nameOnly || "trailer" in nameOnly || "ncop" in nameOnly || "nced" in nameOnly) &&
            sizeBytes < 80L * 1024L * 1024L
        return !isSample && sizeBytes > 5L * 1024L * 1024L
    }

    fun isSubtitleFile(relativePath: String): Boolean {
        val lower = relativePath.lowercase(Locale.US)
        if (lower.contains("__macosx/") || lower.substringAfterLast('/').startsWith("._")) return false
        val ext = lower.substringAfterLast('.', "")
        return ext in SUBTITLE_EXTENSIONS
    }

    /**
     * Parses `(season, episode)` from Stremio/Kitsu/TMDB episode IDs:
     * - `"tt1234567:2:5"` -> `(2, 5)`
     * - `"tmdb:1396:2:5"` -> `(2, 5)`
     * - `"kitsu:1234:5"` -> `(1, 5)`
     * - `"tt1234567"` -> `(null, null)`
     */
    fun parseSeasonEpisodeFromId(id: String): Pair<Int?, Int?> {
        val clean = id.trim()
        if (clean.isBlank() || ':' !in clean) return null to null
        val parts = clean.split(':')
        if (parts.firstOrNull().equals("kitsu", ignoreCase = true)) {
            if (parts.size == 3) {
                val ep = parts[2].toIntOrNull()
                if (ep != null) return 1 to ep
            } else if (parts.size >= 4) {
                val s = parts[parts.size - 2].toIntOrNull()
                val ep = parts[parts.size - 1].toIntOrNull()
                if (s != null && ep != null) return s to ep
            }
            return null to null
        }
        if (parts.size >= 3) {
            val s = parts[parts.size - 2].toIntOrNull()
            val ep = parts[parts.size - 1].toIntOrNull()
            if (s != null && ep != null) return s to ep
        }
        return null to null
    }

    /**
     * Strips any trailing `:season:episode` (or Kitsu `:episode`) suffix from a media/episode ID
     * to recover the canonical base series ID.
     */
    fun extractBaseMediaId(rawId: String): String {
        val clean = rawId.trim()
        if (clean.isBlank() || ':' !in clean) return clean
        val parts = clean.split(':')
        return when {
            parts.firstOrNull().equals("kitsu", ignoreCase = true) && parts.size >= 2 ->
                "${parts[0]}:${parts[1]}"
            parts.firstOrNull().equals("tmdb", ignoreCase = true) && parts.size >= 2 ->
                "${parts[0]}:${parts[1]}"
            parts.firstOrNull().equals("mal", ignoreCase = true) && parts.size >= 2 ->
                "${parts[0]}:${parts[1]}"
            parts.firstOrNull()?.startsWith("tt", ignoreCase = true) == true ->
                parts[0]
            parts.size >= 3 && parts[parts.size - 1].toIntOrNull() != null && parts[parts.size - 2].toIntOrNull() != null ->
                parts.dropLast(2).joinToString(":")
            else -> clean
        }
    }

    /**
     * Builds a canonical Stremio episode lookup ID for subtitle & stream addons.
     */
    fun buildCanonicalEpisodeId(mediaId: String, mediaType: String, season: Int?, episode: Int?): String {
        val baseId = extractBaseMediaId(mediaId)
        val isEpisodic = mediaType.equals("series", ignoreCase = true) ||
            mediaType.equals("anime", ignoreCase = true) ||
            (season != null && episode != null)
        if (!isEpisodic || episode == null) return baseId
        if (baseId.startsWith("kitsu:", ignoreCase = true)) {
            return "$baseId:$episode"
        }
        val safeSeason = season ?: 1
        return "$baseId:$safeSeason:$episode"
    }

    fun parseSeasonEpisode(fileName: String, relativePath: String = fileName): Pair<Int?, Int?> {
        val cleanName = fileName.substringAfterLast('/')

        // 0) Multi-episode pack range (e.g. "S01E01-E12") should NOT be misclassified as single episode 1!
        val rangeMatch = SXXEYY_RANGE_REGEX.find(cleanName)
        if (rangeMatch != null) {
            val s = rangeMatch.groupValues[1].toIntOrNull()
            val eStart = rangeMatch.groupValues[2].toIntOrNull()
            val eEnd = rangeMatch.groupValues[3].toIntOrNull()
            if (eStart != null && eEnd != null && eEnd > eStart + 1) {
                return s to null
            }
        }

        // 1) Explicit S01E02 / S1E02 in filename or path
        SXXEYY_REGEX.find(cleanName)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) return s to e
        }
        SXXEYY_REGEX.find(relativePath)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) return s to e
        }

        // 2) 1x02 format
        NXNN_REGEX.find(cleanName)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) return s to e
        }

        // 3) S01 - 05 format
        SEASON_DASH_EP_REGEX.find(cleanName)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null && e in 1..999) return s to e
        }

        // 4) Check folder/path for Season number (e.g. "Season 02/...")
        val folderSeason = SEASON_FOLDER_REGEX.find(relativePath)?.groupValues?.getOrNull(1)?.toIntOrNull()

        // 5) Anime "- 05" format (very common in SubsPlease, Erai-raws, Judas, EMBER)
        val stripped = cleanName.substringBeforeLast('.')
        ANIME_DASH_EP_REGEX.find(stripped)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null && e in 1..999 && e !in RESOLUTION_OR_CODEC_NUMBERS) {
                return (folderSeason ?: 1) to e
            }
        }

        // 6) "Episode 05" / "EP05" / "E05"
        EPISODE_WORD_REGEX.find(stripped)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null && e in 1..999) {
                return (folderSeason ?: 1) to e
            }
        }

        // 7) Pure numeric filename inside a season folder or ZIP (e.g. "03.srt", "03.ar.srt", "12.mkv")
        PURE_NUMBER_NAME_REGEX.find(stripped)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null && e in 1..999 && e !in RESOLUTION_OR_CODEC_NUMBERS) {
                return (folderSeason ?: 1) to e
            }
        }

        // 8) Bracketed episode number like "[05]" when not a resolution/codec/year
        BRACKET_EP_REGEX.findAll(stripped).forEach { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null && e in 1..400 && e !in RESOLUTION_OR_CODEC_NUMBERS) {
                return (folderSeason ?: 1) to e
            }
        }

        return folderSeason to null
    }

    /**
     * Evaluates whether a candidate subtitle/file name or release description matches the target
     * `(targetSeason, targetEpisode)`, represents a multi-episode season pack, or belongs to a
     * DIFFERENT episode (`MISMATCH` — must be strictly rejected!).
     */
    fun evaluateEpisodeMatch(
        text: String,
        targetSeason: Int?,
        targetEpisode: Int?,
        parentPath: String? = null
    ): EpisodeMatchResult {
        if (targetEpisode == null) return EpisodeMatchResult.UNKNOWN
        val combinedPath = if (!parentPath.isNullOrBlank()) "$parentPath/$text" else text

        // Check explicit multi-episode range (e.g. S01E01-E12)
        SXXEYY_RANGE_REGEX.find(combinedPath)?.let { m ->
            val rangeSeason = m.groupValues[1].toIntOrNull()
            val startEp = m.groupValues[2].toIntOrNull()
            val endEp = m.groupValues[3].toIntOrNull()
            if (startEp != null && endEp != null && endEp > startEp) {
                if (targetSeason != null && rangeSeason != null && rangeSeason != targetSeason) {
                    return EpisodeMatchResult.MISMATCH
                }
                return if (targetEpisode in startEp..endEp) {
                    EpisodeMatchResult.SEASON_PACK_CANDIDATE
                } else {
                    EpisodeMatchResult.MISMATCH
                }
            }
        }

        val (parsedSeason, parsedEpisode) = parseSeasonEpisode(text, combinedPath)
        if (parsedEpisode != null) {
            if (parsedEpisode != targetEpisode) {
                return EpisodeMatchResult.MISMATCH
            }
            if (targetSeason != null && parsedSeason != null && parsedSeason != targetSeason) {
                return EpisodeMatchResult.MISMATCH
            }
            return EpisodeMatchResult.EXACT_MATCH
        }

        // No single episode detected — check if it mentions a season pack or another season
        if (targetSeason != null && parsedSeason != null && parsedSeason != targetSeason) {
            return EpisodeMatchResult.MISMATCH
        }
        if (SEASON_PACK_HINT_REGEX.containsMatchIn(combinedPath)) {
            return EpisodeMatchResult.SEASON_PACK_CANDIDATE
        }
        if (targetSeason != null && parsedSeason == targetSeason) {
            return EpisodeMatchResult.SEASON_PACK_CANDIDATE
        }
        return EpisodeMatchResult.UNKNOWN
    }

    fun extractReleaseGroup(combinedTitle: String, filename: String?): String? {
        val candidate = filename?.trim().takeIf { !it.isNullOrBlank() }
            ?: combinedTitle.lineSequence().firstOrNull()?.trim()
            ?: return null

        // Check leading [GroupName] (Anime standard)
        ANIME_BRACKET_GROUP_REGEX.find(candidate)?.groupValues?.getOrNull(1)?.trim()?.let { grp ->
            if (grp.length in 2..20 && !grp.equals("RD+", true) && !grp.equals("AD+", true)) {
                return grp
            }
        }

        // Check trailing -GROUP before extension (Scene / P2P standard: NTb, FLUX, PSA, QxR, SPARKS)
        val cleanName = candidate.substringBeforeLast('.')
        DASH_RELEASE_GROUP_REGEX.find(cleanName)?.groupValues?.getOrNull(1)?.trim()?.let { grp ->
            val lower = grp.lowercase(Locale.US)
            val ignored = setOf("dl", "rip", "hd", "sdr", "hdr", "10bit", "x264", "x265", "hevc", "avc", "ddp5", "aac", "ac3", "dts")
            if (lower !in ignored && grp.any { it.isLetter() }) {
                return grp
            }
        }

        return null
    }

    fun formatEpisodeCode(season: Int?, episode: Int?): String? {
        if (episode == null) return null
        val s = season ?: 1
        return String.format(Locale.US, "S%02dE%02d", s, episode)
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.2f GB", gb)
        } else {
            val mb = bytes / (1024.0 * 1024.0)
            String.format(Locale.US, "%.0f MB", mb)
        }
    }
}
