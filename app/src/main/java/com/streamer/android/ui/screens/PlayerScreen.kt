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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Subtitles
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.video.MediaCodecVideoDecoderException
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.streamer.android.R
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.subtitle.SubtitleCue
import com.streamer.android.data.torrent.TorrentStreamState
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CairoFontFamily
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.util.ExternalPlayerHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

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

    val prefs by repository.preferencesFlow.collectAsStateWithLifecycle(initialValue = UserPreferences())
    val torrentState by repository.torrentEngine.state.collectAsStateWithLifecycle()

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

    LaunchedEffect(session) {
        resolutionError = null
        playableHttpUrl = null

        if (!isTorrentMode && session.streamUrl.startsWith("http", ignoreCase = true)) {
            playableHttpUrl = session.streamUrl
        } else if (extractedHash != null) {
            isResolvingDebrid = true
            val debridUrl = repository.resolveInfoHashToDirectHttp(extractedHash, session.fileIdx)
            isResolvingDebrid = false
            if (!debridUrl.isNullOrBlank()) {
                playableHttpUrl = debridUrl
            } else {
                // Start real embedded libtorrent4j P2P sequential streaming engine!
                repository.torrentEngine.startTorrentStream(
                    infoHash = extractedHash,
                    magnetUri = session.magnetUrl ?: session.streamUrl,
                    fileIdx = session.fileIdx,
                    extraSources = session.sources,
                    displayName = session.title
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

    // Bind local HTTP 206 Range stream URL once torrent engine buffers initial pieces
    LaunchedEffect(torrentState) {
        val ready = torrentState as? TorrentStreamState.Ready
        if (ready != null && playableHttpUrl != ready.localHttpUrl) {
            playableHttpUrl = ready.localHttpUrl
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            repository.torrentEngine.stopAndCleanup()
        }
    }

    val activeStreamUrl = playableHttpUrl
    if (activeStreamUrl == null) {
        TorrentOrPrepLoadingOverlay(
            title = session.title,
            subtitleLabel = session.subtitleLabel,
            isResolvingDebrid = isResolvingDebrid,
            torrentState = torrentState,
            errorMessage = resolutionError,
            externalUri = session.magnetUrl ?: session.streamUrl,
            onToggleRotate = { isLandscape = !isLandscape },
            onBack = onBack
        )
        return
    }

    CinemaExoPlayerSurface(
        repository = repository,
        session = session,
        streamUrl = activeStreamUrl,
        prefs = prefs,
        torrentTelemetry = torrentState as? TorrentStreamState.Ready,
        onToggleRotate = { isLandscape = !isLandscape },
        onBack = onBack
    )
}

@Composable
private fun TorrentOrPrepLoadingOverlay(
    title: String,
    subtitleLabel: String,
    isResolvingDebrid: Boolean,
    torrentState: TorrentStreamState,
    errorMessage: String?,
    externalUri: String,
    onToggleRotate: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val isArabic = LocalAppStrings.current.isArabic

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF15192B), Color(0xFF06070C))
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("torrent_buffering_screen")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .align(Alignment.TopCenter),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("player_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitleLabel.isNotBlank()) {
                    Text(
                        text = subtitleLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.72f),
                        maxLines = 1
                    )
                }
            }
            IconButton(onClick = onToggleRotate, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Filled.ScreenRotation, contentDescription = "Rotate", tint = Color.White)
            }
        }

        val err = errorMessage ?: (torrentState as? TorrentStreamState.Error)?.message
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp)
                .border(1.dp, GlassBorder, RoundedCornerShape(24.dp))
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (err != null) {
                    Text(
                        text = if (isArabic) "تعذّر بدء البث" else "Unable to Start Stream",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.error
                    )
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = onBack) {
                            Text(if (isArabic) "اختيار رابط آخر" else "Pick Another Stream")
                        }
                        if (externalUri.isNotBlank()) {
                            OutlinedButton(
                                onClick = { ExternalPlayerHelper.launchExternalPlayer(context, externalUri, title) }
                            ) {
                                Text(if (isArabic) "تطبيق خارجي" else "External App")
                            }
                        }
                    }
                } else {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.5.dp,
                        modifier = Modifier.size(44.dp)
                    )

                    when (torrentState) {
                        is TorrentStreamState.Buffering -> {
                            Text(
                                text = if (isArabic) "جاري تخزين التورنت للبث السلس..." else "Buffering Torrent Stream...",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White
                            )
                            Text(
                                text = torrentState.fileName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            LinearProgressIndicator(
                                progress = { (torrentState.bufferedPercent / 100f).coerceIn(0.05f, 1f) },
                                modifier = Modifier
                                    .width(240.dp)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = Color.White.copy(alpha = 0.16f)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                BadgePill(
                                    text = "${torrentState.bufferedPercent}%",
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.primary
                                )
                                BadgePill(
                                    text = formatSpeed(torrentState.downloadSpeedBps),
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.secondary
                                )
                                BadgePill(
                                    text = "👤 ${torrentState.seeds}/${torrentState.peers}",
                                    containerColor = EmeraldContainer,
                                    contentColor = EmeraldVerified
                                )
                            }
                        }

                        else -> {
                            Text(
                                text = when {
                                    isResolvingDebrid -> if (isArabic) "جاري فك الرابط عبر Debrid..." else "Resolving Debrid link..."
                                    torrentState is TorrentStreamState.Connecting -> torrentState.message
                                    else -> if (isArabic) "جاري الاتصال بالمتتبعات وجلب ملف التورنت..." else "Connecting to BitTorrent swarm..."
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = Color.White,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun CinemaExoPlayerSurface(
    repository: StreamerRepository,
    session: PlaybackSession,
    streamUrl: String,
    prefs: UserPreferences,
    torrentTelemetry: TorrentStreamState.Ready?,
    onToggleRotate: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val strings = LocalAppStrings.current
    val isArabic = strings.isArabic
    val scope = rememberCoroutineScope()

    var controlsVisible by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var playbackError by remember(streamUrl) { mutableStateOf<String?>(null) }
    var isCodecUnsupportedError by remember(streamUrl) { mutableStateOf(false) }
    var compatAttempt by remember(streamUrl) { mutableIntStateOf(0) }
    var failedDecoderName by remember(streamUrl) { mutableStateOf<String?>(null) }
    var currentPosMs by remember { mutableLongStateOf(session.startPositionMs) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }

    // Gesture indicator overlay state
    var gestureLabel by remember { mutableStateOf<String?>(null) }
    var gestureIsBrightness by remember { mutableStateOf(true) }
    var gestureFraction by remember { mutableFloatStateOf(0.5f) }
    var seekFeedbackText by remember { mutableStateOf<String?>(null) }

    // Dialogs & Studio Sheet
    var showSubtitleStudio by remember { mutableStateOf(false) }
    var showSpeedDialog by remember { mutableStateOf(false) }
    var showAudioDialog by remember { mutableStateOf(false) }

    // Subtitle Engine State
    var availableSubtitles by remember { mutableStateOf<List<SubtitleTrack>>(emptyList()) }
    var activeSubtitleId by remember { mutableStateOf<String?>(null) }
    var activeEmbeddedKey by remember { mutableStateOf<String?>(null) }
    var parsedExternalCues by remember { mutableStateOf<List<SubtitleCue>>(emptyList()) }
    var embeddedCueText by remember { mutableStateOf("") }
    var subtitleDelayMs by remember { mutableLongStateOf(0L) }
    var isLoadingSub by remember { mutableStateOf(false) }
    var subStatusMsg by remember { mutableStateOf<String?>(null) }
    var embeddedSubTracks by remember { mutableStateOf<List<EmbeddedTrackOption>>(emptyList()) }
    var audioTracks by remember { mutableStateOf<List<AudioTrackOption>>(emptyList()) }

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

    val exoPlayer = remember(streamUrl, compatAttempt) {
        val headers = buildMap {
            put("Accept", "*/*")
            put("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            putAll(session.proxyHeaders)
        }
        val userAgent = session.proxyHeaders["User-Agent"]
            ?: session.proxyHeaders["user-agent"]
            ?: "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(30_000)
            .setDefaultRequestProperties(headers)

        val dataSourceFactory = DefaultDataSource.Factory(context, httpDataSourceFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(dataSourceFactory)

        // Resilient RenderersFactory:
        // - forceDisableMediaCodecAsynchronousQueueing(): fixes AsynchronousMediaCodecAdapter.flush()
        //   IllegalStateException & C2 software HEVC decoder err 0xe on Android emulators / certain SoCs.
        // - setEnableDecoderFallback(true): allows Media3 to automatically try alternate decoders.
        // - Custom MediaCodecSelector: if a specific decoder failed in attempt 0, deprioritize/skip it
        //   when another decoder exists for the MIME type.
        val skipDecoder = failedDecoderName
        val resilientCodecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            if (skipDecoder != null && all.size > 1) {
                val filtered = all.filterNot { it.name.equals(skipDecoder, ignoreCase = true) }
                if (filtered.isNotEmpty()) filtered else all
            } else {
                all
            }
        }

        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .forceDisableMediaCodecAsynchronousQueueing()
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setMediaCodecSelector(resilientCodecSelector)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000, // minBufferMs
                60_000, // maxBufferMs
                2_000,  // bufferForPlaybackMs
                4_000   // bufferForPlaybackAfterRebufferMs
            )
            .build()

        ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()
            .apply {
                playWhenReady = true
            }
    }

    // Load ExoPlayer stream cleanly (never merge unverified external subtitle URLs into ExoPlayer)
    LaunchedEffect(exoPlayer, streamUrl) {
        playbackError = null
        isCodecUnsupportedError = false
        val mediaItem = MediaItem.Builder().setUri(streamUrl).build()
        exoPlayer.setMediaItem(mediaItem)
        val resumePos = currentPosMs.takeIf { it > 0L } ?: session.startPositionMs
        if (resumePos > 0L) {
            exoPlayer.seekTo(resumePos)
        }
        exoPlayer.prepare()
    }

    // Fetch subtitles from OpenSubtitles v3 & SubDL, and auto-load top Arabic / preferred track!
    LaunchedEffect(session.mediaId, session.episodeId) {
        val targetSubId = session.episodeId.ifBlank { session.mediaId }
        val fetched = repository.fetchSubtitles(session.mediaType, targetSubId)
        availableSubtitles = fetched

        // Auto-select preferred language (Arabic by default) if available
        val autoPick = fetched.firstOrNull { it.languageCode == prefs.preferredSubtitleLang }
            ?: fetched.firstOrNull { it.isArabic }
        if (autoPick != null && activeSubtitleId == null && activeEmbeddedKey == null) {
            isLoadingSub = true
            repository.subtitleParser.fetchAndParseUrl(autoPick.url).onSuccess { cues ->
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
                if (playbackState == Player.STATE_READY) {
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                    playbackError = null
                }
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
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
                            val label = fmt.label ?: "$lang$ch"
                            audios.add(AudioTrackOption(gIdx, tIdx, label))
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
                val isVideoCodecFailure =
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                        cause is MediaCodecVideoDecoderException

                if (isVideoCodecFailure && compatAttempt == 0) {
                    // Record failing decoder name and automatically retry once in TextureView + alternate decoder mode
                    val decoderName = (cause as? MediaCodecVideoDecoderException)?.codecInfo?.name
                    if (decoderName != null) {
                        failedDecoderName = decoderName
                    }
                    compatAttempt = 1
                    isBuffering = true
                    return
                }

                if (isVideoCodecFailure) {
                    isCodecUnsupportedError = true
                    val formatCodec = (error as? ExoPlaybackException)?.rendererFormat?.let { fmt ->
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
                        "هذا الجهاز لا يدعم فك ترميز الفيديو بصيغة $formatCodec داخل المشغل المدمج.\n\n" +
                            "يمكنك تشغيله فوراً في مشغل خارجي (مثل VLC أو MX Player أو MPV)، أو العودة واختيار رابط بصيغة H.264 / x264 أو SDR من خانة البحث."
                    } else {
                        "This device's built-in decoder cannot play $formatCodec.\n\n" +
                            "Tap 'External Player' (VLC / MX Player / MPV) to play the live stream directly, or go back and pick an H.264 / SDR link."
                    }
                } else {
                    isCodecUnsupportedError = false
                    playbackError = error.localizedMessage ?: "Playback error (${error.errorCodeName})"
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

    // Smooth 120ms ticker for accurate real-time subtitle sync + watch progress save
    LaunchedEffect(exoPlayer) {
        var tick = 0
        while (true) {
            currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            durationMs = exoPlayer.duration.coerceAtLeast(0L)
            tick++
            if (tick % 45 == 0 && durationMs > 0L) {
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
            delay(120L)
        }
    }

    // Auto-hide controls after 4.5s while playing
    LaunchedEffect(controlsVisible, isPlaying, showSubtitleStudio, showSpeedDialog, showAudioDialog) {
        if (controlsVisible && isPlaying && !showSubtitleStudio && !showSpeedDialog && !showAudioDialog) {
            delay(4500L)
            controlsVisible = false
        }
    }

    // Clear transient gesture & seek indicators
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(isLocked) {
                detectTapGestures(
                    onTap = {
                        controlsVisible = !controlsVisible
                    },
                    onDoubleTap = { offset ->
                        if (isLocked) return@detectTapGestures
                        val isRightHalf = offset.x > size.width / 2f
                        val delta = if (isRightHalf) 10_000L else -10_000L
                        val target = (exoPlayer.currentPosition + delta).coerceAtLeast(0L)
                        exoPlayer.seekTo(target)
                        seekFeedbackText = if (isRightHalf) "+10s ⏩" else "⏪ -10s"
                    }
                )
            }
            .pointerInput(isLocked) {
                detectVerticalDragGestures { change, dragAmount ->
                    if (isLocked) return@detectVerticalDragGestures
                    change.consume()
                    val isLeftHalf = change.position.x < size.width / 2f
                    val deltaFraction = (-dragAmount / (size.height * 0.75f))
                    if (isLeftHalf) {
                        val win = activity?.window ?: return@detectVerticalDragGestures
                        val lp = win.attributes
                        val current = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                        val updated = (current + deltaFraction).coerceIn(0.05f, 1.0f)
                        lp.screenBrightness = updated
                        win.attributes = lp
                        gestureIsBrightness = true
                        gestureFraction = updated
                        gestureLabel = "${(updated * 100).toInt()}%"
                    } else {
                        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        val curFrac = curVol.toFloat() / maxVol.toFloat()
                        val updatedFrac = (curFrac + deltaFraction).coerceIn(0f, 1f)
                        val targetVol = (updatedFrac * maxVol).toInt().coerceIn(0, maxVol)
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                        gestureIsBrightness = false
                        gestureFraction = updatedFrac
                        gestureLabel = "${(updatedFrac * 100).toInt()}%"
                    }
                }
            }
            .testTag("player_screen")
    ) {
        // Video Surface:
        // Uses SurfaceView by default (best HDR/4K hardware performance) and automatically switches
        // to TextureView (view_player_texture.xml) on compatAttempt > 0 if SurfaceView fails with
        // a 10-bit HEVC MediaCodec error.
        key(compatAttempt) {
            AndroidView(
                factory = { ctx ->
                    val view = if (compatAttempt > 0) {
                        LayoutInflater.from(ctx).inflate(R.layout.view_player_texture, null) as PlayerView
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
                    view.subtitleView?.visibility = android.view.View.GONE
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Custom Real-Time Synchronized & Vertically Adjustable Subtitle Overlay
        if (activeSubtitleText.isNotBlank()) {
            val textColor = subtitleColorForIndex(prefs.subtitleColorIndex)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = 24.dp,
                        end = 24.dp,
                        bottom = prefs.subtitleBottomPaddingDp.dp
                    )
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = prefs.subtitleBgOpacity))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("player_subtitle_overlay")
            ) {
                Text(
                    text = activeSubtitleText,
                    style = TextStyle(
                        fontFamily = CairoFontFamily,
                        fontSize = prefs.subtitleFontSizeSp.sp,
                        fontWeight = if (prefs.subtitleBold) FontWeight.Bold else FontWeight.Medium,
                        color = textColor,
                        textAlign = TextAlign.Center,
                        lineHeight = (prefs.subtitleFontSizeSp * 1.32f).sp,
                        shadow = Shadow(
                            color = Color.Black.copy(alpha = 0.9f),
                            offset = Offset(1.5f, 1.5f),
                            blurRadius = 4f
                        )
                    )
                )
            }
        }

        // Buffering Indicator
        if (isBuffering && playbackError == null) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = MaterialTheme.colorScheme.primary
            )
        }

        // Brightness / Volume Gesture Pill HUD
        gestureLabel?.let { lbl ->
            Surface(
                color = Color.Black.copy(alpha = 0.78f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .align(Alignment.Center)
                    .border(1.dp, GlassBorder, RoundedCornerShape(20.dp))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (gestureIsBrightness) Icons.Filled.Brightness6 else Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    LinearProgressIndicator(
                        progress = { gestureFraction },
                        modifier = Modifier
                            .width(100.dp)
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = Color.White.copy(alpha = 0.2f)
                    )
                    Text(
                        text = lbl,
                        style = MaterialTheme.typography.labelLarge,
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

        // Error Card
        playbackError?.let { err ->
            Surface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .border(1.dp, GlassBorder, RoundedCornerShape(20.dp)),
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = if (isCodecUnsupportedError && isArabic) {
                            "ترميز الفيديو غير مدعوم على هذا الجهاز"
                        } else {
                            strings.playbackIssue
                        },
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                // Pass the LIVE HTTP streamUrl (including local P2P HTTP server) so VLC/MX plays it immediately
                                ExternalPlayerHelper.launchExternalPlayer(context, streamUrl, session.title)
                            }
                        ) {
                            Text(if (isArabic) "تشغيل في VLC / MX" else strings.openInExternalPlayer)
                        }
                        OutlinedButton(onClick = onBack) {
                            Text(if (isArabic) "اختيار رابط آخر" else strings.back)
                        }
                    }
                }
            }
        }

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
                // Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .align(Alignment.TopCenter),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("player_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Exit player",
                            tint = Color.White
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = session.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (session.subtitleLabel.isNotBlank()) {
                                Text(
                                    text = session.subtitleLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.75f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (torrentTelemetry != null) {
                                BadgePill(
                                    text = "P2P • 👤 ${torrentTelemetry.seeds} • ${formatSpeed(torrentTelemetry.downloadSpeedBps)}",
                                    containerColor = EmeraldContainer.copy(alpha = 0.85f),
                                    contentColor = EmeraldVerified
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = { isLocked = true },
                        modifier = Modifier
                            .size(44.dp)
                            .testTag("player_lock_button")
                    ) {
                        Icon(Icons.Filled.LockOpen, contentDescription = "Lock screen", tint = Color.White)
                    }
                    IconButton(
                        onClick = onToggleRotate,
                        modifier = Modifier
                            .size(44.dp)
                            .testTag("player_rotate_button")
                    ) {
                        Icon(Icons.Filled.ScreenRotation, contentDescription = "Rotate", tint = Color.White)
                    }
                    IconButton(
                        onClick = {
                            ExternalPlayerHelper.shareOrCastStream(context, streamUrl, session.title)
                        },
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(Icons.Filled.Cast, contentDescription = "Cast", tint = Color.White)
                    }
                    IconButton(
                        onClick = {
                            ExternalPlayerHelper.launchExternalPlayer(context, streamUrl, session.title)
                        },
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(Icons.Filled.OpenInNew, contentDescription = "External player", tint = Color.White)
                    }
                }

                // Center Transport Controls
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(34.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { exoPlayer.seekTo((exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L)) },
                        modifier = Modifier
                            .size(56.dp)
                            .testTag("player_replay_10")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Replay10,
                            contentDescription = "Rewind 10s",
                            tint = Color.White,
                            modifier = Modifier.size(38.dp)
                        )
                    }

                    Surface(
                        modifier = Modifier
                            .size(74.dp)
                            .clip(CircleShape)
                            .clickable {
                                if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                            }
                            .testTag("player_play_pause"),
                        color = MaterialTheme.colorScheme.primary
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (isPlaying) "Pause" else "Play",
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(42.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = { exoPlayer.seekTo(exoPlayer.currentPosition + 10_000L) },
                        modifier = Modifier
                            .size(56.dp)
                            .testTag("player_forward_10")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Forward10,
                            contentDescription = "Forward 10s",
                            tint = Color.White,
                            modifier = Modifier.size(38.dp)
                        )
                    }
                }

                // Bottom Timeline & Tool Dock
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = formatDuration(currentPosMs),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White
                        )
                        if (subtitleDelayMs != 0L) {
                            val sign = if (subtitleDelayMs > 0) "+" else ""
                            Text(
                                text = String.format(Locale.US, "CC %s%.1fs", sign, subtitleDelayMs / 1000.0),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                        Text(
                            text = formatDuration(durationMs),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.78f)
                        )
                    }

                    Slider(
                        value = if (durationMs > 0) (currentPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f,
                        onValueChange = { fraction ->
                            if (durationMs > 0) {
                                exoPlayer.seekTo((fraction * durationMs).toLong())
                            }
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = Color.White.copy(alpha = 0.28f)
                        )
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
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

                        if (audioTracks.size > 1) {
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

        // Complete Subtitle Studio Sheet (Tracks + Delay Sync + Vertical Height + Style)
        if (showSubtitleStudio) {
            PlayerSubtitleStudioSheet(
                availableSubtitles = availableSubtitles,
                embeddedTracks = embeddedSubTracks,
                activeSubtitleId = activeSubtitleId,
                activeEmbeddedKey = activeEmbeddedKey,
                isLoadingSubtitle = isLoadingSub,
                subtitleStatusMessage = subStatusMsg,
                subtitleDelayMs = subtitleDelayMs,
                subtitleBottomPaddingDp = prefs.subtitleBottomPaddingDp,
                subtitleFontSizeSp = prefs.subtitleFontSizeSp,
                subtitleColorIndex = prefs.subtitleColorIndex,
                subtitleBgOpacity = prefs.subtitleBgOpacity,
                subtitleBold = prefs.subtitleBold,
                onSelectAddonSubtitle = { sub ->
                    scope.launch {
                        isLoadingSub = true
                        subStatusMsg = null
                        repository.subtitleParser.fetchAndParseUrl(sub.url).fold(
                            onSuccess = { cues ->
                                parsedExternalCues = cues
                                activeSubtitleId = sub.id
                                activeEmbeddedKey = null
                                embeddedCueText = ""
                                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                    .buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                    .build()
                                subStatusMsg = "${sub.languageName} • ${sub.providerName} (${cues.size})"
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
                onDismiss = { showSubtitleStudio = false }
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
    }
}

private fun extractInfoHashFromMagnet(uri: String): String? {
    if (!uri.startsWith("magnet:", ignoreCase = true)) return null
    val regex = Regex("btih:([a-fA-F0-9]{40}|[a-zA-Z2-7]{32})")
    return regex.find(uri)?.groupValues?.getOrNull(1)?.lowercase(Locale.US)
}

private fun formatSpeed(bps: Long): String {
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
