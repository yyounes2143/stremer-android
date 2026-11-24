package com.streamer.android.data.torrent

import java.util.Locale

/**
 * Parses season numbers, episode numbers, release groups, and video eligibility
 * from torrent filenames & relative folder paths across TV series and Anime naming conventions.
 */
object EpisodeFilenameParser {

    private val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")

    private val SXXEYY_REGEX = Regex("""(?i)\bS(\d{1,2})\s*[._\- ]?\s*E(\d{1,3})\b""")
    private val NXNN_REGEX = Regex("""(?i)\b(\d{1,2})x(\d{1,3})\b""")
    private val SEASON_FOLDER_REGEX = Regex("""(?i)(?:season[\s._\-]*|s)(\d{1,2})\b""")
    private val EPISODE_WORD_REGEX = Regex("""(?i)\b(?:ep(?:isode)?|e)[\s._\-]?(\d{1,3})\b""")
    // Anime fansub patterns like "[SubsPlease] Show - 05 (1080p).mkv" or "Show - 12v2 [1080p]"
    private val ANIME_DASH_EP_REGEX = Regex("""(?i)\s-\s(\d{1,3})(?:v\d)?(?:\s|\.|\[|\(|$)""")
    private val ANIME_BRACKET_GROUP_REGEX = Regex("""^\[([^\]]{2,24})\]""")
    private val DASH_RELEASE_GROUP_REGEX = Regex("""-([A-Za-z0-9]{2,18})(?:\.[a-z0-9]{2,4})?$""")

    fun isVideoFile(relativePath: String, sizeBytes: Long): Boolean {
        val lower = relativePath.lowercase(Locale.US)
        val ext = lower.substringAfterLast('.', "")
        if (ext !in VIDEO_EXTENSIONS) return false
        val nameOnly = lower.substringAfterLast('/')
        val isSample = ("sample" in nameOnly || "trailer" in nameOnly || "ncop" in nameOnly || "nced" in nameOnly) &&
            sizeBytes < 80L * 1024L * 1024L
        return !isSample && sizeBytes > 5L * 1024L * 1024L
    }

    fun parseSeasonEpisode(fileName: String, relativePath: String = fileName): Pair<Int?, Int?> {
        // 1) Explicit S01E02 / S1E02 in filename or path
        SXXEYY_REGEX.find(fileName)?.let { m ->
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
        NXNN_REGEX.find(fileName)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) return s to e
        }

        // 3) Check folder/path for Season number (e.g. "Season 02/...")
        val folderSeason = SEASON_FOLDER_REGEX.find(relativePath)?.groupValues?.getOrNull(1)?.toIntOrNull()

        // 4) Anime "- 05" format (very common in SubsPlease, Erai-raws, Judas, EMBER)
        val stripped = fileName.substringBeforeLast('.')
        ANIME_DASH_EP_REGEX.find(stripped)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null && e in 1..999) {
                return (folderSeason ?: 1) to e
            }
        }

        // 5) "Episode 05" / "EP05" / "E05"
        EPISODE_WORD_REGEX.find(stripped)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null && e in 1..999) {
                return (folderSeason ?: 1) to e
            }
        }

        return folderSeason to null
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
