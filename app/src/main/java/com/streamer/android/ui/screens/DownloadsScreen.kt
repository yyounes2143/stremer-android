package com.streamer.android.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.streamer.android.data.download.StorageAccessStatus
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.DownloadedSubtitleEntity
import com.streamer.android.data.model.DownloadStatus
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.ui.components.DownloadSegmentsBar
import com.streamer.android.ui.components.WatchProgressPlayButton
import com.streamer.android.ui.components.formatRemainingMinutes
import com.streamer.android.ui.theme.AmberWarning
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CinemaSurface
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CrimsonError
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.theme.ObsidianBg
import com.streamer.android.ui.theme.SlateText
import com.streamer.android.ui.viewmodel.ActiveDownloadUiItem
import com.streamer.android.ui.viewmodel.DownloadedTitleGroup
import com.streamer.android.ui.viewmodel.DownloadsViewModel
import java.util.Locale

@Composable
fun DownloadsScreen(
    viewModel: DownloadsViewModel,
    onOpenSeries: (mediaId: String, mediaTitle: String, posterUrl: String) -> Unit,
    onOpenPlayer: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val subtitleSheet by viewModel.subtitleSheetState.collectAsStateWithLifecycle()
    val toastMsg by viewModel.toastMessage.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var autoSwitchedToActive by rememberSaveable { mutableStateOf(false) }
    var movieChooserVersions by remember { mutableStateOf<Pair<String, List<DownloadItemEntity>>?>(null) }

    var hasNotificationPermission by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var triedRuntimeNotifPrompt by rememberSaveable { mutableStateOf(false) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
        triedRuntimeNotifPrompt = true
        if (granted) {
            Toast.makeText(context, "تم تفعيل إشعارات التنزيل بنجاح", Toast.LENGTH_SHORT).show()
        }
    }

    // Re-check permission whenever user returns from Android App Settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                hasNotificationPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Auto-open the Active tab if there are active transfers and no completed library items yet
    LaunchedEffect(state.activeItems.size, state.downloadedGroups.size) {
        if (!autoSwitchedToActive && state.activeItems.isNotEmpty() && state.downloadedGroups.isEmpty()) {
            selectedTab = 1
            autoSwitchedToActive = true
        }
    }

    LaunchedEffect(toastMsg) {
        if (!toastMsg.isNullOrBlank()) {
            Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
            viewModel.clearToast()
        }
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            viewModel.onCustomFolderSelected(treeUri)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .statusBarsPadding()
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "التنزيلات",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White
                )
                Text(
                    text = if (state.totalDownloadedBytes > 0L) {
                        "المحفوظ على جهازك: ${EpisodeFilenameParser.formatFileSize(state.totalDownloadedBytes)} • ${state.storageFolderLabel}"
                    } else {
                        "مجلد الحفظ: ${state.storageFolderLabel}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = SlateText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (state.telemetry.activeCount > 0) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = EmeraldVerified.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.55f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Speed,
                            contentDescription = null,
                            tint = EmeraldVerified,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = formatSpeedBps(state.telemetry.totalSpeedBps),
                            color = EmeraldVerified,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // 2-Tab switcher: المحمّلة (Downloaded) | الجارية (Active Transfers)
        TabRow(
            selectedTabIndex = selectedTab,
            containerColor = CinemaSurface,
            contentColor = Color.White,
            modifier = Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(14.dp))
        ) {
            Tab(
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                modifier = Modifier.testTag("downloads_tab_completed"),
                text = {
                    Text(
                        text = "المحمّلة (${state.downloadedGroups.size})",
                        fontWeight = if (selectedTab == 0) FontWeight.Bold else FontWeight.Medium
                    )
                }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                modifier = Modifier.testTag("downloads_tab_active"),
                text = {
                    val activeTotal = state.activeItems.size
                    Text(
                        text = if (activeTotal > 0) "الجارية ($activeTotal)" else "الجارية",
                        fontWeight = if (selectedTab == 1) FontWeight.Bold else FontWeight.Medium
                    )
                }
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Notification permission banner on Android 13+ when not yet granted
        if (!hasNotificationPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = GoldRating.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, GoldRating.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.NotificationsActive,
                        contentDescription = null,
                        tint = GoldRating,
                        modifier = Modifier.size(22.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "تفعيل إشعارات التنزيل في الخلفية",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            text = "اسمح بالإشعارات لمتابعة سرعة التنزيل وإيقافه أو استئنافه عند إغلاق الشاشة",
                            style = MaterialTheme.typography.labelSmall,
                            color = SlateText
                        )
                    }
                    Button(
                        onClick = {
                            if (!triedRuntimeNotifPrompt) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                // Open app notification settings directly if user denied the system dialog previously
                                runCatching {
                                    val settingsIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    }
                                    context.startActivity(settingsIntent)
                                }.onFailure {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        },
                        modifier = Modifier.testTag("enable_download_notifications_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GoldRating,
                            contentColor = Color.Black
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("تفعيل", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        if (selectedTab == 0) {
            CompletedLibraryTab(
                groups = state.downloadedGroups,
                activeCount = state.activeItems.size,
                onSwitchToActive = { selectedTab = 1 },
                onClickGroup = { group ->
                    if (group.mediaType == "series") {
                        onOpenSeries(group.mediaId, group.mediaTitle, group.posterUrl)
                    } else {
                        // Movie: 1 version -> resume offline immediately! 2+ versions -> open chooser sheet!
                        if (group.items.size == 1) {
                            viewModel.startOfflinePlayback(group.items.first(), onReady = onOpenPlayer)
                        } else if (group.items.size > 1) {
                            movieChooserVersions = group.mediaTitle to group.items
                        }
                    }
                },
                onPlayMovieFromStart = { item ->
                    viewModel.startOfflinePlayback(item, forceFromStart = true, onReady = onOpenPlayer)
                },
                onMarkMovieWatched = { item -> viewModel.markEpisodeWatched(item) },
                onResetMovieProgress = { item -> viewModel.resetEpisodeProgress(item) },
                onOpenMovieSubtitles = { item -> viewModel.openSubtitleManager(item) },
                onDeleteMovie = { item -> viewModel.deleteDownload(item.id) }
            )
        } else {
            ActiveTransfersTab(
                items = state.activeItems,
                totalSpeedBps = state.telemetry.totalSpeedBps,
                activeCount = state.telemetry.activeCount,
                queuedCount = state.telemetry.queuedCount,
                pausedCount = state.telemetry.pausedCount,
                maxConcurrent = state.maxConcurrentDownloads,
                httpSegments = state.httpDownloadSegments,
                torrentDownloadEngine = state.torrentDownloadEngine,
                folderLabel = state.storageFolderLabel,
                isCustomFolder = state.isCustomFolder,
                storageAccessStatus = state.storageAccessStatus,
                onChangeConcurrency = { viewModel.setMaxConcurrentDownloads(it) },
                onChangeHttpSegments = { viewModel.setHttpDownloadSegments(it) },
                onChangeTorrentDownloadEngine = { viewModel.setTorrentDownloadEngine(it) },
                onPauseAll = { viewModel.pauseAll() },
                onResumeAll = { viewModel.resumeAll() },
                onPickFolder = { folderPickerLauncher.launch(null) },
                onResetFolder = { viewModel.resetFolderToDefault() },
                onPauseItem = { viewModel.pauseDownload(it) },
                onResumeItem = { viewModel.resumeDownload(it) },
                onRetryItem = { viewModel.retryDownload(it) },
                onDeleteItem = { viewModel.deleteDownload(it) },
                onToggleBoostItem = { viewModel.toggleBoost(it) },
                onShareItem = { entity ->
                    val sharePair = viewModel.buildShareableLink(entity)
                    if (sharePair != null) {
                        val (title, url) = sharePair
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, title)
                            putExtra(Intent.EXTRA_TEXT, "$title\n$url")
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(shareIntent, "مشاركة رابط التنزيل"))
                        }.onFailure {
                            Toast.makeText(context, "تعذر فتح قائمة المشاركة", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(context, "لا يوجد رابط متاح للمشاركة لهذا التنزيل", Toast.LENGTH_SHORT).show()
                    }
                },
                onWatchItem = { entity ->
                    viewModel.startWatchWhileDownloading(entity, onReady = onOpenPlayer)
                }
            )
        }
    }

    // Multi-source chooser sheet for a movie with 2+ downloaded files
    val chooser = movieChooserVersions
    if (chooser != null) {
        val liveGroup = state.downloadedGroups.firstOrNull { it.mediaTitle == chooser.first }
        val versions = liveGroup?.items ?: chooser.second
        if (versions.isEmpty()) {
            movieChooserVersions = null
        } else {
            EpisodeSourceChooserDialog(
                title = chooser.first,
                versions = versions,
                subtitlesByDownloadId = state.subtitlesByDownloadId,
                onDismiss = { movieChooserVersions = null },
                onPlayInternal = { item ->
                    movieChooserVersions = null
                    viewModel.startOfflinePlayback(item, onReady = onOpenPlayer)
                },
                onPlayExternal = { item ->
                    launchExternalOfflinePlayer(context, item)
                },
                onManageSubtitles = { item ->
                    movieChooserVersions = null
                    viewModel.openSubtitleManager(item)
                },
                onDeleteVersion = { item ->
                    viewModel.deleteDownload(item.id)
                }
            )
        }
    }

    // Offline Subtitles Manager Dialog
    val activeSubItem = subtitleSheet.downloadItem
    if (activeSubItem != null) {
        val savedSubs = state.subtitlesByDownloadId[activeSubItem.id].orEmpty()
        OfflineSubtitlesManagerDialog(
            item = activeSubItem,
            savedSubtitles = savedSubs,
            sheetState = subtitleSheet,
            onDismiss = { viewModel.dismissSubtitleManager() },
            onRefreshOnline = { viewModel.refreshOnlineSubtitles() },
            onDownloadTrack = { viewModel.downloadExtraSubtitle(it) },
            onSetDefault = { sub -> viewModel.setDefaultSubtitle(activeSubItem.id, sub.id) },
            onDeleteSaved = { sub -> viewModel.deleteSubtitle(sub) }
        )
    }
}

@Composable
private fun CompletedLibraryTab(
    groups: List<DownloadedTitleGroup>,
    activeCount: Int,
    onSwitchToActive: () -> Unit,
    onClickGroup: (DownloadedTitleGroup) -> Unit,
    onPlayMovieFromStart: (DownloadItemEntity) -> Unit,
    onMarkMovieWatched: (DownloadItemEntity) -> Unit,
    onResetMovieProgress: (DownloadItemEntity) -> Unit,
    onOpenMovieSubtitles: (DownloadItemEntity) -> Unit,
    onDeleteMovie: (DownloadItemEntity) -> Unit
) {
    if (groups.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(28.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = CinemaIndigo.copy(alpha = 0.16f),
                    modifier = Modifier.size(72.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.DownloadDone,
                            contentDescription = null,
                            tint = CyanAccent,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                }
                Text(
                    text = "لا توجد ملفات محمّلة بعد",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "اضغط زر التنزيل على أي رابط فيلم أو حلقة، أو نزّل موسماً كاملاً دفعة واحدة من «ملفات الحزمة» وستظهر هنا مرتّبة جاهزة للمشاهدة بدون إنترنت.",
                    style = MaterialTheme.typography.bodySmall,
                    color = SlateText
                )
                if (activeCount > 0) {
                    Button(
                        onClick = onSwitchToActive,
                        colors = ButtonDefaults.buttonColors(containerColor = CinemaIndigo)
                    ) {
                        Text("عرض التنزيلات الجارية ($activeCount)")
                    }
                }
            }
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(groups, key = { it.mediaId }) { group ->
            DownloadedTitleCard(
                group = group,
                onClick = { onClickGroup(group) },
                onPlayMovieFromStart = {
                    if (group.mediaType != "series" && group.items.isNotEmpty()) {
                        onPlayMovieFromStart(group.items.first())
                    }
                },
                onMarkMovieWatched = {
                    if (group.mediaType != "series" && group.items.isNotEmpty()) {
                        onMarkMovieWatched(group.items.first())
                    }
                },
                onResetMovieProgress = {
                    if (group.mediaType != "series" && group.items.isNotEmpty()) {
                        onResetMovieProgress(group.items.first())
                    }
                },
                onOpenMovieSubtitles = {
                    if (group.mediaType != "series" && group.items.size == 1) {
                        onOpenMovieSubtitles(group.items.first())
                    }
                },
                onDeleteMovie = {
                    if (group.mediaType != "series" && group.items.size == 1) {
                        onDeleteMovie(group.items.first())
                    }
                }
            )
        }
        item { Spacer(modifier = Modifier.height(24.dp)) }
    }
}

@Composable
private fun DownloadedTitleCard(
    group: DownloadedTitleGroup,
    onClick: () -> Unit,
    onPlayMovieFromStart: () -> Unit,
    onMarkMovieWatched: () -> Unit,
    onResetMovieProgress: () -> Unit,
    onOpenMovieSubtitles: () -> Unit,
    onDeleteMovie: () -> Unit
) {
    val isSeries = group.mediaType == "series"
    val singleMovie = !isSeries && group.items.size == 1
    val accent = if (isSeries) CyanAccent else GoldRating
    val movieProgress = group.movieProgress
    val seriesAllWatched = isSeries && group.distinctEpisodeCount > 0 && group.watchedEpisodesCount >= group.distinctEpisodeCount
    var movieMenuExpanded by remember { mutableStateOf(false) }

    val borderColor = when {
        !isSeries && movieProgress.isWatched -> EmeraldVerified.copy(alpha = 0.42f)
        !isSeries && movieProgress.isStarted -> CyanAccent.copy(alpha = 0.42f)
        seriesAllWatched -> EmeraldVerified.copy(alpha = 0.42f)
        else -> GlassBorder
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .testTag("downloaded_title_${group.mediaId}"),
        shape = RoundedCornerShape(18.dp),
        color = CinemaSurface,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Poster
            Box(
                modifier = Modifier
                    .width(74.dp)
                    .aspectRatio(0.68f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(CinemaSurfaceVariant)
            ) {
                if (group.posterUrl.isNotBlank()) {
                    AsyncImage(
                        model = group.posterUrl,
                        contentDescription = group.mediaTitle,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = if (isSeries) Icons.Filled.Tv else Icons.Filled.Movie,
                        contentDescription = null,
                        tint = SlateText,
                        modifier = Modifier
                            .size(30.dp)
                            .align(Alignment.Center)
                    )
                }
                // Type pill
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = Color.Black.copy(alpha = 0.72f),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp)
                ) {
                    Text(
                        text = if (isSeries) "مسلسل" else "فيلم",
                        color = accent,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
            }

            // Metadata
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = group.mediaTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                val summaryLine = if (isSeries) {
                    val seasonsLabel = if (group.seasonNumbers.size == 1) {
                        "موسم واحد (الموسم ${group.seasonNumbers.first()})"
                    } else {
                        "${group.seasonNumbers.size} مواسم"
                    }
                    "$seasonsLabel • ${group.distinctEpisodeCount} حلقة"
                } else {
                    if (group.items.size == 1) {
                        if (movieProgress.isStarted && !movieProgress.isWatched) {
                            "استكمال المشاهدة • ${group.items.first().qualityBadge}"
                        } else {
                            "نسخة واحدة (${group.items.first().qualityBadge}) • اضغط للتشغيل"
                        }
                    } else {
                        "${group.items.size} نسخ محمّلة • اضغط لاختيار النسخة"
                    }
                }
                Text(
                    text = summaryLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = CyanAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!isSeries) {
                        if (movieProgress.isWatched) {
                            MiniInfoPill(text = "✓ تمت المشاهدة", color = EmeraldVerified)
                        } else if (movieProgress.isStarted) {
                            val rem = formatRemainingMinutes(movieProgress.remainingMs)
                            val label = if (rem.isNotBlank()) "${movieProgress.progressPercent}% • $rem" else "${movieProgress.progressPercent}%"
                            MiniInfoPill(text = label, color = CyanAccent)
                        }
                    } else if (group.watchedEpisodesCount > 0 || group.seriesProgressFraction > 0f) {
                        if (seriesAllWatched) {
                            MiniInfoPill(
                                text = "✓ مكتمل (${group.watchedEpisodesCount}/${group.distinctEpisodeCount})",
                                color = EmeraldVerified
                            )
                        } else {
                            MiniInfoPill(
                                text = "شاهدت ${group.watchedEpisodesCount} من ${group.distinctEpisodeCount}",
                                color = CyanAccent
                            )
                        }
                    }

                    MiniInfoPill(
                        text = EpisodeFilenameParser.formatFileSize(group.totalSizeBytes),
                        color = Color.White
                    )
                    if (group.subtitleCount > 0) {
                        MiniInfoPill(
                            text = "CC ${group.subtitleCount}",
                            color = EmeraldVerified
                        )
                    }
                    if (!isSeries && group.items.size > 1) {
                        MiniInfoPill(
                            text = "${group.items.size} مصادر",
                            color = GoldRating
                        )
                    }
                }
            }

            // Right-side circular watch-progress Play / Folder ring + compact menu for single movie
            if (singleMovie) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    WatchProgressPlayButton(
                        progressFraction = movieProgress.progressFraction,
                        isWatched = movieProgress.isWatched,
                        contentDescription = "تشغيل الفيلم",
                        size = 46.dp
                    )
                    Box {
                        IconButton(
                            onClick = { movieMenuExpanded = true },
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("downloaded_movie_menu_${group.mediaId}")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.MoreVert,
                                contentDescription = "خيارات الفيلم",
                                tint = SlateText,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        DropdownMenu(
                            expanded = movieMenuExpanded,
                            onDismissRequest = { movieMenuExpanded = false }
                        ) {
                            if (movieProgress.isStarted || movieProgress.isWatched) {
                                DropdownMenuItem(
                                    text = { Text("التشغيل من البداية (0:00)") },
                                    leadingIcon = { Icon(Icons.Filled.Replay, contentDescription = null, tint = CyanAccent) },
                                    onClick = {
                                        movieMenuExpanded = false
                                        onPlayMovieFromStart()
                                    }
                                )
                            }
                            if (!movieProgress.isWatched) {
                                DropdownMenuItem(
                                    text = { Text("تحديد كمشاهَد (100%)") },
                                    leadingIcon = { Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = EmeraldVerified) },
                                    onClick = {
                                        movieMenuExpanded = false
                                        onMarkMovieWatched()
                                    }
                                )
                            }
                            if (movieProgress.isStarted || movieProgress.isWatched) {
                                DropdownMenuItem(
                                    text = { Text("تصفير نسبة المشاهدة") },
                                    leadingIcon = { Icon(Icons.Filled.RestartAlt, contentDescription = null, tint = GoldRating) },
                                    onClick = {
                                        movieMenuExpanded = false
                                        onResetMovieProgress()
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("إدارة الترجمات") },
                                leadingIcon = { Icon(Icons.Filled.ClosedCaption, contentDescription = null, tint = EmeraldVerified) },
                                onClick = {
                                    movieMenuExpanded = false
                                    onOpenMovieSubtitles()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("حذف الفيلم", color = CrimsonError) },
                                leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null, tint = CrimsonError) },
                                onClick = {
                                    movieMenuExpanded = false
                                    onDeleteMovie()
                                }
                            )
                        }
                    }
                }
            } else {
                WatchProgressPlayButton(
                    progressFraction = if (isSeries) group.seriesProgressFraction else movieProgress.progressFraction,
                    isWatched = if (isSeries) seriesAllWatched else movieProgress.isWatched,
                    hasMultipleVersions = !isSeries && group.items.size > 1,
                    centerIcon = if (isSeries) Icons.Filled.FolderOpen else null,
                    contentDescription = if (isSeries) "فتح المسلسل" else "اختيار النسخة",
                    size = 46.dp
                )
            }
        }
    }
}

@Composable
private fun ActiveTransfersTab(
    items: List<ActiveDownloadUiItem>,
    totalSpeedBps: Long,
    activeCount: Int,
    queuedCount: Int,
    pausedCount: Int,
    maxConcurrent: Int,
    httpSegments: Int,
    torrentDownloadEngine: String,
    folderLabel: String,
    isCustomFolder: Boolean,
    storageAccessStatus: StorageAccessStatus,
    onChangeConcurrency: (Int) -> Unit,
    onChangeHttpSegments: (Int) -> Unit,
    onChangeTorrentDownloadEngine: (String) -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onPickFolder: () -> Unit,
    onResetFolder: () -> Unit,
    onPauseItem: (String) -> Unit,
    onResumeItem: (String) -> Unit,
    onRetryItem: (String) -> Unit,
    onDeleteItem: (String) -> Unit,
    onToggleBoostItem: (String) -> Unit,
    onShareItem: (DownloadItemEntity) -> Unit,
    onWatchItem: (DownloadItemEntity) -> Unit
) {
    val needsStorageAttention = storageAccessStatus == StorageAccessStatus.NEEDS_SETUP ||
        storageAccessStatus == StorageAccessStatus.CUSTOM_PERMISSION_REVOKED
    // Collapsed by default so active downloads immediately appear at top!
    var showDownloadSettings by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1) Compact 1-row Speed + Pause/Resume + Collapsible Settings Toggle
        item(key = "compact_speed_bar") {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = CinemaSurface,
                border = BorderStroke(1.dp, CinemaIndigo.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    CinemaIndigo.copy(alpha = 0.14f),
                                    CyanAccent.copy(alpha = 0.06f)
                                )
                            )
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = formatSpeedBps(totalSpeedBps),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.ExtraBold,
                                color = if (totalSpeedBps > 0L) EmeraldVerified else Color.White
                            )
                            val engineShort = if (torrentDownloadEngine.equals("TORRSERVE_HTTP", ignoreCase = true)) {
                                "TorrServer HTTP"
                            } else {
                                "Ghost-BT ⚡"
                            }
                            Text(
                                text = "نشط: $activeCount • انتظار: $queuedCount • $engineShort",
                                style = MaterialTheme.typography.labelSmall,
                                color = CyanAccent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (items.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = GoldRating.copy(alpha = 0.14f),
                                    border = BorderStroke(1.dp, GoldRating.copy(alpha = 0.45f)),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable(onClick = onPauseAll)
                                        .testTag("pause_all_downloads_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Pause,
                                        contentDescription = "إيقاف الكل",
                                        tint = GoldRating,
                                        modifier = Modifier.padding(8.dp).size(18.dp)
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = CinemaIndigo.copy(alpha = 0.28f),
                                    border = BorderStroke(1.dp, CinemaIndigo.copy(alpha = 0.65f)),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable(onClick = onResumeAll)
                                        .testTag("resume_all_downloads_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.PlayArrow,
                                        contentDescription = "استئناف الكل",
                                        tint = Color.White,
                                        modifier = Modifier.padding(8.dp).size(18.dp)
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (showDownloadSettings) CyanAccent.copy(alpha = 0.18f) else CinemaSurfaceVariant,
                                border = BorderStroke(
                                    1.dp,
                                    if (showDownloadSettings) CyanAccent else GlassBorder
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { showDownloadSettings = !showDownloadSettings }
                                    .testTag("toggle_download_settings_button")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Settings,
                                        contentDescription = null,
                                        tint = if (showDownloadSettings) CyanAccent else Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "إعدادات",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (showDownloadSettings) CyanAccent else Color.White
                                    )
                                    Icon(
                                        imageVector = if (showDownloadSettings) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                        contentDescription = null,
                                        tint = if (showDownloadSettings) CyanAccent else SlateText,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Collapsible Download Settings Panel (Engine Toggle + Concurrency + Segments + Save Folder)
                    AnimatedVisibility(
                        visible = showDownloadSettings,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            HorizontalDivider(color = GlassBorder)

                            // A) Torrent Download Engine Toggle (Ghost-Downloader-3 vs TorrServer HTTP)
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Bolt,
                                        contentDescription = null,
                                        tint = EmeraldVerified,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "محرك تنزيل التورنت",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                }
                                Text(
                                    text = "اختر بين خوارزمية Ghost-Downloader-3 المباشرة أو السحب السريع عبر TorrServer المدمج",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SlateText
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    val isGhost = !torrentDownloadEngine.equals("TORRSERVE_HTTP", ignoreCase = true)
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (isGhost) EmeraldVerified.copy(alpha = 0.16f) else CinemaSurfaceVariant,
                                        border = BorderStroke(1.dp, if (isGhost) EmeraldVerified else GlassBorder),
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable { onChangeTorrentDownloadEngine("GHOST_LIBTORRENT") }
                                            .testTag("download_engine_ghost_button")
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
                                        ) {
                                            Text(
                                                text = "Ghost-Downloader-3 ⚡",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = if (isGhost) FontWeight.Bold else FontWeight.Medium,
                                                color = if (isGhost) EmeraldVerified else Color.White,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (!isGhost) CyanAccent.copy(alpha = 0.16f) else CinemaSurfaceVariant,
                                        border = BorderStroke(1.dp, if (!isGhost) CyanAccent else GlassBorder),
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable { onChangeTorrentDownloadEngine("TORRSERVE_HTTP") }
                                            .testTag("download_engine_torrserve_button")
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
                                        ) {
                                            Text(
                                                text = "TorrServer HTTP ⚡",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = if (!isGhost) FontWeight.Bold else FontWeight.Medium,
                                                color = if (!isGhost) CyanAccent else Color.White,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(color = GlassBorder.copy(alpha = 0.6f))

                            // B) Concurrency Stepper (1..6)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "التنزيلات المتزامنة",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                    Text(
                                        text = "عدد الملفات التي تنزل معاً (1–6)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = SlateText
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Surface(
                                        shape = CircleShape,
                                        color = CinemaSurfaceVariant,
                                        border = BorderStroke(1.dp, GlassBorder),
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(CircleShape)
                                            .clickable(enabled = maxConcurrent > 1) {
                                                onChangeConcurrency(maxConcurrent - 1)
                                            }
                                            .testTag("concurrency_minus_button")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Filled.Remove,
                                                contentDescription = "تقليل التنزيلات المتزامنة",
                                                tint = if (maxConcurrent > 1) Color.White else SlateText,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = "$maxConcurrent",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = CyanAccent,
                                        modifier = Modifier.padding(horizontal = 6.dp)
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = CinemaSurfaceVariant,
                                        border = BorderStroke(1.dp, GlassBorder),
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(CircleShape)
                                            .clickable(enabled = maxConcurrent < 6) {
                                                onChangeConcurrency(maxConcurrent + 1)
                                            }
                                            .testTag("concurrency_plus_button")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Filled.Add,
                                                contentDescription = "زيادة التنزيلات المتزامنة",
                                                tint = if (maxConcurrent < 6) Color.White else SlateText,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(color = GlassBorder.copy(alpha = 0.6f))

                            // C) Parallel HTTP Segments Stepper (2..16)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "أجزاء التحميل المتوازية (HTTP)",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                    Text(
                                        text = "تقسيم ديناميكي بأسلوب Ghost-Downloader-3 (2–16)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = SlateText
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Surface(
                                        shape = CircleShape,
                                        color = CinemaSurfaceVariant,
                                        border = BorderStroke(1.dp, GlassBorder),
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(CircleShape)
                                            .clickable(enabled = httpSegments > 2) {
                                                onChangeHttpSegments((httpSegments - 2).coerceAtLeast(2))
                                            }
                                            .testTag("segments_minus_button")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Filled.Remove,
                                                contentDescription = "تقليل أجزاء التحميل",
                                                tint = if (httpSegments > 2) Color.White else SlateText,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = "$httpSegments",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = EmeraldVerified,
                                        modifier = Modifier.padding(horizontal = 6.dp)
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = CinemaSurfaceVariant,
                                        border = BorderStroke(1.dp, GlassBorder),
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(CircleShape)
                                            .clickable(enabled = httpSegments < 16) {
                                                onChangeHttpSegments((httpSegments + 2).coerceAtMost(16))
                                            }
                                            .testTag("segments_plus_button")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Filled.Add,
                                                contentDescription = "زيادة أجزاء التحميل",
                                                tint = if (httpSegments < 16) Color.White else SlateText,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(color = GlassBorder.copy(alpha = 0.6f))

                            // D) Save Folder Picker
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.FolderOpen,
                                    contentDescription = null,
                                    tint = CyanAccent,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "مجلد الحفظ: $folderLabel",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (isCustomFolder) {
                                    TextButton(onClick = onResetFolder) {
                                        Text("افتراضي", color = SlateText, fontSize = 12.sp)
                                    }
                                }
                                OutlinedButton(
                                    onClick = onPickFolder,
                                    modifier = Modifier.testTag("change_download_folder_button"),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    border = BorderStroke(1.dp, GlassBorder)
                                ) {
                                    Text("تغيير", color = Color.White, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Urgent Storage Permission Warning ONLY if folder access is missing/revoked
        if (needsStorageAttention) {
            item(key = "storage_warning_banner") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = AmberWarning.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, AmberWarning.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = null,
                            tint = AmberWarning,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = "يرجى منح صلاحية الكتابة لمجلد الحفظ لإكمال التنزيل",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = onPickFolder,
                            colors = ButtonDefaults.buttonColors(containerColor = AmberWarning, contentColor = Color.Black),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("منح الصلاحية", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // 2) Active / Queued / Paused / Failed Transfer Cards IMMEDIATELY at top!
        if (items.isEmpty()) {
            item(key = "empty_active") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 44.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            tint = SlateText,
                            modifier = Modifier.size(42.dp)
                        )
                        Text(
                            text = "لا توجد تنزيلات جارية حالياً",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color.White,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "أي فيلم أو حلقة تبدأ تنزيلها ستظهر هنا فوراً بالسرعة والتقدم المباشر.",
                            style = MaterialTheme.typography.bodySmall,
                            color = SlateText
                        )
                    }
                }
            }
        } else {
            items(items, key = { it.entity.id }) { activeItem ->
                ActiveTransferCard(
                    item = activeItem,
                    onPause = { onPauseItem(activeItem.entity.id) },
                    onResume = { onResumeItem(activeItem.entity.id) },
                    onRetry = { onRetryItem(activeItem.entity.id) },
                    onDelete = { onDeleteItem(activeItem.entity.id) },
                    onToggleBoost = { onToggleBoostItem(activeItem.entity.id) },
                    onShare = { onShareItem(activeItem.entity) },
                    onWatch = { onWatchItem(activeItem.entity) }
                )
            }
        }

        item { Spacer(modifier = Modifier.height(24.dp)) }
    }
}

@Composable
private fun ActiveTransferCard(
    item: ActiveDownloadUiItem,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
    onToggleBoost: () -> Unit,
    onShare: () -> Unit,
    onWatch: () -> Unit
) {
    val entity = item.entity
    val isWaitingNet = item.isWaitingForNetwork && item.status == DownloadStatus.DOWNLOADING
    val statusColor = when {
        isWaitingNet -> AmberWarning
        item.status == DownloadStatus.DOWNLOADING -> EmeraldVerified
        item.status == DownloadStatus.EXPORTING -> CyanAccent
        item.status == DownloadStatus.QUEUED -> CinemaIndigo
        item.status == DownloadStatus.PAUSED -> GoldRating
        item.status == DownloadStatus.FAILED -> CrimsonError
        else -> SlateText
    }
    val statusLabel = when {
        isWaitingNet -> "بانتظار عودة الإنترنت... • ${item.progressPercent}%"
        item.status == DownloadStatus.DOWNLOADING -> "جاري التنزيل • ${item.progressPercent}%"
        item.status == DownloadStatus.EXPORTING -> {
            if (item.exportProgressPercent > 0) "جاري الحفظ في المجلد • ${item.exportProgressPercent}%"
            else "جاري الحفظ في المجلد..."
        }
        item.status == DownloadStatus.QUEUED -> "في قائمة الانتظار"
        item.status == DownloadStatus.PAUSED -> "متوقف مؤقتاً • ${item.progressPercent}%"
        item.status == DownloadStatus.FAILED -> "فشل التنزيل"
        else -> item.status
    }

    val epSuffix = if (entity.season != null && entity.episode != null) {
        String.format(Locale.US, " • S%02dE%02d", entity.season, entity.episode)
    } else ""

    val cardBorderWidth = if (item.isBoosted) 1.5.dp else 1.dp
    val cardBorderColor = if (item.isBoosted) GoldRating.copy(alpha = 0.85f) else statusColor.copy(alpha = 0.35f)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = CinemaSurface,
        border = BorderStroke(cardBorderWidth, cardBorderColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("active_download_card_${entity.id}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "${entity.mediaTitle}$epSuffix",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = entity.sourceLabel.ifBlank { "${entity.qualityBadge} • ${entity.addonName}" },
                        style = MaterialTheme.typography.labelSmall,
                        color = SlateText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (item.isBoosted) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = GoldRating.copy(alpha = 0.2f),
                            border = BorderStroke(1.dp, GoldRating.copy(alpha = 0.8f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.RocketLaunch,
                                    contentDescription = null,
                                    tint = GoldRating,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "وضع التركيز",
                                    color = GoldRating,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                        }
                    }

                    // Shared Swarm indicator when sister episodes share ONE live torrent connection!
                    if (item.isSharedSwarm) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = CyanAccent.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.5f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Hub,
                                    contentDescription = null,
                                    tint = CyanAccent,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "حزمة مشتركة",
                                    color = CyanAccent,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

            // Progress bar (determinate export progress if available, indeterminate only when unknown)
            val isIndeterminate = (item.status == DownloadStatus.EXPORTING && item.exportProgressPercent <= 0) ||
                (item.status == DownloadStatus.DOWNLOADING && item.totalBytes <= 0L)
            if (isIndeterminate) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = statusColor,
                    trackColor = CinemaSurfaceVariant
                )
            } else {
                LinearProgressIndicator(
                    progress = { item.progressFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = statusColor,
                    trackColor = CinemaSurfaceVariant
                )
            }

            // Multi-segment parallel chunk visualizer for high-speed HTTP/Debrid downloads
            if (item.status == DownloadStatus.DOWNLOADING && item.totalSegments > 1) {
                DownloadSegmentsBar(
                    segmentProgress = item.segmentProgress,
                    activeSegments = item.activeSegments,
                    totalSegments = item.totalSegments
                )
            }

            // Telemetry row: status | speed | size | seeds/ETA
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                    fontWeight = FontWeight.Bold
                )
                val sizeStr = if (item.totalBytes > 0L) {
                    "${EpisodeFilenameParser.formatFileSize(item.downloadedBytes)} / ${EpisodeFilenameParser.formatFileSize(item.totalBytes)}"
                } else {
                    EpisodeFilenameParser.formatFileSize(item.downloadedBytes)
                }
                Text(
                    text = sizeStr,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White
                )
            }

            if (item.status == DownloadStatus.DOWNLOADING && !isWaitingNet) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = buildString {
                            append(formatSpeedBps(item.speedBps))
                            if (item.seeds > 0 || item.peers > 0) {
                                append("  •  Seeds ${item.seeds} / Peers ${item.peers}")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = CyanAccent,
                        fontWeight = FontWeight.SemiBold
                    )
                    item.etaSeconds?.let { eta ->
                        Text(
                            text = "متبقي: ${formatEta(eta)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = SlateText
                        )
                    }
                }
            }

            if (item.status == DownloadStatus.FAILED && !entity.errorMessage.isNullOrBlank()) {
                Text(
                    text = entity.errorMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = CrimsonError
                )
            }

            // Smart Quick-Actions Row: Watch While Downloading | Boost Focus | Share Link
            if (item.status != DownloadStatus.EXPORTING) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 1) Watch While Downloading (plays downloaded portion immediately)
                    if (item.status != DownloadStatus.FAILED) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = EmeraldVerified.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.55f)),
                            modifier = Modifier
                                .weight(1.15f)
                                .heightIn(min = 42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(onClick = onWatch)
                                .testTag("watch_downloading_${entity.id}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = "مشاهدة أثناء التنزيل",
                                    tint = EmeraldVerified,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "مشاهدة الآن",
                                    color = EmeraldVerified,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        // 2) Boost / Focus Mode toggle
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (item.isBoosted) GoldRating else GoldRating.copy(alpha = 0.14f),
                            border = BorderStroke(
                                1.dp,
                                if (item.isBoosted) GoldRating else GoldRating.copy(alpha = 0.5f)
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(onClick = onToggleBoost)
                                .testTag("boost_download_${entity.id}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.RocketLaunch,
                                    contentDescription = if (item.isBoosted) "إلغاء التركيز" else "تفعيل التركيز السريع",
                                    tint = if (item.isBoosted) Color.Black else GoldRating,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (item.isBoosted) "مُركّز" else "تركيز",
                                    color = if (item.isBoosted) Color.Black else GoldRating,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1
                                )
                            }
                        }
                    }

                    // 3) Share Download Link (direct HTTP URL or enriched magnet)
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = CyanAccent.copy(alpha = 0.13f),
                        border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .heightIn(min = 42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(onClick = onShare)
                            .testTag("share_download_${entity.id}")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Share,
                                contentDescription = "مشاركة رابط التنزيل",
                                tint = CyanAccent,
                                modifier = Modifier.size(17.dp)
                            )
                            if (item.status == DownloadStatus.FAILED) {
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = "مشاركة الرابط",
                                    color = CyanAccent,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

            // Controls Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (item.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
                        TextButton(onClick = onPause) {
                            Icon(Icons.Filled.Pause, contentDescription = null, tint = GoldRating, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("إيقاف مؤقت", color = GoldRating)
                        }
                    }
                    DownloadStatus.PAUSED -> {
                        TextButton(onClick = onResume) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = EmeraldVerified, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("استئناف", color = EmeraldVerified)
                        }
                    }
                    DownloadStatus.FAILED -> {
                        TextButton(onClick = onRetry) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("إعادة المحاولة", color = CyanAccent)
                        }
                    }
                }

                if (item.status != DownloadStatus.EXPORTING) {
                    TextButton(onClick = onDelete) {
                        Icon(Icons.Filled.Delete, contentDescription = null, tint = CrimsonError, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("حذف", color = CrimsonError)
                    }
                }
            }
        }
    }
}

/**
 * Reusable Chooser Dialog shown whenever the user taps a Movie or Episode
 * that has 2 or more downloaded sources/versions.
 */
@Composable
fun EpisodeSourceChooserDialog(
    title: String,
    versions: List<DownloadItemEntity>,
    subtitlesByDownloadId: Map<String, List<DownloadedSubtitleEntity>>,
    onDismiss: () -> Unit,
    onPlayInternal: (DownloadItemEntity) -> Unit,
    onPlayExternal: (DownloadItemEntity) -> Unit,
    onManageSubtitles: (DownloadItemEntity) -> Unit,
    onDeleteVersion: (DownloadItemEntity) -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 580.dp),
            shape = RoundedCornerShape(22.dp),
            color = CinemaSurface,
            border = BorderStroke(1.dp, GlassBorder)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "اختر النسخة للتشغيل",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Text(
                            text = "$title • ${versions.size} مصادر محمّلة",
                            style = MaterialTheme.typography.bodySmall,
                            color = CyanAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "إغلاق", tint = SlateText)
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(versions, key = { it.id }) { ver ->
                        val subsCount = subtitlesByDownloadId[ver.id]?.size ?: 0
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = CinemaSurfaceVariant,
                            border = BorderStroke(1.dp, GlassBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { onPlayInternal(ver) }
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        MiniInfoPill(text = ver.qualityBadge, color = GoldRating)
                                        ver.codecTag?.let { MiniInfoPill(text = it, color = CyanAccent) }
                                        MiniInfoPill(
                                            text = EpisodeFilenameParser.formatFileSize(ver.totalBytes),
                                            color = Color.White
                                        )
                                        if (subsCount > 0) {
                                            MiniInfoPill(text = "CC $subsCount", color = EmeraldVerified)
                                        }
                                    }
                                    Icon(
                                        imageVector = Icons.Filled.PlayArrow,
                                        contentDescription = "تشغيل",
                                        tint = EmeraldVerified
                                    )
                                }

                                Text(
                                    text = ver.sourceLabel.ifBlank { ver.fileName },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SlateText,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TextButton(onClick = { onManageSubtitles(ver) }) {
                                        Icon(Icons.Filled.ClosedCaption, contentDescription = null, tint = EmeraldVerified, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("ترجمات ($subsCount)", color = EmeraldVerified, fontSize = 12.sp)
                                    }
                                    Row {
                                        IconButton(onClick = { onPlayExternal(ver) }) {
                                            Icon(Icons.Filled.OpenInNew, contentDescription = "مشغل خارجي", tint = CyanAccent, modifier = Modifier.size(19.dp))
                                        }
                                        IconButton(onClick = { onDeleteVersion(ver) }) {
                                            Icon(Icons.Filled.Delete, contentDescription = "حذف النسخة", tint = CrimsonError, modifier = Modifier.size(19.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Easy Offline Subtitles Manager Dialog:
 * - Shows saved `.srt` files inside the episode/movie folder (set default or delete).
 * - Lets the user fetch & download extra online subtitles directly into that episode's folder!
 */
@Composable
fun OfflineSubtitlesManagerDialog(
    item: DownloadItemEntity,
    savedSubtitles: List<DownloadedSubtitleEntity>,
    sheetState: com.streamer.android.ui.viewmodel.SubtitleManagerSheetState,
    onDismiss: () -> Unit,
    onRefreshOnline: () -> Unit,
    onDownloadTrack: (com.streamer.android.data.model.SubtitleTrack) -> Unit,
    onSetDefault: (DownloadedSubtitleEntity) -> Unit,
    onDeleteSaved: (DownloadedSubtitleEntity) -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .heightIn(max = 640.dp),
            shape = RoundedCornerShape(22.dp),
            color = CinemaSurface,
            border = BorderStroke(1.dp, GlassBorder)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "ترجمات الحلقة المحفوظة",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Text(
                            text = item.relativeFolder.ifBlank { "Downloads/Streamer" },
                            style = MaterialTheme.typography.labelSmall,
                            color = CyanAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onRefreshOnline) {
                        Icon(Icons.Filled.Refresh, contentDescription = "تحديث الترجمات", tint = CyanAccent)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "إغلاق", tint = SlateText)
                    }
                }

                if (!sheetState.statusMessage.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = EmeraldVerified.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = sheetState.statusMessage,
                            color = EmeraldVerified,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item(key = "saved_header") {
                        Text(
                            text = "المحفوظة في مجلد الحلقة (${savedSubtitles.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = EmeraldVerified
                        )
                    }

                    if (savedSubtitles.isEmpty()) {
                        item(key = "no_saved_subs") {
                            Text(
                                text = "لا توجد ترجمات محفوظة بعد — اختر أي ترجمة من القائمة بالأسفل لتنزيلها داخل المجلد.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SlateText
                            )
                        }
                    } else {
                        items(savedSubtitles, key = { it.id }) { sub ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = CinemaSurfaceVariant,
                                border = BorderStroke(
                                    1.dp,
                                    if (sub.isDefault) EmeraldVerified.copy(alpha = 0.65f) else GlassBorder
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = if (sub.isDefault) Icons.Filled.CheckCircle else Icons.Filled.ClosedCaption,
                                        contentDescription = null,
                                        tint = if (sub.isDefault) EmeraldVerified else SlateText,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${sub.languageName} • ${sub.providerName}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = sub.fileName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = SlateText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (!sub.isDefault) {
                                        IconButton(onClick = { onSetDefault(sub) }) {
                                            Icon(Icons.Filled.Star, contentDescription = "تعيين افتراضي", tint = GoldRating, modifier = Modifier.size(19.dp))
                                        }
                                    }
                                    IconButton(onClick = { onDeleteSaved(sub) }) {
                                        Icon(Icons.Filled.Delete, contentDescription = "حذف الترجمة", tint = CrimsonError, modifier = Modifier.size(19.dp))
                                    }
                                }
                            }
                        }
                    }

                    item(key = "online_header") {
                        Spacer(modifier = Modifier.height(6.dp))
                        HorizontalDivider(color = GlassBorder)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "تنزيل ترجمات إضافية (${sheetState.onlineTracks.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = CyanAccent
                        )
                    }

                    if (sheetState.isLoadingOnline) {
                        item(key = "loading_subs") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = CyanAccent, modifier = Modifier.size(28.dp))
                            }
                        }
                    } else if (sheetState.onlineTracks.isEmpty()) {
                        item(key = "empty_online_subs") {
                            Text(
                                text = "لم يتم العثور على ترجمات إضافية حالياً.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SlateText
                            )
                        }
                    } else {
                        items(sheetState.onlineTracks.take(40), key = { it.id }) { track ->
                            val isBusy = sheetState.downloadingTrackId == track.id
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = CinemaSurfaceVariant.copy(alpha = 0.72f),
                                border = BorderStroke(1.dp, GlassBorder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = !isBusy) { onDownloadTrack(track) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = track.languageName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = if (track.isArabic) EmeraldVerified else Color.White
                                        )
                                        Text(
                                            text = track.providerName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = SlateText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (isBusy) {
                                        CircularProgressIndicator(
                                            color = CyanAccent,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Filled.Download,
                                            contentDescription = "تنزيل الترجمة",
                                            tint = CyanAccent
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MiniInfoPill(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f))
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

internal fun launchExternalOfflinePlayer(context: android.content.Context, item: DownloadItemEntity) {
    val uriStr = item.savedUri ?: return
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(uriStr), "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "تشغيل باستخدام مشغل خارجي"))
    }.onFailure {
        Toast.makeText(context, "تعذر فتح مشغل خارجي لهذا الملف", Toast.LENGTH_SHORT).show()
    }
}

internal fun formatSpeedBps(bps: Long): String {
    if (bps <= 0L) return "0 KB/s"
    val kb = bps / 1024.0
    val mb = kb / 1024.0
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.2f MB/s", mb)
    } else {
        String.format(Locale.US, "%.0f KB/s", kb)
    }
}

internal fun formatEta(seconds: Long): String {
    if (seconds < 60L) return "${seconds}ث"
    val mins = seconds / 60L
    val remSec = seconds % 60L
    if (mins < 60L) return "${mins}د ${remSec}ث"
    val hrs = mins / 60L
    val remMin = mins % 60L
    return "${hrs}س ${remMin}د"
}
