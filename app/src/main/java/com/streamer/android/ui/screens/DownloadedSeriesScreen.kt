package com.streamer.android.ui.screens

import android.widget.Toast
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.ui.components.WatchProgressPlayButton
import com.streamer.android.ui.components.formatRemainingMinutes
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
import com.streamer.android.ui.viewmodel.DownloadedEpisodeGroup
import com.streamer.android.ui.viewmodel.DownloadsViewModel
import java.util.Locale

/**
 * Organized Downloaded Series drill-down screen:
 * - Displays ONLY the Seasons that actually have downloaded episodes.
 * - Quick actions to open the original Torrent Pack ("تنزيل المزيد من نفس المصدر") or Series Details page.
 * - Clean 2-row episode cards so badges (1080p, HEVC, MB, CC 1, Source) never wrap vertically or overlap.
 * - Tap Episode:
 *    - 1 downloaded source -> plays offline immediately!
 *    - 2+ downloaded sources -> opens `EpisodeSourceChooserDialog` so user picks which file to play!
 */
@Composable
fun DownloadedSeriesScreen(
    mediaId: String,
    mediaTitle: String,
    posterUrl: String,
    viewModel: DownloadsViewModel,
    onBack: () -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenSeriesDetails: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val subtitleSheet by viewModel.subtitleSheetState.collectAsStateWithLifecycle()
    val sourcePackState by viewModel.sourcePackState.collectAsStateWithLifecycle()
    val toastMsg by viewModel.toastMessage.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val seriesGroup = remember(state.downloadedGroups, mediaId) {
        state.downloadedGroups.firstOrNull { it.mediaId == mediaId }
    }
    val primaryTorrentSource = remember(seriesGroup) {
        seriesGroup?.items?.firstOrNull { !it.infoHash.isNullOrBlank() }
    }

    val seasons = remember(
        state.downloadedGroups,
        state.subtitlesByDownloadId,
        state.watchProgressByDownloadId,
        mediaId
    ) {
        viewModel.buildSeasonsForSeries(mediaId)
    }

    val continueTarget = remember(
        state.downloadedGroups,
        state.watchProgressByDownloadId,
        state.continueWatchingAutoAdvance,
        mediaId
    ) {
        viewModel.resolveContinueWatchingTarget(mediaId)
    }

    var selectedSeason by rememberSaveable(mediaId) {
        mutableIntStateOf(seasons.firstOrNull()?.first ?: 1)
    }

    // Keep selected season valid if user deletes the last episode of a season
    LaunchedEffect(seasons) {
        if (seasons.isNotEmpty() && seasons.none { it.first == selectedSeason }) {
            selectedSeason = seasons.first().first
        }
    }

    LaunchedEffect(toastMsg) {
        if (!toastMsg.isNullOrBlank()) {
            Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
            viewModel.clearToast()
        }
    }

    var chooserEpisode by remember { mutableStateOf<DownloadedEpisodeGroup?>(null) }

    val currentSeasonEpisodes = remember(seasons, selectedSeason) {
        seasons.firstOrNull { it.first == selectedSeason }?.second.orEmpty()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .statusBarsPadding()
    ) {
        // Top Header with poster + series info
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("downloaded_series_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "رجوع",
                    tint = Color.White
                )
            }

            Box(
                modifier = Modifier
                    .width(46.dp)
                    .aspectRatio(0.68f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(CinemaSurfaceVariant)
            ) {
                if (posterUrl.isNotBlank()) {
                    AsyncImage(
                        model = posterUrl,
                        contentDescription = mediaTitle,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Tv,
                        contentDescription = null,
                        tint = SlateText,
                        modifier = Modifier
                            .size(22.dp)
                            .align(Alignment.Center)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = mediaTitle,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val totalEpCount = seasons.sumOf { it.second.size }
                val totalSizeText = seriesGroup?.let {
                    EpisodeFilenameParser.formatFileSize(it.totalSizeBytes)
                }
                val subLine = buildString {
                    append("${seasons.size} مواسم • $totalEpCount حلقة")
                    if (!totalSizeText.isNullOrBlank()) {
                        append(" • $totalSizeText")
                    }
                    val watchedCount = seriesGroup?.watchedEpisodesCount ?: 0
                    if (watchedCount > 0) {
                        append(" • شاهدت $watchedCount/$totalEpCount")
                    }
                }
                Text(
                    text = subLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = CyanAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = onOpenSeriesDetails,
                modifier = Modifier
                    .size(44.dp)
                    .testTag("downloaded_series_open_details")
            ) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = "صفحة المسلسل",
                    tint = CyanAccent
                )
            }
        }

        // Top Action Bar: Smart Continue Watching button right beside Download More from Same Source!
        if (continueTarget != null || primaryTorrentSource != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (continueTarget != null) {
                    val targetCode = String.format(
                        Locale.US,
                        "S%02dE%02d",
                        continueTarget.season,
                        continueTarget.episode
                    )
                    val primaryText = when {
                        continueTarget.isNextEpisodeAfterFinish -> "التالي $targetCode"
                        continueTarget.isFirstUnwatched -> "ابدأ $targetCode"
                        continueTarget.progress.isWatched -> "إعادة $targetCode"
                        else -> "متابعة $targetCode"
                    }
                    val secondaryText = when {
                        continueTarget.isNextEpisodeAfterFinish -> "الحلقة المحمّلة التالية"
                        continueTarget.isFirstUnwatched -> "أول حلقة محمّلة"
                        continueTarget.progress.isWatched -> "تمت المشاهدة • اضغط للإعادة"
                        continueTarget.progress.isStarted -> {
                            val rem = formatRemainingMinutes(continueTarget.progress.remainingMs)
                            if (rem.isNotBlank()) "${continueTarget.progress.progressPercent}% • $rem"
                            else "${continueTarget.progress.progressPercent}%"
                        }
                        else -> "استكمال المشاهدة"
                    }

                    Surface(
                        onClick = {
                            viewModel.startOfflinePlayback(
                                item = continueTarget.item,
                                forceFromStart = continueTarget.progress.isWatched,
                                onReady = onOpenPlayer
                            )
                        },
                        modifier = Modifier
                            .weight(1.15f)
                            .height(50.dp)
                            .testTag("downloaded_series_continue_watching"),
                        shape = RoundedCornerShape(13.dp),
                        color = Color.Transparent,
                        border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.65f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(
                                            EmeraldVerified.copy(alpha = 0.24f),
                                            CyanAccent.copy(alpha = 0.16f)
                                        )
                                    )
                                )
                                .padding(horizontal = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = EmeraldVerified,
                                modifier = Modifier.size(28.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Filled.PlayArrow,
                                        contentDescription = null,
                                        tint = Color.Black,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = primaryText,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = secondaryText,
                                    color = EmeraldVerified,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                if (primaryTorrentSource != null) {
                    Surface(
                        onClick = { viewModel.openSourcePack(primaryTorrentSource) },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("downloaded_series_open_source_pack"),
                        shape = RoundedCornerShape(13.dp),
                        color = CinemaIndigo.copy(alpha = 0.22f),
                        border = BorderStroke(1.dp, CinemaIndigo.copy(alpha = 0.55f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.FolderZip,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "تنزيل من نفس المصدر",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                lineHeight = 14.sp,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        if (seasons.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "لا توجد حلقات محمّلة متبقية لهذا المسلسل.",
                    style = MaterialTheme.typography.titleSmall,
                    color = SlateText
                )
            }
            return
        }

        // ONLY Seasons that have downloaded episodes!
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(seasons, key = { it.first }) { (seasonNum, eps) ->
                val isSelected = seasonNum == selectedSeason
                FilterChip(
                    selected = isSelected,
                    onClick = { selectedSeason = seasonNum },
                    modifier = Modifier.testTag("downloaded_season_chip_$seasonNum"),
                    label = {
                        Text(
                            text = "الموسم $seasonNum (${eps.size})",
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = CinemaIndigo,
                        selectedLabelColor = Color.White,
                        containerColor = CinemaSurface,
                        labelColor = SlateText
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Downloaded Episodes inside Selected Season
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(currentSeasonEpisodes, key = { "${it.season}_${it.episode}" }) { epGroup ->
                val leadVersion = epGroup.versions.first()
                DownloadedEpisodeCard(
                    epGroup = epGroup,
                    onClick = {
                        if (epGroup.versions.size == 1) {
                            viewModel.startOfflinePlayback(leadVersion, onReady = onOpenPlayer)
                        } else {
                            chooserEpisode = epGroup
                        }
                    },
                    onPlayFromStart = {
                        viewModel.startOfflinePlayback(
                            item = leadVersion,
                            forceFromStart = true,
                            onReady = onOpenPlayer
                        )
                    },
                    onMarkWatched = { viewModel.markEpisodeWatched(leadVersion) },
                    onResetProgress = { viewModel.resetEpisodeProgress(leadVersion) },
                    onManageSubtitles = {
                        viewModel.openSubtitleManager(leadVersion)
                    },
                    onOpenSourcePack = if (!leadVersion.infoHash.isNullOrBlank()) {
                        { viewModel.openSourcePack(leadVersion) }
                    } else null,
                    onDeleteSingle = {
                        if (epGroup.versions.size == 1) {
                            viewModel.deleteDownload(leadVersion.id)
                        } else {
                            chooserEpisode = epGroup
                        }
                    }
                )
            }
            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }

    // Multi-source chooser when the same episode was downloaded from 2+ sources!
    val activeChooser = chooserEpisode
    if (activeChooser != null) {
        val refreshed = currentSeasonEpisodes.firstOrNull {
            it.season == activeChooser.season && it.episode == activeChooser.episode
        }
        val versions = refreshed?.versions.orEmpty()
        if (versions.isEmpty()) {
            chooserEpisode = null
        } else {
            val epCode = String.format(Locale.US, "S%02dE%02d", activeChooser.season, activeChooser.episode)
            EpisodeSourceChooserDialog(
                title = "$mediaTitle • $epCode",
                versions = versions,
                subtitlesByDownloadId = state.subtitlesByDownloadId,
                onDismiss = { chooserEpisode = null },
                onPlayInternal = { ver ->
                    chooserEpisode = null
                    viewModel.startOfflinePlayback(ver, onReady = onOpenPlayer)
                },
                onPlayExternal = { ver -> launchExternalOfflinePlayer(context, ver) },
                onManageSubtitles = { ver ->
                    chooserEpisode = null
                    viewModel.openSubtitleManager(ver)
                },
                onDeleteVersion = { ver -> viewModel.deleteDownload(ver.id) }
            )
        }
    }

    // Offline & Online Subtitles manager
    val activeSubItem = subtitleSheet.downloadItem
    if (activeSubItem != null) {
        OfflineSubtitlesManagerDialog(
            item = activeSubItem,
            savedSubtitles = state.subtitlesByDownloadId[activeSubItem.id].orEmpty(),
            sheetState = subtitleSheet,
            onDismiss = { viewModel.dismissSubtitleManager() },
            onRefreshOnline = { viewModel.refreshOnlineSubtitles() },
            onDownloadTrack = { viewModel.downloadExtraSubtitle(it) },
            onSetDefault = { sub -> viewModel.setDefaultSubtitle(activeSubItem.id, sub.id) },
            onDeleteSaved = { sub -> viewModel.deleteSubtitle(sub) }
        )
    }

    // Source Torrent Pack Inspector (Download more episodes from the exact same torrent source!)
    val activeSource = sourcePackState.sourceItem
    if (sourcePackState.isOpen && activeSource != null) {
        val subInfo = listOfNotNull(
            activeSource.addonName.takeIf { it.isNotBlank() },
            activeSource.qualityBadge.takeIf { it.isNotBlank() },
            activeSource.releaseGroup?.takeIf { it.isNotBlank() }
        ).joinToString(" • ")

        val allMediaDownloads = remember(state.downloadedGroups, state.activeItems, mediaId) {
            val completedForMedia = state.downloadedGroups
                .firstOrNull { it.mediaId == mediaId }
                ?.items
                .orEmpty()
            val activeForMedia = state.activeItems
                .filter { it.entity.mediaId == mediaId }
                .map { it.entity }
            completedForMedia + activeForMedia
        }

        SeasonPackInspectorDialog(
            packTitle = activeSource.mediaTitle,
            subtitleInfo = subInfo,
            isLoading = sourcePackState.isLoading,
            errorMessage = sourcePackState.errorMessage,
            files = sourcePackState.files,
            activeFileIdx = activeSource.fileIdx,
            activeSeason = activeSource.season,
            activeEpisode = activeSource.episode,
            mediaDownloads = allMediaDownloads,
            currentPackInfoHash = activeSource.infoHash,
            onSelectFile = { file ->
                if (viewModel.playPackFileFromSource(file)) {
                    onOpenPlayer()
                }
            },
            onDownloadFile = { file -> viewModel.downloadMoreFromSourcePack(listOf(file)) },
            onDownloadBatch = { files -> viewModel.downloadMoreFromSourcePack(files) },
            onRetry = { viewModel.openSourcePack(activeSource, forceRefresh = true) },
            onDismiss = { viewModel.dismissSourcePack() }
        )
    }
}

@Composable
private fun DownloadedEpisodeCard(
    epGroup: DownloadedEpisodeGroup,
    onClick: () -> Unit,
    onPlayFromStart: () -> Unit,
    onMarkWatched: () -> Unit,
    onResetProgress: () -> Unit,
    onManageSubtitles: () -> Unit,
    onOpenSourcePack: (() -> Unit)?,
    onDeleteSingle: () -> Unit
) {
    val primary = epGroup.versions.first()
    val hasMultiple = epGroup.versions.size > 1
    val epCode = String.format(Locale.US, "S%02dE%02d", epGroup.season, epGroup.episode)
    val totalSize = epGroup.versions.sumOf { it.totalBytes.coerceAtLeast(it.downloadedBytes) }
    val progress = epGroup.watchProgress
    var menuExpanded by remember { mutableStateOf(false) }

    val cardBorderColor = when {
        hasMultiple -> GoldRating.copy(alpha = 0.45f)
        progress.isWatched -> EmeraldVerified.copy(alpha = 0.42f)
        progress.isStarted -> CyanAccent.copy(alpha = 0.42f)
        else -> GlassBorder
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag("downloaded_episode_${epGroup.season}_${epGroup.episode}"),
        shape = RoundedCornerShape(16.dp),
        color = CinemaSurface,
        border = BorderStroke(1.dp, cardBorderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            // Row 1: Circular Watch-Progress Play Button + Episode title/code + Compact action icons
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                WatchProgressPlayButton(
                    progressFraction = progress.progressFraction,
                    isWatched = progress.isWatched,
                    hasMultipleVersions = hasMultiple,
                    contentDescription = "تشغيل الحلقة",
                    size = 46.dp
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "الحلقة ${epGroup.episode}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White,
                            maxLines = 1,
                            softWrap = false
                        )
                        MiniInfoPill(text = epCode, color = CyanAccent)
                        if (hasMultiple) {
                            MiniInfoPill(text = "${epGroup.versions.size} نسخ", color = GoldRating)
                        }
                    }

                    if (epGroup.episodeTitle.isNotBlank()) {
                        Text(
                            text = epGroup.episodeTitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = SlateText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (!hasMultiple) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        IconButton(
                            onClick = onManageSubtitles,
                            modifier = Modifier
                                .size(40.dp)
                                .testTag("downloaded_ep_subtitles_${epGroup.season}_${epGroup.episode}")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ClosedCaption,
                                contentDescription = "ترجمات الحلقة",
                                tint = EmeraldVerified,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Box {
                            IconButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier
                                    .size(40.dp)
                                    .testTag("downloaded_ep_menu_${epGroup.season}_${epGroup.episode}")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.MoreVert,
                                    contentDescription = "خيارات الحلقة",
                                    tint = SlateText,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false }
                            ) {
                                if (progress.isStarted || progress.isWatched) {
                                    DropdownMenuItem(
                                        text = { Text("التشغيل من البداية (0:00)") },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Filled.Replay,
                                                contentDescription = null,
                                                tint = CyanAccent
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            onPlayFromStart()
                                        }
                                    )
                                }
                                if (!progress.isWatched) {
                                    DropdownMenuItem(
                                        text = { Text("تحديد كمشاهَدة (100%)") },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Filled.CheckCircle,
                                                contentDescription = null,
                                                tint = EmeraldVerified
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            onMarkWatched()
                                        }
                                    )
                                }
                                if (progress.isStarted || progress.isWatched) {
                                    DropdownMenuItem(
                                        text = { Text("تصفير نسبة المشاهدة") },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Filled.RestartAlt,
                                                contentDescription = null,
                                                tint = GoldRating
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            onResetProgress()
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("حذف الحلقة", color = CrimsonError) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Filled.Delete,
                                            contentDescription = null,
                                            tint = CrimsonError
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onDeleteSingle()
                                    }
                                )
                            }
                        }
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = GoldRating.copy(alpha = 0.16f),
                        border = BorderStroke(0.75.dp, GoldRating.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = "اختر",
                            color = GoldRating,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = GlassBorder.copy(alpha = 0.6f))

            // Row 2: Watch progress pill + full-width clean single-line metadata chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (progress.isWatched) {
                    MiniInfoPill(text = "✓ تمت المشاهدة", color = EmeraldVerified)
                } else if (progress.isStarted) {
                    val rem = formatRemainingMinutes(progress.remainingMs)
                    val label = if (rem.isNotBlank()) "${progress.progressPercent}% • $rem" else "${progress.progressPercent}%"
                    MiniInfoPill(text = label, color = CyanAccent)
                }

                if (!hasMultiple) {
                    MiniInfoPill(text = primary.qualityBadge, color = GoldRating)
                    primary.codecTag?.takeIf { it.isNotBlank() }?.let {
                        MiniInfoPill(text = it, color = CyanAccent)
                    }
                }
                MiniInfoPill(
                    text = EpisodeFilenameParser.formatFileSize(totalSize),
                    color = Color.White
                )
                if (epGroup.subtitleCount > 0) {
                    MiniInfoPill(
                        text = "CC ${epGroup.subtitleCount}",
                        color = EmeraldVerified
                    )
                }
                if (!hasMultiple && onOpenSourcePack != null) {
                    val sourceLabel = primary.addonName.ifBlank { "المصدر" }
                    Surface(
                        onClick = onOpenSourcePack,
                        shape = RoundedCornerShape(7.dp),
                        color = CinemaIndigo.copy(alpha = 0.18f),
                        border = BorderStroke(0.75.dp, CinemaIndigo.copy(alpha = 0.5f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.FolderZip,
                                contentDescription = "فتح حزمة المصدر",
                                tint = Color.White,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = sourceLabel,
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }
    }
}
