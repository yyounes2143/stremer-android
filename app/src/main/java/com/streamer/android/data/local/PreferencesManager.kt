package com.streamer.android.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.streamer.android.data.model.ResolverProvider
import com.streamer.android.data.model.ResolverState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.util.UUID

private val Context.streamerDataStore: DataStore<Preferences> by preferencesDataStore(name = "streamer_prefs")

data class UserPreferences(
    val userId: String = "",
    val appLanguage: String = "ar",
    val preferredSubtitleLang: String = "ara",
    val subtitleTextScale: Float = 1.0f,
    val subtitleFontSizeSp: Float = 21f,
    val subtitleBottomPaddingDp: Float = 44f,
    val subtitleColorIndex: Int = 0, // 0=White, 1=Cinema Yellow, 2=Ice Cyan, 3=Soft Mint, 4=Warm Amber
    val subtitleBgOpacity: Float = 0.45f,
    val subtitleBold: Boolean = true,
    val subtitleFontId: Int = 0, // 0=Cairo, 1=Tajawal, 2=Almarai, 3=Noto Arabic, 4=Amiri
    val subtitleOutlineWidth: Float = 2.6f, // 0f..6f dp-equivalent stroke
    val subtitleOutlineColorIndex: Int = 0, // 0=Pure Black, 1=Deep Navy, 2=Dark Charcoal
    val subtitleShadowBlur: Float = 4.0f, // 0f..12f
    val subtitleBgCornerRadiusDp: Float = 10f, // 0f..22f
    val playerDecoderMode: String = "AUTO", // AUTO, SW, HW, HW_PLUS
    val playerEngine: String = "MPV", // MPV (REX libmpv + libass engine) or EXO (Media3 ExoPlayer)
    val preferExternalPlayer: Boolean = false,
    val autoPlayNextEpisode: Boolean = true,
    val traktUsername: String = "",
    val traktClientId: String = "",
    val traktAccessToken: String = "",
    val subsourceApiKey: String = "",
    val tmdbApiKey: String = "",
    val recentSearches: List<String> = emptyList(),
    val maxConcurrentDownloads: Int = 3,
    val httpDownloadSegments: Int = 12, // 2..16 parallel dynamic segments per file (auto stepped down on mobile)
    val customDownloadTreeUri: String = "",
    val customDownloadDisplayName: String = "",
    val downloadStorageConfirmed: Boolean = false,
    val continueWatchingAutoAdvance: Boolean = true,
    val seasonZeroMode: String = "HIDE", // HIDE (default) or SPECIALS_END
    val turboNetworkMode: String = "ADAPTIVE", // ADAPTIVE (Wi-Fi Turbo / Mobile Lite), ALWAYS_TURBO, DATA_SAVER
    val warmDhtOnStartup: Boolean = true,
    val autoSmartInspectTopLinks: Boolean = false,
    val torrentEngineMode: String = "BUILTIN_ONLY", // BUILTIN_ONLY (libtorrent RAM+Sub-Piece default), EMBEDDED_TORRSERVE (Webtor), EXTERNAL_TORRSERVE
    val torrServeUrl: String = "http://127.0.0.1:8090",
    val torrServeAutoTune: Boolean = true,
    val torrentDownloadEngine: String = "GHOST_LIBTORRENT", // GHOST_LIBTORRENT or TORRSERVE_HTTP
    val downloadSubtitleMaxCount: Int = 0, // 0 = All available Arabic subtitles, or 1..25 cap per downloaded item
    val routerStorageEnabled: Boolean = false,
    val routerProtocol: String = "SMB", // SMB or FTP
    val routerHost: String = "",
    val routerPort: Int = 445,
    val routerShareName: String = "",
    val routerUsername: String = "",
    val routerBasePath: String = "",
    val routerBufferSizeMb: Int = 32, // 16, 32, or 64 MB RAM read-ahead ring buffer
    val routerTurboPrefetch: Boolean = true,
    val routerDownloadEnabled: Boolean = false,
    val routerDownloadFolderPath: String = "",
    val routerDownloadWriteVerified: Boolean = false,
    val resolverStates: List<ResolverState> = emptyList()
)

class PreferencesManager(private val context: Context) {

    private object Keys {
        val USER_ID = stringPreferencesKey("user_id")
        val APP_LANGUAGE = stringPreferencesKey("app_language")
        val SUBTITLE_LANG = stringPreferencesKey("subtitle_lang")
        val SUBTITLE_SCALE = floatPreferencesKey("subtitle_scale")
        val SUBTITLE_FONT_SIZE = floatPreferencesKey("subtitle_font_size_sp")
        val SUBTITLE_BOTTOM_PADDING = floatPreferencesKey("subtitle_bottom_padding_dp")
        val SUBTITLE_COLOR_INDEX = intPreferencesKey("subtitle_color_index")
        val SUBTITLE_BG_OPACITY = floatPreferencesKey("subtitle_bg_opacity")
        val SUBTITLE_BOLD = booleanPreferencesKey("subtitle_bold")
        val SUBTITLE_FONT_ID = intPreferencesKey("subtitle_font_id")
        val SUBTITLE_OUTLINE_WIDTH = floatPreferencesKey("subtitle_outline_width")
        val SUBTITLE_OUTLINE_COLOR_INDEX = intPreferencesKey("subtitle_outline_color_index")
        val SUBTITLE_SHADOW_BLUR = floatPreferencesKey("subtitle_shadow_blur")
        val SUBTITLE_BG_CORNER_RADIUS = floatPreferencesKey("subtitle_bg_corner_radius_dp")
        val PLAYER_DECODER_MODE = stringPreferencesKey("player_decoder_mode")
        val PLAYER_ENGINE = stringPreferencesKey("player_engine")
        val PREFER_EXTERNAL_PLAYER = booleanPreferencesKey("prefer_external_player")
        val AUTO_PLAY_NEXT = booleanPreferencesKey("auto_play_next")
        val TRAKT_USERNAME = stringPreferencesKey("trakt_username")
        val TRAKT_CLIENT_ID = stringPreferencesKey("trakt_client_id")
        val TRAKT_ACCESS_TOKEN = stringPreferencesKey("trakt_access_token")
        val SUBSOURCE_API_KEY = stringPreferencesKey("subsource_api_key")
        val TMDB_API_KEY = stringPreferencesKey("tmdb_api_key")
        val RECENT_SEARCHES = stringPreferencesKey("recent_searches_v1")
        val MAX_CONCURRENT_DOWNLOADS = intPreferencesKey("max_concurrent_downloads")
        val HTTP_DOWNLOAD_SEGMENTS = intPreferencesKey("http_download_segments")
        val CUSTOM_DOWNLOAD_TREE_URI = stringPreferencesKey("custom_download_tree_uri")
        val CUSTOM_DOWNLOAD_DISPLAY_NAME = stringPreferencesKey("custom_download_display_name")
        val DOWNLOAD_STORAGE_CONFIRMED = booleanPreferencesKey("download_storage_confirmed")
        val CONTINUE_WATCHING_AUTO_ADVANCE = booleanPreferencesKey("continue_watching_auto_advance")
        val SEASON_ZERO_MODE = stringPreferencesKey("season_zero_mode")
        val TURBO_NETWORK_MODE = stringPreferencesKey("turbo_network_mode")
        val WARM_DHT_ON_STARTUP = booleanPreferencesKey("warm_dht_on_startup")
        val AUTO_SMART_INSPECT_TOP_LINKS = booleanPreferencesKey("auto_smart_inspect_top_links")
        val TORRENT_ENGINE_MODE = stringPreferencesKey("torrent_engine_mode")
        val TORRSERVE_URL = stringPreferencesKey("torrserve_url")
        val TORRSERVE_AUTO_TUNE = booleanPreferencesKey("torrserve_auto_tune")
        val TORRENT_DOWNLOAD_ENGINE = stringPreferencesKey("torrent_download_engine")
        val DOWNLOAD_SUBTITLE_MAX_COUNT = intPreferencesKey("download_subtitle_max_count")
        val ROUTER_STORAGE_ENABLED = booleanPreferencesKey("router_storage_enabled")
        val ROUTER_PROTOCOL = stringPreferencesKey("router_protocol")
        val ROUTER_HOST = stringPreferencesKey("router_host")
        val ROUTER_PORT = intPreferencesKey("router_port")
        val ROUTER_SHARE_NAME = stringPreferencesKey("router_share_name")
        val ROUTER_USERNAME = stringPreferencesKey("router_username")
        val ROUTER_BASE_PATH = stringPreferencesKey("router_base_path")
        val ROUTER_BUFFER_SIZE_MB = intPreferencesKey("router_buffer_size_mb")
        val ROUTER_TURBO_PREFETCH = booleanPreferencesKey("router_turbo_prefetch")
        val ROUTER_DOWNLOAD_ENABLED = booleanPreferencesKey("router_download_enabled")
        val ROUTER_DOWNLOAD_FOLDER_PATH = stringPreferencesKey("router_download_folder_path")
        val ROUTER_DOWNLOAD_WRITE_VERIFIED = booleanPreferencesKey("router_download_write_verified")

        fun resolverKey(provider: ResolverProvider) = stringPreferencesKey("resolver_key_${provider.id}")
        fun resolverVerified(provider: ResolverProvider) = booleanPreferencesKey("resolver_verified_${provider.id}")
        fun resolverSummary(provider: ResolverProvider) = stringPreferencesKey("resolver_summary_${provider.id}")
    }

    val preferencesFlow: Flow<UserPreferences> = context.streamerDataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs ->
        val resolvers = ResolverProvider.entries.map { provider ->
            ResolverState(
                provider = provider,
                apiKey = prefs[Keys.resolverKey(provider)].orEmpty(),
                isVerified = prefs[Keys.resolverVerified(provider)] ?: false,
                accountSummary = prefs[Keys.resolverSummary(provider)]
            )
        }
        UserPreferences(
            userId = prefs[Keys.USER_ID].orEmpty(),
            appLanguage = prefs[Keys.APP_LANGUAGE] ?: "ar",
            preferredSubtitleLang = prefs[Keys.SUBTITLE_LANG] ?: "ara",
            subtitleTextScale = prefs[Keys.SUBTITLE_SCALE] ?: 1.0f,
            subtitleFontSizeSp = prefs[Keys.SUBTITLE_FONT_SIZE] ?: 21f,
            subtitleBottomPaddingDp = prefs[Keys.SUBTITLE_BOTTOM_PADDING] ?: 44f,
            subtitleColorIndex = prefs[Keys.SUBTITLE_COLOR_INDEX] ?: 0,
            subtitleBgOpacity = prefs[Keys.SUBTITLE_BG_OPACITY] ?: 0.45f,
            subtitleBold = prefs[Keys.SUBTITLE_BOLD] ?: true,
            subtitleFontId = (prefs[Keys.SUBTITLE_FONT_ID] ?: 0).coerceIn(0, com.streamer.android.ui.theme.SubtitleFontCatalog.maxId),
            subtitleOutlineWidth = (prefs[Keys.SUBTITLE_OUTLINE_WIDTH] ?: 2.6f).coerceIn(0f, 6f),
            subtitleOutlineColorIndex = (prefs[Keys.SUBTITLE_OUTLINE_COLOR_INDEX] ?: 0).coerceIn(0, 2),
            subtitleShadowBlur = (prefs[Keys.SUBTITLE_SHADOW_BLUR] ?: 4.0f).coerceIn(0f, 12f),
            subtitleBgCornerRadiusDp = (prefs[Keys.SUBTITLE_BG_CORNER_RADIUS] ?: 10f).coerceIn(0f, 22f),
            playerDecoderMode = prefs[Keys.PLAYER_DECODER_MODE] ?: "AUTO",
            playerEngine = prefs[Keys.PLAYER_ENGINE] ?: "MPV",
            preferExternalPlayer = prefs[Keys.PREFER_EXTERNAL_PLAYER] ?: false,
            autoPlayNextEpisode = prefs[Keys.AUTO_PLAY_NEXT] ?: true,
            traktUsername = prefs[Keys.TRAKT_USERNAME].orEmpty(),
            traktClientId = prefs[Keys.TRAKT_CLIENT_ID].orEmpty(),
            traktAccessToken = prefs[Keys.TRAKT_ACCESS_TOKEN].orEmpty(),
            subsourceApiKey = prefs[Keys.SUBSOURCE_API_KEY].orEmpty(),
            tmdbApiKey = prefs[Keys.TMDB_API_KEY].orEmpty(),
            recentSearches = prefs[Keys.RECENT_SEARCHES]
                .orEmpty()
                .split("\u001F")
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .take(10),
            maxConcurrentDownloads = (prefs[Keys.MAX_CONCURRENT_DOWNLOADS] ?: 3).coerceIn(1, 6),
            httpDownloadSegments = (prefs[Keys.HTTP_DOWNLOAD_SEGMENTS] ?: 12).coerceIn(2, 16),
            customDownloadTreeUri = prefs[Keys.CUSTOM_DOWNLOAD_TREE_URI].orEmpty(),
            customDownloadDisplayName = prefs[Keys.CUSTOM_DOWNLOAD_DISPLAY_NAME].orEmpty(),
            downloadStorageConfirmed = prefs[Keys.DOWNLOAD_STORAGE_CONFIRMED] ?: false,
            continueWatchingAutoAdvance = prefs[Keys.CONTINUE_WATCHING_AUTO_ADVANCE] ?: true,
            seasonZeroMode = prefs[Keys.SEASON_ZERO_MODE] ?: "HIDE",
            turboNetworkMode = prefs[Keys.TURBO_NETWORK_MODE] ?: "ADAPTIVE",
            warmDhtOnStartup = prefs[Keys.WARM_DHT_ON_STARTUP] ?: true,
            autoSmartInspectTopLinks = false,
            torrentEngineMode = prefs[Keys.TORRENT_ENGINE_MODE] ?: "BUILTIN_ONLY",
            torrServeUrl = prefs[Keys.TORRSERVE_URL]?.takeIf { it.isNotBlank() } ?: "http://127.0.0.1:8090",
            torrServeAutoTune = prefs[Keys.TORRSERVE_AUTO_TUNE] ?: true,
            torrentDownloadEngine = prefs[Keys.TORRENT_DOWNLOAD_ENGINE] ?: "GHOST_LIBTORRENT",
            downloadSubtitleMaxCount = (prefs[Keys.DOWNLOAD_SUBTITLE_MAX_COUNT] ?: 0).coerceIn(0, 25),
            routerStorageEnabled = prefs[Keys.ROUTER_STORAGE_ENABLED] ?: false,
            routerProtocol = prefs[Keys.ROUTER_PROTOCOL] ?: "SMB",
            routerHost = prefs[Keys.ROUTER_HOST].orEmpty(),
            routerPort = (prefs[Keys.ROUTER_PORT] ?: 445).coerceIn(1, 65535),
            routerShareName = prefs[Keys.ROUTER_SHARE_NAME].orEmpty(),
            routerUsername = prefs[Keys.ROUTER_USERNAME].orEmpty(),
            routerBasePath = prefs[Keys.ROUTER_BASE_PATH].orEmpty(),
            routerBufferSizeMb = (prefs[Keys.ROUTER_BUFFER_SIZE_MB] ?: 32).coerceIn(16, 64),
            routerTurboPrefetch = prefs[Keys.ROUTER_TURBO_PREFETCH] ?: true,
            routerDownloadEnabled = prefs[Keys.ROUTER_DOWNLOAD_ENABLED] ?: false,
            routerDownloadFolderPath = prefs[Keys.ROUTER_DOWNLOAD_FOLDER_PATH].orEmpty(),
            routerDownloadWriteVerified = prefs[Keys.ROUTER_DOWNLOAD_WRITE_VERIFIED] ?: false,
            resolverStates = resolvers
        )
    }

    suspend fun ensureUserId(): String {
        val current = runCatching {
            context.streamerDataStore.data
                .catch { err -> if (err is IOException) emit(emptyPreferences()) else throw err }
                .first()[Keys.USER_ID]
        }.getOrNull()
        if (!current.isNullOrBlank()) return current
        val generated = UUID.randomUUID().toString()
        runCatching {
            context.streamerDataStore.edit { it[Keys.USER_ID] = generated }
        }
        return generated
    }

    suspend fun setAppLanguage(langCode: String) {
        context.streamerDataStore.edit { it[Keys.APP_LANGUAGE] = langCode }
    }

    suspend fun saveResolverKey(
        provider: ResolverProvider,
        apiKey: String,
        isVerified: Boolean = false,
        accountSummary: String? = null
    ) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.resolverKey(provider)] = apiKey.trim()
            prefs[Keys.resolverVerified(provider)] = isVerified
            if (accountSummary != null) {
                prefs[Keys.resolverSummary(provider)] = accountSummary
            } else {
                prefs.remove(Keys.resolverSummary(provider))
            }
        }
    }

    suspend fun setSubtitleLanguage(langCode: String) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_LANG] = langCode }
    }

    suspend fun setSubtitleScale(scale: Float) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_SCALE] = scale }
    }

    suspend fun setSubtitleFontSize(sizeSp: Float) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_FONT_SIZE] = sizeSp.coerceIn(13f, 40f) }
    }

    suspend fun setSubtitleBottomPadding(paddingDp: Float) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_BOTTOM_PADDING] = paddingDp.coerceIn(8f, 220f) }
    }

    suspend fun setSubtitleColorIndex(index: Int) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_COLOR_INDEX] = index.coerceIn(0, 4) }
    }

    suspend fun setSubtitleBgOpacity(opacity: Float) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_BG_OPACITY] = opacity.coerceIn(0f, 0.92f) }
    }

    suspend fun setSubtitleBold(bold: Boolean) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_BOLD] = bold }
    }

    suspend fun setSubtitleFontId(fontId: Int) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_FONT_ID] = fontId.coerceIn(0, com.streamer.android.ui.theme.SubtitleFontCatalog.maxId) }
    }

    suspend fun setSubtitleOutlineWidth(width: Float) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_OUTLINE_WIDTH] = width.coerceIn(0f, 6f) }
    }

    suspend fun setSubtitleOutlineColorIndex(index: Int) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_OUTLINE_COLOR_INDEX] = index.coerceIn(0, 2) }
    }

    suspend fun setSubtitleShadowBlur(blur: Float) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_SHADOW_BLUR] = blur.coerceIn(0f, 12f) }
    }

    suspend fun setSubtitleBgCornerRadius(radiusDp: Float) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_BG_CORNER_RADIUS] = radiusDp.coerceIn(0f, 22f) }
    }

    suspend fun applySubtitlePreset(presetId: Int) {
        context.streamerDataStore.edit { prefs ->
            when (presetId) {
                // 0: Cinema Classic — Crisp White + Sharp Black Outline + No Box
                0 -> {
                    prefs[Keys.SUBTITLE_COLOR_INDEX] = 0
                    prefs[Keys.SUBTITLE_BG_OPACITY] = 0f
                    prefs[Keys.SUBTITLE_OUTLINE_WIDTH] = 3.2f
                    prefs[Keys.SUBTITLE_OUTLINE_COLOR_INDEX] = 0
                    prefs[Keys.SUBTITLE_SHADOW_BLUR] = 5f
                    prefs[Keys.SUBTITLE_BOLD] = true
                    prefs[Keys.SUBTITLE_FONT_ID] = 0
                }
                // 1: Cinema Gold — Warm Yellow + Bold Outline + Subtle Shadow
                1 -> {
                    prefs[Keys.SUBTITLE_COLOR_INDEX] = 1
                    prefs[Keys.SUBTITLE_BG_OPACITY] = 0f
                    prefs[Keys.SUBTITLE_OUTLINE_WIDTH] = 3.6f
                    prefs[Keys.SUBTITLE_OUTLINE_COLOR_INDEX] = 0
                    prefs[Keys.SUBTITLE_SHADOW_BLUR] = 6f
                    prefs[Keys.SUBTITLE_BOLD] = true
                    prefs[Keys.SUBTITLE_FONT_ID] = 1
                }
                // 2: Frosted Glass — Clean White + Soft Translucent Pill + Subtle Outline
                2 -> {
                    prefs[Keys.SUBTITLE_COLOR_INDEX] = 0
                    prefs[Keys.SUBTITLE_BG_OPACITY] = 0.52f
                    prefs[Keys.SUBTITLE_BG_CORNER_RADIUS] = 12f
                    prefs[Keys.SUBTITLE_OUTLINE_WIDTH] = 1.2f
                    prefs[Keys.SUBTITLE_OUTLINE_COLOR_INDEX] = 0
                    prefs[Keys.SUBTITLE_SHADOW_BLUR] = 3f
                    prefs[Keys.SUBTITLE_BOLD] = true
                    prefs[Keys.SUBTITLE_FONT_ID] = 2
                }
                // 3: High Contrast — Bold White + Solid Dark Cinema Box
                3 -> {
                    prefs[Keys.SUBTITLE_COLOR_INDEX] = 0
                    prefs[Keys.SUBTITLE_BG_OPACITY] = 0.84f
                    prefs[Keys.SUBTITLE_BG_CORNER_RADIUS] = 8f
                    prefs[Keys.SUBTITLE_OUTLINE_WIDTH] = 0f
                    prefs[Keys.SUBTITLE_OUTLINE_COLOR_INDEX] = 0
                    prefs[Keys.SUBTITLE_SHADOW_BLUR] = 2f
                    prefs[Keys.SUBTITLE_BOLD] = true
                    prefs[Keys.SUBTITLE_FONT_ID] = 3
                }
            }
        }
    }

    suspend fun setPlayerDecoderMode(modeName: String) {
        context.streamerDataStore.edit { it[Keys.PLAYER_DECODER_MODE] = modeName }
    }

    suspend fun setPlayerEngine(engine: String) {
        context.streamerDataStore.edit { it[Keys.PLAYER_ENGINE] = engine }
    }

    suspend fun setPreferExternalPlayer(prefer: Boolean) {
        context.streamerDataStore.edit { it[Keys.PREFER_EXTERNAL_PLAYER] = prefer }
    }

    suspend fun setAutoPlayNext(autoPlay: Boolean) {
        context.streamerDataStore.edit { it[Keys.AUTO_PLAY_NEXT] = autoPlay }
    }

    suspend fun saveTraktConfig(username: String, clientId: String, accessToken: String) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.TRAKT_USERNAME] = username.trim()
            prefs[Keys.TRAKT_CLIENT_ID] = clientId.trim()
            prefs[Keys.TRAKT_ACCESS_TOKEN] = accessToken.trim()
        }
    }

    suspend fun setSubsourceApiKey(apiKey: String) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.SUBSOURCE_API_KEY] = apiKey.trim()
        }
    }

    suspend fun setTmdbApiKey(apiKey: String) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.TMDB_API_KEY] = apiKey.trim()
        }
    }

    suspend fun saveRecentSearches(terms: List<String>) {
        val cleaned = terms.map { it.trim().replace("\u001F", " ") }
            .filter { it.length >= 2 }
            .distinctBy { it.lowercase() }
            .take(10)
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.RECENT_SEARCHES] = cleaned.joinToString("\u001F")
        }
    }

    suspend fun setMaxConcurrentDownloads(count: Int) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.MAX_CONCURRENT_DOWNLOADS] = count.coerceIn(1, 6)
        }
    }

    suspend fun setHttpDownloadSegments(count: Int) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.HTTP_DOWNLOAD_SEGMENTS] = count.coerceIn(2, 16)
        }
    }

    suspend fun setDownloadSubtitleMaxCount(count: Int) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.DOWNLOAD_SUBTITLE_MAX_COUNT] = count.coerceIn(0, 25)
        }
    }

    suspend fun setCustomDownloadFolder(treeUri: String, displayName: String) {
        context.streamerDataStore.edit { prefs ->
            val trimmedUri = treeUri.trim()
            prefs[Keys.CUSTOM_DOWNLOAD_TREE_URI] = trimmedUri
            prefs[Keys.CUSTOM_DOWNLOAD_DISPLAY_NAME] = displayName.trim()
            if (trimmedUri.isNotBlank()) {
                prefs[Keys.DOWNLOAD_STORAGE_CONFIRMED] = true
            }
        }
    }

    suspend fun setDownloadStorageConfirmed(confirmed: Boolean) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.DOWNLOAD_STORAGE_CONFIRMED] = confirmed
        }
    }

    suspend fun setContinueWatchingAutoAdvance(autoAdvance: Boolean) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.CONTINUE_WATCHING_AUTO_ADVANCE] = autoAdvance
        }
    }

    suspend fun setSeasonZeroMode(mode: String) {
        val clean = if (mode.equals("SPECIALS_END", ignoreCase = true)) "SPECIALS_END" else "HIDE"
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.SEASON_ZERO_MODE] = clean
        }
    }

    suspend fun setTurboNetworkMode(mode: String) {
        val clean = when (mode.trim().uppercase()) {
            "ALWAYS", "ALWAYS_TURBO" -> "ALWAYS_TURBO"
            "SAVER", "DATA_SAVER" -> "DATA_SAVER"
            else -> "ADAPTIVE"
        }
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.TURBO_NETWORK_MODE] = clean
        }
    }

    suspend fun setWarmDhtOnStartup(enabled: Boolean) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.WARM_DHT_ON_STARTUP] = enabled
        }
    }

    suspend fun setAutoSmartInspectTopLinks(enabled: Boolean) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.AUTO_SMART_INSPECT_TOP_LINKS] = enabled
        }
    }

    suspend fun setTorrentEngineMode(mode: String) {
        val clean = when (mode.trim().uppercase()) {
            "EMBEDDED_TORRSERVE", "WEBTOR" -> "EMBEDDED_TORRSERVE"
            "AUTO", "SMART_AUTO", "EXTERNAL_TORRSERVE", "TORRSERVE_ONLY", "TORRSERVE" -> "AUTO"
            else -> "BUILTIN_ONLY"
        }
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.TORRENT_ENGINE_MODE] = clean
        }
    }

    suspend fun setTorrentDownloadEngine(engine: String) {
        val clean = when (engine.trim().uppercase()) {
            "TORRSERVE_HTTP", "TORRSERVE" -> "TORRSERVE_HTTP"
            else -> "GHOST_LIBTORRENT"
        }
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.TORRENT_DOWNLOAD_ENGINE] = clean
        }
    }

    suspend fun setTorrServeUrl(url: String) {
        val clean = url.trim().ifBlank { "http://127.0.0.1:8090" }
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.TORRSERVE_URL] = clean
        }
    }

    suspend fun setTorrServeAutoTune(enabled: Boolean) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.TORRSERVE_AUTO_TUNE] = enabled
        }
    }

    suspend fun saveRouterStorageConfig(
        enabled: Boolean,
        protocol: String,
        host: String,
        port: Int,
        shareName: String,
        username: String,
        basePath: String,
        bufferSizeMb: Int,
        turboPrefetch: Boolean
    ) {
        val cleanProtocol = if (protocol.equals("FTP", ignoreCase = true)) "FTP" else "SMB"
        val defaultPort = if (cleanProtocol == "FTP") 21 else 445
        val safePort = port.takeIf { it in 1..65535 } ?: defaultPort
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.ROUTER_STORAGE_ENABLED] = enabled
            prefs[Keys.ROUTER_PROTOCOL] = cleanProtocol
            prefs[Keys.ROUTER_HOST] = host.trim()
            prefs[Keys.ROUTER_PORT] = safePort
            prefs[Keys.ROUTER_SHARE_NAME] = shareName.trim().trim('/', '\\')
            prefs[Keys.ROUTER_USERNAME] = username.trim()
            prefs[Keys.ROUTER_BASE_PATH] = basePath.trim()
            prefs[Keys.ROUTER_BUFFER_SIZE_MB] = bufferSizeMb.coerceIn(16, 64)
            prefs[Keys.ROUTER_TURBO_PREFETCH] = turboPrefetch
        }
    }

    suspend fun saveRouterDownloadSettings(
        enabled: Boolean,
        folderPath: String,
        writeVerified: Boolean
    ) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.ROUTER_DOWNLOAD_ENABLED] = enabled
            prefs[Keys.ROUTER_DOWNLOAD_FOLDER_PATH] = folderPath.trim()
            prefs[Keys.ROUTER_DOWNLOAD_WRITE_VERIFIED] = writeVerified
        }
    }
}
