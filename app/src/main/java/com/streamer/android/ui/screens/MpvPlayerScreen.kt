package com.streamer.android.ui.screens

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.net.Uri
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.nas.DownloadStorageTarget
import com.streamer.android.data.player.DecoderMode
import com.streamer.android.data.player.MediaChapter
import com.streamer.android.data.player.MediaChapterParser
import com.streamer.android.data.player.StreamerMpvSurfaceView
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.subtitle.SubtitleCue
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.TorrentStreamState
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.components.DownloadDestinationSheet
import com.streamer.android.ui.components.RouterDestinationSummary
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CinemaIndigo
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

/**
 * REX-Player / mpvKt-powered Cinema Player Screen built on native libmpv + libass.
 *
 * Highlights:
 * - Instant live hwdec switching (AutoCopy / SW / HW / +HW) without reloading the video
 * - Native libass embedded subtitle rendering (ASS / SSA / PGS / VobSub / SRT with full anime typesetting & Arabic shaping)
 * - Full compatibility with Streamer's Subtitle Studio, Live Sync/Height HUD, Chapters, Gestures, Offline Downloads & P2P Torrents
 */
@OptIn(UnstableApi::class)
@Composable
fun CinemaMpvPlayerSurface(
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

    val lifecycleOwner = LocalLifecycleOwner.current
    val isLocalMedia = remember(session, streamUrl) {
        session.isLocalOffline || (streamUrl != null && StreamerMpvSurfaceView.isLocalPath(streamUrl))
    }
    val isLoopbackTorrentSession = remember(session, extractedHash, streamUrl) {
        !session.isRouterNasStream && (
            extractedHash != null ||
                (streamUrl != null && StreamerMpvSurfaceView.isLoopbackStreamUrl(streamUrl))
            )
    }

    // Single native libmpv surface instance retained cleanly for the lifetime of this player screen.
    // Initializes IMMEDIATELY in parallel while torrent metadata resolves so loadMedia() fires with 0ms GPU init overhead!
    val mpvView = remember(context) {
        StreamerMpvSurfaceView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            initializeEngine(
                decoderMode = decoderMode,
                prefs = prefs,
                isLocalOffline = isLocalMedia,
                isRouterNasStream = session.isRouterNasStream,
                isLoopbackStream = isLoopbackTorrentSession
            )
        }
    }
    val mpvState by mpvView.state.collectAsStateWithLifecycle()

    var controlsVisible by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var dismissedUpNext by remember(session) { mutableStateOf(false) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }

    // Chapters: prefer native libmpv chapter-list, fallback to MediaChapterParser
    var parsedFallbackChapters by remember(session) { mutableStateOf<List<MediaChapter>>(emptyList()) }
    val chapters = if (mpvState.chapters.isNotEmpty()) mpvState.chapters else parsedFallbackChapters
    var dismissedSkipChapterIdx by remember(session) { mutableIntStateOf(-1) }

    // Scrubbing, Horizontal Swipe-to-Seek, 2x Hold & Center Double-Tap Pulse
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubTargetMs by remember { mutableLongStateOf(0L) }
    var isHorizontalSwiping by remember { mutableStateOf(false) }
    var horizontalSwipeTargetMs by remember { mutableLongStateOf(0L) }
    var horizontalSwipeDeltaMs by remember { mutableLongStateOf(0L) }
    var smoothPosMs by remember(session) { mutableLongStateOf(session.startPositionMs) }
    val seekAccumulator = remember(session) { RelativeSeekAccumulator() }
    var relativeSeekCommitJob by remember(session) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var directionalSeekDeltaSec by remember(session) { mutableLongStateOf(0L) }
    var directionalSeekToken by remember(session) { mutableIntStateOf(0) }
    var controlsInteractionToken by remember(session) { mutableIntStateOf(0) }
    var isLongPress2x by remember { mutableStateOf(false) }
    var centerPulseVisible by remember { mutableStateOf(false) }
    var centerPulseIsPlaying by remember { mutableStateOf(true) }
    var centerPulseToken by remember { mutableIntStateOf(0) }

    // Transient HUDs & Feedback
    var gestureLabel by remember { mutableStateOf<String?>(null) }
    var gestureIsBrightness by remember { mutableStateOf(true) }
    var gestureFraction by remember { mutableFloatStateOf(0.5f) }
    var seekFeedbackText by remember { mutableStateOf<String?>(null) }
    var episodeSwitchFeedback by remember { mutableStateOf<String?>(null) }
    var isSwitchingEpisode by remember { mutableStateOf(false) }

    val triggerDebouncedRelativeSeek: (Long) -> Unit = { stepMs ->
        val now = System.currentTimeMillis()
        val dur = mpvView.getDurationMs()
        val (clampedTarget, totalDeltaMs) = seekAccumulator.accumulateStep(
            stepMs = stepMs,
            livePositionMs = mpvView.getCurrentPositionMs(),
            durationMs = dur,
            nowMs = now
        )
        smoothPosMs = clampedTarget
        directionalSeekDeltaSec = totalDeltaMs / 1000L
        directionalSeekToken++
        controlsInteractionToken++
        relativeSeekCommitJob?.cancel()
        if (isLocalMedia || session.isRouterNasStream) {
            val commitTarget = seekAccumulator.consumeCommitTarget(now) ?: clampedTarget
            mpvView.seekToMs(commitTarget)
        } else {
            relativeSeekCommitJob = scope.launch {
                delay(180L)
                val commitNow = System.currentTimeMillis()
                val commitTarget = seekAccumulator.consumeCommitTarget(commitNow) ?: return@launch
                mpvView.seekToMs(commitTarget)
            }
        }
    }

    // Sheets & Dialogs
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

    // Subtitles:
    // - Embedded MKV/MP4 tracks (ASS/SSA/PGS/VobSub/SRT) -> rendered NATIVELY by libmpv / libass!
    // - External addon/saved SRT tracks -> rendered by Compose StyledSubtitleText (with libmpv sid="no" so never doubled)
    var availableSubtitles by remember(session) { mutableStateOf<List<SubtitleTrack>>(emptyList()) }
    var activeSubtitleId by remember(session) { mutableStateOf<String?>(null) }
    var parsedExternalCues by remember(session) { mutableStateOf<List<SubtitleCue>>(emptyList()) }
    var subtitleDelayMs by remember(session) { mutableLongStateOf(0L) }
    var isLoadingSub by remember(session) { mutableStateOf(false) }
    var isRefreshingOnlineSubs by remember(session) { mutableStateOf(false) }
    var subStatusMsg by remember(session) { mutableStateOf<String?>(null) }

    val embeddedSubTracks = remember(mpvState.subtitleTracks) {
        mpvState.subtitleTracks
            .filterNot { it.isExternal }
            .map { tr ->
                EmbeddedTrackOption(
                    groupIndex = 0,
                    trackIndex = tr.id,
                    label = tr.displayLabel,
                    language = tr.lang.ifBlank { null }
                )
            }
    }
    val activeEmbeddedKey: String? = remember(activeSubtitleId, mpvState.selectedSubId, embeddedSubTracks) {
        if (activeSubtitleId != null) {
            null
        } else {
            val sid = mpvState.selectedSubId
            if (sid != null && embeddedSubTracks.any { it.trackIndex == sid }) "0:$sid" else null
        }
    }

    // Track whether the current session has rendered its first ready frame (single continuous timer across connect -> open -> frame 1)
    var hasEverReachedReady by remember(session) { mutableStateOf(false) }
    var startupElapsedMs by remember(session) { mutableLongStateOf(0L) }
    val effectiveError = resolutionError ?: (torrentState as? TorrentStreamState.Error)?.message ?: mpvState.errorMessage

    LaunchedEffect(streamUrl, mpvState.isBuffering, mpvState.durationMs, mpvState.positionMs, mpvState.isPlaying) {
        if (!hasEverReachedReady && !streamUrl.isNullOrBlank() &&
            ((!mpvState.isBuffering && mpvState.durationMs > 0L) || mpvState.positionMs > 0L)
        ) {
            hasEverReachedReady = true
        }
    }

    LaunchedEffect(session, hasEverReachedReady, effectiveError) {
        if (hasEverReachedReady || effectiveError != null) return@LaunchedEffect
        val t0 = System.currentTimeMillis()
        while (!hasEverReachedReady && effectiveError == null) {
            startupElapsedMs = System.currentTimeMillis() - t0
            delay(100L)
        }
    }

    // Load media into native libmpv immediately once streamUrl becomes ready
    LaunchedEffect(streamUrl) {
        val url = streamUrl ?: return@LaunchedEffect
        smoothPosMs = session.startPositionMs
        mpvView.loadMedia(
            streamUrl = url,
            startPositionMs = session.startPositionMs,
            headers = session.proxyHeaders
        )
    }

    // Fallback chapter scan ONLY for local offline files (never send competing Range/EOF seeks over TorrServer/HTTP streams;
    // libmpv natively reads MKV/MP4 chapters from the active stream without extra requests!)
    LaunchedEffect(streamUrl) {
        parsedFallbackChapters = emptyList()
        val url = streamUrl ?: return@LaunchedEffect
        val isLocalFile = url.startsWith("file://", ignoreCase = true) ||
            url.startsWith("content://", ignoreCase = true)
        if (isLocalFile) {
            val parsed = MediaChapterParser.extractChapters(context, url, session.proxyHeaders)
            if (parsed.isNotEmpty()) {
                parsedFallbackChapters = parsed
            }
        }
    }

    // Apply live hwdec mode immediately with ZERO reload!
    LaunchedEffect(decoderMode) {
        mpvView.setDecoderModeLive(decoderMode)
    }

    // Apply live libass subtitle style & delay whenever preferences or delay change
    LaunchedEffect(
        prefs.subtitleFontId,
        prefs.subtitleFontSizeSp,
        prefs.subtitleBold,
        prefs.subtitleColorIndex,
        prefs.subtitleOutlineWidth,
        prefs.subtitleOutlineColorIndex,
        prefs.subtitleShadowBlur,
        prefs.subtitleBgOpacity,
        prefs.subtitleBottomPaddingDp,
        subtitleDelayMs
    ) {
        mpvView.applySubtitleStyle(prefs, subtitleDelayMs)
    }

    // Poll exact smooth position (120ms while playing/scrubbing; relaxed 650ms while paused to save battery)
    LaunchedEffect(mpvView, session) {
        var tick = 0
        var lastSavedPosMs = -1L
        while (true) {
            val activeNow = mpvView.state.value.isPlaying || isScrubbing || isHorizontalSwiping
            val livePos = mpvView.getCurrentPositionMs()
            val liveDur = mpvView.getDurationMs()
            if (!isScrubbing && !isHorizontalSwiping && !seekAccumulator.isLocked(System.currentTimeMillis())) {
                if (smoothPosMs != livePos) {
                    smoothPosMs = livePos
                }
            }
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

    // Auto-pause & save watch progress when app goes to background or screen locks (saves battery & codec power)
    DisposableEffect(lifecycleOwner, mpvView, session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                val pos = mpvView.getCurrentPositionMs()
                val dur = mpvView.getDurationMs()
                if (mpvView.state.value.isPlaying) {
                    mpvView.setPlaying(false)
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

    // Save watch progress & cleanly destroy libmpv native resources on exit
    DisposableEffect(mpvView) {
        onDispose {
            val pos = mpvView.getCurrentPositionMs()
            val dur = mpvView.getDurationMs()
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
            mpvView.destroyEngine()
        }
    }

    // Load saved offline subtitles & online Stremio addon subtitles.
    // NOTE: If an MKV already has an embedded Arabic ASS/SRT track selected by libmpv, we keep libass
    // active unless a user-saved local subtitle exists or the user selects an external subtitle!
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
            if (activeSubtitleId == null) {
                // Never compete with Frame-1 video startup over the router link when loading sidecar SRTs!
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
                    mpvView.disableSubtitles()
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
        // For online streams, never compete with Frame-1 fetch: wait for ready frame (or 2.2s cap) if uncached.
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

        // Only auto-pick online subtitle if no saved subtitle AND no embedded Arabic track is already playing in libass
        val autoPick = fetchedOnline.firstOrNull { it.languageCode == prefs.preferredSubtitleLang }
            ?: fetchedOnline.firstOrNull { it.isArabic }
        if (autoPick != null && activeSubtitleId == null) {
            val subWaitStart = System.currentTimeMillis()
            while (!hasEverReachedReady && System.currentTimeMillis() - subWaitStart < 1_500L) {
                delay(120L)
            }
            val hasEmbeddedArabicActive = mpvView.state.value.subtitleTracks.any {
                it.isSelected && (it.lang.startsWith("ar", ignoreCase = true) || it.title.contains("arab", ignoreCase = true))
            }
            if (!hasEmbeddedArabicActive && activeSubtitleId == null) {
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
                    mpvView.disableSubtitles()
                    subStatusMsg = "${autoPick.languageName} • ${autoPick.providerName}"
                }
                isLoadingSub = false
            }
        }
    }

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
                    if (isArabic) "لم يتم العثور على ترجمات عبر الإنترنت حالياً" else "No online subtitles found right now"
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
        val pos = mpvView.getCurrentPositionMs()
        val dur = mpvView.getDurationMs()
        if (dur > 0L) {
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
                val name = uri.lastPathSegment.orEmpty().lowercase(Locale.US)
                if (name.endsWith(".ass") || name.endsWith(".ssa")) {
                    // Load styled ASS/SSA directly into libmpv's native libass engine!
                    val bytes = runCatching {
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        val tempFile = StreamerMpvSurfaceView.writeTempSubtitleFile(context, bytes, "ass")
                        activeSubtitleId = null
                        parsedExternalCues = emptyList()
                        mpvView.addAndSelectExternalSubtitleFile(tempFile.absolutePath, "Local ASS", "ar")
                        subStatusMsg = if (isArabic) "تم تحميل ترجمة ASS عبر libass ✓" else "Loaded ASS via libass ✓"
                    } else {
                        subStatusMsg = if (isArabic) "تعذر قراءة ملف الترجمة" else "Could not read subtitle file"
                    }
                } else {
                    repository.subtitleParser.loadAndParseLocalUri(context, uri).fold(
                        onSuccess = { cues ->
                            parsedExternalCues = cues
                            activeSubtitleId = "local_${uri}"
                            mpvView.disableSubtitles()
                            subStatusMsg = if (isArabic) "تم تحميل الترجمة المحلية (${cues.size} سطر)" else "Loaded local subtitle (${cues.size} cues)"
                        },
                        onFailure = { err ->
                            subStatusMsg = err.localizedMessage ?: "Failed to parse subtitle file"
                        }
                    )
                }
                isLoadingSub = false
            }
        }
    }

    // Auto-hide controls after 4.5s while playing (paused while scrubbing, holding 2x, or any sheet is open)
    LaunchedEffect(
        controlsVisible,
        controlsInteractionToken,
        mpvState.isPlaying,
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
            mpvState.isPlaying &&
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

    val durationMs = mpvState.durationMs
    val bufferedPosMs = mpvState.bufferedMs
    val currentPosMs = smoothPosMs
    val isPlaying = mpvState.isPlaying
    val isBuffering = mpvState.isBuffering
    val isEnded = mpvState.isEnded
    val playbackError = effectiveError

    val activeSubtitleText = remember(
        parsedExternalCues,
        currentPosMs,
        subtitleDelayMs,
        activeSubtitleId
    ) {
        if (activeSubtitleId != null && parsedExternalCues.isNotEmpty()) {
            repository.subtitleParser.findActiveText(parsedExternalCues, currentPosMs, subtitleDelayMs)
        } else {
            ""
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("mpv_player_screen")
    ) {
        // Native libmpv GPU Surface (renders video + native libass embedded ASS/SSA/PGS/SRT subtitles!)
        AndroidView(
            factory = { mpvView },
            update = { view ->
                view.setAspectResizeMode(resizeMode)
                view.keepScreenOn = mpvState.isPlaying && !mpvState.isEnded
            },
            modifier = Modifier.fillMaxSize()
        )

        // Isolated Video Surface Gesture Layer (sits BEHIND controls so ChapterSeekBar & buttons never conflict!)
        PlayerVideoGestureSurface(
            isLocked = isLocked,
            isScrubbing = isScrubbing,
            playbackSpeed = playbackSpeed,
            activity = activity,
            audioManager = audioManager,
            getCurrentPositionMs = { mpvView.getCurrentPositionMs() },
            getDurationMs = { mpvView.getDurationMs() },
            onToggleControls = { controlsVisible = !controlsVisible },
            onTogglePlayPauseInstant = {
                val willPlay = !mpvView.state.value.isPlaying
                mpvView.setPlaying(willPlay)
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
                relativeSeekCommitJob?.cancel()
                seekAccumulator.lockExplicitSeek(finalTarget, System.currentTimeMillis())
                smoothPosMs = finalTarget
                mpvView.seekToMs(finalTarget, exact = true)
                isHorizontalSwiping = false
            },
            onBrightnessOrVolumeChanged = { isBright, frac, label ->
                gestureIsBrightness = isBright
                gestureFraction = frac
                gestureLabel = label
            },
            onSetLiveSpeed = { spd ->
                mpvView.setPlaybackSpeed(spd)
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

        // Compose External Subtitle Overlay (active when user selects an external online/saved SRT)
        val renderedSubtitleText = when {
            activeSubtitleText.isNotBlank() -> activeSubtitleText
            showLiveSyncHud && activeEmbeddedKey == null -> if (liveHudTab == 1) {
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

        // Single Unified Live Startup Stage HUD before first frame; compact spinner during mid-playback seek rebuffering
        if ((streamUrl == null || isBuffering) && playbackError == null) {
            if (!hasEverReachedReady) {
                val startupStage = when {
                    durationMs > 0L -> 3
                    streamUrl != null || torrentTelemetry != null -> 2
                    else -> 1
                }
                val engineBadge = resolvePlayerEngineBadge(
                    playerLabel = "MPV",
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
                    alternateEngineLabel = if (isArabic) "التبديل إلى ExoPlayer" else "Switch to ExoPlayer",
                    onSwitchEngine = {
                        scope.launch { repository.setPlayerEngine("EXO") }
                    },
                    onReconnect = {
                        if (streamUrl.isNullOrBlank()) {
                            onRetryResolution()
                        } else {
                            mpvView.loadMedia(
                                streamUrl = streamUrl,
                                startPositionMs = smoothPosMs,
                                headers = session.proxyHeaders
                            )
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
            val absDeltaStr = formatMpvDuration(abs(horizontalSwipeDeltaMs))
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
                            text = "${formatMpvDuration(horizontalSwipeTargetMs)} / ${formatMpvDuration(durationMs)}",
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
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                }
            }
        }

        // Seek Feedback Toast
        seekFeedbackText?.let { txt ->
            Surface(
                color = Color(0xCC0D111D),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 68.dp)
            ) {
                Text(
                    text = txt,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)
                )
            }
        }

        // Episode / Decoder Toast Banner
        episodeSwitchFeedback?.let { msg ->
            Surface(
                color = Color(0xE6141929),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.6f)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 112.dp, start = 20.dp, end = 20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (isSwitchingEpisode) {
                        CircularProgressIndicator(
                            color = CyanAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White
                    )
                }
            }
        }

        // Floating "Up Next" Pill in last 90 seconds of a series episode
        val remainingMs = if (durationMs > 0L) (durationMs - currentPosMs).coerceAtLeast(0L) else Long.MAX_VALUE
        val showUpNextPill = session.mediaType == "series" &&
            !dismissedUpNext &&
            !isLocked &&
            playbackError == null &&
            (isEnded || (durationMs > 120_000L && remainingMs <= 90_000L))
        AnimatedVisibility(
            visible = showUpNextPill,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 20.dp, bottom = if (controlsVisible) 136.dp else 32.dp)
        ) {
            Surface(
                color = Color(0xEB141826),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.2.dp, CinemaIndigo.copy(alpha = 0.7f)),
                modifier = Modifier.testTag("player_up_next_pill")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column {
                        Text(
                            text = if (isArabic) "الحلقة التالية جاهزة" else "Up Next Episode",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = Color.White
                        )
                        Text(
                            text = if (session.isLocalOffline) {
                                if (isArabic) "تشغيل فوري من التنزيلات" else "Instant offline playback"
                            } else {
                                if (isArabic) "من نفس المصدر تلقائياً" else "Same source automatically"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = CyanAccent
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

        // Floating Quick Skip Intro / Chapter Pill
        val showSkipChapterPill = activeChapter != null &&
            activeChapter.isSkippableIntro &&
            nextChapterAfterActive != null &&
            dismissedSkipChapterIdx != activeChapter.index &&
            !isLocked &&
            playbackError == null &&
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
                        relativeSeekCommitJob?.cancel()
                        seekAccumulator.lockExplicitSeek(targetNext.startMs, System.currentTimeMillis())
                        smoothPosMs = targetNext.startMs
                        mpvView.seekToMs(targetNext.startMs, exact = true)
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

        // Screen Lock Floating Button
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

        // Modern Frosted-Glass Cinema Controls Overlay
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
                // Floating Glass Top Bar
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
                                val p2pLabel = if (torrentTelemetry.downloadSpeedBps > 0L) {
                                    "P2P • ${torrentTelemetry.seeds} • ${formatSpeed(torrentTelemetry.downloadSpeedBps)}"
                                } else {
                                    "P2P • ${torrentTelemetry.seeds}"
                                }
                                BadgePill(
                                    text = p2pLabel,
                                    containerColor = EmeraldContainer.copy(alpha = 0.85f),
                                    contentColor = EmeraldVerified
                                )
                            }
                            BadgePill(
                                text = "MPV",
                                containerColor = CinemaIndigo.copy(alpha = 0.35f),
                                contentColor = CyanAccent
                            )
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

                    // Live Instant hwdec Mode Pill (+HW / HW / SW / AutoCopy)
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

                // Center Transport Controls (hidden behind Startup HUD until Frame 1 renders)
                if (playbackError == null && hasEverReachedReady) {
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
                                            relativeSeekCommitJob?.cancel()
                                            seekAccumulator.lockExplicitSeek(target.startMs, System.currentTimeMillis())
                                            smoothPosMs = target.startMs
                                            mpvView.seekToMs(target.startMs, exact = true)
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
                                    mpvView.togglePlayPause()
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
                                            relativeSeekCommitJob?.cancel()
                                            seekAccumulator.lockExplicitSeek(nextCh.startMs, System.currentTimeMillis())
                                            smoothPosMs = nextCh.startMs
                                            mpvView.seekToMs(nextCh.startMs, exact = true)
                                            seekFeedbackText = "⏭ ${nextCh.title}"
                                        }
                                    },
                                    modifier = Modifier.testTag("player_next_chapter_button")
                                )
                            }
                        }
                    }
                }

                // Bottom Precision Chapter Timeline & Action Dock (swallows stray padding taps so drags near seekbar never bleed through)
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
                    // Forced LTR timestamp row so elapsed time aligns with left start and total duration with right end of ChapterSeekBar
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = formatMpvDuration(displayPosMs),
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
                                text = formatMpvDuration(durationMs),
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White.copy(alpha = 0.78f)
                            )
                        }
                    }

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
                            relativeSeekCommitJob?.cancel()
                            seekAccumulator.lockExplicitSeek(finalTarget, System.currentTimeMillis())
                            smoothPosMs = finalTarget
                            mpvView.seekToMs(finalTarget, exact = true)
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

                        if (!session.isLocalOffline && extractedHash != null) {
                            TextButton(
                                onClick = { openPackInspector(false) },
                                modifier = Modifier.testTag("player_pack_files_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.FolderZip,
                                    contentDescription = null,
                                    tint = CyanAccent,
                                    modifier = Modifier.size(19.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (packFiles.isNotEmpty()) {
                                        if (isArabic) "الحزمة (${packFiles.size})" else "Pack (${packFiles.size})"
                                    } else {
                                        if (isArabic) "ملفات الحزمة" else "Pack Files"
                                    },
                                    color = CyanAccent,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                                )
                            }
                        }

                        if (chapters.isNotEmpty()) {
                            TextButton(
                                onClick = { showChaptersSheet = true },
                                modifier = Modifier.testTag("player_chapters_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Bookmarks,
                                    contentDescription = null,
                                    tint = CyanAccent,
                                    modifier = Modifier.size(19.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (isArabic) "الفصول (${chapters.size})" else "Chapters (${chapters.size})",
                                    color = CyanAccent,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                                )
                            }
                        }

                        val totalSubCount = availableSubtitles.size + embeddedSubTracks.size
                        val isSubActive = activeSubtitleId != null || activeEmbeddedKey != null
                        TextButton(
                            onClick = { showSubtitleStudio = true },
                            modifier = Modifier.testTag("player_subtitle_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Subtitles,
                                contentDescription = null,
                                tint = if (isSubActive) MaterialTheme.colorScheme.primary else Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = strings.subtitlesBtn(totalSubCount),
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        TextButton(
                            onClick = {
                                controlsVisible = false
                                showLiveSyncHud = true
                            },
                            modifier = Modifier.testTag("player_live_sync_hud_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = null,
                                tint = if (subtitleDelayMs != 0L) CyanAccent else Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = if (isArabic) "توقيت/ارتفاع" else "Sync/Pos",
                                color = if (subtitleDelayMs != 0L) CyanAccent else Color.White,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        if (mpvState.audioTracks.isNotEmpty()) {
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
                                mpvView.setAspectResizeMode(resizeMode)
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

        // Unobstructed Error Card (covers torrent, debrid & MPV errors cleanly with instant ExoPlayer fallback + Retry + External Player)
        playbackError?.let { err ->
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
                        text = strings.playbackIssue,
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
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = {
                                if (streamUrl.isNullOrBlank()) {
                                    onRetryResolution()
                                } else {
                                    mpvView.loadMedia(streamUrl, currentPosMs, session.proxyHeaders)
                                }
                            }
                        ) {
                            Text(if (isArabic) "إعادة المحاولة" else "Retry")
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch { repository.setPlayerEngine("EXO") }
                            }
                        ) {
                            Text(if (isArabic) "التبديل إلى ExoPlayer" else "Switch to ExoPlayer")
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

        // Pro Subtitle Studio Sheet (Embedded libass ASS/SSA/PGS/SRT + External Online/Offline SRT + Full Styling!)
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
                                mpvView.disableSubtitles()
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
                    // Instant native libass track switch (ASS / SSA / PGS / VobSub / SRT — 0 crashes!)
                    activeSubtitleId = null
                    parsedExternalCues = emptyList()
                    mpvView.selectSubtitleTrack(track.trackIndex)
                    subStatusMsg = "${track.label} (libass ✓)"
                },
                onDisableSubtitles = {
                    activeSubtitleId = null
                    parsedExternalCues = emptyList()
                    mpvView.disableSubtitles()
                    subStatusMsg = if (isArabic) "تم إيقاف الترجمة" else "Subtitles disabled"
                },
                onPickLocalSubtitleFile = {
                    localSubtitlePicker.launch(arrayOf("*/*"))
                },
                onAdjustDelayMs = { delta ->
                    subtitleDelayMs += delta
                    mpvView.setSubtitleDelayMs(subtitleDelayMs)
                },
                onResetDelay = {
                    subtitleDelayMs = 0L
                    mpvView.setSubtitleDelayMs(0L)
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
                // In libmpv, sub-delay works on BOTH external AND embedded ASS/SRT tracks!
                isExternalSubtitleActive = activeSubtitleId != null || activeEmbeddedKey != null,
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
                onTogglePlayPause = { mpvView.togglePlayPause() },
                onRewind5s = {
                    val t = (mpvView.getCurrentPositionMs() - 5_000L).coerceAtLeast(0L)
                    relativeSeekCommitJob?.cancel()
                    seekAccumulator.lockExplicitSeek(t, System.currentTimeMillis())
                    smoothPosMs = t
                    mpvView.seekToMs(t)
                },
                onFlipSide = { syncHudOnStart = !syncHudOnStart },
                onOpenTracksStudio = {
                    showLiveSyncHud = false
                    showSubtitleStudio = true
                },
                onAdjustDelayMs = { delta ->
                    subtitleDelayMs += delta
                    mpvView.setSubtitleDelayMs(subtitleDelayMs)
                },
                onResetDelay = {
                    subtitleDelayMs = 0L
                    mpvView.setSubtitleDelayMs(0L)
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

        // Instant Live hwdec Decoder Sheet (+HW / HW / SW / AutoCopy — ZERO reload!)
        if (showDecoderSheet) {
            PlayerDecoderModalSheet(
                selectedMode = decoderMode,
                activeCodecInfo = mpvState.activeCodecInfo,
                onSelectMode = { chosen ->
                    showDecoderSheet = false
                    if (chosen != decoderMode) {
                        mpvView.setDecoderModeLive(chosen)
                        scope.launch { repository.setPlayerDecoderMode(chosen.id) }
                        episodeSwitchFeedback = if (isArabic) {
                            "تم التبديل الفوري إلى: ${chosen.titleEn} (${chosen.techSubtitle})"
                        } else {
                            "Switched live to ${chosen.titleEn} (${chosen.techSubtitle})"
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
                    relativeSeekCommitJob?.cancel()
                    seekAccumulator.lockExplicitSeek(ch.startMs, System.currentTimeMillis())
                    smoothPosMs = ch.startMs
                    mpvView.seekToMs(ch.startMs, exact = true)
                    seekFeedbackText = ch.title
                },
                onDismiss = { showChaptersSheet = false }
            )
        }

        if (showMoreSheet) {
            PlayerMoreSettingsSheet(
                currentEngine = "MPV",
                decoderMode = decoderMode,
                activeCodecInfo = mpvState.activeCodecInfo,
                playbackSpeed = playbackSpeed,
                resizeMode = resizeMode,
                hasAudioTracks = mpvState.audioTracks.isNotEmpty(),
                chapterCount = chapters.size,
                onSelectEngine = { engine ->
                    scope.launch { repository.setPlayerEngine(engine) }
                },
                onOpenDecoderSheet = { showDecoderSheet = true },
                onOpenAudioSheet = { showAudioDialog = true },
                onOpenChaptersSheet = { showChaptersSheet = true },
                onSelectSpeed = { speed ->
                    playbackSpeed = speed
                    mpvView.setPlaybackSpeed(speed)
                },
                onSelectResizeMode = { mode ->
                    resizeMode = mode
                    mpvView.setAspectResizeMode(mode)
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
                containerColor = MaterialTheme.colorScheme.surface,
                title = { Text(if (isArabic) "مسار الصوت" else "Audio Track") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        mpvState.audioTracks.forEach { track ->
                            val isSel = track.id == mpvState.selectedAudioId || track.isSelected
                            Surface(
                                color = if (isSel) CinemaIndigo.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(12.dp),
                                border = if (isSel) BorderStroke(1.dp, CyanAccent) else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        mpvView.selectAudioTrack(track.id)
                                        showAudioDialog = false
                                    }
                            ) {
                                Text(
                                    text = if (isSel) "${track.displayLabel} ✓" else track.displayLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color.White,
                                    modifier = Modifier.padding(12.dp)
                                )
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
                containerColor = MaterialTheme.colorScheme.surface,
                title = { Text(strings.playbackSpeed) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        speeds.forEach { spd ->
                            Surface(
                                color = if (spd == playbackSpeed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        playbackSpeed = spd
                                        mpvView.setPlaybackSpeed(spd)
                                        showSpeedDialog = false
                                    }
                            ) {
                                Text(
                                    text = "${spd}x",
                                    color = if (spd == playbackSpeed) MaterialTheme.colorScheme.onPrimary else Color.White,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showSpeedDialog = false }) { Text(strings.close) }
                }
            )
        }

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

private fun formatMpvDuration(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSeconds = ms / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
