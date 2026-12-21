package com.streamer.android.data.torrent

import com.streamer.android.data.model.TorrentPackFile
import kotlinx.coroutines.flow.StateFlow
import java.net.URLEncoder
import java.util.Locale

/**
 * User-configurable torrent streaming engine routing strategy:
 * - BUILTIN_ONLY: Strictly uses built-in libtorrent4j RAM engine in ALL cases (never starts Webtor-Core).
 * - EMBEDDED_TORRSERVE: Strictly uses embedded Webtor-Core v2.0 engine in ALL cases (never starts libtorrent4j).
 * - AUTO: Smart automatic mode — picks Webtor-Core v2.0 first with seamless fallback to libtorrent RAM if needed.
 */
enum class TorrentEngineMode(val key: String) {
    BUILTIN_ONLY("BUILTIN_ONLY"),
    EMBEDDED_TORRSERVE("EMBEDDED_TORRSERVE"),
    AUTO("AUTO");

    companion object {
        fun fromKey(raw: String?): TorrentEngineMode = when (raw?.trim()?.uppercase(Locale.US)) {
            "EMBEDDED_TORRSERVE", "WEBTOR", "WEBTOR_ONLY" -> EMBEDDED_TORRSERVE
            "AUTO", "SMART_AUTO", "EXTERNAL_TORRSERVE", "TORRSERVE_ONLY", "TORRSERVE" -> AUTO
            else -> BUILTIN_ONLY
        }
    }
}

/**
 * User-selectable Torrent download backend:
 * - GHOST_LIBTORRENT: Exact Ghost-Downloader-3 `bittorrent_pack` clean libtorrent4j session (default).
 * - TORRSERVE_HTTP: Streams the torrent file from our Embedded TorrServer HTTP endpoint straight to disk.
 */
enum class TorrentDownloadEngineMode(val key: String) {
    GHOST_LIBTORRENT("GHOST_LIBTORRENT"),
    TORRSERVE_HTTP("TORRSERVE_HTTP");

    companion object {
        fun fromKey(raw: String?): TorrentDownloadEngineMode = when (raw?.trim()?.uppercase(Locale.US)) {
            "TORRSERVE_HTTP", "TORRSERVE" -> TORRSERVE_HTTP
            else -> GHOST_LIBTORRENT
        }
    }
}

data class TorrServerStatus(
    val isAvailable: Boolean,
    val baseUrl: String,
    val version: String = "",
    val latencyMs: Long = 0L,
    val tunedForInstantStart: Boolean = false,
    val errorMessage: String? = null
)

data class TorrServerFileStat(
    val id: Int, // 1-based file index in TorrServer MatriX API
    val path: String,
    val length: Long
)

data class TorrServerTorrentInfo(
    val hash: String,
    val title: String,
    val stat: Int,
    val statString: String,
    val downloadSpeedBps: Long,
    val activePeers: Int,
    val totalPeers: Int,
    val connectedSeeders: Int,
    val torrentSize: Long,
    val preloadedBytes: Long,
    val preloadSize: Long,
    val files: List<TorrServerFileStat>
)

/**
 * Unified backend contract implemented by both the built-in libtorrent4j engine and TorrServer bridge,
 * enabling strict single-active-engine arbitration (never running two engines on the same torrent).
 */
interface TorrentEngineBackend {
    val id: String
    val state: StateFlow<TorrentStreamState>
    suspend fun isAvailable(): Boolean
    fun startStream(
        infoHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String>,
        displayName: String,
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)? = null
    )
    suspend fun stopStreamSync()
}

/**
 * Single verified source of truth for live BitTorrent trackers across streaming, probing, and downloads.
 * Removes the 5 dead trackers identified in benchmark diagnostics (`moeking`, `tiny-vps`, `tamersunion`,
 * `gbitt`, `openbittorrent`) and ensures healthy HTTP/HTTPS + UDP trackers so peer discovery succeeds
 * even on networks that filter UDP.
 */
object VerifiedPublicTrackers {

    val DEAD_TRACKER_HOSTS: Set<String> = setOf(
        "tracker.moeking.me",
        "tracker.tiny-vps.com",
        "tracker.tamersunion.org",
        "tracker.gbitt.info",
        "tracker-udp.gbitt.info",
        "tracker.openbittorrent.com",
        "tracker.publicbt.com"
    )

    val LIVE_UDP_TRACKERS: List<String> = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.filemail.com:6969/announce",
        "udp://tracker.nyaa.vc:6969/announce",
        "udp://tracker.bittor.pw:1337/announce",
        "udp://p4p.arenabg.com:1337/announce",
        "udp://tracker.tryhackx.org:6969/announce",
        "udp://tracker-udp.gbitt.info:80/announce",
        "udp://opentor.org:2710/announce",
        "udp://tracker.srv00.com:6969/announce",
        "udp://uploads.gamecoast.net:6969/announce"
    ).filter { tr -> DEAD_TRACKER_HOSTS.none { dead -> tr.contains(dead, ignoreCase = true) } }

    val LIVE_HTTP_ANNOUNCE_TRACKERS: List<String> = listOf(
        "http://tracker.opentrackr.org:1337/announce",
        "https://tracker.opentrackr.org:443/announce",
        "http://tracker.dler.org:6969/announce",
        "http://open.acgnxtracker.com:80/announce",
        "http://tracker.mywaifu.best:6969/announce",
        "https://tracker.bt4g.com:443/announce",
        "https://tracker.tamersunion.org:443/announce",
        "http://tracker.files.fm:6969/announce"
    ).filter { tr -> DEAD_TRACKER_HOSTS.none { dead -> tr.contains(dead, ignoreCase = true) } }

    val LIVE_HTTP_SCRAPE_TRACKERS: List<String> = listOf(
        "http://tracker.opentrackr.org:1337/scrape",
        "https://tracker.opentrackr.org:443/scrape",
        "http://tracker.dler.org:6969/scrape",
        "http://open.acgnxtracker.com:80/scrape"
    )

    val ALL_LIVE_TRACKERS: List<String> = (LIVE_UDP_TRACKERS + LIVE_HTTP_ANNOUNCE_TRACKERS).distinct()

    @Volatile
    private var dynamicExtraTrackers: List<String> = emptyList()

    private const val LIVE_TRACKERS_CACHE_FILE = "live_trackers_best_v1.txt"
    private const val LIVE_TRACKERS_TTL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_DYNAMIC_TRACKERS = 28

    private val LIVE_TRACKER_FEED_URLS = listOf(
        "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt",
        "https://cf.trackerslist.com/best.txt"
    )

    fun effectiveLiveTrackers(): List<String> {
        val extras = dynamicExtraTrackers
        return if (extras.isEmpty()) ALL_LIVE_TRACKERS else (ALL_LIVE_TRACKERS + extras).distinct()
    }

    /**
     * Loads any previously cached fresh trackers from disk immediately (<1ms) and refreshes
     * once every 24h in the background so medium & weak torrents always reach live public trackers.
     */
    fun loadCachedTrackers(cacheDir: java.io.File) {
        runCatching {
            val file = java.io.File(cacheDir, LIVE_TRACKERS_CACHE_FILE)
            if (!file.exists()) return
            val parsed = parseAndFilterTrackerLines(file.readText())
            if (parsed.isNotEmpty()) {
                dynamicExtraTrackers = parsed
            }
        }
    }

    fun refreshLiveTrackersIfStale(cacheDir: java.io.File, client: okhttp3.OkHttpClient) {
        loadCachedTrackers(cacheDir)
        runCatching {
            val file = java.io.File(cacheDir, LIVE_TRACKERS_CACHE_FILE)
            val ageMs = System.currentTimeMillis() - file.lastModified()
            if (file.exists() && file.length() > 64L && ageMs in 0L..LIVE_TRACKERS_TTL_MS) {
                return
            }
            val shortClient = client.newBuilder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            for (feedUrl in LIVE_TRACKER_FEED_URLS) {
                val fetched = runCatching {
                    val req = okhttp3.Request.Builder()
                        .url(feedUrl)
                        .header("User-Agent", "Streamer/4.9.2")
                        .get()
                        .build()
                    shortClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        resp.body?.string()
                    }
                }.getOrNull()
                if (!fetched.isNullOrBlank()) {
                    val parsed = parseAndFilterTrackerLines(fetched)
                    if (parsed.size >= 5) {
                        dynamicExtraTrackers = parsed
                        val tmp = java.io.File(cacheDir, "$LIVE_TRACKERS_CACHE_FILE.tmp")
                        tmp.writeText(parsed.joinToString("\n"))
                        tmp.renameTo(file)
                        return
                    }
                }
            }
        }
    }

    internal fun parseAndFilterTrackerLines(rawText: String): List<String> {
        return rawText
            .lineSequence()
            .map { it.trim() }
            .filter { tr ->
                tr.isNotBlank() &&
                    !tr.startsWith("#") &&
                    (tr.startsWith("udp://", true) || tr.startsWith("http://", true) || tr.startsWith("https://", true)) &&
                    DEAD_TRACKER_HOSTS.none { dead -> tr.contains(dead, ignoreCase = true) }
            }
            .distinct()
            .take(MAX_DYNAMIC_TRACKERS)
            .toList()
    }

    const val MAX_MAGNET_TRACKERS: Int = 20
    const val MAX_SOURCE_SWARM_TRACKERS: Int = 12

    fun filterHealthyTrackers(rawTrackers: List<String>): List<String> {
        val cleaned = rawTrackers
            .map { it.trim() }
            .filter { tr ->
                tr.isNotBlank() &&
                    (tr.startsWith("udp://", true) || tr.startsWith("http://", true) || tr.startsWith("https://", true)) &&
                    DEAD_TRACKER_HOSTS.none { dead -> tr.contains(dead, ignoreCase = true) }
            }
        return (cleaned + effectiveLiveTrackers()).distinct()
    }

    /**
     * Returns a fast, swarm-first subset of verified UDP + HTTP/HTTPS trackers (capped at [maxTotal]):
     * Preserves up to 12 healthy swarm-specific trackers from Stremio/Torrentio `stream.sources` and
     * `.torrent` files FIRST (matching Stremio's exact seeder discovery!), then supplements with
     * verified public UDP + HTTP/HTTPS trackers without flooding Android UDP/DNS sockets.
     */
    fun selectLeanFastTrackers(
        rawTrackers: List<String>,
        maxTotal: Int = MAX_MAGNET_TRACKERS
    ): List<String> {
        val safeMax = maxTotal.coerceAtLeast(4)
        val out = LinkedHashSet<String>(safeMax)

        fun tryAdd(tr: String, limit: Int = safeMax) {
            if (out.size >= limit) return
            val trimmed = tr.trim()
            if (trimmed.isBlank()) return
            val validScheme = trimmed.startsWith("udp://", true) ||
                trimmed.startsWith("http://", true) ||
                trimmed.startsWith("https://", true)
            if (!validScheme) return
            if (DEAD_TRACKER_HOSTS.any { dead -> trimmed.contains(dead, ignoreCase = true) }) return
            out.add(trimmed)
        }

        // 1) Preserve up to 12 healthy swarm-specific trackers from Torrentio/Stremio addon & `.torrent` FIRST
        val sourceLimit = minOf(MAX_SOURCE_SWARM_TRACKERS, (safeMax - 3).coerceAtLeast(4))
        var sourceAdded = 0
        for (raw in rawTrackers) {
            if (sourceAdded >= sourceLimit) break
            val before = out.size
            tryAdd(raw)
            if (out.size > before) sourceAdded++
        }

        // 2) Reserve room for at least 3 verified HTTP/HTTPS trackers (critical on UDP-filtered mobile ISPs)
        val existingHttpCount = out.count { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val neededHttp = (3 - existingHttpCount).coerceAtLeast(0)
        val udpBudget = (safeMax - neededHttp).coerceAtLeast(out.size)
        for (tr in LIVE_UDP_TRACKERS) {
            if (out.size >= udpBudget) break
            tryAdd(tr, udpBudget)
        }

        // 3) Add verified HTTP/HTTPS announce trackers
        for (tr in LIVE_HTTP_ANNOUNCE_TRACKERS) {
            if (out.size >= safeMax) break
            tryAdd(tr, safeMax)
        }

        // 4) Fill any remaining slots with fresh dynamic best trackers
        for (tr in dynamicExtraTrackers) {
            if (out.size >= safeMax) break
            tryAdd(tr, safeMax)
        }

        return out.toList()
    }

    fun buildRichMagnetUri(
        infoHash: String,
        existingMagnet: String?,
        displayName: String,
        extraSources: List<String>
    ): String {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        val encodedName = URLEncoder.encode(displayName.take(80), "UTF-8")
        val fromSources = extraSources
            .filter { it.startsWith("tracker:", ignoreCase = true) }
            .map { it.substringAfter("tracker:") }

        if (!existingMagnet.isNullOrBlank() && existingMagnet.startsWith("magnet:", ignoreCase = true)) {
            if (existingMagnet.contains("&tr=")) {
                // Extract any existing trackers and merge missing swarm/HTTP trackers up to MAX_MAGNET_TRACKERS
                val existingEncodedCount = "&tr=".toRegex().findAll(existingMagnet).count()
                val remainingBudget = (MAX_MAGNET_TRACKERS - existingEncodedCount).coerceAtLeast(0)
                val extrasToAppend = LinkedHashSet<String>()
                for (tr in fromSources) {
                    if (extrasToAppend.size >= remainingBudget) break
                    val trimmed = tr.trim()
                    if (trimmed.isBlank()) continue
                    if (DEAD_TRACKER_HOSTS.any { dead -> trimmed.contains(dead, ignoreCase = true) }) continue
                    val enc = URLEncoder.encode(trimmed, "UTF-8")
                    if (!existingMagnet.contains(enc, ignoreCase = true)) {
                        extrasToAppend.add(enc)
                    }
                }
                val hasHttpAlready = existingMagnet.contains("http%3A", ignoreCase = true) ||
                    existingMagnet.contains("https%3A", ignoreCase = true) ||
                    extrasToAppend.any { it.startsWith("http%3A", true) || it.startsWith("https%3A", true) }
                if (!hasHttpAlready) {
                    for (tr in LIVE_HTTP_ANNOUNCE_TRACKERS.take(3)) {
                        val enc = URLEncoder.encode(tr, "UTF-8")
                        if (!existingMagnet.contains(enc, ignoreCase = true)) {
                            extrasToAppend.add(enc)
                        }
                    }
                }
                return if (extrasToAppend.isEmpty()) {
                    existingMagnet
                } else {
                    existingMagnet + extrasToAppend.joinToString("") { "&tr=$it" }
                }
            }
            val leanTrackers = selectLeanFastTrackers(fromSources, maxTotal = MAX_MAGNET_TRACKERS)
            val trackerParams = leanTrackers.joinToString("") { "&tr=${URLEncoder.encode(it, "UTF-8")}" }
            return "$existingMagnet$trackerParams"
        }

        val leanTrackers = selectLeanFastTrackers(fromSources, maxTotal = MAX_MAGNET_TRACKERS)
        val trackerParams = leanTrackers.joinToString("") { "&tr=${URLEncoder.encode(it, "UTF-8")}" }
        return "magnet:?xt=urn:btih:$cleanHash&dn=$encodedName$trackerParams"
    }

    /**
     * Pure deterministic startup-readiness helper for built-in libtorrent streaming:
     * Eliminates the double buffering wall by returning ready as soon as Piece 0 is on disk
     * (and for non-faststart MP4, waits briefly only for the tail moov piece up to 3.2s).
     */
    fun isStreamPiece0Ready(
        haveFirstPiece: Boolean,
        diskFileExistsAndNonEmpty: Boolean,
        isMp4Family: Boolean,
        mp4NeedsTailMoov: Boolean,
        haveLastPiece: Boolean,
        firstPiece: Int,
        lastPiece: Int,
        elapsedMs: Long
    ): Boolean {
        if (!haveFirstPiece || !diskFileExistsAndNonEmpty) return false
        if (!isMp4Family || !mp4NeedsTailMoov || lastPiece <= firstPiece) return true
        return haveLastPiece || elapsedMs >= 3_200L
    }
}
