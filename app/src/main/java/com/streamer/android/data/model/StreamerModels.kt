package com.streamer.android.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class StremioManifest(
    val id: String = "",
    val name: String = "",
    val version: String = "1.0.0",
    val description: String = "",
    val logo: String? = null,
    val background: String? = null,
    val types: List<String> = emptyList(),
    val catalogs: List<StremioCatalogDef> = emptyList(),
    val resources: List<JsonElement> = emptyList(),
    val idPrefixes: List<String>? = null
) {
    fun supportsResource(resourceName: String): Boolean {
        return resources.any { element ->
            when {
                element is JsonPrimitive -> element.contentOrNull == resourceName
                else -> runCatching { element.jsonObject["name"]?.jsonPrimitive?.contentOrNull == resourceName }
                    .getOrDefault(false)
            }
        }
    }
}

@Serializable
data class StremioCatalogDef(
    val type: String = "movie",
    val id: String = "",
    val name: String? = null,
    val genres: List<String> = emptyList(),
    val extra: List<StremioExtraDef> = emptyList(),
    val extraSupported: List<String> = emptyList()
) {
    val supportsSearch: Boolean
        get() = extra.any { it.name.equals("search", ignoreCase = true) } ||
            extraSupported.any { it.equals("search", ignoreCase = true) }
}

@Serializable
data class StremioExtraDef(
    val name: String = "",
    val isRequired: Boolean? = null,
    val options: List<String>? = null
)

@Serializable
data class StremioCatalogResponse(
    val metas: List<StremioMeta> = emptyList()
)

@Serializable
data class StremioMetaResponse(
    val meta: StremioMeta? = null
)

@Serializable
data class StremioMeta(
    val id: String = "",
    @SerialName("imdb_id")
    val imdbId: String? = null,
    val type: String = "movie",
    val name: String = "",
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val description: String? = null,
    val releaseInfo: JsonElement? = null,
    val year: JsonElement? = null,
    val imdbRating: JsonElement? = null,
    val runtime: JsonElement? = null,
    val genres: JsonElement? = null,
    val cast: JsonElement? = null,
    val director: JsonElement? = null,
    val country: String? = null,
    val videos: List<StremioVideo> = emptyList(),
    val trailers: List<StremioTrailer> = emptyList(),
    val trailerStreams: List<StremioTrailerStream> = emptyList()
) {
    val resolvedImdbId: String?
        get() = imdbId?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }
            ?: id.trim().takeIf { it.startsWith("tt", ignoreCase = true) }

    val resolvedReleaseInfo: String?
        get() = extractScalarString(releaseInfo) ?: extractScalarString(year)

    val resolvedImdbRating: String?
        get() = extractScalarString(imdbRating)
            ?.takeIf { it.isNotBlank() && !it.equals("N/A", ignoreCase = true) && !it.equals("0", ignoreCase = true) && !it.equals("0.0", ignoreCase = true) }

    val resolvedRuntime: String?
        get() = extractScalarString(runtime)

    val resolvedGenres: List<String>
        get() = extractStringList(genres)

    val resolvedCast: List<String>
        get() = extractStringList(cast)

    val resolvedDirectors: List<String>
        get() = extractStringList(director)

    companion object {
        internal fun extractScalarString(el: JsonElement?): String? {
            if (el == null || el is JsonNull) return null
            return when (el) {
                is JsonPrimitive -> el.contentOrNull?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                is JsonArray -> el.firstOrNull()?.let { extractScalarString(it) }
                else -> null
            }
        }

        internal fun extractStringList(el: JsonElement?): List<String> {
            if (el == null || el is JsonNull) return emptyList()
            return when (el) {
                is JsonArray -> el.mapNotNull { item ->
                    when (item) {
                        is JsonPrimitive -> item.contentOrNull?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                        is JsonObject -> item["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                        else -> null
                    }
                }
                is JsonPrimitive -> el.contentOrNull
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                    .orEmpty()
                else -> emptyList()
            }
        }
    }
}

@Serializable
data class StremioTrailer(
    val source: String = "",
    val type: String = "Trailer"
)

@Serializable
data class StremioTrailerStream(
    val title: String? = null,
    val ytId: String? = null
)

@Serializable
data class StremioVideo(
    val id: String = "",
    val title: String? = null,
    val name: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val number: Int? = null,
    val released: String? = null,
    val overview: String? = null,
    val description: String? = null,
    val thumbnail: String? = null,
    val imdbSeason: Int? = null,
    val imdbEpisode: Int? = null
)

@Serializable
data class StremioStreamsResponse(
    val streams: List<StremioStream> = emptyList()
)

@Serializable
data class StremioStream(
    val name: String? = null,
    val title: String? = null,
    val description: String? = null,
    val url: String? = null,
    val externalUrl: String? = null,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String> = emptyList(),
    @SerialName("behaviorHints")
    val behaviorHints: StremioBehaviorHints? = null
)

@Serializable
data class StremioBehaviorHints(
    val bingeGroup: String? = null,
    val filename: String? = null,
    val videoSize: Long? = null,
    val videoHash: String? = null,
    val notWebReady: Boolean? = null,
    val proxyHeaders: StremioProxyHeaders? = null
)

@Serializable
data class StremioProxyHeaders(
    val request: Map<String, String> = emptyMap(),
    val response: Map<String, String> = emptyMap()
)

@Serializable
data class StremioSubtitlesResponse(
    val subtitles: List<StremioSubtitle> = emptyList()
)

@Serializable
data class StremioSubtitle(
    val id: String = "",
    val url: String = "",
    val lang: String = "eng"
)

// Domain models used across ViewModels & UI
data class MediaItem(
    val id: String,
    val type: String,
    val title: String,
    val posterUrl: String?,
    val backgroundUrl: String?,
    val year: String?,
    val rating: String?,
    val description: String?,
    val genres: List<String> = emptyList(),
    val sourceAddonUrl: String = CINEMETA_BASE_URL,
    val imdbId: String? = null,
    val arabicTitle: String? = null
)

data class MediaDetail(
    val item: MediaItem,
    val runtime: String?,
    val cast: List<String>,
    val directors: List<String>,
    val episodes: List<EpisodeItem>,
    val trailerYoutubeId: String? = null,
    val initialSelectedSeason: Int? = null
)

data class PersonCredit(
    val name: String,
    val role: String, // "director" or "actor"
    val photoUrl: String? = null,
    val knownFor: String? = null
)

data class PersonProfile(
    val name: String,
    val role: String, // "director" or "actor"
    val photoUrl: String? = null,
    val imdbId: String? = null,
    val knownFor: String? = null,
    val bioArabic: String? = null,
    val bioOriginal: String? = null,
    val works: List<MediaItem> = emptyList()
)

data class LocalizedMediaContent(
    val titleArabic: String? = null,
    val descriptionArabic: String? = null,
    val genresArabic: List<String> = emptyList(),
    val runtimeArabic: String? = null,
    val episodeOverviewsArabic: Map<String, String> = emptyMap()
)

data class EpisodeItem(
    val id: String,
    val title: String,
    val season: Int,
    val episode: Int,
    val overview: String?,
    val thumbnailUrl: String?,
    val released: String?,
    val bridgedImdbSeason: Int? = null,
    val bridgedImdbEpisode: Int? = null
)

data class ResolvedStream(
    val id: String,
    val addonName: String,
    val title: String,
    val qualityBadge: String,
    val url: String?,
    val externalUrl: String?,
    val infoHash: String?,
    val fileIdx: Int? = null,
    val magnetUrl: String? = null,
    val fileSizeLabel: String?,
    val isDebridCached: Boolean,
    val isPlayableDirectly: Boolean,
    val isWebEmbed: Boolean = false,
    val seeders: Int = 0,
    val sizeBytes: Long = 0L,
    val codecTag: String? = null,
    val dynamicRangeTag: String? = null,
    val audioTag: String? = null,
    val sourceTag: String? = null,
    val filename: String? = null,
    val bingeGroup: String? = null,
    val releaseGroup: String? = null,
    val sources: List<String> = emptyList(),
    val proxyHeaders: Map<String, String> = emptyMap(),
    val isSeasonPack: Boolean = false,
    val isVerifiedSeasonPack: Boolean = false,
    val packEpisodeCountHint: Int? = null,
    val hintedSubtitleLangs: List<String> = emptyList()
) {
    val resolvedInfoHash: String?
        get() {
            val direct = infoHash?.trim()?.lowercase()?.takeIf { it.length == 40 }
            if (direct != null) return direct
            val u = url ?: return null
            val match = EMBEDDED_HASH_REGEX.find(u) ?: return null
            return match.groupValues.getOrNull(1)?.lowercase()
        }

    /** True if this Debrid link is NOT cached yet (e.g. [RD download]) — MUST NOT be auto-probed! */
    val isUncachedDebridDownload: Boolean
        get() {
            val t = title.lowercase()
            return "[rd download]" in t ||
                "[ad download]" in t ||
                "[tb download]" in t ||
                "[pm download]" in t ||
                "[dl download]" in t ||
                "⏳" in title
        }

    val primaryUri: String
        get() = url?.takeIf { it.isNotBlank() }
            ?: externalUrl?.takeIf { it.isNotBlank() }
            ?: magnetUrl?.takeIf { it.isNotBlank() }
            ?: ""

    val trackCacheKey: String
        get() {
            val hash = resolvedInfoHash
            return when {
                !hash.isNullOrBlank() -> "bt:$hash:${fileIdx ?: -1}"
                !url.isNullOrBlank() -> "url:${url.substringBefore('?').hashCode()}"
                else -> "id:$id"
            }
        }

    val searchableText: String
        get() = listOfNotNull(
            title,
            addonName,
            qualityBadge,
            codecTag,
            dynamicRangeTag,
            audioTag,
            sourceTag,
            filename,
            releaseGroup,
            fileSizeLabel,
            if (isSeasonPack) "pack season complete batch حزمة موسم كامل" else null,
            hintedSubtitleLangs.joinToString(" "),
            if (isDebridCached) "debrid cached rd+ ad+ pm+ tb+" else "p2p torrent"
        ).joinToString(" ").lowercase()

    companion object {
        private val EMBEDDED_HASH_REGEX = Regex("""(?i)(?:/resolve/[^/]+/[^/]+/|btih:|/)([0-9a-f]{40})(?:/|\?|$)""")
    }
}

enum class SeasonZeroMode(val key: String) {
    HIDE("HIDE"),
    SPECIALS_END("SPECIALS_END");

    companion object {
        fun fromKey(key: String?): SeasonZeroMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: HIDE
    }
}

enum class TurboNetworkMode(val key: String) {
    ADAPTIVE("ADAPTIVE"),
    ALWAYS_TURBO("ALWAYS"),
    DATA_SAVER("SAVER");

    companion object {
        fun fromKey(key: String?): TurboNetworkMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: ADAPTIVE
    }
}

enum class StreamSpeedTier(val rank: Int) {
    EXCELLENT(4),
    GOOD(3),
    FAIR(2),
    SLOW(1),
    DEAD(0)
}

data class StreamSpeedProbeResult(
    val streamId: String,
    val isDirectHttp: Boolean,
    val tier: StreamSpeedTier,
    val score: Double,
    val topsisScore: Double = 0.0, // 0..100 Fixed-Ideal TOPSIS score (Speed-First)
    val headroomRatio: Double? = null, // e.g., 5.4x (estimated/measured throughput / required bitrate)
    val latencyMs: Long = -1L,
    val serverTtfbMs: Long = -1L,
    val speedBps: Long = 0L,
    val tailGoodputBps: Long = 0L,
    val liveSeeders: Int? = null,
    val liveLeechers: Int? = null,
    val verifiedPeerCount: Int = 0,
    val piece0Verified: Boolean = false,
    val isWarmReady: Boolean = false,
    val finalCdnUrl: String? = null,
    val probeStage: Int = 1, // 1 = Batch Scrape/Initial, 2 = Deep Live Verified
    val trackerResponded: Boolean = false,
    val httpStatusCode: Int? = null,
    val errorNote: String? = null,
    val discoveredTracks: EmbeddedMediaTracks? = null
)

data class BatchSpeedTestProgress(
    val isRunning: Boolean = false,
    val isAutoRunning: Boolean = false,
    val testedCount: Int = 0,
    val totalCount: Int = 0,
    val deepProbedCount: Int = 0,
    val deepTotalCount: Int = 0,
    val isMeteredNetwork: Boolean = false,
    val isTurboActive: Boolean = true,
    val elapsedMs: Long = 0L,
    val summaryMessage: String? = null
)

data class BatchArabicScanState(
    val isScanning: Boolean = false,
    val totalCandidates: Int = 0,
    val completedCount: Int = 0,
    val arabicMatchesCount: Int = 0,
    val activeRescueCount: Int = 0,
    val elapsedMs: Long = 0L,
    val wasCancelled: Boolean = false,
    val hasCompletedOnce: Boolean = false
) {
    val progressFraction: Float
        get() = if (totalCandidates <= 0) 0f else (completedCount.toFloat() / totalCandidates.toFloat()).coerceIn(0f, 1f)
}

@Serializable
data class EmbeddedTrackInfo(
    val languageCode: String,
    val languageNameAr: String,
    val languageNameEn: String,
    val trackName: String? = null,
    val codec: String = "",
    val isForced: Boolean = false,
    val isArabic: Boolean = false,
    val trackNumber: Int? = null,
    val isHearingImpaired: Boolean = false,
    val isLanguageExplicit: Boolean = true,
    val isSidecarFile: Boolean = false,
    val inferredByContent: Boolean = false
)

@Serializable
data class EmbeddedMediaTracks(
    val containerFormat: String = "MKV",
    val subtitleTracks: List<EmbeddedTrackInfo> = emptyList(),
    val audioTracks: List<EmbeddedTrackInfo> = emptyList(),
    val isVerifiedFromHeader: Boolean = true,
    val durationSeconds: Double? = null,
    val sidecarSubtitleCount: Int = 0,
    val detectionSource: String = "HEADER", // HEADER, SIDECAR, DEBRID_API, MEDIA3, CONTENT_SNIFF
    val errorMessage: String? = null,
    val inspectedAt: Long = System.currentTimeMillis()
) {
    val hasArabicSubtitle: Boolean
        get() = subtitleTracks.any { it.isArabic || it.languageCode == "ara" }

    val hasFullArabicSubtitle: Boolean
        get() = subtitleTracks.any { (it.isArabic || it.languageCode == "ara") && !it.isForced }

    val hasForcedOnlyArabic: Boolean
        get() = hasArabicSubtitle && !hasFullArabicSubtitle

    val distinctSubtitleLanguages: List<EmbeddedTrackInfo>
        get() = subtitleTracks
            .sortedWith(
                compareByDescending<EmbeddedTrackInfo> { it.isArabic && !it.isForced }
                    .thenByDescending { it.isArabic }
                    .thenBy { it.isForced }
                    .thenBy { it.isSidecarFile }
            )
            .distinctBy { it.languageCode }
}

data class TorrentPackFile(
    val infoHash: String,
    val fileIdx: Int,
    val fileName: String,
    val relativePath: String,
    val sizeBytes: Long,
    val parsedSeason: Int? = null,
    val parsedEpisode: Int? = null,
    val isVideoFile: Boolean = true,
    val downloadStatus: String = "NONE",
    val localFilePath: String? = null
)

object DownloadStatus {
    const val QUEUED = "QUEUED"
    const val DOWNLOADING = "DOWNLOADING"
    const val PAUSED = "PAUSED"
    const val EXPORTING = "EXPORTING"
    const val COMPLETED = "COMPLETED"
    const val FAILED = "FAILED"
}

data class PlaybackSession(
    val streamUrl: String,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val magnetUrl: String? = null,
    val sources: List<String> = emptyList(),
    val proxyHeaders: Map<String, String> = emptyMap(),
    val isWebEmbed: Boolean = false,
    val title: String,
    val mediaId: String,
    val mediaType: String,
    val episodeId: String = "",
    val season: Int? = null,
    val episode: Int? = null,
    val subtitleLabel: String = "",
    val posterUrl: String = "",
    val startPositionMs: Long = 0L,
    val bingeGroup: String? = null,
    val releaseGroup: String? = null,
    val addonName: String = "",
    val qualityBadge: String = "",
    val codecTag: String? = null,
    val dynamicRangeTag: String? = null,
    val downloadId: String? = null,
    val isLocalOffline: Boolean = false,
    val isRouterNasStream: Boolean = false,
    val routerSidecarSubtitles: List<SubtitleTrack> = emptyList(),
    val routerSiblingPlaylist: List<com.streamer.android.data.nas.RouterPlaylistEntry> = emptyList(),
    val routerPlaylistIndex: Int = -1
)

data class SubtitleTrack(
    val id: String,
    val languageCode: String,
    val languageName: String,
    val url: String,
    val providerName: String,
    val isArabic: Boolean = false,
    val isLocalFile: Boolean = false,
    val extraHeaders: Map<String, String> = emptyMap()
)

data class CatalogSection(
    val id: String,
    val title: String,
    val type: String,
    val addonName: String,
    val items: List<MediaItem>
)

enum class ResolverProvider(
    val id: String,
    val displayName: String,
    val tagline: String,
    val portalUrl: String,
    val setupSteps: List<String>
) {
    REAL_DEBRID(
        id = "real_debrid",
        displayName = "Real-Debrid",
        tagline = "High-speed cached torrent & hoster unrestrictor",
        portalUrl = "https://real-debrid.com/apitoken",
        setupSteps = listOf(
            "Visit real-debrid.com and sign in to your account.",
            "Open real-debrid.com/apitoken to view your private API token.",
            "Copy and paste the API token below, then tap Verify Key."
        )
    ),
    TORBOX(
        id = "torbox",
        displayName = "TorBox",
        tagline = "Fast cloud torrent & Usenet instant streaming",
        portalUrl = "https://torbox.app/settings",
        setupSteps = listOf(
            "Sign in to torbox.app and open Settings.",
            "Scroll to API Key and copy your TorBox API token.",
            "Paste the token below to enable instant TorBox streams."
        )
    ),
    ALL_DEBRID(
        id = "all_debrid",
        displayName = "AllDebrid",
        tagline = "Multi-hoster & instant cached stream resolver",
        portalUrl = "https://alldebrid.com/apikeys/",
        setupSteps = listOf(
            "Log in at alldebrid.com and navigate to alldebrid.com/apikeys/.",
            "Click Generate under the API Key section.",
            "Paste the generated key below and verify your connection."
        )
    ),
    PREMIUMIZE(
        id = "premiumize",
        displayName = "Premiumize",
        tagline = "Cloud torrenting, Usenet, and VPN-backed streams",
        portalUrl = "https://www.premiumize.me/account",
        setupSteps = listOf(
            "Sign in to premiumize.me and open your Account page.",
            "Scroll down to the API Key section and copy your key.",
            "Paste the API key below to unlock Premiumize resolution."
        )
    ),
    DEBRID_LINK(
        id = "debrid_link",
        displayName = "DebridLink",
        tagline = "Seedbox & debrid streaming accelerator",
        portalUrl = "https://debrid-link.com/webapp/account",
        setupSteps = listOf(
            "Visit debrid-link.com and open your Webapp Account settings.",
            "In the Passkey / API section, click Show to reveal your key.",
            "Paste the key below and test your account status."
        )
    ),
    OFFCLOUD(
        id = "offcloud",
        displayName = "Offcloud",
        tagline = "Remote cloud fetch & instant stream cache",
        portalUrl = "https://offcloud.com/#/account",
        setupSteps = listOf(
            "Log in at offcloud.com and open Settings -> Account.",
            "Select the API Key tab to display your key.",
            "Copy and paste the key below."
        )
    ),
    ORIONOID(
        id = "orionoid",
        displayName = "Orionoid",
        tagline = "Metadata & indexed stream link aggregator",
        portalUrl = "https://panel.orionoid.com/",
        setupSteps = listOf(
            "Create or sign in to your account at orionoid.com.",
            "Open panel.orionoid.com and click Generate under API Key.",
            "Paste the Orionoid API key below."
        )
    ),
    EASYNEWS(
        id = "easynews",
        displayName = "Easynews",
        tagline = "Direct HTTP Usenet video streaming",
        portalUrl = "https://www.easynews.com/",
        setupSteps = listOf(
            "Enter your Easynews credentials in username:password format.",
            "Used with Easynews Stremio addons and direct Usenet links."
        )
    )
}

data class ResolverState(
    val provider: ResolverProvider,
    val apiKey: String = "",
    val isVerified: Boolean = false,
    val accountSummary: String? = null
)

data class AddonPreset(
    val name: String,
    val category: String,
    val description: String,
    val descriptionAr: String,
    val manifestUrl: String,
    val configureUrl: String
)

const val CINEMETA_MANIFEST_URL = "https://v3-cinemeta.strem.io/manifest.json"
const val CINEMETA_BASE_URL = "https://v3-cinemeta.strem.io"
const val TMDB_MANIFEST_URL = "https://94c8cb9f702d-tmdb-addon.baby-beamup.club/manifest.json"
const val OPENSUBTITLES_MANIFEST_URL = "https://opensubtitles-v3.strem.io/manifest.json"
const val SUBDL_MANIFEST_URL = "https://subdl.strem.top/manifest.json"
const val SUBSOURCE_MANIFEST_URL = "https://subsource.strem.bar/manifest.json"
const val TORRENTIO_MANIFEST_URL = "https://torrentio.strem.fun/manifest.json"
const val COMET_MANIFEST_URL = "https://comet.elfhosted.com/manifest.json"
const val MEDIAFUSION_MANIFEST_URL = "https://mediafusion.elfhosted.com/manifest.json"

const val KITSU_ANIME_BASE_URL = "https://anime-kitsu.strem.fun"

enum class LibraryUpdateFilter {
    ALL,
    SERIES,
    ANIME
}

data class EpisodeReleaseCardItem(
    val mediaId: String,
    val type: String,
    val title: String,
    val posterUrl: String?,
    val backdropUrl: String?,
    val rating: String?,
    val year: String?,
    val season: Int,
    val episode: Int,
    val episodeTitle: String,
    val releasedDate: String?,
    val daysSinceRelease: Long? = null,
    val isNewRelease: Boolean = false,
    val isUnwatched: Boolean = false,
    val isAnime: Boolean = false,
    val isFromLibrary: Boolean = false,
    val unreadEpisodesCount: Int = 0,
    val airTimeLabel: String? = null,
    val airingAtEpochSec: Long? = null,
    val isAlreadyAired: Boolean = true,
    val sourceAddonUrl: String = CINEMETA_BASE_URL,
    val secondaryTitle: String? = null
) {
    val episodeCode: String
        get() = if (isAnime && season <= 1 && episode > 0) {
            "EP $episode"
        } else {
            String.format(java.util.Locale.US, "S%02dE%02d", season, episode)
        }

    fun toMediaItem(): MediaItem = MediaItem(
        id = mediaId,
        type = type,
        title = title,
        posterUrl = posterUrl,
        backgroundUrl = backdropUrl,
        year = year,
        rating = rating,
        description = episodeTitle.takeIf { it.isNotBlank() },
        sourceAddonUrl = sourceAddonUrl
    )
}

data class TodayAnimeScheduleResult(
    val airedToday: List<EpisodeReleaseCardItem> = emptyList(),
    val nextUpcomingTitle: String? = null,
    val nextUpcomingEpisode: Int? = null,
    val nextUpcomingTimeLabel: String? = null
)

data class RecentAnimeReleasesPageResult(
    val items: List<EpisodeReleaseCardItem> = emptyList(),
    val nextPage: Int = 1,
    val hasNextPage: Boolean = false
)



