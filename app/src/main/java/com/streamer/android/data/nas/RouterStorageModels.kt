package com.streamer.android.data.nas

import java.util.Locale

enum class RouterProtocol(val key: String, val defaultPort: Int, val displayName: String) {
    SMB("SMB", 445, "SMB 2/3"),
    FTP("FTP", 21, "FTP");

    companion object {
        fun fromKey(key: String?): RouterProtocol =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) } ?: SMB
    }
}

object DownloadStorageTarget {
    const val PHONE = "PHONE"
    const val ROUTER_HDD = "ROUTER_HDD"
}

data class RouterStorageConfig(
    val enabled: Boolean = false,
    val protocol: RouterProtocol = RouterProtocol.SMB,
    val host: String = "",
    val port: Int = 445,
    val shareName: String = "",
    val username: String = "",
    val password: String = "",
    val basePath: String = "",
    val bufferSizeMb: Int = 32,
    val turboPrefetch: Boolean = true,
    val downloadEnabled: Boolean = false,
    val downloadFolderPath: String = "",
    val downloadWriteVerified: Boolean = false
) {
    val sanitizedHost: String
        get() = host.trim()
            .removePrefix("smb://")
            .removePrefix("ftp://")
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
            .trim()

    val effectivePort: Int
        get() = port.takeIf { it in 1..65535 } ?: protocol.defaultPort

    val sanitizedShareName: String
        get() = shareName.trim().trim('/', '\\')

    val sanitizedBasePath: String
        get() = RouterPathUtils.normalizeRelativePath(basePath)

    val sanitizedDownloadFolderPath: String
        get() = RouterPathUtils.normalizeRelativePath(downloadFolderPath)

    val isConfigured: Boolean
        get() = sanitizedHost.isNotBlank()

    val isDirectDownloadReady: Boolean
        get() = enabled && downloadEnabled && isConfigured

    val displayEndpoint: String
        get() {
            if (sanitizedHost.isBlank()) return ""
            val portSuffix = if (effectivePort != protocol.defaultPort) ":$effectivePort" else ""
            return when (protocol) {
                RouterProtocol.SMB -> {
                    if (sanitizedShareName.isNotBlank()) "$sanitizedHost$portSuffix/$sanitizedShareName"
                    else "$sanitizedHost$portSuffix"
                }
                RouterProtocol.FTP -> "$sanitizedHost$portSuffix"
            }
        }
}

data class RouterWriteTestResult(
    val writable: Boolean,
    val freeSpaceBytes: Long? = null,
    val totalSpaceBytes: Long? = null,
    val latencyMs: Long = 0L,
    val message: String = ""
)

data class RouterFileItem(
    val name: String,
    val fullPath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModifiedMs: Long = 0L,
    val shareName: String = ""
) {
    val extension: String
        get() = name.substringAfterLast('.', "").lowercase(Locale.US)

    val isVideo: Boolean
        get() = !isDirectory && extension in VIDEO_EXTENSIONS

    val isSubtitle: Boolean
        get() = !isDirectory && extension in SUBTITLE_EXTENSIONS

    val isAudio: Boolean
        get() = !isDirectory && extension in AUDIO_EXTENSIONS

    val baseNameWithoutExtension: String
        get() = name.substringBeforeLast('.', name)

    /** Stable synthetic mediaId for WatchHistory resume tracking without leaking credentials. */
    fun stableMediaId(protocol: RouterProtocol, host: String): String {
        val normalized = "${protocol.key.lowercase(Locale.US)}://${host.lowercase(Locale.US)}/${shareName.lowercase(Locale.US)}/$fullPath"
        return "nas_${normalized.hashCode().toUInt().toString(16)}"
    }

    val qualityBadge: String?
        get() = when {
            REGEX_4K.containsMatchIn(name) -> "4K"
            REGEX_1080P.containsMatchIn(name) -> "1080p"
            REGEX_720P.containsMatchIn(name) -> "720p"
            REGEX_480P.containsMatchIn(name) -> "480p"
            else -> null
        }

    val dynamicRangeBadge: String?
        get() = when {
            REGEX_DV.containsMatchIn(name) -> "DV"
            REGEX_HDR.containsMatchIn(name) -> "HDR"
            else -> null
        }

    val codecBadge: String?
        get() = when {
            REGEX_AV1.containsMatchIn(name) -> "AV1"
            REGEX_HEVC.containsMatchIn(name) -> "HEVC"
            REGEX_H264.containsMatchIn(name) -> "H.264"
            else -> null
        }

    val episodeCodeBadge: String?
        get() {
            val match = REGEX_SEASON_EP.find(name) ?: return null
            val s = match.groupValues[1].toIntOrNull() ?: return null
            val e = match.groupValues[2].toIntOrNull() ?: return null
            return String.format(Locale.US, "S%02dE%02d", s, e)
        }

    companion object {
        val VIDEO_EXTENSIONS = setOf(
            "mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "mts",
            "webm", "flv", "wmv", "mpg", "mpeg", "3gp", "ogv", "vob"
        )
        val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub", "smi")
        val AUDIO_EXTENSIONS = setOf("mp3", "flac", "aac", "m4a", "ogg", "opus", "wav")

        private val REGEX_4K = Regex("""(?i)(?:^|[\s._\-\[\(])(2160p|4k|uhd)(?:$|[\s._\-\]\)])""")
        private val REGEX_1080P = Regex("""(?i)(?:^|[\s._\-\[\(])(1080p|1080i|fhd)(?:$|[\s._\-\]\)])""")
        private val REGEX_720P = Regex("""(?i)(?:^|[\s._\-\[\(])(720p|hd)(?:$|[\s._\-\]\)])""")
        private val REGEX_480P = Regex("""(?i)(?:^|[\s._\-\[\(])(480p|576p|sd)(?:$|[\s._\-\]\)])""")
        private val REGEX_DV = Regex("""(?i)(?:^|[\s._\-\[\(])(dovi|dv|dolby[\s._-]?vision)(?:$|[\s._\-\]\)])""")
        private val REGEX_HDR = Regex("""(?i)(?:^|[\s._\-\[\(])(hdr10\+?|hdr)(?:$|[\s._\-\]\)])""")
        private val REGEX_AV1 = Regex("""(?i)(?:^|[\s._\-\[\(])(av1)(?:$|[\s._\-\]\)])""")
        private val REGEX_HEVC = Regex("""(?i)(?:^|[\s._\-\[\(])(x265|h\.?265|hevc)(?:$|[\s._\-\]\)])""")
        private val REGEX_H264 = Regex("""(?i)(?:^|[\s._\-\[\(])(x264|h\.?264|avc)(?:$|[\s._\-\]\)])""")
        private val REGEX_SEASON_EP = Regex("""(?i)S(\d{1,2})[\s._-]*E(\d{1,3})""")
    }
}

data class RouterPlaylistEntry(
    val name: String,
    val fullPath: String,
    val shareName: String,
    val sizeBytes: Long,
    val siblingSubtitles: List<RouterFileItem> = emptyList()
)

data class RouterConnectionResult(
    val success: Boolean,
    val protocol: RouterProtocol,
    val latencyMs: Long = 0L,
    val discoveredShares: List<String> = emptyList(),
    val rootItemCount: Int = 0,
    val serverInfo: String = "",
    val errorMessage: String? = null
)

data class RouterDiscoveryResult(
    val gatewayIp: String?,
    val smbOpen: Boolean,
    val ftpOpen: Boolean,
    val probeLatencyMs: Long
)

data class RouterStreamStats(
    val isActive: Boolean = false,
    val fileName: String = "",
    val protocol: RouterProtocol = RouterProtocol.SMB,
    val currentReadSpeedBps: Long = 0L,
    val bufferFillBytes: Long = 0L,
    val bufferCapacityBytes: Long = 0L,
    val cacheHitCount: Long = 0L,
    val seekCount: Int = 0
)

object RouterPathUtils {
    /**
     * Normalizes a remote path safely, eliminating traversal segments (".." / ".")
     * and collapsing redundant slashes into clean forward-slash relative paths.
     */
    fun normalizeRelativePath(raw: String): String {
        val replaced = raw.replace('\\', '/').trim()
        if (replaced.isEmpty() || replaced == "/") return ""
        val stack = ArrayDeque<String>()
        replaced.split('/').forEach { segment ->
            val clean = segment.trim()
            when {
                clean.isEmpty() || clean == "." -> Unit
                clean == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(clean)
            }
        }
        return stack.joinToString("/")
    }

    fun joinPath(parent: String, child: String): String {
        val p = normalizeRelativePath(parent)
        val c = normalizeRelativePath(child)
        return when {
            p.isEmpty() -> c
            c.isEmpty() -> p
            else -> "$p/$c"
        }
    }

    fun parentPath(path: String): String {
        val normalized = normalizeRelativePath(path)
        if (normalized.isEmpty()) return ""
        val idx = normalized.lastIndexOf('/')
        return if (idx <= 0) "" else normalized.substring(0, idx)
    }

    fun toSmbPath(relativePath: String): String =
        normalizeRelativePath(relativePath).replace('/', '\\')

    fun toFtpPath(relativePath: String): String {
        val norm = normalizeRelativePath(relativePath)
        return if (norm.isEmpty()) "/" else "/$norm"
    }

    /** Matches sidecar subtitle files in the same folder that belong to [videoFile]. */
    fun findMatchingSubtitles(videoFile: RouterFileItem, folderItems: List<RouterFileItem>): List<RouterFileItem> {
        val videoBase = videoFile.baseNameWithoutExtension.lowercase(Locale.US)
        val subtitleFiles = folderItems.filter { it.isSubtitle }
        if (subtitleFiles.isEmpty()) return emptyList()

        val exactOrPrefix = subtitleFiles.filter { sub ->
            val subBase = sub.baseNameWithoutExtension.lowercase(Locale.US)
            subBase == videoBase ||
                subBase.startsWith("$videoBase.") ||
                subBase.startsWith("$videoBase ") ||
                subBase.startsWith("${videoBase}_") ||
                subBase.startsWith("$videoBase-")
        }

        val candidates = if (exactOrPrefix.isNotEmpty()) {
            exactOrPrefix
        } else {
            // If there's only 1 video in the folder, attach any subtitles in that folder
            val videoCount = folderItems.count { it.isVideo }
            if (videoCount == 1) subtitleFiles else emptyList()
        }

        // Prioritize Arabic subtitles first
        return candidates.sortedByDescending { sub ->
            val lower = sub.name.lowercase(Locale.US)
            when {
                lower.contains(".ar.") || lower.contains(".ara.") || lower.contains("arabic") || lower.contains("عرب") -> 3
                lower.contains(".en.") || lower.contains(".eng.") || lower.contains("english") -> 2
                else -> 1
            }
        }
    }

    fun isValidHost(host: String): Boolean {
        val clean = host.trim()
        if (clean.isEmpty() || clean.length > 253) return false
        if (clean.any { it.isWhitespace() || it.isISOControl() || it == '/' || it == '\\' }) return false
        return true
    }

    fun guessMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts", "m2ts", "mts" -> "video/mp2t"
            "flv" -> "video/x-flv"
            "wmv" -> "video/x-ms-wmv"
            "mpg", "mpeg" -> "video/mpeg"
            "srt" -> "application/x-subrip; charset=utf-8"
            "vtt" -> "text/vtt; charset=utf-8"
            "ass", "ssa" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
    }
}
