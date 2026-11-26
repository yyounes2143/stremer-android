package com.streamer.android.data.torrent

import com.streamer.android.data.model.TorrentPackFile
import kotlinx.coroutines.flow.StateFlow
import java.net.URLEncoder
import java.util.Locale

/**
 * User-configurable torrent streaming engine routing strategy:
 * - EMBEDDED_TORRSERVE: Default zero-setup experience — launches the bundled official TorrServer
 *   MatriX native binary inside Streamer (`127.0.0.1:8095`) in RAM ResponsiveMode just like Stremio!
 * - EXTERNAL_TORRSERVE: Connects to an external TorrServe app or LAN/NAS server (`127.0.0.1:8090` etc.).
 * - BUILTIN_ONLY: Fallback libtorrent4j sequential engine.
 */
enum class TorrentEngineMode(val key: String) {
    EMBEDDED_TORRSERVE("EMBEDDED_TORRSERVE"),
    EXTERNAL_TORRSERVE("EXTERNAL_TORRSERVE"),
    BUILTIN_ONLY("BUILTIN_ONLY");

    companion object {
        fun fromKey(raw: String?): TorrentEngineMode = when (raw?.trim()?.uppercase(Locale.US)) {
            "BUILTIN_ONLY", "BUILTIN" -> BUILTIN_ONLY
            "EXTERNAL_TORRSERVE", "TORRSERVE_ONLY", "TORRSERVE" -> EXTERNAL_TORRSERVE
            else -> EMBEDDED_TORRSERVE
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
        "tracker.openbittorrent.com"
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
        "udp://tracker.tryhackx.org:6969/announce"
    )

    val LIVE_HTTP_ANNOUNCE_TRACKERS: List<String> = listOf(
        "http://tracker.opentrackr.org:1337/announce",
        "https://tracker.opentrackr.org:443/announce",
        "http://tracker.dler.org:6969/announce",
        "http://open.acgnxtracker.com:80/announce",
        "http://tracker.mywaifu.best:6969/announce",
        "https://tracker.bt4g.com:443/announce"
    )

    val LIVE_HTTP_SCRAPE_TRACKERS: List<String> = listOf(
        "http://tracker.opentrackr.org:1337/scrape",
        "https://tracker.opentrackr.org:443/scrape",
        "http://tracker.dler.org:6969/scrape",
        "http://open.acgnxtracker.com:80/scrape"
    )

    val ALL_LIVE_TRACKERS: List<String> = (LIVE_UDP_TRACKERS + LIVE_HTTP_ANNOUNCE_TRACKERS).distinct()

    fun filterHealthyTrackers(rawTrackers: List<String>): List<String> {
        val cleaned = rawTrackers
            .map { it.trim() }
            .filter { tr ->
                tr.isNotBlank() &&
                    (tr.startsWith("udp://", true) || tr.startsWith("http://", true) || tr.startsWith("https://", true)) &&
                    DEAD_TRACKER_HOSTS.none { dead -> tr.contains(dead, ignoreCase = true) }
            }
        return (cleaned + ALL_LIVE_TRACKERS).distinct()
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
        val trackers = filterHealthyTrackers(fromSources)
        val trackerParams = trackers.joinToString("") { "&tr=${URLEncoder.encode(it, "UTF-8")}" }
        return if (!existingMagnet.isNullOrBlank() && existingMagnet.startsWith("magnet:", ignoreCase = true)) {
            if (existingMagnet.contains("&tr=")) {
                // Append live HTTP trackers if the magnet didn't include any HTTP/HTTPS trackers
                if (!existingMagnet.contains("http%3A", ignoreCase = true) &&
                    !existingMagnet.contains("https%3A", ignoreCase = true)
                ) {
                    val httpOnly = LIVE_HTTP_ANNOUNCE_TRACKERS.joinToString("") { "&tr=${URLEncoder.encode(it, "UTF-8")}" }
                    "$existingMagnet$httpOnly"
                } else {
                    existingMagnet
                }
            } else {
                "$existingMagnet$trackerParams"
            }
        } else {
            "magnet:?xt=urn:btih:$cleanHash&dn=$encodedName$trackerParams"
        }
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
