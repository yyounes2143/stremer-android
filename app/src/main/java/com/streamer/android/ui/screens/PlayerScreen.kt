package com.streamer.android.ui.screens

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.net.Uri
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.MediaCodecVideoDecoderException
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.metadata.id3.ChapterFrame
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.streamer.android.R
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.nas.DownloadStorageTarget
import com.streamer.android.data.player.ActiveCodecInfo
import com.streamer.android.data.player.DecoderMode
import com.streamer.android.data.player.MediaChapter
import com.streamer.android.data.player.MediaChapterParser
import com.streamer.android.data.player.PlayerDecoderFactory
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.subtitle.SubtitleCue
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.TorrentStreamState
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.components.DownloadDestinationSheet
import com.streamer.android.ui.components.RouterDestinationSummary
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.util.ExternalPlayerHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

private data class AudioTrackOption(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String
)

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    repository: StreamerRepository,
    session: PlaybackSession,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val strings = LocalAppStrings.current
    val isArabic = strings.isArabic
    val scope = rememberCoroutineScope()

    val loadedPrefs by repository.preferencesFlow.collectAsStateWithLifecycle(initialValue = null)
    val prefs = loadedPrefs ?: run {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black))
        return
    }
    val torrentState by repository.torrentRouter.state.collectAsStateWithLifecycle()
    val activeTorrentEngineId by repository.torrentRouter.activeEngineId.collectAsStateWithLifecycle()
    val torrentFallbackReason by repository.torrentRouter.lastFallbackReason.collectAsStateWithLifecycle()
    var resolutionRetryToken by remember(session) { mutableIntStateOf(0) }

    // Auto-landscape + immersive fullscreen while watching, cleanly restored on exit
    var isLandscape by remember { mutableStateOf(true) }
    DisposableEffect(activity, isLandscape) {
        val window = activity?.window
        if (activity != null && window != null) {
            activity.requestedOrientation = if (isLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (activity != null && window != null) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // Resolve playback URL: Direct HTTP -> Debrid InfoHash -> Embedded P2P Torrent Engine
    var playableHttpUrl by remember(session) { mutableStateOf<String?>(null) }
    var staleReadyUrl by remember { mutableStateOf<String?>(null) }
    var isResolvingDebrid by remember(session) { mutableStateOf(false) }
    var resolutionError by remember(session) { mutableStateOf<String?>(null) }

    val extractedHash = remember(session) {
        session.infoHash?.takeIf { it.isNotBlank() }
            ?: extractInfoHashFromMagnet(session.streamUrl)
            ?: session.magnetUrl?.let(::extractInfoHashFromMagnet)
    }
    val isTorrentMode = remember(session, extractedHash) {
        extractedHash != null &&
            (!session.streamUrl.startsWith("http", ignoreCase = true) ||
                session.streamUrl.startsWith("magnet:", ignoreCase = true))
    }

    val isLocalOfflineStream = remember(session) {
        session.isLocalOffline ||
            session.streamUrl.startsWith("content://", ignoreCase = true) ||
            session.streamUrl.startsWith("file://", ignoreCase = true)
    }

    LaunchedEffect(session, resolutionRetryToken) {
        resolutionError = null
        playableHttpUrl = null
        val sameStreamAlreadyActive = resolutionRetryToken == 0 &&
            extractedHash != null &&
            repository.torrentRouter.isSameStreamActive(extractedHash, session.fileIdx)
        staleReadyUrl = if (sameStreamAlreadyActive) {
            null
        } else {
            (repository.torrentRouter.state.value as? TorrentStreamState.Ready)?.localHttpUrl
        }

        if (isLocalOfflineStream) {
            if (session.streamUrl.isNotBlank()) {
                playableHttpUrl = session.streamUrl
            } else {
                resolutionError = if (isArabic) {
                    "تعذر العثور على الملف المحمّل على الجهاز."
                } else {
                    "Downloaded video file could not be found."
                }
            }
            return@LaunchedEffect
        }

        if (session.mediaType == "series") {
            scope.launch { repository.savePreferredSourceFromSession(session, isManualPin = false) }
        }

        if (!isTorrentMode && session.streamUrl.startsWith("http", ignoreCase = true)) {
            // Instant 0ms handoff using any already-resolved post-302 CDN URL while OkHttp pool stays warm
            playableHttpUrl = repository.getCachedFinalCdnUrl(session.streamUrl) ?: session.streamUrl
        } else if (extractedHash != null) {
            // If tap-time warmup already reached Ready for THIS exact torrent, attach in 0ms!
            if (sameStreamAlreadyActive) {
                val curReady = repository.torrentRouter.state.value as? TorrentStreamState.Ready
                if (curReady != null) {
                    playableHttpUrl = curReady.localHttpUrl
                    return@LaunchedEffect
                }
            }

            // Skip Debrid network wait completely in 0ms when no Debrid API key is configured!
            val hasDebridConfigured = prefs.resolverStates.any { it.apiKey.isNotBlank() }
            val warmedUrl = if (hasDebridConfigured) {
                isResolvingDebrid = true
                val hadWarmup = resolutionRetryToken == 0 && repository.hasWarmupForSession(session)
                val resolved = if (hadWarmup) {
                    // Warmup already raced Debrid with a 2.5s budget; don't add a second serial 2.5s wait!
                    repository.awaitWarmupDirectUrl(session, timeoutMs = 2_600L)
                } else {
                    repository.resolveInfoHashToDirectHttp(extractedHash, session.fileIdx)
                }
                isResolvingDebrid = false
                resolved
            } else {
                isResolvingDebrid = false
                null
            }

            if (!warmedUrl.isNullOrBlank()) {
                playableHttpUrl = warmedUrl
            } else {
                if (resolutionRetryToken > 0) {
                    repository.torrentRouter.stopAndCleanup()
                }
                // Deduplicated: attaches seamlessly if tap-time warmup already started this stream!
                repository.torrentRouter.startTorrentStream(
                    infoHash = extractedHash,
                    magnetUri = session.magnetUrl ?: session.streamUrl,
                    fileIdx = session.fileIdx,
                    extraSources = session.sources,
                    displayName = session.title,
                    onPackDiscovered = { hash, files ->
                        scope.launch {
                            repository.cacheDiscoveredPackFiles(hash, files)
                        }
                    }
                )
            }
        } else {
            resolutionError = if (isArabic) {
                "لا يوجد رابط بث صالح للتشغيل."
            } else {
                "No valid stream URL or torrent hash provided."
            }
        }
    }

    // Bind local HTTP 206 Range stream URL immediately once torrent router emits Ready (ignore stale URL from prior episode)
    LaunchedEffect(torrentState, session) {
        val ready = torrentState as? TorrentStreamState.Ready
        if (ready != null && ready.localHttpUrl != staleReadyUrl && playableHttpUrl != ready.localHttpUrl) {
            playableHttpUrl = ready.localHttpUrl
        }
    }

    // Notify ResourceGovernor when watching a downloaded local file so idle torrent engines sleep
    // and RAM caches trim for maximum battery/RAM savings, restoring full speed immediately on exit!
    DisposableEffect(isLocalOfflineStream) {
        if (isLocalOfflineStream) {
            repository.setOfflinePlaybackActive(true)
        }
        onDispose {
            if (isLocalOfflineStream) {
                repository.setOfflinePlaybackActive(false)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            repository.torrentRouter.stopAndCleanup()
            repository.routerStreamServer.stopActiveMedia()
        }
    }

    val activeStreamUrl = playableHttpUrl
    val activeReadyTelemetry = (torrentState as? TorrentStreamState.Ready)?.takeIf {
        it.localHttpUrl != staleReadyUrl
    }

    // Single Stremio-style instant player screen: mount MPV or ExoPlayer IMMEDIATELY so the GPU surface
    // & native engine warm up in parallel while torrent metadata resolves (zero 2-screen reload flash!).
    if (prefs.playerEngine.equals("EXO", ignoreCase = true)) {
        CinemaExoPlayerSurface(
            repository = repository,
            session = session,
            extractedHash = extractedHash,
            streamUrl = activeStreamUrl,
            prefs = prefs,
            torrentState = torrentState,
            torrentTelemetry = activeReadyTelemetry,
            activeTorrentEngineId = activeTorrentEngineId,
            torrentFallbackReason = torrentFallbackReason,
            isResolvingDebrid = isResolvingDebrid,
            resolutionError = resolutionError,
            onRetryResolution = { resolutionRetryToken++ },
            onToggleRotate = { isLandscape = !isLandscape },
            onBack = onBack
        )
    } else {
        CinemaMpvPlayerSurface(
            repository = repository,
            session = session,
            extractedHash = extractedHash,
            streamUrl = activeStreamUrl,
            prefs = prefs,
            torrentState = torrentState,
            torrentTelemetry = activeReadyTelemetry,
            activeTorrentEngineId = activeTorrentEngineId,
            torrentFallbackReason = torrentFallbackReason,
            isResolvingDebrid = isResolvingDebrid,
            resolutionError = resolutionError,
            onRetryResolution = { resolutionRetryToken++ },
            onToggleRotate = { isLandscape = !isLandscape },
            onBack = onBack
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun CinemaExoPlayerSurface(
    repository: StreamerRepository,
    session: PlaybackSession,
    extractedHash: String?,
    streamUrl: String?,
    prefs: UserPreferences,
    torrentState: TorrentStreamState,
    torrentTelemetry: TorrentStreamState.Ready?,
    activeTorrentEngineId: String,
    torrentFallbackReason: String?,
    isResolvingDebrid: Boolean,
    resolutionError: String?,
    onRetryResolution: () -> Unit,
    onToggleRotate: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val strings = LocalAppStrings.current
    val isArabic = strings.isArabic
    val scope = rememberCoroutineScope()
    val routerDestination = remember(prefs) {
        RouterDestinationSummary.fromPreferences(prefs)
    }
    var pendingDownloadLabel by remember { mutableStateOf("") }
    var pendingDownloadDispatch by remember { mutableStateOf<((String) -> Unit)?>(null) }
    val requestDownload: (String, (String) -> Unit) -> Unit = { label, dispatch ->
        if (routerDestination.isReady) {
            pendingDownloadLabel = label
            pendingDownloadDispatch = dispatch
        } else {
            dispatch(DownloadStorageTarget.PHONE)
        }
    }

    val packFiles by remember(extractedHash) {
        if (extractedHash != null) repository.observePackVideoFiles(extractedHash) else flowOf(emptyList())
    }.collectAsStateWithLifecycle(initialValue = emptyList())

    val mediaDownloads by remember(session.mediaId) {
        repository.observeDownloadsForMedia(session.mediaId)
    }.collectAsStateWithLifecycle(initialValue = emptyList())

    val adjacentOfflineCodes by remember(session) {
        repository.observeAdjacentOfflineEpisodeCodes(session)
    }.collectAsStateWithLifecycle(initialValue = null to null)

    val preferredSource by remember(session.mediaId, session.mediaType) {
        if (session.mediaType == "series" && session.mediaId.isNotBlank()) {
            repository.observePreferredSource(session.mediaId)
        } else {
            flowOf(null)
        }
    }.collectAsStateWithLifecycle(initialValue = null)

    val decoderMode = remember(prefs.playerDecoderMode) { DecoderMode.fromId(prefs.playerDecoderMode) }
    var activeCodecInfo by remember(session) { mutableStateOf(ActiveCodecInfo()) }
    var controlsVisible by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var isEnded by remember(session) { mutableStateOf(false) }
    var dismissedUpNext by remember(session) { mutableStateOf(false) }
    var playbackError by remember(session, decoderMode) { mutableStateOf<String?>(null) }
    var playbackErrorDetail by remember(session, decoderMode) { mutableStateOf<String?>(null) }
    var isCodecUnsupportedError by remember(session, decoderMode) { mutableStateOf(false) }
    var compatAttempt by remember(session, decoderMode) { mutableIntStateOf(0) }
    var failedDecoderName by remember(session, decoderMode) { mutableStateOf<String?>(null) }
    var hasEverReachedReady by remember(session, decoderMode) { mutableStateOf(false) }
    var seekRecoveryCount by remember(session, decoderMode) { mutableIntStateOf(0) }
    var lastErrorPosMs by remember(session, decoderMode) { mutableLongStateOf(-1L) }
    var currentPosMs by remember(session) { mutableLongStateOf(session.startPositionMs) }
    var bufferedPosMs by remember(session) { mutableLongStateOf(0L) }
    var durationMs by remember(session) { mutableLongStateOf(0L) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }

    // Video Chapters state (auto-extracted from MKV EBML / MP4 chpl / Media3 metadata)
    var chapters by remember(session) { mutableStateOf<List<MediaChapter>>(emptyList()) }
    var dismissedSkipChapterIdx by remember(session) { mutableIntStateOf(-1) }

    // Timeline scrubbing, Horizontal Swipe-to-Seek, 2x Hold & Center Double-Tap Pulse
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubTargetMs by remember { mutableLongStateOf(0L) }
    var isHorizontalSwiping by remember { mutableStateOf(false) }
    var horizontalSwipeTargetMs by remember { mutableLongStateOf(0L) }
    var horizontalSwipeDeltaMs by remember { mutableLongStateOf(0L) }
    val seekAccumulator = remember(session) { RelativeSeekAccumulator() }
    var exoSeekCommitJob by remember(session) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var directionalSeekDeltaSec by remember(session) { mutableLongStateOf(0L) }
    var directionalSeekToken by remember(session) { mutableIntStateOf(0) }
    var controlsInteractionToken by remember(session) { mutableIntStateOf(0) }
    val isLocalMedia = remember(session, streamUrl) {
        session.isLocalOffline ||
            streamUrl?.startsWith("file://", ignoreCase = true) == true ||
            streamUrl?.startsWith("content://", ignoreCase = true) == true
    }
    val isLoopbackTorrentSession = remember(session, extractedHash, streamUrl) {
        !session.isRouterNasStream && (
            extractedHash != null ||
                streamUrl?.startsWith("http://127.0.0.1:", ignoreCase = true) == true ||
                streamUrl?.startsWith("http://localhost:", ignoreCase = true) == true
            )
    }
    val effectiveError = resolutionError ?: (torrentState as? TorrentStreamState.Error)?.message ?: playbackError
    var isLongPress2x by remember { mutableStateOf(false) }
    var centerPulseVisible by remember { mutableStateOf(false) }
    var centerPulseIsPlaying by remember { mutableStateOf(true) }
    var centerPulseToken by remember { mutableIntStateOf(0) }

    // Gesture indicator overlay state
    var gestureLabel by remember { mutableStateOf<String?>(null) }
    var gestureIsBrightness by remember { mutableStateOf(true) }
    var gestureFraction by remember { mutableFloatStateOf(0.5f) }
    var seekFeedbackText by remember { mutableStateOf<String?>(null) }
    var episodeSwitchFeedback by remember { mutableStateOf<String?>(null) }
    var isSwitchingEpisode by remember { mutableStateOf(false) }

    // Dialogs, Modern Sheets & Transparent Side Sync/Height HUD
    var showSubtitleStudio by remember { mutableStateOf(false) }
    var showLiveSyncHud by remember { mutableStateOf(false) }
    var liveHudTab by remember { mutableIntStateOf(0) }
    var syncHudOnStart by remember { mutableStateOf(false) }
    var showSpeedDialog by remember { mutableStateOf(false) }
    var showAudioDialog by remember { mutableStateOf(false) }
    var showDecoderSheet by remember { mutableStateOf(false) }
    var showChaptersSheet by remember { mutableStateOf(false) }
    var showMoreSheet by remember { mutableStateOf(false) }
    var showPackInspector by remember { mutableStateOf(false) }
    var isInspectingPack by remember { mutableStateOf(false) }
    var packInspectError by remember { mutableStateOf<String?>(null) }

    // Subtitle Engine State (reset cleanly on live episode switch)
    var availableSubtitles by remember(session) { mutableStateOf<List<SubtitleTrack>>(emptyList()) }
    var activeSubtitleId by remember(session) { mutableStateOf<String?>(null) }
    var activeEmbeddedKey by remember(session) { mutableStateOf<String?>(null) }
    var parsedExternalCues by remember(session) { mutableStateOf<List<SubtitleCue>>(emptyList()) }
    var embeddedCueText by remember(session) { mutableStateOf("") }
    var subtitleDelayMs by remember(session) { mutableLongStateOf(0L) }
    var isLoadingSub by remember(session) { mutableStateOf(false) }
    var isRefreshingOnlineSubs by remember(session) { mutableStateOf(false) }
    var subStatusMsg by remember(session) { mutableStateOf<String?>(null) }
    var embeddedSubTracks by remember(session) { mutableStateOf<List<EmbeddedTrackOption>>(emptyList()) }
    var audioTracks by remember(session) { mutableStateOf<List<AudioTrackOption>>(emptyList()) }

    val refreshOnlineSubtitles: () -> Unit = {
        val targetSubId = session.episodeId.ifBlank { session.mediaId }
        if (targetSubId.isNotBlank() && !isRefreshingOnlineSubs) {
            scope.launch {
                isRefreshingOnlineSubs = true
                val existingLocal = availableSubtitles.filter { it.isLocalFile }
                val fetchedOnline = runCatching {
                    repository.fetchSubtitles(session.mediaType, targetSubId, forceRefresh = true)
                }.getOrDefault(emptyList())
                availableSubtitles = (existingLocal + fetchedOnline).distinctBy { it.id }
                subStatusMsg = if (fetchedOnline.isNotEmpty()) {
                    if (isArabic) "تم جلب ${fetchedOnline.size} ترجمة من الإنترنت" else "Fetched ${fetchedOnline.size} online subtitles"
                } else {
                    if (isArabic) "لم يتم العثور على ترجمات عبر الإنترنت حالياً (تأكد من الاتصال)" else "No online subtitles found right now"
                }
                isRefreshingOnlineSubs = false
            }
        }
    }

    val openPackInspector: (Boolean) -> Unit = { forceRefresh ->
        val hash = extractedHash
        if (hash != null) {
            showPackInspector = true
            packInspectError = null
            if (packFiles.isEmpty() || forceRefresh) {
                scope.launch {
                    isInspectingPack = true
                    repository.inspectAndCacheTorrentPack(
                        infoHash = hash,
                        magnetUrl = session.magnetUrl ?: session.streamUrl,
                        sources = session.sources,
                        displayName = session.title,
                        forceRefresh = forceRefresh
                    ).onFailure { err ->
                        packInspectError = err.localizedMessage
                            ?: if (isArabic) "تعذر جلب ملفات الحزمة حالياً" else "Could not fetch pack files"
                    }
                    isInspectingPack = false
                }
            }
        }
    }

    val saveCurrentProgressBeforeSwitch: suspend () -> Unit = {
        if (durationMs > 0L) {
            repository.saveWatchProgress(
                mediaId = session.mediaId,
                episodeId = session.episodeId.ifBlank { null },
                type = session.mediaType,
                title = session.title,
                subtitle = session.subtitleLabel.ifBlank { null },
                posterUrl = session.posterUrl.ifBlank { null },
                streamUrl = session.magnetUrl ?: session.streamUrl,
                positionMs = currentPosMs,
                durationMs = durationMs
            )
        }
    }

    val triggerNextEpisode: () -> Unit = {
        if (!isSwitchingEpisode && (session.mediaType == "series" || session.isRouterNasStream)) {
            scope.launch {
                isSwitchingEpisode = true
                saveCurrentProgressBeforeSwitch()
                episodeSwitchFeedback = when {
                    session.isRouterNasStream -> if (isArabic) "جاري فتح الفيديو التالي من القرص..." else "Loading next video from Router HDD..."
                    session.isLocalOffline -> if (isArabic) "جاري فتح الحلقة المحمّلة التالية..." else "Loading next downloaded episode..."
                    else -> if (isArabic) "جاري تجهيز الحلقة التالية من نفس المصدر..." else "Loading next episode from same source..."
                }
                val result = when {
                    session.isRouterNasStream -> repository.resolveAdjacentRouterEpisodeSession(session, +1)
                    session.isLocalOffline -> repository.resolveNextOfflineEpisodeSession(session)
                    else -> repository.resolveNextEpisodeSession(session)
                }
                result.fold(
                    onSuccess = { nextSession ->
                        episodeSwitchFeedback = null
                        repository.startPlaybackSession(nextSession)
                    },
                    onFailure = { err ->
                        episodeSwitchFeedback = err.localizedMessage
                            ?: if (isArabic) "لا توجد حلقة تالية متاحة" else "No next episode found"
                    }
                )
                isSwitchingEpisode = false
            }
        }
    }

    val triggerPreviousEpisode: () -> Unit = {
        if (!isSwitchingEpisode && (session.mediaType == "series" || session.isRouterNasStream)) {
            scope.launch {
                isSwitchingEpisode = true
                saveCurrentProgressBeforeSwitch()
                episodeSwitchFeedback = when {
                    session.isRouterNasStream -> if (isArabic) "جاري فتح الفيديو السابق من القرص..." else "Loading previous video from Router HDD..."
                    session.isLocalOffline -> if (isArabic) "جاري فتح الحلقة المحمّلة السابقة..." else "Loading previous downloaded episode..."
                    else -> if (isArabic) "جاري تجهيز الحلقة السابقة من نفس المصدر..." else "Loading previous episode..."
                }
                val result = when {
                    session.isRouterNasStream -> repository.resolveAdjacentRouterEpisodeSession(session, -1)
                    session.isLocalOffline -> repository.resolvePreviousOfflineEpisodeSession(session)
                    else -> repository.resolvePreviousEpisodeSession(session)
                }
                result.fold(
                    onSuccess = { prevSession ->
                        episodeSwitchFeedback = null
                        repository.startPlaybackSession(prevSession)
                    },
                    onFailure = { err ->
                        episodeSwitchFeedback = err.localizedMessage
                            ?: if (isArabic) "لا توجد حلقة سابقة متاحة" else "No previous episode found"
                    }
                )
                isSwitchingEpisode = false
            }
        }
    }

    val localSubtitlePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                isLoadingSub = true
                subStatusMsg = null
                repository.subtitleParser.loadAndParseLocalUri(context, uri).fold(
                    onSuccess = { cues ->
                        parsedExternalCues = cues
                        activeSubtitleId = "local_${uri}"
                        activeEmbeddedKey = null
                        subStatusMsg = if (isArabic) "تم تحميل الترجمة المحلية (${cues.size} سطر)" else "Loaded local subtitle (${cues.size} cues)"
                    },
                    onFailure = { err ->
                        subStatusMsg = err.localizedMessage ?: "Failed to parse subtitle file"
                    }
                )
                isLoadingSub = false
            }
        }
    }

    // Extract MKV / MP4 Chapters ONLY for local offline files — never issue competing HTTP Range/EOF
    // requests against TorrServer or live streams while ExoPlayer is parsing headers and duration!
    LaunchedEffect(streamUrl) {
        chapters = emptyList()
        val url = streamUrl ?: return@LaunchedEffect
        val isLocalFile = url.startsWith("file://", ignoreCase = true) ||
            url.startsWith("content://", ignoreCase = true)
        if (isLocalFile) {
            val parsed = MediaChapterParser.extractChapters(context, url, session.proxyHeaders)
            if (parsed.isNotEmpty()) {
                chapters = parsed
            }
        }
    }

    // Pre-initialize ExoPlayer immediately on session mount so decoders & HTTP pool are ALREADY warm
    // the exact millisecond the local torrent URL becomes available (zero cold-init stall!).
    val exoPlayer = remember(session, decoderMode, compatAttempt) {
        val headers = buildMap {
            put("Accept", "*/*")
            put("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            putAll(session.proxyHeaders)
        }
        val userAgent = session.proxyHeaders["User-Agent"]
            ?: session.proxyHeaders["user-agent"]
            ?: "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        // Shared OkHttp HTTP/2 + TLS pooled DataSource: reuses pre-warmed CDN sockets!
        val httpDataSourceFactory = OkHttpDataSource.Factory(repository.streamingOkHttpClient)
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(headers)

        val dataSourceFactory = DefaultDataSource.Factory(context, httpDataSourceFactory)
        // CRITICAL FOR ANIME MKVs: Disable extraction-time subtitle transcoding so malformed
        // embedded ASS/SSA/PGS tracks inside MKV files NEVER crash MatroskaExtractor mid-playback!
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .experimentalSetTextTrackTranscodingEnabled(false)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .experimentalParseSubtitlesDuringExtraction(false)

        // Tailored Decoder Factory supporting Auto (auto-copy), SW (no), HW (mediacodec-copy), +HW (mediacodec)
        val renderersFactory = PlayerDecoderFactory.createRenderersFactory(
            context = context,
            mode = decoderMode,
            skipDecoderName = failedDecoderName,
            forceCompatFallback = compatAttempt > 0
        )

        val trackSelector = DefaultTrackSelector(context).apply {
            setParameters(
                buildUponParameters()
                    // Keep embedded text tracks disabled until the user explicitly chooses one,
                    // preventing unused anime ASS/PGS tracks from triggering TextRenderer errors.
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    // Never silently drop 5.1/7.1 AC3/EAC3/DTS/TrueHD surround tracks on stereo phones;
                    // Jellyfin's FfmpegAudioRenderer decodes & downmixes them to crisp PCM audio.
                    .setExceedAudioConstraintsIfNecessary(true)
            )
        }

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                when {
                    isLocalMedia -> 4_000
                    session.isRouterNasStream -> 8_000
                    isLoopbackTorrentSession -> 15_000
                    else -> 20_000
                },
                when {
                    isLocalMedia -> 12_000
                    session.isRouterNasStream -> 30_000
                    isLoopbackTorrentSession -> 60_000
                    else -> 75_000
                },
                when {
                    session.isRouterNasStream -> 100
                    isLocalMedia || isLoopbackTorrentSession -> 150
                    else -> 200
                },
                when {
                    isLocalMedia || session.isRouterNasStream -> 250
                    isLoopbackTorrentSession -> 400
                    else -> 500
                }
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .apply {
                // Snap seeks to nearest clean IDR keyframe: 5x faster & prevents HEVC/AV1 MediaCodec flush errors!
                setSeekParameters(SeekParameters.CLOSEST_SYNC)
                setPlaybackSpeed(playbackSpeed)
                playWhenReady = true
                volume = 1.0f
            }
    }

    // Track single continuous elapsed startup latency until first ready frame
    var startupElapsedMs by remember(session, decoderMode) { mutableLongStateOf(0L) }
    LaunchedEffect(session, decoderMode, hasEverReachedReady, effectiveError) {
        if (hasEverReachedReady || effectiveError != null) return@LaunchedEffect
        val t0 = System.currentTimeMillis()
        while (!hasEverReachedReady && effectiveError == null) {
            startupElapsedMs = System.currentTimeMillis() - t0
            delay(100L)
        }
    }

    // Load ExoPlayer stream cleanly once URL is ready (preserves exact position when switching DecoderMode live!)
    LaunchedEffect(exoPlayer, streamUrl) {
        val url = streamUrl ?: return@LaunchedEffect
        playbackError = null
        playbackErrorDetail = null
        isCodecUnsupportedError = false
        val mediaItem = MediaItem.Builder().setUri(url).build()
        exoPlayer.setMediaItem(mediaItem)
        val resumePos = currentPosMs.takeIf { it > 0L } ?: session.startPositionMs
        if (resumePos > 0L) {
            exoPlayer.seekTo(resumePos)
        }
        exoPlayer.prepare()
    }

    // Load saved local offline subtitles & cached online subtitles immediately (0 network contention!),
    // deferring any uncached online addon HTTP calls until Frame 1 is ready (capped at 2.2s).
    LaunchedEffect(session.mediaId, session.episodeId, session.downloadId) {
        val savedLocalTracks = if (!session.downloadId.isNullOrBlank()) {
            val savedList = repository.getSubtitlesForDownload(session.downloadId)
            savedList.mapIndexed { idx, sub ->
                val numTag = if (savedList.size > 1) "#${idx + 1} • " else ""
                SubtitleTrack(
                    id = "offline_sub_${sub.id}",
                    languageCode = sub.languageCode,
                    languageName = sub.languageName,
                    url = sub.savedUri,
                    providerName = if (isArabic) "محفوظة ($numTag${sub.providerName})" else "Saved ($numTag${sub.providerName})",
                    isArabic = sub.languageCode.startsWith("ar", ignoreCase = true) || sub.languageName.contains("عرب"),
                    isLocalFile = true
                )
            }
        } else {
            emptyList()
        }

        val routerSidecars = session.routerSidecarSubtitles
        val combinedInitialTracks = (savedLocalTracks + routerSidecars).distinctBy { it.id }

        if (combinedInitialTracks.isNotEmpty()) {
            availableSubtitles = combinedInitialTracks
            val defaultLocal = combinedInitialTracks.firstOrNull { it.isArabic } ?: combinedInitialTracks.first()
            if (activeSubtitleId == null && activeEmbeddedKey == null) {
                if (!defaultLocal.isLocalFile && session.isRouterNasStream) {
                    val waitStart = System.currentTimeMillis()
                    while (!hasEverReachedReady && System.currentTimeMillis() - waitStart < 700L) {
                        delay(60L)
                    }
                }
                isLoadingSub = true
                val parsedRes = if (defaultLocal.isLocalFile) {
                    repository.subtitleParser.loadAndParseLocalUri(context, Uri.parse(defaultLocal.url))
                } else {
                    repository.subtitleParser.fetchAndParseUrl(
                        url = defaultLocal.url,
                        extraHeaders = defaultLocal.extraHeaders,
                        videoFileName = session.title
                    )
                }
                parsedRes.onSuccess { cues ->
                    parsedExternalCues = cues
                    activeSubtitleId = defaultLocal.id
                    subStatusMsg = "${defaultLocal.languageName} • ${defaultLocal.providerName}"
                }
                isLoadingSub = false
            }
        }

        val targetSubId = session.episodeId.ifBlank { session.mediaId }
        val cachedOnline = if (!session.isRouterNasStream && targetSubId.isNotBlank()) {
            repository.getCachedSubtitles(session.mediaType, targetSubId)
        } else {
            null
        }

        // Never wake up Wi-Fi/cellular radio during offline downloaded playback (manual refresh button still works!)
        // For online streams, wait until first frame renders (or 2.2s max) before hitting online subtitle servers.
        val fetchedOnline = if (cachedOnline != null) {
            cachedOnline
        } else if (session.isLocalOffline || session.isRouterNasStream) {
            emptyList()
        } else {
            val waitStart = System.currentTimeMillis()
            while (!hasEverReachedReady && System.currentTimeMillis() - waitStart < 2_200L) {
                delay(120L)
            }
            runCatching {
                if (targetSubId.isNotBlank()) repository.fetchSubtitles(session.mediaType, targetSubId) else emptyList()
            }.getOrDefault(emptyList())
        }

        availableSubtitles = (combinedInitialTracks + fetchedOnline).distinctBy { it.id }

        // Auto-select preferred online subtitle ONLY after first frame (or 1.5s cap) so SRT download never slows Frame 1
        val autoPick = fetchedOnline.firstOrNull { it.languageCode == prefs.preferredSubtitleLang }
            ?: fetchedOnline.firstOrNull { it.isArabic }
        if (autoPick != null && activeSubtitleId == null && activeEmbeddedKey == null) {
            val subWaitStart = System.currentTimeMillis()
            while (!hasEverReachedReady && System.currentTimeMillis() - subWaitStart < 1_500L) {
                delay(120L)
            }
            isLoadingSub = true
            repository.subtitleParser.fetchAndParseUrl(
                url = autoPick.url,
                extraHeaders = autoPick.extraHeaders,
                targetSeason = session.season,
                targetEpisode = session.episode,
                videoFileName = session.title
            ).onSuccess { cues ->
                parsedExternalCues = cues
                activeSubtitleId = autoPick.id
                subStatusMsg = "${autoPick.languageName} • ${autoPick.providerName}"
            }
            isLoadingSub = false
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                isEnded = playbackState == Player.STATE_ENDED
                if (playbackState == Player.STATE_READY) {
                    hasEverReachedReady = true
                    seekRecoveryCount = 0
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                    activeCodecInfo = PlayerDecoderFactory.describeFormats(
                        exoPlayer.videoFormat,
                        exoPlayer.audioFormat,
                        decoderMode
                    )
                    playbackError = null
                    playbackErrorDetail = null
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                activeCodecInfo = PlayerDecoderFactory.describeFormats(
                    exoPlayer.videoFormat,
                    exoPlayer.audioFormat,
                    decoderMode
                )
            }

            override fun onMetadata(metadata: Metadata) {
                val id3Chapters = mutableListOf<MediaChapter>()
                for (i in 0 until metadata.length()) {
                    val entry = metadata[i]
                    if (entry is ChapterFrame) {
                        id3Chapters.add(
                            MediaChapter(
                                index = id3Chapters.size,
                                title = entry.chapterId.ifBlank { "Chapter ${id3Chapters.size + 1}" },
                                startMs = entry.startTimeMs.toLong().coerceAtLeast(0L),
                                endMs = entry.endTimeMs.toLong().takeIf { it > 0L }
                            )
                        )
                    }
                }
                if (id3Chapters.isNotEmpty() && chapters.isEmpty()) {
                    chapters = MediaChapterParser.normalizeChapters(id3Chapters)
                }
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                activeCodecInfo = PlayerDecoderFactory.describeFormats(
                    exoPlayer.videoFormat,
                    exoPlayer.audioFormat,
                    decoderMode
                )
                val subs = mutableListOf<EmbeddedTrackOption>()
                val audios = mutableListOf<AudioTrackOption>()
                tracks.groups.forEachIndexed { gIdx, group ->
                    if (group.type == C.TRACK_TYPE_TEXT) {
                        for (tIdx in 0 until group.length) {
                            val fmt = group.getTrackFormat(tIdx)
                            val label = fmt.label
                                ?: fmt.language?.let { com.streamer.android.data.model.AddonPresets.subtitleLanguageDisplayName(it) }
                                ?: "Subtitle #${subs.size + 1}"
                            subs.add(EmbeddedTrackOption(gIdx, tIdx, label, fmt.language))
                        }
                    } else if (group.type == C.TRACK_TYPE_AUDIO) {
                        for (tIdx in 0 until group.length) {
                            val fmt = group.getTrackFormat(tIdx)
                            val lang = fmt.language?.uppercase(Locale.US) ?: "UND"
                            val ch = if (fmt.channelCount > 0) " • ${fmt.channelCount}ch" else ""
                            val codecShort = fmt.sampleMimeType
                                ?.substringAfter("audio/", "")
                                ?.uppercase(Locale.US)
                                ?.replace("EAC3-JOC", "ATMOS")
                                ?.replace("MP4A-LATM", "AAC")
                                ?.takeIf { it.isNotBlank() }
                                ?.let { " • $it" }
                                ?: ""
                            val base = fmt.label?.takeIf { it.isNotBlank() } ?: lang
                            val selectedMark = if (group.isTrackSelected(tIdx)) " ✓" else ""
                            audios.add(AudioTrackOption(gIdx, tIdx, "$base$ch$codecShort$selectedMark"))
                        }
                    }
                }
                embeddedSubTracks = subs
                audioTracks = audios
            }

            override fun onCues(cueGroup: CueGroup) {
                if (activeEmbeddedKey != null) {
                    embeddedCueText = cueGroup.cues
                        .mapNotNull { it.text?.toString()?.trim() }
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                } else {
                    embeddedCueText = ""
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                val cause = error.cause
                val exoErr = error as? ExoPlaybackException
                val failingRendererType = if (
                    exoErr != null &&
                    exoErr.type == ExoPlaybackException.TYPE_RENDERER &&
                    exoErr.rendererIndex >= 0
                ) {
                    runCatching { exoPlayer.getRendererType(exoErr.rendererIndex) }.getOrDefault(C.TRACK_TYPE_UNKNOWN)
                } else {
                    C.TRACK_TYPE_UNKNOWN
                }

                // 1) Never let a broken embedded subtitle track (ASS/SSA/PGS) kill video playback!
                if (failingRendererType == C.TRACK_TYPE_TEXT) {
                    activeEmbeddedKey = null
                    embeddedCueText = ""
                    val resumeAt = currentPosMs.coerceAtLeast(0L)
                    val activeUrl = streamUrl
                    runCatching {
                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                            .build()
                        if (!activeUrl.isNullOrBlank()) {
                            exoPlayer.stop()
                            exoPlayer.setMediaItem(MediaItem.Builder().setUri(activeUrl).build(), resumeAt)
                            exoPlayer.prepare()
                            exoPlayer.playWhenReady = true
                        }
                    }
                    episodeSwitchFeedback = if (isArabic) {
                        "تم إيقاف الترجمة المدمجة التالفة ومواصلة التشغيل"
                    } else {
                        "Disabled corrupted embedded subtitle & resumed"
                    }
                    return
                }

                val isVideoCodecFailure =
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                        cause is MediaCodecVideoDecoderException

                val recoverPos = (if (scrubTargetMs > 0L) scrubTargetMs else currentPosMs).coerceAtLeast(0L)

                // 2) SMART MID-PLAYBACK & SEEK RECOVERY:
                // Attempt 1: clean re-prepare at exact position (fixes transient flush / HTTP range glitches).
                // Attempt 2: if failing again at the exact same spot (damaged MKV cluster/frame in a file),
                //            nudge forward +4s using NEXT_SYNC so playback cleanly hops over the bad frame!
                if (hasEverReachedReady && seekRecoveryCount < 2) {
                    val isSameSpotRepeat = seekRecoveryCount >= 1 &&
                        lastErrorPosMs >= 0L &&
                        abs(recoverPos - lastErrorPosMs) < 3_500L &&
                        durationMs > 0L &&
                        recoverPos + 5_000L < durationMs
                    seekRecoveryCount += 1
                    lastErrorPosMs = recoverPos
                    val targetPos = if (isSameSpotRepeat) {
                        (recoverPos + 4_000L).coerceAtMost((durationMs - 1_000L).coerceAtLeast(0L))
                    } else {
                        recoverPos
                    }
                    isBuffering = true
                    playbackError = null
                    playbackErrorDetail = null
                    val activeUrl = streamUrl
                    runCatching {
                        if (!activeUrl.isNullOrBlank()) {
                            exoPlayer.setSeekParameters(
                                if (isSameSpotRepeat) SeekParameters.NEXT_SYNC else SeekParameters.CLOSEST_SYNC
                            )
                            exoPlayer.stop()
                            exoPlayer.setMediaItem(MediaItem.Builder().setUri(activeUrl).build(), targetPos)
                            exoPlayer.prepare()
                            exoPlayer.playWhenReady = true
                            exoPlayer.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                        }
                    }
                    if (isSameSpotRepeat) {
                        currentPosMs = targetPos
                        episodeSwitchFeedback = if (isArabic) {
                            "تم تجاوز جزء غير سليم في الملف تلقائياً"
                        } else {
                            "Automatically skipped a damaged segment"
                        }
                    }
                    return
                }

                // 3) Automatic compatibility fallback (TextureView + alternate decoder + FFmpeg prefer)
                if (compatAttempt == 0 && (isVideoCodecFailure || hasEverReachedReady)) {
                    val decoderName = (cause as? MediaCodecVideoDecoderException)?.codecInfo?.name
                    if (decoderName != null) {
                        failedDecoderName = decoderName
                    }
                    compatAttempt = 1
                    isBuffering = true
                    return
                }

                playbackErrorDetail = buildString {
                    append(error.errorCodeName)
                    val causeName = cause?.javaClass?.simpleName
                    if (!causeName.isNullOrBlank()) {
                        append(" • ")
                        append(causeName)
                    }
                }

                if (isVideoCodecFailure) {
                    isCodecUnsupportedError = true
                    val formatCodec = exoErr?.rendererFormat?.let { fmt ->
                        val mime = fmt.sampleMimeType ?: ""
                        val codecs = fmt.codecs ?: ""
                        when {
                            mime.contains("hevc", true) && codecs.contains("hvc1.2", true) -> "HEVC 10-bit (x265)"
                            mime.contains("hevc", true) -> "HEVC (x265)"
                            mime.contains("av01", true) -> "AV1"
                            mime.contains("dolby", true) -> "Dolby Vision"
                            else -> mime.ifBlank { "Video Codec" }
                        }
                    } ?: "HEVC 10-bit"

                    playbackError = if (isArabic) {
                        "هذا الجهاز لا يدعم فك ترميز الفيديو بصيغة $formatCodec على هذا الوضع.\nجرّب التبديل إلى فك الترميز البرمجي (SW) أو التشغيل في مشغل خارجي."
                    } else {
                        "This device's built-in decoder cannot play $formatCodec in this mode.\nTry switching to SW Decoder or open in an external player."
                    }
                } else {
                    isCodecUnsupportedError = false
                    playbackError = if (isArabic) {
                        when (error.errorCode) {
                            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                                "يوجد جزء غير سليم أو غير متوافق داخل ملف الفيديو عند هذه اللحظة. يمكنك تخطي 5 ثوانٍ ومواصلة المشاهدة أو إعادة تنزيل الحلقة."
                            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                                "لم يعد الملف المحمّل متاحاً في مجلد التخزين (ربما تم نقله أو حذفه)."
                            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ->
                                "تعذّرت تهيئة مسار الصوت لهذا المقطع. جرّب التبديل إلى وضع SW أو اختيار مسار صوت آخر."
                            else -> error.localizedMessage ?: "حدث خطأ أثناء التشغيل (${error.errorCodeName})"
                        }
                    } else {
                        error.localizedMessage ?: "Playback error (${error.errorCodeName})"
                    }
                }
            }
        }
        exoPlayer.addListener(listener)

        onDispose {
            val pos = runCatching { exoPlayer.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
            val dur = runCatching { exoPlayer.duration.coerceAtLeast(0L) }.getOrDefault(0L)
            if (dur > 0L) {
                scope.launch {
                    repository.saveWatchProgress(
                        mediaId = session.mediaId,
                        episodeId = session.episodeId.ifBlank { null },
                        type = session.mediaType,
                        title = session.title,
                        subtitle = session.subtitleLabel.ifBlank { null },
                        posterUrl = session.posterUrl.ifBlank { null },
                        streamUrl = session.magnetUrl ?: session.streamUrl,
                        positionMs = pos,
                        durationMs = dur
                    )
                }
            }
            exoPlayer.removeListener(listener)
            runCatching { exoPlayer.stop() }
            runCatching { exoPlayer.release() }
        }
    }

    // Auto-pause & save watch progress when app goes to background or screen locks
    DisposableEffect(lifecycleOwner, exoPlayer, session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                val pos = runCatching { exoPlayer.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                val dur = runCatching { exoPlayer.duration.coerceAtLeast(0L) }.getOrDefault(0L)
                if (exoPlayer.isPlaying || exoPlayer.playWhenReady) {
                    runCatching { exoPlayer.pause() }
                }
                if (dur > 0L) {
                    scope.launch {
                        repository.saveWatchProgress(
                            mediaId = session.mediaId,
                            episodeId = session.episodeId.ifBlank { null },
                            type = session.mediaType,
                            title = session.title,
                            subtitle = session.subtitleLabel.ifBlank { null },
                            posterUrl = session.posterUrl.ifBlank { null },
                            streamUrl = session.magnetUrl ?: session.streamUrl,
                            positionMs = pos,
                            durationMs = dur
                        )
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Smooth 120ms ticker while playing/scrubbing; relaxed 650ms while paused to save battery & CPU
    LaunchedEffect(exoPlayer) {
        var tick = 0
        var lastSavedPosMs = -1L
        while (true) {
            val activeNow = isPlaying || isScrubbing || isHorizontalSwiping
            val livePos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val liveBuf = exoPlayer.bufferedPosition.coerceAtLeast(0L)
            val liveDur = exoPlayer.duration.coerceAtLeast(0L)
            if (!isScrubbing && !isHorizontalSwiping && !seekAccumulator.isLocked(System.currentTimeMillis())) {
                if (currentPosMs != livePos) currentPosMs = livePos
            }
            if (bufferedPosMs != liveBuf) bufferedPosMs = liveBuf
            if (durationMs != liveDur) durationMs = liveDur
            if (activeNow) {
                tick++
                if (tick % 45 == 0 && liveDur > 0L && livePos != lastSavedPosMs) {
                    lastSavedPosMs = livePos
                    repository.saveWatchProgress(
                        mediaId = session.mediaId,
                        episodeId = session.episodeId.ifBlank { null },
                        type = session.mediaType,
                        title = session.title,
                        subtitle = session.subtitleLabel.ifBlank { null },
                        posterUrl = session.posterUrl.ifBlank { null },
                        streamUrl = session.magnetUrl ?: session.streamUrl,
                        positionMs = livePos,
                        durationMs = liveDur
                    )
                }
                delay(120L)
            } else {
                delay(650L)
            }
        }
    }

    // Auto-hide controls after 4.5s while playing (pause timer while scrubbing, holding 2x, or any sheet/HUD is open)
    LaunchedEffect(
        controlsVisible,
        controlsInteractionToken,
        isPlaying,
        isScrubbing,
        isLongPress2x,
        showSubtitleStudio,
        showLiveSyncHud,
        showSpeedDialog,
        showAudioDialog,
        showDecoderSheet,
        showChaptersSheet,
        showMoreSheet,
        showPackInspector
    ) {
        if (controlsVisible &&
            isPlaying &&
            !isScrubbing &&
            !isLongPress2x &&
            !showSubtitleStudio &&
            !showLiveSyncHud &&
            !showSpeedDialog &&
            !showAudioDialog &&
            !showDecoderSheet &&
            !showChaptersSheet &&
            !showMoreSheet &&
            !showPackInspector
        ) {
            delay(4500L)
            controlsVisible = false
        }
    }

    LaunchedEffect(directionalSeekToken) {
        if (directionalSeekToken > 0) {
            delay(1_050L)
            directionalSeekDeltaSec = 0L
        }
    }

    LaunchedEffect(centerPulseToken) {
        if (centerPulseToken > 0) {
            centerPulseVisible = true
            delay(520L)
            centerPulseVisible = false
        }
    }

    // Clear transient gesture, seek & episode switch indicators
    LaunchedEffect(gestureLabel) {
        if (gestureLabel != null) {
            delay(1100L)
            gestureLabel = null
        }
    }
    LaunchedEffect(seekFeedbackText) {
        if (seekFeedbackText != null) {
            delay(850L)
            seekFeedbackText = null
        }
    }
    LaunchedEffect(episodeSwitchFeedback) {
        if (episodeSwitchFeedback != null && !isSwitchingEpisode) {
            delay(3200L)
            episodeSwitchFeedback = null
        }
    }

    val activeSubtitleText = remember(
        parsedExternalCues,
        embeddedCueText,
        currentPosMs,
        subtitleDelayMs,
        activeSubtitleId,
        activeEmbeddedKey
    ) {
        when {
            activeSubtitleId != null && parsedExternalCues.isNotEmpty() ->
                repository.subtitleParser.findActiveText(parsedExternalCues, currentPosMs, subtitleDelayMs)
            activeEmbeddedKey != null -> embeddedCueText
            else -> ""
        }
    }

    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    val activeChapter = remember(chapters, currentPosMs) {
        chapters.lastOrNull { currentPosMs >= it.startMs }
    }
    val nextChapterAfterActive = remember(chapters, activeChapter) {
        val idx = activeChapter?.index ?: return@remember null
        chapters.getOrNull(idx + 1)
    }

    val triggerDebouncedRelativeSeek: (Long) -> Unit = { stepMs ->
        val now = System.currentTimeMillis()
        val dur = exoPlayer.duration.coerceAtLeast(durationMs).coerceAtLeast(0L)
        val (clampedTarget, totalDeltaMs) = seekAccumulator.accumulateStep(
            stepMs = stepMs,
            livePositionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
            durationMs = dur,
            nowMs = now
        )
        currentPosMs = clampedTarget
        directionalSeekDeltaSec = totalDeltaMs / 1000L
        directionalSeekToken++
        controlsInteractionToken++
        exoSeekCommitJob?.cancel()
        if (isLocalMedia) {
            val commitTarget = seekAccumulator.consumeCommitTarget(now) ?: clampedTarget
            exoPlayer.seekTo(commitTarget)
        } else {
            exoSeekCommitJob = scope.launch {
                delay(380L)
                val commitNow = System.currentTimeMillis()
                val commitTarget = seekAccumulator.consumeCommitTarget(commitNow) ?: return@launch
                exoPlayer.seekTo(commitTarget)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("player_screen")
    ) {
        // Video Surface:
        // Uses SurfaceView for +HW / Auto (best 4K/HDR performance) and TextureView for HW (mediacodec-copy)
        // or automatic compatibility fallback.
        val useTextureSurface = decoderMode.usesTextureView || compatAttempt > 0
        key(decoderMode, compatAttempt) {
            AndroidView(
                factory = { ctx ->
                    val view = if (useTextureSurface) {
                        LayoutInflater.from(ctx).inflate(R.layout.view_player_texture, FrameLayout(ctx), false) as PlayerView
                    } else {
                        PlayerView(ctx)
                    }
                    view.apply {
                        player = exoPlayer
                        useController = false
                        subtitleView?.visibility = android.view.View.GONE
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                },
                update = { view ->
                    view.player = exoPlayer
                    view.resizeMode = resizeMode
                    view.keepScreenOn = isPlaying && !isEnded
                    view.subtitleView?.visibility = android.view.View.GONE
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Isolated Video Surface Gesture Layer (sits BEHIND controls so ChapterSeekBar & buttons never conflict!)
        PlayerVideoGestureSurface(
            isLocked = isLocked,
            isScrubbing = isScrubbing,
            playbackSpeed = playbackSpeed,
            activity = activity,
            audioManager = audioManager,
            getCurrentPositionMs = { exoPlayer.currentPosition.coerceAtLeast(0L) },
            getDurationMs = { exoPlayer.duration.coerceAtLeast(0L) },
            onToggleControls = { controlsVisible = !controlsVisible },
            onTogglePlayPauseInstant = {
                val willPlay = !exoPlayer.isPlaying
                if (willPlay) exoPlayer.play() else exoPlayer.pause()
                centerPulseIsPlaying = willPlay
                centerPulseToken++
            },
            onSeekRelative10s = { isForward ->
                triggerDebouncedRelativeSeek(if (isForward) 10_000L else -10_000L)
            },
            onHorizontalSwipeUpdate = { active, targetMs, deltaMs ->
                isHorizontalSwiping = active
                horizontalSwipeTargetMs = targetMs
                horizontalSwipeDeltaMs = deltaMs
            },
            onHorizontalSwipeCommit = { finalTarget ->
                exoSeekCommitJob?.cancel()
                seekAccumulator.lockExplicitSeek(finalTarget, System.currentTimeMillis())
                currentPosMs = finalTarget
                exoPlayer.seekTo(finalTarget)
                isHorizontalSwiping = false
            },
            onBrightnessOrVolumeChanged = { isBright, frac, label ->
                gestureIsBrightness = isBright
                gestureFraction = frac
                gestureLabel = label
            },
            onSetLiveSpeed = { spd ->
                exoPlayer.setPlaybackSpeed(spd)
            },
            onLongPress2xChanged = { active ->
                isLongPress2x = active
            },
            modifier = Modifier.fillMaxSize()
        )

        // Directional Left/Right Multi-Tap ±10s Seek Feedback (forced LTR so +10s is always Right and -10s always Left)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(modifier = Modifier.fillMaxSize()) {
                DirectionalSeekFeedbackBadge(
                    deltaSec = directionalSeekDeltaSec,
                    visible = directionalSeekDeltaSec != 0L && !isLocked && !isHorizontalSwiping,
                    modifier = Modifier
                        .align(if (directionalSeekDeltaSec >= 0L) Alignment.CenterEnd else Alignment.CenterStart)
                        .padding(horizontal = 44.dp)
                )
            }
        }

        // Subtle Center Double-Tap Play/Pause Pulse (shown only when controls are hidden)
        InstantCenterPlayPausePulse(
            visible = centerPulseVisible && !controlsVisible && !isLocked,
            isPlayingNow = centerPulseIsPlaying,
            modifier = Modifier.align(Alignment.Center)
        )

        // Floating 2x Speed Hold Badge (active while finger is held down anywhere on screen)
        SpeedHold2xPill(
            visible = isLongPress2x && !isLocked,
            isArabic = isArabic,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 18.dp)
        )

        // Pro Real-Time Synchronized, Dual-Pass Outlined & Vertically Adjustable Subtitle Overlay
        val renderedSubtitleText = when {
            activeSubtitleText.isNotBlank() -> activeSubtitleText
            showLiveSyncHud -> if (liveHudTab == 1) {
                if (isArabic) "معاينة حية لمظهر وخط الترجمة — عدّل الآن" else "Live subtitle style & font preview"
            } else {
                if (isArabic) "معاينة موقع الترجمة — اضبط التوقيت أو الارتفاع" else "Subtitle position preview — adjust sync or height"
            }
            else -> ""
        }
        val isGhostPreview = activeSubtitleText.isBlank() && showLiveSyncHud && liveHudTab == 0
        if (renderedSubtitleText.isNotBlank()) {
            val textColor = subtitleColorForIndex(prefs.subtitleColorIndex)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = 24.dp,
                        end = 24.dp,
                        bottom = prefs.subtitleBottomPaddingDp.dp
                    )
                    .testTag("player_subtitle_overlay")
            ) {
                StyledSubtitleText(
                    text = renderedSubtitleText,
                    fontId = prefs.subtitleFontId,
                    fontSizeSp = prefs.subtitleFontSizeSp,
                    isBold = prefs.subtitleBold,
                    textColor = textColor,
                    outlineWidth = prefs.subtitleOutlineWidth,
                    outlineColorIndex = prefs.subtitleOutlineColorIndex,
                    shadowBlur = prefs.subtitleShadowBlur,
                    bgOpacity = prefs.subtitleBgOpacity,
                    bgCornerRadiusDp = prefs.subtitleBgCornerRadiusDp,
                    isGhostPreview = isGhostPreview
                )
            }
        }

        // Single Unified Live Startup Stage HUD before first frame; compact spinner for mid-playback seeks
        if ((streamUrl == null || isBuffering) && effectiveError == null) {
            if (!hasEverReachedReady) {
                val startupStage = when {
                    durationMs > 0L -> 3
                    streamUrl != null || torrentTelemetry != null -> 2
                    else -> 1
                }
                val engineBadge = resolvePlayerEngineBadge(
                    playerLabel = "Exo",
                    isLocalOffline = session.isLocalOffline,
                    isRouterNasStream = session.isRouterNasStream,
                    isTorrentMode = extractedHash != null,
                    activeTorrentEngineId = activeTorrentEngineId,
                    torrentTelemetry = torrentTelemetry
                )
                val statusDetail = when {
                    isResolvingDebrid -> if (isArabic) "جاري فك الرابط عبر Debrid..." else "Resolving Debrid link..."
                    streamUrl == null && torrentState is TorrentStreamState.Connecting -> torrentState.message
                    streamUrl == null && torrentState is TorrentStreamState.Buffering -> torrentState.fileName
                    else -> null
                }
                val fallbackNotice = torrentFallbackReason?.takeIf { extractedHash != null }?.let { reason ->
                    if (isArabic) "التشغيل عبر البديل: $reason" else "Fallback: $reason"
                }
                PlayerStartupStageHud(
                    isArabic = isArabic,
                    engineBadge = engineBadge,
                    stageIndex = startupStage,
                    elapsedMs = startupElapsedMs,
                    torrentTelemetry = torrentTelemetry,
                    statusDetail = statusDetail,
                    fallbackNotice = fallbackNotice,
                    alternateEngineLabel = if (isArabic) "التبديل إلى MPV" else "Switch to MPV",
                    onSwitchEngine = {
                        scope.launch { repository.setPlayerEngine("MPV") }
                    },
                    onReconnect = {
                        if (streamUrl.isNullOrBlank()) {
                            onRetryResolution()
                        } else {
                            runCatching {
                                exoPlayer.stop()
                                exoPlayer.prepare()
                                exoPlayer.play()
                            }
                        }
                    },
                    modifier = Modifier.align(Alignment.Center)
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        // Horizontal Swipe-to-Seek Center Preview HUD
        if (isHorizontalSwiping) {
            val isForward = horizontalSwipeDeltaMs >= 0L
            val deltaSign = if (isForward) "+" else "-"
            val absDeltaStr = formatDuration(abs(horizontalSwipeDeltaMs))
            val swipeChapter = chapters.lastOrNull { horizontalSwipeTargetMs >= it.startMs }

            Surface(
                color = Color(0xD90B0E18),
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.2.dp, CyanAccent.copy(alpha = 0.55f)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .testTag("player_horizontal_seek_hud")
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (isForward) Icons.Filled.FastForward else Icons.Filled.FastRewind,
                            contentDescription = null,
                            tint = CyanAccent,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = "${formatDuration(horizontalSwipeTargetMs)} / ${formatDuration(durationMs)}",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                            color = Color.White
                        )
                    }
                    Text(
                        text = "$deltaSign$absDeltaStr",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = if (isForward) EmeraldVerified else GoldRating
                    )
                    if (swipeChapter != null) {
                        Text(
                            text = swipeChapter.title,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Brightness / Volume Gesture Pill HUD
        gestureLabel?.let { lbl ->
            Surface(
                color = Color(0xD60C101C),
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (gestureIsBrightness) Icons.Filled.Brightness6 else Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = null,
                        tint = CyanAccent
                    )
                    LinearProgressIndicator(
                        progress = { gestureFraction },
                        modifier = Modifier
                            .width(108.dp)
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = CyanAccent,
                        trackColor = Color.White.copy(alpha = 0.2f)
                    )
                    Text(
                        text = lbl,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                }
            }
        }

        // Double-tap ±10s Seek Feedback Pill
        seekFeedbackText?.let { txt ->
            Surface(
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 72.dp)
            ) {
                Text(
                    text = txt,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }

        // Episode Switch / Preferred Source Feedback Pill
        episodeSwitchFeedback?.let { msg ->
            Surface(
                color = Color(0xE615192B),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, GoldRating.copy(alpha = 0.6f)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 66.dp, start = 20.dp, end = 20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isSwitchingEpisode) {
                        CircularProgressIndicator(
                            color = GoldRating,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White
                    )
                }
            }
        }

        // Floating Up-Next Pill (appears in final 45 seconds or when episode ends)
        val showUpNextPill = session.mediaType == "series" &&
            !dismissedUpNext &&
            !isLocked &&
            effectiveError == null &&
            (isEnded || (durationMs > 60_000L && (durationMs - currentPosMs) in 1L..45_000L))
        AnimatedVisibility(
            visible = showUpNextPill,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 20.dp, bottom = if (controlsVisible) 128.dp else 28.dp)
        ) {
            Surface(
                color = Color(0xEB141929),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.2.dp, GoldRating.copy(alpha = 0.7f)),
                modifier = Modifier.testTag("player_up_next_pill")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column {
                        Text(
                            text = if (isArabic) "الحلقة التالية من نفس المصدر" else "Next Episode (Same Source)",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = GoldRating
                        )
                        val remainingSec = ((durationMs - currentPosMs).coerceAtLeast(0L) / 1000L)
                        Text(
                            text = if (isEnded) {
                                if (isArabic) "انتهت الحلقة — اضغط للمتابعة" else "Episode finished — tap to continue"
                            } else {
                                if (isArabic) "تبقى ${remainingSec} ثانية" else "${remainingSec}s remaining"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.78f)
                        )
                    }
                    Button(
                        onClick = triggerNextEpisode,
                        enabled = !isSwitchingEpisode,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("player_up_next_play_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.SkipNext,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (isArabic) "تشغيل" else "Play")
                    }
                    IconButton(
                        onClick = { dismissedUpNext = true },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Dismiss up next",
                            tint = Color.White.copy(alpha = 0.7f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // Floating Quick Skip Intro / Chapter Pill (auto-appears during Intro / Opening / Recap chapters!)
        val showSkipChapterPill = activeChapter != null &&
            activeChapter.isSkippableIntro &&
            nextChapterAfterActive != null &&
            dismissedSkipChapterIdx != activeChapter.index &&
            !isLocked &&
            effectiveError == null &&
            !showUpNextPill
        AnimatedVisibility(
            visible = showSkipChapterPill,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 20.dp, bottom = if (controlsVisible) 134.dp else 30.dp)
        ) {
            val targetNext = nextChapterAfterActive
            if (targetNext != null && activeChapter != null) {
                Surface(
                    onClick = {
                        exoSeekCommitJob?.cancel()
                        seekAccumulator.lockExplicitSeek(targetNext.startMs, System.currentTimeMillis())
                        currentPosMs = targetNext.startMs
                        exoPlayer.seekTo(targetNext.startMs)
                        seekFeedbackText = "⏭ ${targetNext.title}"
                    },
                    color = Color(0xE6141929),
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.2.dp, GoldRating.copy(alpha = 0.8f)),
                    modifier = Modifier.testTag("player_skip_intro_pill")
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.SkipNext,
                            contentDescription = null,
                            tint = GoldRating,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = if (isArabic) "تخطي ${activeChapter.title}" else "Skip ${activeChapter.title}",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = Color.White,
                            maxLines = 1
                        )
                        IconButton(
                            onClick = { dismissedSkipChapterIdx = activeChapter.index },
                            modifier = Modifier.size(26.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Dismiss skip",
                                tint = Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }

        // (Error Card rendered AFTER controls overlay below so center transport buttons never overlap it)

        // Screen Lock Floating Button (when locked)
        if (isLocked) {
            AnimatedVisibility(
                visible = controlsVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 24.dp)
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = CircleShape,
                    modifier = Modifier
                        .size(56.dp)
                        .border(1.dp, GlassBorder, CircleShape)
                        .clickable { isLocked = false }
                        .testTag("player_unlock_button")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = "Unlock screen",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // Full Comfortable Cinema Controls Overlay (when unlocked & visible)
        AnimatedVisibility(
            visible = controlsVisible && !isLocked,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.72f),
                                Color.Black.copy(alpha = 0.18f),
                                Color.Black.copy(alpha = 0.80f)
                            )
                        )
                    )
            ) {
                // Modern Floating Glass Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .align(Alignment.TopCenter),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    GlassCircleIconButton(
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = if (isArabic) "خروج" else "Exit player",
                        onClick = onBack,
                        size = 42.dp,
                        iconSize = 21.dp,
                        modifier = Modifier.testTag("player_back_button")
                    )

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = session.title,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            if (session.subtitleLabel.isNotBlank()) {
                                Text(
                                    text = session.subtitleLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.78f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                            }
                            val nasStats by repository.routerStreamStatsFlow.collectAsStateWithLifecycle()
                            if (session.isRouterNasStream) {
                                val speedPart = if (nasStats.currentReadSpeedBps > 0L) {
                                    " • ${formatSpeed(nasStats.currentReadSpeedBps)}"
                                } else ""
                                val bufMb = (nasStats.bufferFillBytes / (1024L * 1024L)).coerceAtLeast(0L)
                                BadgePill(
                                    text = "HDD ${nasStats.protocol.key}$speedPart • ${bufMb}MB",
                                    containerColor = EmeraldContainer.copy(alpha = 0.85f),
                                    contentColor = EmeraldVerified
                                )
                            } else if (session.isLocalOffline) {
                                BadgePill(
                                    text = if (isArabic) "محمّل" else "Offline",
                                    containerColor = EmeraldContainer.copy(alpha = 0.85f),
                                    contentColor = EmeraldVerified
                                )
                            } else if (torrentTelemetry != null) {
                                BadgePill(
                                    text = "P2P • ${torrentTelemetry.seeds} • ${formatSpeed(torrentTelemetry.downloadSpeedBps)}",
                                    containerColor = EmeraldContainer.copy(alpha = 0.85f),
                                    contentColor = EmeraldVerified
                                )
                            }
                        }
                    }

                    // Active Chapter Pill in Top Bar (keeps center video & subtitles completely clear!)
                    if (activeChapter != null && chapters.isNotEmpty()) {
                        Surface(
                            onClick = {
                                controlsInteractionToken++
                                showChaptersSheet = true
                            },
                            color = Color(0x88101626),
                            shape = RoundedCornerShape(21.dp),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                            modifier = Modifier
                                .height(40.dp)
                                .widthIn(max = 136.dp)
                                .testTag("player_current_chapter_pill")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Bookmarks,
                                    contentDescription = if (isArabic) "الفصل الحالي" else "Current chapter",
                                    tint = CyanAccent,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = activeChapter.title,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    // Sleek Floating Glass Decoder Mode Pill (+HW / HW / SW / AutoCopy)
                    Surface(
                        onClick = { showDecoderSheet = true },
                        color = Color(0x88101626),
                        shape = RoundedCornerShape(21.dp),
                        border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.42f)),
                        modifier = Modifier
                            .height(40.dp)
                            .testTag("player_decoder_pill_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Memory,
                                contentDescription = null,
                                tint = CyanAccent,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = decoderMode.badgeTag,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.ExtraBold),
                                color = Color.White,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    if (session.mediaType == "series") {
                        val isPinnedCurrent = preferredSource?.let { pref ->
                            pref.isPinnedManually && (
                                (!extractedHash.isNullOrBlank() && pref.infoHash.equals(extractedHash, ignoreCase = true)) ||
                                    (!session.bingeGroup.isNullOrBlank() && pref.bingeGroup.equals(session.bingeGroup, ignoreCase = true))
                                )
                        } == true
                        GlassCircleIconButton(
                            icon = if (isPinnedCurrent) Icons.Filled.Star else Icons.Filled.StarBorder,
                            contentDescription = if (isArabic) "تثبيت كمصدر مفضّل" else "Pin preferred source",
                            tint = if (isPinnedCurrent) GoldRating else Color.White,
                            borderColor = if (isPinnedCurrent) GoldRating.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.16f),
                            onClick = {
                                scope.launch {
                                    if (isPinnedCurrent) {
                                        repository.clearPreferredSource(session.mediaId)
                                        episodeSwitchFeedback = if (isArabic) "تم إلغاء تثبيت المصدر المفضّل" else "Unpinned preferred source"
                                    } else {
                                        repository.savePreferredSourceFromSession(session, isManualPin = true)
                                        episodeSwitchFeedback = if (isArabic) "★ تم تثبيت هذا المصدر كالمصدر المفضّل للمسلسل" else "★ Pinned as preferred series source"
                                    }
                                }
                            },
                            modifier = Modifier.testTag("player_pin_preferred_button")
                        )
                    }

                    GlassCircleIconButton(
                        icon = Icons.Filled.LockOpen,
                        contentDescription = if (isArabic) "قفل الشاشة" else "Lock screen",
                        onClick = { isLocked = true },
                        modifier = Modifier.testTag("player_lock_button")
                    )

                    GlassCircleIconButton(
                        icon = Icons.Filled.MoreVert,
                        contentDescription = if (isArabic) "إعدادات المشغل" else "Player settings",
                        onClick = { showMoreSheet = true },
                        modifier = Modifier.testTag("player_more_settings_button")
                    )
                }

                // Modern Frosted-Glass Center Transport Controls (hidden behind Startup HUD until Frame 1 renders)
                if (effectiveError == null && hasEverReachedReady) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalArrangement = Arrangement.spacedBy(22.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (chapters.size > 1) {
                                val prevCh = activeChapter?.let { ch -> chapters.getOrNull(ch.index - 1) }
                                GlassCircleIconButton(
                                    icon = Icons.Filled.SkipPrevious,
                                    contentDescription = if (isArabic) "الفصل السابق" else "Previous chapter",
                                    size = 44.dp,
                                    iconSize = 22.dp,
                                    tint = if (prevCh != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    onClick = {
                                        val target = prevCh ?: activeChapter
                                        if (target != null) {
                                            controlsInteractionToken++
                                            exoSeekCommitJob?.cancel()
                                            seekAccumulator.lockExplicitSeek(target.startMs, System.currentTimeMillis())
                                            currentPosMs = target.startMs
                                            exoPlayer.seekTo(target.startMs)
                                            seekFeedbackText = "⏮ ${target.title}"
                                        }
                                    },
                                    modifier = Modifier.testTag("player_prev_chapter_button")
                                )
                            }

                            GlassCircleIconButton(
                                icon = Icons.Filled.Replay10,
                                contentDescription = "Rewind 10s",
                                size = 54.dp,
                                iconSize = 30.dp,
                                onClick = {
                                    triggerDebouncedRelativeSeek(-10_000L)
                                },
                                modifier = Modifier.testTag("player_replay_10")
                            )

                            Surface(
                                onClick = {
                                    controlsInteractionToken++
                                    if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                                },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary,
                                border = BorderStroke(2.dp, Color.White.copy(alpha = 0.32f)),
                                modifier = Modifier
                                    .size(72.dp)
                                    .testTag("player_play_pause")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                        contentDescription = if (isPlaying) "Pause" else "Play",
                                        tint = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(40.dp)
                                    )
                                }
                            }

                            GlassCircleIconButton(
                                icon = Icons.Filled.Forward10,
                                contentDescription = "Forward 10s",
                                size = 54.dp,
                                iconSize = 30.dp,
                                onClick = {
                                    triggerDebouncedRelativeSeek(10_000L)
                                },
                                modifier = Modifier.testTag("player_forward_10")
                            )

                            if (chapters.size > 1) {
                                val nextCh = nextChapterAfterActive
                                GlassCircleIconButton(
                                    icon = Icons.Filled.SkipNext,
                                    contentDescription = if (isArabic) "الفصل التالي" else "Next chapter",
                                    size = 44.dp,
                                    iconSize = 22.dp,
                                    tint = if (nextCh != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    onClick = {
                                        if (nextCh != null) {
                                            controlsInteractionToken++
                                            exoSeekCommitJob?.cancel()
                                            seekAccumulator.lockExplicitSeek(nextCh.startMs, System.currentTimeMillis())
                                            currentPosMs = nextCh.startMs
                                            exoPlayer.seekTo(nextCh.startMs)
                                            seekFeedbackText = "⏭ ${nextCh.title}"
                                        }
                                    },
                                    modifier = Modifier.testTag("player_next_chapter_button")
                                )
                            }
                        }
                    }
                }

                // Bottom Precision Chapter Timeline & Clean Modern Action Dock (swallows stray padding taps so drags near seekbar never bleed through)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {}
                        )
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val displayPosMs = when {
                        isScrubbing -> scrubTargetMs
                        isHorizontalSwiping -> horizontalSwipeTargetMs
                        else -> currentPosMs
                    }
                    // Forced LTR timestamp row so elapsed time aligns with left start and duration with right end of ChapterSeekBar
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = formatDuration(displayPosMs),
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = if (isScrubbing || isHorizontalSwiping) CyanAccent else Color.White
                            )

                            if (subtitleDelayMs != 0L) {
                                val sign = if (subtitleDelayMs > 0) "+" else ""
                                Text(
                                    text = String.format(Locale.US, "CC %s%.1fs", sign, subtitleDelayMs / 1000.0),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = CyanAccent
                                )
                            }

                            Text(
                                text = formatDuration(durationMs),
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White.copy(alpha = 0.78f)
                            )
                        }
                    }

                    // Custom Precision SeekBar with Visual Chapter Markers
                    ChapterSeekBar(
                        positionMs = displayPosMs,
                        bufferedPositionMs = bufferedPosMs,
                        durationMs = durationMs,
                        chapters = chapters,
                        onScrubChange = { target ->
                            isScrubbing = true
                            scrubTargetMs = target
                            controlsVisible = true
                        },
                        onScrubFinish = { finalTarget ->
                            exoSeekCommitJob?.cancel()
                            seekAccumulator.lockExplicitSeek(finalTarget, System.currentTimeMillis())
                            currentPosMs = finalTarget
                            exoPlayer.seekTo(finalTarget)
                            isScrubbing = false
                        }
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (session.mediaType == "series") {
                            val prevCode = adjacentOfflineCodes.first
                            val nextCode = adjacentOfflineCodes.second
                            val showPrevBtn = if (session.isLocalOffline) {
                                prevCode != null
                            } else {
                                (session.episode ?: 0) > 1 || (session.season ?: 0) > 1
                            }
                            if (showPrevBtn) {
                                TextButton(
                                    onClick = triggerPreviousEpisode,
                                    enabled = !isSwitchingEpisode,
                                    modifier = Modifier.testTag("player_prev_episode_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.SkipPrevious,
                                        contentDescription = null,
                                        tint = CyanAccent,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    val prevText = when {
                                        prevCode != null && isArabic -> "السابقة ($prevCode)"
                                        prevCode != null -> "Prev ($prevCode)"
                                        isArabic -> "السابقة"
                                        else -> "Prev Ep"
                                    }
                                    Text(
                                        text = prevText,
                                        color = CyanAccent,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                                    )
                                }
                            }

                            val showNextBtn = !session.isLocalOffline || nextCode != null
                            if (showNextBtn) {
                                TextButton(
                                    onClick = triggerNextEpisode,
                                    enabled = !isSwitchingEpisode,
                                    modifier = Modifier.testTag("player_next_episode_button")
                                ) {
                                    if (isSwitchingEpisode) {
                                        CircularProgressIndicator(
                                            color = GoldRating,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Filled.SkipNext,
                                            contentDescription = null,
                                            tint = GoldRating,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(4.dp))
                                    val nextText = when {
                                        nextCode != null && isArabic -> "التالية ($nextCode)"
                                        nextCode != null -> "Next ($nextCode)"
                                        isArabic -> "الحلقة التالية"
                                        else -> "Next Ep"
                                    }
                                    Text(
                                        text = nextText,
                                        color = GoldRating,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                                    )
                                }
                            }
                        }

                        if (chapters.isNotEmpty()) {
                            TextButton(
                                onClick = { showChaptersSheet = true },
                                modifier = Modifier.testTag("player_chapters_dock_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Bookmarks,
                                    contentDescription = null,
                                    tint = CyanAccent,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (isArabic) "الفصول (${chapters.size})" else "Chapters (${chapters.size})",
                                    color = CyanAccent,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                                )
                            }
                        }

                        if (!session.isLocalOffline) {
                            TextButton(
                                onClick = {
                                    requestDownload(session.subtitleLabel.ifBlank { session.title }) { target ->
                                        scope.launch {
                                            repository.enqueueSessionDownload(session, storageTarget = target)
                                            episodeSwitchFeedback = if (target == DownloadStorageTarget.ROUTER_HDD) {
                                                if (isArabic) {
                                                    "بدأ التنزيل المباشر إلى قرص الراوتر HDD ⚡ (0 MB هاتف)"
                                                } else {
                                                    "Direct download to Router HDD started ⚡ (0 MB phone)"
                                                }
                                            } else {
                                                if (isArabic) {
                                                    "بدأ التنزيل في الخلفية ⬇ — تابعه من تبويب التنزيلات"
                                                } else {
                                                    "Download started in background ⬇"
                                                }
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("player_download_current_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Download,
                                    contentDescription = null,
                                    tint = EmeraldVerified,
                                    modifier = Modifier.size(19.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (isArabic) "تنزيل" else "Download",
                                    color = EmeraldVerified,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                                )
                            }
                        }

                        if (extractedHash != null) {
                            TextButton(
                                onClick = { openPackInspector(false) },
                                modifier = Modifier.testTag("player_pack_episodes_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.FolderZip,
                                    contentDescription = null,
                                    tint = if (packFiles.size > 1) MaterialTheme.colorScheme.secondary else Color.White,
                                    modifier = Modifier.size(19.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                val countSuffix = if (packFiles.size > 1) " (${packFiles.size})" else ""
                                Text(
                                    text = if (isArabic) "حلقات الحزمة$countSuffix" else "Pack$countSuffix",
                                    color = if (packFiles.size > 1) MaterialTheme.colorScheme.secondary else Color.White,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                                )
                            }
                        }

                        TextButton(
                            onClick = { showSubtitleStudio = true },
                            modifier = Modifier.testTag("player_subtitles_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Subtitles,
                                contentDescription = null,
                                tint = if (activeSubtitleId != null || activeEmbeddedKey != null) MaterialTheme.colorScheme.primary else Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (isArabic) "الترجمة (${availableSubtitles.size + embeddedSubTracks.size})" else "Subtitles (${availableSubtitles.size + embeddedSubTracks.size})",
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        TextButton(
                            onClick = {
                                controlsVisible = false
                                showSubtitleStudio = false
                                showLiveSyncHud = true
                            },
                            modifier = Modifier.testTag("player_live_sync_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = null,
                                tint = if (subtitleDelayMs != 0L) MaterialTheme.colorScheme.secondary else Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = if (isArabic) "توقيت/ارتفاع" else "Sync/Pos",
                                color = if (subtitleDelayMs != 0L) MaterialTheme.colorScheme.secondary else Color.White,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        if (audioTracks.isNotEmpty()) {
                            TextButton(
                                onClick = { showAudioDialog = true },
                                modifier = Modifier.testTag("player_audio_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Audiotrack,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(19.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (isArabic) "الصوت" else "Audio",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }

                        TextButton(
                            onClick = { showSpeedDialog = true },
                            modifier = Modifier.testTag("player_speed_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Speed,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = "${playbackSpeed}x",
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        TextButton(
                            onClick = {
                                resizeMode = when (resizeMode) {
                                    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                                }
                            },
                            modifier = Modifier.testTag("player_aspect_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AspectRatio,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = when (resizeMode) {
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> strings.aspectZoom
                                    AspectRatioFrameLayout.RESIZE_MODE_FILL -> strings.aspectFill
                                    else -> strings.aspectFit
                                },
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            }
        }

        // Unobstructed Error Card rendered ABOVE controls overlay (covers torrent, debrid & playback errors cleanly)
        effectiveError?.let { err ->
            val externalTargetUrl = streamUrl ?: session.magnetUrl ?: session.streamUrl
            Surface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp, vertical = 16.dp)
                    .border(1.dp, GlassBorder, RoundedCornerShape(22.dp)),
                color = Color(0xF2121624),
                shape = RoundedCornerShape(22.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = if (isCodecUnsupportedError && isArabic) {
                            "ترميز الفيديو غير مدعوم على هذا الوضع"
                        } else {
                            strings.playbackIssue
                        },
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.88f),
                        textAlign = TextAlign.Center
                    )
                    playbackErrorDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.48f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (hasEverReachedReady && durationMs > 0L && !streamUrl.isNullOrBlank()) {
                            Button(
                                onClick = {
                                    val skipTarget = (currentPosMs + 5_000L).coerceAtMost((durationMs - 1_000L).coerceAtLeast(0L))
                                    playbackError = null
                                    playbackErrorDetail = null
                                    seekRecoveryCount = 0
                                    currentPosMs = skipTarget
                                    isBuffering = true
                                    runCatching {
                                        exoPlayer.setSeekParameters(SeekParameters.NEXT_SYNC)
                                        exoPlayer.stop()
                                        exoPlayer.setMediaItem(MediaItem.Builder().setUri(streamUrl).build(), skipTarget)
                                        exoPlayer.prepare()
                                        exoPlayer.playWhenReady = true
                                        exoPlayer.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                                    }
                                },
                                modifier = Modifier.testTag("player_error_skip_5s_button")
                            ) {
                                Text(if (isArabic) "تخطي (+5ث)" else "Skip +5s")
                            }
                        }
                        if (decoderMode != DecoderMode.SW && !streamUrl.isNullOrBlank()) {
                            Button(
                                onClick = {
                                    playbackError = null
                                    playbackErrorDetail = null
                                    scope.launch { repository.setPlayerDecoderMode(DecoderMode.SW.id) }
                                },
                                modifier = Modifier.testTag("player_error_try_sw_button")
                            ) {
                                Text(if (isArabic) "جرب SW" else "Try SW")
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                playbackError = null
                                playbackErrorDetail = null
                                seekRecoveryCount = 0
                                isBuffering = true
                                if (streamUrl.isNullOrBlank()) {
                                    onRetryResolution()
                                } else {
                                    runCatching {
                                        exoPlayer.stop()
                                        exoPlayer.setMediaItem(MediaItem.Builder().setUri(streamUrl).build(), currentPosMs.coerceAtLeast(0L))
                                        exoPlayer.prepare()
                                        exoPlayer.playWhenReady = true
                                    }
                                }
                            },
                            modifier = Modifier.testTag("player_error_retry_button")
                        ) {
                            Text(if (isArabic) "إعادة المحاولة" else "Retry")
                        }
                        if (externalTargetUrl.isNotBlank()) {
                            OutlinedButton(
                                onClick = {
                                    ExternalPlayerHelper.launchExternalPlayer(context, externalTargetUrl, session.title)
                                }
                            ) {
                                Text(if (isArabic) "VLC / MX" else strings.openInExternalPlayer)
                            }
                        }
                        OutlinedButton(onClick = onBack) {
                            Text(if (isArabic) "رجوع" else strings.back)
                        }
                    }
                }
            }
        }

        // Complete Pro Subtitle Studio Sheet (Tracks + Sync/Height + Presets + 5 Fonts + Outline + Shadow + Box)
        if (showSubtitleStudio) {
            PlayerSubtitleStudioSheet(
                availableSubtitles = availableSubtitles,
                embeddedTracks = embeddedSubTracks,
                activeSubtitleId = activeSubtitleId,
                activeEmbeddedKey = activeEmbeddedKey,
                isLoadingSubtitle = isLoadingSub,
                isRefreshingOnlineSubtitles = isRefreshingOnlineSubs,
                subtitleStatusMessage = subStatusMsg,
                subtitleDelayMs = subtitleDelayMs,
                subtitleBottomPaddingDp = prefs.subtitleBottomPaddingDp,
                subtitleFontSizeSp = prefs.subtitleFontSizeSp,
                subtitleColorIndex = prefs.subtitleColorIndex,
                subtitleBgOpacity = prefs.subtitleBgOpacity,
                subtitleBold = prefs.subtitleBold,
                subtitleFontId = prefs.subtitleFontId,
                subtitleOutlineWidth = prefs.subtitleOutlineWidth,
                subtitleOutlineColorIndex = prefs.subtitleOutlineColorIndex,
                subtitleShadowBlur = prefs.subtitleShadowBlur,
                subtitleBgCornerRadiusDp = prefs.subtitleBgCornerRadiusDp,
                onRefreshOnlineSubtitles = refreshOnlineSubtitles,
                onSelectAddonSubtitle = { sub ->
                    scope.launch {
                        isLoadingSub = true
                        subStatusMsg = null
                        val isLocal = sub.isLocalFile || sub.url.startsWith("content://") || sub.url.startsWith("file://")
                        val parsedResult = if (isLocal) {
                            repository.subtitleParser.loadAndParseLocalUri(
                                context = context,
                                uri = Uri.parse(sub.url),
                                targetSeason = session.season,
                                targetEpisode = session.episode,
                                videoFileName = session.title
                            )
                        } else {
                            repository.subtitleParser.fetchAndParseUrl(
                                url = sub.url,
                                extraHeaders = sub.extraHeaders,
                                targetSeason = session.season,
                                targetEpisode = session.episode,
                                videoFileName = session.title
                            )
                        }
                        parsedResult.fold(
                            onSuccess = { cues ->
                                parsedExternalCues = cues
                                activeSubtitleId = sub.id
                                activeEmbeddedKey = null
                                embeddedCueText = ""
                                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                    .buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                    .build()
                                // If watching a downloaded episode and user picked an online subtitle,
                                // save a copy directly into the episode's folder for future offline viewing!
                                val dlId = session.downloadId
                                if (!isLocal && !dlId.isNullOrBlank()) {
                                    subStatusMsg = "${sub.languageName} • ${sub.providerName} (${cues.size}) • جاري الحفظ في مجلد الحلقة..."
                                    val dlItem = repository.getDownloadItemById(dlId)
                                    if (dlItem != null) {
                                        repository.downloadExtraSubtitle(dlItem, sub, makeDefault = true).onSuccess { savedSub ->
                                            val savedTrack = SubtitleTrack(
                                                id = "offline_sub_${savedSub.id}",
                                                languageCode = savedSub.languageCode,
                                                languageName = savedSub.languageName,
                                                url = savedSub.savedUri,
                                                providerName = if (isArabic) "محفوظة (${savedSub.providerName})" else "Saved (${savedSub.providerName})",
                                                isArabic = savedSub.languageCode.startsWith("ar", ignoreCase = true) || savedSub.languageName.contains("عرب"),
                                                isLocalFile = true
                                            )
                                            availableSubtitles = (listOf(savedTrack) + availableSubtitles).distinctBy { it.id }
                                            subStatusMsg = if (isArabic) {
                                                "تم تفعيل وحفظ الترجمة (${sub.languageName}) في مجلد الحلقة ✓"
                                            } else {
                                                "Loaded & saved (${sub.languageName}) to episode folder ✓"
                                            }
                                        }
                                    }
                                } else {
                                    subStatusMsg = "${sub.languageName} • ${sub.providerName} (${cues.size})"
                                }
                            },
                            onFailure = { err ->
                                subStatusMsg = if (isArabic) {
                                    "تعذر تحميل ملف الترجمة هذا، جرّب ترجمة أخرى."
                                } else {
                                    err.localizedMessage ?: "Failed to load subtitle"
                                }
                            }
                        )
                        isLoadingSub = false
                    }
                },
                onSelectEmbeddedTrack = { track ->
                    val group = exoPlayer.currentTracks.groups.getOrNull(track.groupIndex)
                    if (group != null) {
                        activeSubtitleId = null
                        parsedExternalCues = emptyList()
                        activeEmbeddedKey = "${track.groupIndex}:${track.trackIndex}"
                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(
                                TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex)
                            )
                            .build()
                        subStatusMsg = track.label
                    }
                },
                onDisableSubtitles = {
                    activeSubtitleId = null
                    activeEmbeddedKey = null
                    parsedExternalCues = emptyList()
                    embeddedCueText = ""
                    exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    subStatusMsg = if (isArabic) "تم إيقاف الترجمة" else "Subtitles disabled"
                },
                onPickLocalSubtitleFile = {
                    localSubtitlePicker.launch(arrayOf("*/*"))
                },
                onAdjustDelayMs = { delta ->
                    subtitleDelayMs += delta
                },
                onResetDelay = {
                    subtitleDelayMs = 0L
                },
                onChangeBottomPadding = { dp ->
                    scope.launch { repository.setSubtitleBottomPadding(dp) }
                },
                onChangeFontSize = { sp ->
                    scope.launch { repository.setSubtitleFontSize(sp) }
                },
                onChangeColorIndex = { idx ->
                    scope.launch { repository.setSubtitleColorIndex(idx) }
                },
                onChangeBgOpacity = { opacity ->
                    scope.launch { repository.setSubtitleBgOpacity(opacity) }
                },
                onChangeBold = { bold ->
                    scope.launch { repository.setSubtitleBold(bold) }
                },
                onChangeFontId = { fontId ->
                    scope.launch { repository.setSubtitleFontId(fontId) }
                },
                onChangeOutlineWidth = { width ->
                    scope.launch { repository.setSubtitleOutlineWidth(width) }
                },
                onChangeOutlineColorIndex = { idx ->
                    scope.launch { repository.setSubtitleOutlineColorIndex(idx) }
                },
                onChangeShadowBlur = { blur ->
                    scope.launch { repository.setSubtitleShadowBlur(blur) }
                },
                onChangeBgCornerRadius = { radius ->
                    scope.launch { repository.setSubtitleBgCornerRadius(radius) }
                },
                onApplyPreset = { presetId ->
                    scope.launch { repository.applySubtitlePreset(presetId) }
                },
                onOpenLiveSyncHud = { targetTab ->
                    liveHudTab = targetTab
                    showSubtitleStudio = false
                    controlsVisible = false
                    showLiveSyncHud = true
                },
                onDismiss = { showSubtitleStudio = false }
            )
        }

        // Unified Compact Transparent Side HUD for Live Subtitle Timing/Height + Style/Font
        AnimatedVisibility(
            visible = showLiveSyncHud && !isLocked,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(if (syncHudOnStart) Alignment.CenterStart else Alignment.CenterEnd)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            LiveSubtitleSyncHeightHud(
                isPlaying = isPlaying,
                isExternalSubtitleActive = activeSubtitleId != null && parsedExternalCues.isNotEmpty(),
                subtitleDelayMs = subtitleDelayMs,
                subtitleBottomPaddingDp = prefs.subtitleBottomPaddingDp,
                initialTab = liveHudTab,
                onActiveTabChanged = { liveHudTab = it },
                subtitleFontSizeSp = prefs.subtitleFontSizeSp,
                subtitleColorIndex = prefs.subtitleColorIndex,
                subtitleBgOpacity = prefs.subtitleBgOpacity,
                subtitleBold = prefs.subtitleBold,
                subtitleFontId = prefs.subtitleFontId,
                subtitleOutlineWidth = prefs.subtitleOutlineWidth,
                subtitleOutlineColorIndex = prefs.subtitleOutlineColorIndex,
                subtitleShadowBlur = prefs.subtitleShadowBlur,
                subtitleBgCornerRadiusDp = prefs.subtitleBgCornerRadiusDp,
                onTogglePlayPause = {
                    if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                },
                onRewind5s = {
                    val t = (exoPlayer.currentPosition - 5_000L).coerceAtLeast(0L)
                    exoSeekCommitJob?.cancel()
                    seekAccumulator.lockExplicitSeek(t, System.currentTimeMillis())
                    currentPosMs = t
                    exoPlayer.seekTo(t)
                },
                onFlipSide = { syncHudOnStart = !syncHudOnStart },
                onOpenTracksStudio = {
                    showLiveSyncHud = false
                    showSubtitleStudio = true
                },
                onAdjustDelayMs = { delta ->
                    subtitleDelayMs += delta
                },
                onResetDelay = {
                    subtitleDelayMs = 0L
                },
                onChangeBottomPadding = { dp ->
                    scope.launch { repository.setSubtitleBottomPadding(dp) }
                },
                onChangeFontSize = { sp ->
                    scope.launch { repository.setSubtitleFontSize(sp) }
                },
                onChangeColorIndex = { idx ->
                    scope.launch { repository.setSubtitleColorIndex(idx) }
                },
                onChangeBgOpacity = { opacity ->
                    scope.launch { repository.setSubtitleBgOpacity(opacity) }
                },
                onChangeBold = { bold ->
                    scope.launch { repository.setSubtitleBold(bold) }
                },
                onChangeFontId = { fontId ->
                    scope.launch { repository.setSubtitleFontId(fontId) }
                },
                onChangeOutlineWidth = { width ->
                    scope.launch { repository.setSubtitleOutlineWidth(width) }
                },
                onChangeOutlineColorIndex = { idx ->
                    scope.launch { repository.setSubtitleOutlineColorIndex(idx) }
                },
                onChangeShadowBlur = { blur ->
                    scope.launch { repository.setSubtitleShadowBlur(blur) }
                },
                onChangeBgCornerRadius = { radius ->
                    scope.launch { repository.setSubtitleBgCornerRadius(radius) }
                },
                onApplyPreset = { presetId ->
                    scope.launch { repository.applySubtitlePreset(presetId) }
                },
                onClose = { showLiveSyncHud = false }
            )
        }

        if (showDecoderSheet) {
            PlayerDecoderModalSheet(
                selectedMode = decoderMode,
                activeCodecInfo = activeCodecInfo,
                onSelectMode = { chosen ->
                    showDecoderSheet = false
                    if (chosen != decoderMode) {
                        currentPosMs = exoPlayer.currentPosition.coerceAtLeast(currentPosMs)
                        scope.launch { repository.setPlayerDecoderMode(chosen.id) }
                        episodeSwitchFeedback = if (isArabic) {
                            "تم التبديل إلى وضع فك الترميز: ${chosen.titleEn} (${chosen.techSubtitle})"
                        } else {
                            "Switched decoder to ${chosen.titleEn} (${chosen.techSubtitle})"
                        }
                    }
                },
                onDismiss = { showDecoderSheet = false }
            )
        }

        if (showChaptersSheet && chapters.isNotEmpty()) {
            PlayerChaptersModalSheet(
                chapters = chapters,
                currentPositionMs = currentPosMs,
                durationMs = durationMs,
                onJumpToChapter = { ch ->
                    exoSeekCommitJob?.cancel()
                    seekAccumulator.lockExplicitSeek(ch.startMs, System.currentTimeMillis())
                    currentPosMs = ch.startMs
                    exoPlayer.seekTo(ch.startMs)
                    seekFeedbackText = ch.title
                },
                onDismiss = { showChaptersSheet = false }
            )
        }

        if (showMoreSheet) {
            PlayerMoreSettingsSheet(
                currentEngine = "EXO",
                decoderMode = decoderMode,
                activeCodecInfo = activeCodecInfo,
                playbackSpeed = playbackSpeed,
                resizeMode = resizeMode,
                hasAudioTracks = audioTracks.isNotEmpty(),
                chapterCount = chapters.size,
                onSelectEngine = { engine ->
                    scope.launch { repository.setPlayerEngine(engine) }
                },
                onOpenDecoderSheet = { showDecoderSheet = true },
                onOpenAudioSheet = { showAudioDialog = true },
                onOpenChaptersSheet = { showChaptersSheet = true },
                onSelectSpeed = { speed ->
                    playbackSpeed = speed
                    exoPlayer.setPlaybackSpeed(speed)
                },
                onSelectResizeMode = { mode ->
                    resizeMode = mode
                },
                onToggleOrientation = onToggleRotate,
                onCastStream = {
                    val target = streamUrl ?: session.magnetUrl ?: session.streamUrl
                    if (target.isNotBlank()) {
                        ExternalPlayerHelper.shareOrCastStream(context, target, session.title)
                    }
                },
                onOpenExternalPlayer = {
                    val target = streamUrl ?: session.magnetUrl ?: session.streamUrl
                    if (target.isNotBlank()) {
                        ExternalPlayerHelper.launchExternalPlayer(context, target, session.title)
                    }
                },
                onDismiss = { showMoreSheet = false }
            )
        }

        if (showAudioDialog) {
            AlertDialog(
                onDismissRequest = { showAudioDialog = false },
                title = { Text(if (isArabic) "المسار الصوتي" else "Audio Track") },
                text = {
                    Column {
                        audioTracks.forEach { track ->
                            TextButton(
                                onClick = {
                                    val group = exoPlayer.currentTracks.groups.getOrNull(track.groupIndex)
                                    if (group != null) {
                                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                            .buildUpon()
                                            .setOverrideForType(
                                                TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex)
                                            )
                                            .build()
                                    }
                                    showAudioDialog = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(track.label)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showAudioDialog = false }) { Text(strings.close) }
                }
            )
        }

        if (showSpeedDialog) {
            val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
            AlertDialog(
                onDismissRequest = { showSpeedDialog = false },
                title = { Text(strings.playbackSpeed) },
                text = {
                    Column {
                        speeds.forEach { speed ->
                            TextButton(
                                onClick = {
                                    playbackSpeed = speed
                                    exoPlayer.setPlaybackSpeed(speed)
                                    showSpeedDialog = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (speed == playbackSpeed) "${speed}x ${strings.activeSuffix}" else "${speed}x")
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showSpeedDialog = false }) { Text(strings.close) }
                }
            )
        }

        // In-Player Season Pack Inspector Dialog (instant same-swarm episode switching!)
        if (showPackInspector && extractedHash != null) {
            val subtitleInfo = listOfNotNull(
                session.addonName.takeIf { it.isNotBlank() },
                session.qualityBadge.takeIf { it.isNotBlank() },
                session.releaseGroup?.takeIf { it.isNotBlank() }
            ).joinToString(" • ")

            SeasonPackInspectorDialog(
                packTitle = session.title,
                subtitleInfo = subtitleInfo.ifBlank { session.subtitleLabel },
                isLoading = isInspectingPack,
                errorMessage = packInspectError,
                files = packFiles,
                activeFileIdx = session.fileIdx,
                activeSeason = session.season,
                activeEpisode = session.episode,
                mediaDownloads = mediaDownloads,
                currentPackInfoHash = extractedHash,
                onSelectFile = { packFile: TorrentPackFile ->
                    showPackInspector = false
                    val nextSeason = packFile.parsedSeason ?: session.season
                    val nextEp = packFile.parsedEpisode ?: session.episode
                    val epCode = EpisodeFilenameParser.formatEpisodeCode(nextSeason, nextEp)
                    val resolvedEpId = if (session.mediaType == "series" && nextSeason != null && nextEp != null) {
                        "${session.mediaId}:$nextSeason:$nextEp"
                    } else {
                        session.episodeId
                    }
                    val label = if (epCode != null) "${session.title} • $epCode" else packFile.fileName
                    val nextSession = session.copy(
                        streamUrl = session.magnetUrl ?: session.streamUrl,
                        infoHash = extractedHash,
                        fileIdx = packFile.fileIdx,
                        episodeId = resolvedEpId,
                        season = nextSeason,
                        episode = nextEp,
                        subtitleLabel = label,
                        startPositionMs = 0L
                    )
                    repository.startPlaybackSession(nextSession)
                },
                onDownloadFile = { packFile ->
                    requestDownload(packFile.fileName) { target ->
                        scope.launch {
                            repository.enqueuePackFilesDownload(
                                mediaType = session.mediaType,
                                mediaId = session.mediaId,
                                mediaTitle = session.title,
                                posterUrl = session.posterUrl,
                                infoHash = extractedHash,
                                magnetUrl = session.magnetUrl,
                                sources = session.sources,
                                addonName = session.addonName,
                                qualityBadge = session.qualityBadge,
                                codecTag = session.codecTag,
                                releaseGroup = session.releaseGroup,
                                files = listOf(packFile),
                                fallbackSeason = session.season,
                                storageTarget = target
                            )
                            episodeSwitchFeedback = if (target == DownloadStorageTarget.ROUTER_HDD) {
                                if (isArabic) "بدأ تنزيل الحلقة مباشرة إلى قرص الراوتر HDD ⚡" else "Episode direct HDD download started ⚡"
                            } else {
                                if (isArabic) "تمت إضافة الحلقة لقائمة التنزيلات ⬇" else "Episode queued for download ⬇"
                            }
                        }
                    }
                },
                onDownloadBatch = { selectedFiles ->
                    requestDownload("${session.title} (${selectedFiles.size})") { target ->
                        showPackInspector = false
                        scope.launch {
                            repository.enqueuePackFilesDownload(
                                mediaType = session.mediaType,
                                mediaId = session.mediaId,
                                mediaTitle = session.title,
                                posterUrl = session.posterUrl,
                                infoHash = extractedHash,
                                magnetUrl = session.magnetUrl,
                                sources = session.sources,
                                addonName = session.addonName,
                                qualityBadge = session.qualityBadge,
                                codecTag = session.codecTag,
                                releaseGroup = session.releaseGroup,
                                files = selectedFiles,
                                fallbackSeason = session.season,
                                storageTarget = target
                            )
                            episodeSwitchFeedback = if (target == DownloadStorageTarget.ROUTER_HDD) {
                                if (isArabic) {
                                    "تمت إضافة ${selectedFiles.size} حلقات للتنزيل المباشر إلى قرص الراوتر HDD ⚡"
                                } else {
                                    "Queued ${selectedFiles.size} episodes for direct Router HDD download ⚡"
                                }
                            } else {
                                if (isArabic) {
                                    "تمت إضافة ${selectedFiles.size} حلقات للتنزيل المشترك ⬇"
                                } else {
                                    "Queued ${selectedFiles.size} episodes for batch download ⬇"
                                }
                            }
                        }
                    }
                },
                onRetry = { openPackInspector(true) },
                onDismiss = { showPackInspector = false }
            )
        }

        val activeDownloadDispatch = pendingDownloadDispatch
        if (activeDownloadDispatch != null) {
            DownloadDestinationSheet(
                titleLabel = pendingDownloadLabel,
                routerSummary = routerDestination,
                isArabic = isArabic,
                onSelectTarget = { target ->
                    pendingDownloadDispatch = null
                    activeDownloadDispatch(target)
                },
                onDismiss = { pendingDownloadDispatch = null }
            )
        }
    }
}

private fun extractInfoHashFromMagnet(uri: String): String? {
    if (!uri.startsWith("magnet:", ignoreCase = true)) return null
    val regex = Regex("btih:([a-fA-F0-9]{40}|[a-zA-Z2-7]{32})")
    return regex.find(uri)?.groupValues?.getOrNull(1)?.lowercase(Locale.US)
}

internal fun formatSpeed(bps: Long): String {
    if (bps <= 0L) return "0 KB/s"
    val mb = bps / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.1f MB/s", mb)
    } else {
        val kb = bps / 1024.0
        String.format(Locale.US, "%.0f KB/s", kb)
    }
}

private fun formatDuration(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSeconds = ms / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
