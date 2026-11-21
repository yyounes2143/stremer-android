package com.streamer.android.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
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
    val extra: List<StremioExtraDef> = emptyList()
) {
    val supportsSearch: Boolean
        get() = extra.any { it.name == "search" }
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
    val type: String = "movie",
    val name: String = "",
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val description: String? = null,
    val releaseInfo: String? = null,
    val imdbRating: String? = null,
    val runtime: String? = null,
    val genres: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val director: List<String> = emptyList(),
    val country: String? = null,
    val videos: List<StremioVideo> = emptyList()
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
    val thumbnail: String? = null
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
    val sourceAddonUrl: String = CINEMETA_BASE_URL
)

data class MediaDetail(
    val item: MediaItem,
    val runtime: String?,
    val cast: List<String>,
    val directors: List<String>,
    val episodes: List<EpisodeItem>
)

data class EpisodeItem(
    val id: String,
    val title: String,
    val season: Int,
    val episode: Int,
    val overview: String?,
    val thumbnailUrl: String?,
    val released: String?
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
    val sources: List<String> = emptyList(),
    val proxyHeaders: Map<String, String> = emptyMap()
) {
    val primaryUri: String
        get() = url?.takeIf { it.isNotBlank() }
            ?: externalUrl?.takeIf { it.isNotBlank() }
            ?: magnetUrl?.takeIf { it.isNotBlank() }
            ?: ""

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
            fileSizeLabel,
            if (isDebridCached) "debrid cached rd+ ad+ pm+ tb+" else "p2p torrent"
        ).joinToString(" ").lowercase()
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
    val subtitleLabel: String = "",
    val posterUrl: String = "",
    val startPositionMs: Long = 0L
)

data class SubtitleTrack(
    val id: String,
    val languageCode: String,
    val languageName: String,
    val url: String,
    val providerName: String,
    val isArabic: Boolean = false,
    val isLocalFile: Boolean = false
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
