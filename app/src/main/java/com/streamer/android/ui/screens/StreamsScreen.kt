package com.streamer.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.data.model.StreamSpeedTier
import com.streamer.android.data.nas.DownloadStorageTarget
import com.streamer.android.data.probe.subtitle.SubtitleProbeUiState
import com.streamer.android.data.torrent.TorrentEngineMode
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
import com.streamer.android.ui.viewmodel.PackInspectorUiState
import com.streamer.android.ui.viewmodel.StreamsSortMode
import com.streamer.android.ui.viewmodel.StreamsViewModel
import com.streamer.android.ui.viewmodel.TorrentFileUiState
import kotlinx.coroutines.delay

private val WHITESPACE_SPLIT_REGEX = Regex("\\s+")
private val HDR_DYNAMIC_RANGES = setOf("HDR", "HDR10", "HDR10+", "DV", "DV/HDR")

/**
 * Spacious v4.0.0 Streams Screen:
 * - Everything lives in ONE scrollable LazyColumn so stream cards start immediately at the top!
 * - Search & Filters panel is collapsible (collapsed by default) via the TopAppBar Tune button.
 * - Speed Check ("فحص الأسرع ⚡") is strictly MANUAL via the TopAppBar button — never runs automatically.
 * - Embedded subtitle inspection UI is strictly manual via explicit user tap.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun StreamsScreen(
    viewModel: StreamsViewModel,
    onBack: () -> Unit,
    onPlaySession: (PlaybackSession) -> Unit,
    onOpenAddons: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic

    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val routerDestination = remember(preferences) {
        RouterDestinationSummary.fromPreferences(preferences)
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
    val streams by viewModel.streams.collectAsStateWithLifecycle()
    val subtitles by viewModel.subtitles.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val isLoadingMoreSources by viewModel.isLoadingMoreSources.collectAsStateWithLifecycle()
    val pendingAddonCount by viewModel.pendingAddonCount.collectAsStateWithLifecycle()
    val preferredSource by viewModel.preferredSource.collectAsStateWithLifecycle()
    val preferredMatch by viewModel.preferredMatch.collectAsStateWithLifecycle()
    val packInspectorState by viewModel.packInspectorState.collectAsStateWithLifecycle()
    val mediaDownloads by viewModel.mediaDownloads.collectAsStateWithLifecycle()
    val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()

    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val selectedQuality by viewModel.selectedQuality.collectAsStateWithLifecycle()
    val selectedCodec by viewModel.selectedCodec.collectAsStateWithLifecycle()
    val selectedRange by viewModel.selectedRange.collectAsStateWithLifecycle()
    val onlyDebrid by viewModel.onlyDebrid.collectAsStateWithLifecycle()
    val onlyCachedTorrent by viewModel.onlyCachedTorrent.collectAsStateWithLifecycle()
    val onlySeasonPacks by viewModel.onlySeasonPacks.collectAsStateWithLifecycle()
    val onlyArabicEmbeddedSubs by viewModel.onlyArabicEmbeddedSubs.collectAsStateWithLifecycle()
    val selectedAddon by viewModel.selectedAddon.collectAsStateWithLifecycle()
    val sortMode by viewModel.sortMode.collectAsStateWithLifecycle()

    val speedResults by viewModel.speedResults.collectAsStateWithLifecycle()
    val speedTestProgress by viewModel.speedTestProgress.collectAsStateWithLifecycle()
    val torrServerStatus by viewModel.torrServerStatus.collectAsStateWithLifecycle()
    val subtitleProbeStates by viewModel.subtitleProbeStates.collectAsStateWithLifecycle()
    val batchArabicScanState by viewModel.batchArabicScanState.collectAsStateWithLifecycle()
    val torrentFileStates by viewModel.torrentFileStates.collectAsStateWithLifecycle()
    val batchTorrentFetchState by viewModel.batchTorrentFetchState.collectAsStateWithLifecycle()

    // Collapsed by default so stream cards immediately fill the viewport!
    var showFiltersPanel by rememberSaveable { mutableStateOf(false) }

    val listState = rememberLazyListState()

    LaunchedEffect(statusBanner) {
        if (statusBanner != null) {
            delay(3200)
            viewModel.clearStatusBanner()
        }
    }

    val availableAddons = remember(streams) {
        streams.map { it.addonName }.distinct().filter { it.isNotBlank() }
    }

    val seasonPackCount = remember(streams) {
        streams.count { it.isSeasonPack || it.isVerifiedSeasonPack }
    }

    val hasTorrentLinks = remember(streams) {
        streams.any { !it.resolvedInfoHash.isNullOrBlank() }
    }

    val cachedTorrentCount by remember(streams, torrentFileStates) {
        derivedStateOf {
            streams.count { st ->
                val h = st.resolvedInfoHash ?: return@count false
                torrentFileStates[h] is TorrentFileUiState.Ready
            }
        }
    }

    val sortSpeedResults = if (sortMode == StreamsSortMode.FASTEST || sortMode == StreamsSortMode.QUALITY) {
        speedResults
    } else {
        emptyMap()
    }
    val filterTorrentFileStates = if (onlyCachedTorrent) torrentFileStates else emptyMap()

    val baseFilteredStreams by remember(
        streams,
        searchQuery,
        selectedQuality,
        selectedCodec,
        selectedRange,
        onlyDebrid,
        onlyCachedTorrent,
        onlySeasonPacks,
        selectedAddon,
        sortMode,
        sortSpeedResults,
        filterTorrentFileStates
    ) {
        derivedStateOf {
            val tokens = if (searchQuery.isBlank()) {
                emptyList()
            } else {
                searchQuery.trim().lowercase().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
            }
            val filtered = streams.filter { stream ->
                val matchesSearch = tokens.isEmpty() || tokens.all { token ->
                    stream.searchableText.contains(token)
                }
                val matchesQuality = selectedQuality == null ||
                    stream.qualityBadge.equals(selectedQuality, ignoreCase = true)
                val matchesCodec = selectedCodec == null ||
                    stream.codecTag?.equals(selectedCodec, ignoreCase = true) == true
                val matchesRange = when (selectedRange) {
                    null -> true
                    "SDR" -> stream.dynamicRangeTag.equals("SDR", ignoreCase = true)
                    "HDR/DV" -> stream.dynamicRangeTag in HDR_DYNAMIC_RANGES
                    else -> true
                }
                val matchesDebrid = !onlyDebrid || stream.isDebridCached
                val matchesCachedTorrent = !onlyCachedTorrent || (
                    stream.resolvedInfoHash?.let { filterTorrentFileStates[it] is TorrentFileUiState.Ready } == true
                    )
                val matchesPack = !onlySeasonPacks || stream.isSeasonPack || stream.isVerifiedSeasonPack
                val matchesAddon = selectedAddon == null || stream.addonName == selectedAddon

                matchesSearch && matchesQuality && matchesCodec && matchesRange &&
                    matchesDebrid && matchesCachedTorrent && matchesPack && matchesAddon
            }

            when (sortMode) {
                StreamsSortMode.FASTEST -> filtered.sortedWith(
                    compareByDescending<ResolvedStream> { sortSpeedResults[it.id] != null }
                        .thenByDescending { sortSpeedResults[it.id]?.topsisScore ?: -1.0 }
                        .thenByDescending { it.isDebridCached }
                        .thenByDescending { it.seeders }
                        .thenByDescending { streamsQualityRank(it.qualityBadge) }
                )
                StreamsSortMode.SEEDERS -> filtered.sortedWith(
                    compareByDescending<ResolvedStream> { it.isVerifiedSeasonPack && viewModel.seasonPackMode }
                        .thenByDescending { it.isDebridCached }
                        .thenByDescending { it.seeders }
                        .thenByDescending { streamsQualityRank(it.qualityBadge) }
                )
                StreamsSortMode.QUALITY -> filtered.sortedWith(
                    compareByDescending<ResolvedStream> { streamsQualityRank(it.qualityBadge) }
                        .thenByDescending { sortSpeedResults[it.id]?.topsisScore ?: it.seeders.toDouble() }
                )
                StreamsSortMode.SMALLEST -> filtered.sortedBy {
                    it.sizeBytes.takeIf { s -> s > 0L } ?: Long.MAX_VALUE
                }
                StreamsSortMode.LARGEST -> filtered.sortedByDescending { it.sizeBytes }
            }
        }
    }

    val verifiedArabicCount by remember(baseFilteredStreams, subtitleProbeStates) {
        derivedStateOf {
            baseFilteredStreams.count { st ->
                (subtitleProbeStates[st.id] as? SubtitleProbeUiState.Loaded)?.tracks?.hasArabicSubtitle == true
            }
        }
    }

    val activeArabicProbeStates = if (onlyArabicEmbeddedSubs) subtitleProbeStates else emptyMap()
    val filteredStreams by remember(baseFilteredStreams, onlyArabicEmbeddedSubs, activeArabicProbeStates) {
        derivedStateOf {
            if (!onlyArabicEmbeddedSubs) {
                baseFilteredStreams
            } else {
                StreamsViewModel.filterAndRankArabicEmbeddedStreams(
                    baseOrderedStreams = baseFilteredStreams,
                    probeStates = activeArabicProbeStates
                )
            }
        }
    }

    val hasActiveFilters = searchQuery.isNotBlank() ||
        selectedQuality != null ||
        selectedCodec != null ||
        selectedRange != null ||
        onlyDebrid ||
        onlyCachedTorrent ||
        onlySeasonPacks ||
        onlyArabicEmbeddedSubs ||
        selectedAddon != null

    val fastestWinner = remember(streams, speedResults) {
        if (speedResults.isEmpty()) return@remember null
        streams
            .mapNotNull { st ->
                val res = speedResults[st.id] ?: return@mapNotNull null
                if (res.tier == StreamSpeedTier.DEAD) return@mapNotNull null
                st to res
            }
            .maxWithOrNull(
                compareBy<Pair<ResolvedStream, StreamSpeedProbeResult>> { it.second.topsisScore }
                    .thenBy { it.first.isDebridCached }
                    .thenBy { it.first.seeders }
            )
    }

    val torrServeWillBeUsed = torrServerStatus.isAvailable &&
        TorrentEngineMode.fromKey(preferences.torrentEngineMode) != TorrentEngineMode.BUILTIN_ONLY

    val playStreamAction: (ResolvedStream) -> Unit = { stream ->
        viewModel.recordPlayedStream(stream)
        if (preferences.preferExternalPlayer && !stream.isWebEmbed) {
            ExternalPlayerHelper.launchExternalPlayer(context, stream.primaryUri, viewModel.targetTitle)
        } else {
            onPlaySession(viewModel.buildSessionForStream(stream))
        }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("streams_screen"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = if (viewModel.seasonPackMode && viewModel.season != null) {
                                if (isAr) "حزم الموسم ${viewModel.season} الكاملة" else "Season ${viewModel.season} Full Packs"
                            } else {
                                viewModel.targetTitle
                            },
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (viewModel.seasonPackMode) {
                                if (isAr) {
                                    "${viewModel.mediaTitle} • ${streams.size} حزمة"
                                } else {
                                    "${viewModel.mediaTitle} • ${streams.size} packs"
                                }
                            } else if (isAr) {
                                "${streams.size} رابط • ${subtitles.size} ترجمة"
                            } else {
                                "${streams.size} streams • ${subtitles.size} subs"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("streams_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = strings.back
                        )
                    }
                },
                actions = {
                    // 0) Batch ".torrent" File Fetch Button (speeds up playback & downloads by skipping magnet/DHT wait)
                    if (hasTorrentLinks) {
                        val isBatchFetching = batchTorrentFetchState.isRunning
                        Surface(
                            color = when {
                                isBatchFetching -> CyanAccent.copy(alpha = 0.20f)
                                cachedTorrentCount > 0 -> EmeraldContainer
                                else -> CyanAccent.copy(alpha = 0.13f)
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                color = when {
                                    isBatchFetching -> CyanAccent
                                    cachedTorrentCount > 0 -> EmeraldVerified.copy(alpha = 0.7f)
                                    else -> CyanAccent.copy(alpha = 0.55f)
                                }
                            ),
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    if (isBatchFetching) {
                                        viewModel.cancelBatchTorrentFileFetch()
                                    } else {
                                        viewModel.startBatchTorrentFileFetch(filteredStreams.ifEmpty { streams })
                                    }
                                }
                                .testTag("batch_fetch_torrent_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                when {
                                    isBatchFetching -> {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(12.dp),
                                            strokeWidth = 2.dp,
                                            color = CyanAccent
                                        )
                                    }
                                    cachedTorrentCount > 0 -> {
                                        Icon(
                                            imageVector = Icons.Filled.CheckCircle,
                                            contentDescription = if (isAr) "جلب ملفات .torrent للروابط" else "Fetch .torrent files",
                                            tint = EmeraldVerified,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                    else -> {
                                        Icon(
                                            imageVector = Icons.Filled.FileDownload,
                                            contentDescription = if (isAr) "جلب ملفات .torrent للروابط" else "Fetch .torrent files",
                                            tint = CyanAccent,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = when {
                                        isBatchFetching -> if (isAr) "إيقاف" else "Stop"
                                        cachedTorrentCount > 0 -> ".torrent ($cachedTorrentCount)"
                                        else -> ".torrent"
                                    },
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (cachedTorrentCount > 0 && !isBatchFetching) EmeraldVerified else CyanAccent,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }

                    // 1) Parallel Embedded-Arabic Subtitle Filter Button ("عربي مدمج") right beside "الأسرع"
                    if (streams.isNotEmpty()) {
                        Surface(
                            color = when {
                                onlyArabicEmbeddedSubs -> EmeraldContainer
                                else -> CyanAccent.copy(alpha = 0.12f)
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                width = if (onlyArabicEmbeddedSubs) 1.2.dp else 1.dp,
                                color = if (onlyArabicEmbeddedSubs) EmeraldVerified else CyanAccent.copy(alpha = 0.55f)
                            ),
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    viewModel.toggleArabicEmbeddedFilter(
                                        candidateStreams = baseFilteredStreams.ifEmpty { streams }
                                    )
                                }
                                .testTag("filter_arabic_subs_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                when {
                                    onlyArabicEmbeddedSubs && batchArabicScanState.isScanning -> {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(13.dp),
                                            strokeWidth = 2.dp,
                                            color = EmeraldVerified
                                        )
                                    }
                                    onlyArabicEmbeddedSubs -> {
                                        Icon(
                                            imageVector = Icons.Filled.CheckCircle,
                                            contentDescription = if (isAr) "ترجمة عربية مدمجة مفعّلة" else "Arabic embedded active",
                                            tint = EmeraldVerified,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                    else -> {
                                        Icon(
                                            imageVector = Icons.Filled.Subtitles,
                                            contentDescription = if (isAr) "فلتر الترجمة العربية المدمجة" else "Filter Arabic embedded subtitles",
                                            tint = CyanAccent,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                                val arBtnText = when {
                                    onlyArabicEmbeddedSubs && verifiedArabicCount > 0 ->
                                        if (isAr) "عربي ($verifiedArabicCount)" else "AR ($verifiedArabicCount)"
                                    onlyArabicEmbeddedSubs ->
                                        if (isAr) "عربي مدمج" else "AR Sub"
                                    else ->
                                        if (isAr) "عربي مدمج" else "AR Sub"
                                }
                                Text(
                                    text = arBtnText,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (onlyArabicEmbeddedSubs) EmeraldVerified else CyanAccent,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        // 2) Strictly MANUAL "فحص الأسرع ⚡" button
                        Surface(
                            color = if (speedTestProgress.isRunning) {
                                CyanAccent.copy(alpha = 0.18f)
                            } else {
                                EmeraldContainer
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                1.dp,
                                if (speedTestProgress.isRunning) CyanAccent else EmeraldVerified.copy(alpha = 0.65f)
                            ),
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    if (speedTestProgress.isRunning) {
                                        viewModel.cancelBatchSpeedTest()
                                    } else {
                                        viewModel.startBatchSpeedTest(filteredStreams.ifEmpty { streams })
                                    }
                                }
                                .testTag("start_speed_test_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (speedTestProgress.isRunning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(13.dp),
                                        strokeWidth = 2.dp,
                                        color = CyanAccent
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.Bolt,
                                        contentDescription = null,
                                        tint = EmeraldVerified,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                                Text(
                                    text = if (speedTestProgress.isRunning) {
                                        if (isAr) "إيقاف" else "Stop"
                                    } else {
                                        if (isAr) "الأسرع" else "Speed"
                                    },
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (speedTestProgress.isRunning) CyanAccent else EmeraldVerified,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }

                    // 2) Collapsible Search & Filters Toggle Button (with active dot badge)
                    IconButton(
                        onClick = { showFiltersPanel = !showFiltersPanel },
                        modifier = Modifier.testTag("toggle_filters_button")
                    ) {
                        Box {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = if (isAr) "بحث وفلترة" else "Search & Filter",
                                tint = if (showFiltersPanel || hasActiveFilters) CyanAccent else MaterialTheme.colorScheme.onSurface
                            )
                            if (hasActiveFilters) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(EmeraldVerified)
                                        .align(Alignment.TopEnd)
                                )
                            }
                        }
                    }

                    // 3) Refresh Button (bypasses 3-min source cache)
                    IconButton(
                        onClick = { viewModel.loadStreams(forceRefresh = true) },
                        modifier = Modifier.testTag("streams_refresh_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = if (isAr) "تحديث الروابط" else "Refresh streams"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding()
        ) {
            // Collapsible Search, Filter & Sort Panel (hidden by default so stream cards fill the screen!)
            AnimatedVisibility(
                visible = showFiltersPanel,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(0.8.dp, GlassBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = viewModel::setSearchQuery,
                            placeholder = {
                                Text(
                                    text = if (isAr) "ابحث في الروابط... 1080p، HEVC، اسم الفريق..." else "Search streams... 1080p, HEVC, group...",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Search,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.setSearchQuery("") }) {
                                        Icon(Icons.Filled.Clear, contentDescription = null)
                                    }
                                }
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("streams_search_input")
                        )

                        // Quick Filter Chips Row (including Ready .torrent & Embedded Arabic Subtitles chips)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            if (hasTorrentLinks) {
                                item(key = "filter_chip_cached_torrent", contentType = "filter_chip") {
                                    FilterChip(
                                        selected = onlyCachedTorrent,
                                        onClick = { viewModel.toggleOnlyCachedTorrent() },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = if (onlyCachedTorrent) Icons.Filled.CheckCircle else Icons.Filled.FileDownload,
                                                contentDescription = null,
                                                tint = if (onlyCachedTorrent || cachedTorrentCount > 0) EmeraldVerified else CyanAccent,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = if (isAr) {
                                                    if (cachedTorrentCount > 0) "ملف .torrent جاهز ($cachedTorrentCount)" else "ملف .torrent جاهز"
                                                } else {
                                                    if (cachedTorrentCount > 0) "Ready .torrent ($cachedTorrentCount)" else "Ready .torrent"
                                                }
                                            )
                                        },
                                        modifier = Modifier.testTag("filter_chip_cached_torrent")
                                    )
                                }
                            }
                            item(key = "filter_chip_arabic_subs", contentType = "filter_chip") {
                                FilterChip(
                                    selected = onlyArabicEmbeddedSubs,
                                    onClick = {
                                        viewModel.toggleArabicEmbeddedFilter(
                                            candidateStreams = baseFilteredStreams.ifEmpty { streams }
                                        )
                                    },
                                    leadingIcon = {
                                        if (onlyArabicEmbeddedSubs && batchArabicScanState.isScanning) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = EmeraldVerified
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Filled.Subtitles,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = if (isAr) {
                                                if (verifiedArabicCount > 0) "ترجمة عربية مدمجة ($verifiedArabicCount)" else "ترجمة عربية مدمجة"
                                            } else {
                                                if (verifiedArabicCount > 0) "Arabic Embedded ($verifiedArabicCount)" else "Arabic Embedded"
                                            }
                                        )
                                    },
                                    modifier = Modifier.testTag("filter_chip_arabic_subs")
                                )
                            }
                            if (viewModel.mediaType == "series" && !viewModel.seasonPackMode) {
                                item(key = "filter_chip_season_packs", contentType = "filter_chip") {
                                    FilterChip(
                                        selected = onlySeasonPacks,
                                        onClick = { viewModel.toggleOnlySeasonPacks() },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Filled.FolderZip,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = if (isAr) {
                                                    if (seasonPackCount > 0) "حزم كاملة ($seasonPackCount)" else "حزم كاملة"
                                                } else {
                                                    if (seasonPackCount > 0) "Full Packs ($seasonPackCount)" else "Full Packs"
                                                }
                                            )
                                        },
                                        modifier = Modifier.testTag("filter_chip_season_packs")
                                    )
                                }
                            }
                            item(key = "filter_chip_4k", contentType = "filter_chip") {
                                FilterChip(
                                    selected = selectedQuality == "4K",
                                    onClick = { viewModel.toggleQuality("4K") },
                                    label = { Text("4K") },
                                    modifier = Modifier.testTag("filter_chip_4k")
                                )
                            }
                            item(key = "filter_chip_1080p", contentType = "filter_chip") {
                                FilterChip(
                                    selected = selectedQuality == "1080p",
                                    onClick = { viewModel.toggleQuality("1080p") },
                                    label = { Text("1080p") },
                                    modifier = Modifier.testTag("filter_chip_1080p")
                                )
                            }
                            item(key = "filter_chip_720p", contentType = "filter_chip") {
                                FilterChip(
                                    selected = selectedQuality == "720p",
                                    onClick = { viewModel.toggleQuality("720p") },
                                    label = { Text("720p") },
                                    modifier = Modifier.testTag("filter_chip_720p")
                                )
                            }
                            item(key = "filter_chip_hevc", contentType = "filter_chip") {
                                FilterChip(
                                    selected = selectedCodec == "HEVC",
                                    onClick = { viewModel.toggleCodec("HEVC") },
                                    label = { Text("HEVC / x265") },
                                    modifier = Modifier.testTag("filter_chip_hevc")
                                )
                            }
                            item(key = "filter_chip_h264", contentType = "filter_chip") {
                                FilterChip(
                                    selected = selectedCodec == "H.264",
                                    onClick = { viewModel.toggleCodec("H.264") },
                                    label = { Text("H.264 / x264") },
                                    modifier = Modifier.testTag("filter_chip_h264")
                                )
                            }
                            item(key = "filter_chip_sdr", contentType = "filter_chip") {
                                FilterChip(
                                    selected = selectedRange == "SDR",
                                    onClick = { viewModel.toggleRange("SDR") },
                                    label = { Text("SDR") },
                                    modifier = Modifier.testTag("filter_chip_sdr")
                                )
                            }
                            item(key = "filter_chip_hdr", contentType = "filter_chip") {
                                FilterChip(
                                    selected = selectedRange == "HDR/DV",
                                    onClick = { viewModel.toggleRange("HDR/DV") },
                                    label = { Text("HDR / DV") },
                                    modifier = Modifier.testTag("filter_chip_hdr")
                                )
                            }
                            item(key = "filter_chip_debrid", contentType = "filter_chip") {
                                FilterChip(
                                    selected = onlyDebrid,
                                    onClick = { viewModel.toggleOnlyDebrid() },
                                    label = { Text("Debrid ⚡") },
                                    modifier = Modifier.testTag("filter_chip_debrid")
                                )
                            }
                        }

                        // Sort & Addon Chips Row
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            item(key = "sort_icon", contentType = "sort_icon") {
                                Icon(
                                    imageVector = Icons.Filled.Sort,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            item(key = "sort_modes_row", contentType = "sort_modes") {
                                val sortLabels = listOf(
                                    StreamsSortMode.SEEDERS to (if (isAr) "الأكثر سيدرز" else "Seeders"),
                                    StreamsSortMode.FASTEST to (if (isAr) "الأسرع ⚡" else "Fastest ⚡"),
                                    StreamsSortMode.QUALITY to (if (isAr) "الأعلى جودة" else "Quality"),
                                    StreamsSortMode.SMALLEST to (if (isAr) "الأصغر حجماً" else "Smallest"),
                                    StreamsSortMode.LARGEST to (if (isAr) "الأكبر حجماً" else "Largest")
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    sortLabels.forEach { (mode, label) ->
                                        FilterChip(
                                            selected = sortMode == mode,
                                            onClick = {
                                                if (mode == StreamsSortMode.FASTEST && speedResults.isEmpty() && streams.isNotEmpty()) {
                                                    viewModel.startBatchSpeedTest(filteredStreams.ifEmpty { streams })
                                                } else {
                                                    viewModel.setSortMode(mode)
                                                }
                                            },
                                            label = { Text(label, style = MaterialTheme.typography.labelMedium) }
                                        )
                                    }
                                }
                            }
                            if (availableAddons.size > 1) {
                                items(
                                    items = availableAddons,
                                    key = { addonName -> "addon_$addonName" },
                                    contentType = { "addon_chip" }
                                ) { addonName ->
                                    FilterChip(
                                        selected = selectedAddon == addonName,
                                        onClick = { viewModel.toggleAddon(addonName) },
                                        label = { Text(addonName, style = MaterialTheme.typography.labelMedium) }
                                    )
                                }
                            }
                        }

                        if (hasActiveFilters) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    onClick = { viewModel.resetFilters() },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text(
                                        text = if (isAr) "إعادة ضبط الفلاتر" else "Reset filters",
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Main Unified Scrollable Content Area (Full viewport height for Stream Cards!)
            when {
                isLoading && streams.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                            Text(
                                text = if (viewModel.seasonPackMode) {
                                    if (isAr) "جاري البحث عن حزم الموسم الكامل..." else "Discovering full season packs..."
                                } else {
                                    strings.queryingStreams
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                streams.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(1.dp, GlassBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = if (viewModel.seasonPackMode) Icons.Filled.FolderZip else Icons.Filled.Extension,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(38.dp)
                                )
                                Text(
                                    text = if (viewModel.seasonPackMode) {
                                        if (isAr) "لم يتم العثور على حزم موسم كامل لهذا الموسم" else "No full season packs found"
                                    } else {
                                        strings.noStreamingAddonsTitle
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = if (viewModel.seasonPackMode) {
                                        if (isAr) "قد يكون الموسم لا يزال يُعرض أسبوعياً. يمكنك الرجوع وفتح مصادر كل حلقة على حدة."
                                        else "This season may still be airing. You can still browse each episode's individual streams."
                                    } else {
                                        strings.noStreamingAddonsDesc
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (!viewModel.seasonPackMode) {
                                    Button(
                                        onClick = onOpenAddons,
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text(strings.configureStremioAddons)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = onBack,
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text(if (isAr) "العودة لقائمة الحلقات" else "Back to Episodes")
                                    }
                                }
                            }
                        }
                    }
                }

                filteredStreams.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (onlyArabicEmbeddedSubs) {
                            ArabicFilterEmptyStateCard(
                                scanState = batchArabicScanState,
                                totalStreamsCount = streams.size,
                                isAr = isAr,
                                onStopScan = { viewModel.cancelBatchArabicScan() },
                                onShowAllStreams = {
                                    viewModel.toggleArabicEmbeddedFilter(streams)
                                },
                                onRescanDeep = {
                                    viewModel.startBatchArabicSubtitleScan(
                                        candidateStreams = baseFilteredStreams.ifEmpty { streams },
                                        forceRefreshErrors = true
                                    )
                                }
                            )
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = if (isAr) "لا توجد روابط مطابقة للبحث أو الفلاتر" else "No streams match your filters",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                OutlinedButton(onClick = { viewModel.resetFilters() }) {
                                    Text(if (isAr) "عرض جميع الروابط (${streams.size})" else "Show all (${streams.size})")
                                }
                            }
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Optional inline toast banner
                        statusBanner?.let { banner ->
                            item(key = "status_banner", contentType = "status_banner") {
                                Surface(
                                    color = EmeraldContainer,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.5f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = banner,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = EmeraldVerified,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                    )
                                }
                            }
                        }

                        // Full Season Packs Mode Hero Banner
                        if (viewModel.seasonPackMode && viewModel.season != null) {
                            item(key = "season_pack_hero", contentType = "season_pack_hero") {
                                SeasonPackModeHeroBanner(
                                    seasonNumber = viewModel.season,
                                    packCount = streams.size,
                                    isAr = isAr
                                )
                            }
                        }

                        // Live progressive Arabic embedded subtitle scan progress strip
                        if (onlyArabicEmbeddedSubs || batchArabicScanState.isScanning) {
                            item(key = "batch_arabic_scan_progress", contentType = "progress_strip") {
                                BatchArabicScanProgressStrip(
                                    scanState = batchArabicScanState,
                                    visibleArabicCount = verifiedArabicCount,
                                    isAr = isAr,
                                    onStopScan = { viewModel.cancelBatchArabicScan() },
                                    onRescanDeep = {
                                        viewModel.startBatchArabicSubtitleScan(
                                            candidateStreams = baseFilteredStreams.ifEmpty { streams },
                                            forceRefreshErrors = true
                                        )
                                    },
                                    onDisableFilter = {
                                        if (onlyArabicEmbeddedSubs) {
                                            viewModel.toggleArabicEmbeddedFilter(streams)
                                        } else {
                                            viewModel.cancelBatchArabicScan()
                                        }
                                    }
                                )
                            }
                        }

                        // Non-blocking progressive multi-addon loading pill
                        if (isLoadingMoreSources && pendingAddonCount > 0) {
                            item(key = "progressive_sources_strip", contentType = "progress_strip") {
                                ProgressiveSourcesLoadingStrip(
                                    pendingAddonCount = pendingAddonCount,
                                    isAr = isAr
                                )
                            }
                        }

                        // Batch `.torrent` acquisition live progress strip
                        if (batchTorrentFetchState.isRunning) {
                            item(key = "batch_torrent_fetch_progress", contentType = "progress_strip") {
                                BatchTorrentFetchProgressStrip(
                                    state = batchTorrentFetchState,
                                    isAr = isAr,
                                    onCancel = { viewModel.cancelBatchTorrentFileFetch() }
                                )
                            }
                        }

                        // Slim progress strip ONLY while user-triggered manual speed test is running
                        if (speedTestProgress.isRunning) {
                            item(key = "manual_speed_progress", contentType = "progress_strip") {
                                ManualSpeedProgressStrip(
                                    progress = speedTestProgress,
                                    isAr = isAr,
                                    onCancelTest = { viewModel.cancelBatchSpeedTest() }
                                )
                            }
                        }

                        // Compact Fastest Ready Spotlight ONLY when user manually ran the speed test
                        if (fastestWinner != null && !viewModel.seasonPackMode) {
                            val (bestStream, bestProbe) = fastestWinner
                            val bestAllowedByArabicFilter = !onlyArabicEmbeddedSubs ||
                                (subtitleProbeStates[bestStream.id] as? SubtitleProbeUiState.Loaded)?.tracks?.hasArabicSubtitle == true
                            if (bestAllowedByArabicFilter) {
                                item(key = "fastest_spotlight", contentType = "fastest_spotlight") {
                                    FastestReadySpotlightCard(
                                        stream = bestStream,
                                        probeResult = bestProbe,
                                        torrServeActive = torrServeWillBeUsed,
                                        isAr = isAr,
                                        onPlayNow = { playStreamAction(bestStream) },
                                        onDownloadNow = {
                                            requestDownload(viewModel.targetTitle) { target ->
                                                viewModel.enqueueStreamDownload(bestStream, target)
                                            }
                                        }
                                    )
                                }
                            }
                        }

                        // Pinned "Same Preferred Source" card (inside scroll so it never crowds out links!)
                        val match = preferredMatch
                        if (match != null && !viewModel.seasonPackMode) {
                            val (prefStream, reason) = match
                            val prefAllowedByArabicFilter = !onlyArabicEmbeddedSubs ||
                                (subtitleProbeStates[prefStream.id] as? SubtitleProbeUiState.Loaded)?.tracks?.hasArabicSubtitle == true
                            if (prefAllowedByArabicFilter) {
                                item(key = "preferred_source_hero", contentType = "preferred_source_hero") {
                                    val prefTorrentState = prefStream.resolvedInfoHash
                                        ?.let { torrentFileStates[it] }
                                        ?: TorrentFileUiState.Idle
                                    PreferredSourceHeroCard(
                                        stream = prefStream,
                                        matchReason = reason,
                                        isAr = isAr,
                                        subtitleProbeState = subtitleProbeStates[prefStream.id] ?: SubtitleProbeUiState.Idle,
                                        torrentFileState = prefTorrentState,
                                        onFetchTorrentFile = { force -> viewModel.fetchTorrentFileForStream(prefStream, forceRetry = force) },
                                        onCancelTorrentFetch = { viewModel.cancelTorrentFileFetch(prefStream.resolvedInfoHash) },
                                        onProbeSubtitles = { force -> viewModel.probeStreamSubtitles(prefStream, forceRefresh = force) },
                                        onCancelSubtitleProbe = { viewModel.cancelSubtitleProbe(prefStream.id) },
                                        onPlayNow = { playStreamAction(prefStream) },
                                        onDownload = {
                                            requestDownload(viewModel.targetTitle) { target ->
                                                viewModel.enqueueStreamDownload(prefStream, target)
                                            }
                                        },
                                        onInspectPack = if (!prefStream.infoHash.isNullOrBlank()) {
                                            { viewModel.inspectPack(prefStream) }
                                        } else null,
                                        onClearPin = { viewModel.clearPreferredSource() }
                                    )
                                }
                            }
                        }

                        // Compact count + active filter clear line
                        if (hasActiveFilters || speedResults.isNotEmpty()) {
                            item(key = "results_count_row", contentType = "results_count") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (isAr) {
                                            "عرض ${filteredStreams.size} من أصل ${streams.size} رابط"
                                        } else {
                                            "Showing ${filteredStreams.size} of ${streams.size} streams"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (hasActiveFilters) {
                                        TextButton(
                                            onClick = { viewModel.resetFilters() },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                        ) {
                                            Text(
                                                text = if (isAr) "مسح الفلاتر" else "Clear filters",
                                                style = MaterialTheme.typography.labelMedium
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Stream Cards
                        val uniqueFilteredStreams = filteredStreams.distinctBy { it.id }
                        items(
                            items = uniqueFilteredStreams,
                            key = { s -> "stream_${s.id}" },
                            contentType = { "stream_card" }
                        ) { stream ->
                            val isPinned = preferredSource != null && (
                                (!stream.infoHash.isNullOrBlank() && stream.infoHash.equals(preferredSource?.infoHash, ignoreCase = true)) ||
                                    (!stream.bingeGroup.isNullOrBlank() && stream.bingeGroup.equals(preferredSource?.bingeGroup, ignoreCase = true))
                                )

                            val speedProbe = speedResults[stream.id]
                            val subProbeState = subtitleProbeStates[stream.id] ?: SubtitleProbeUiState.Idle
                            val cardTorrentState = stream.resolvedInfoHash
                                ?.let { torrentFileStates[it] }
                                ?: TorrentFileUiState.Idle

                            EnhancedStreamCard(
                                stream = stream,
                                isAr = isAr,
                                isSeries = viewModel.mediaType == "series",
                                isSeasonPackMode = viewModel.seasonPackMode,
                                isPinnedPreferred = isPinned,
                                speedProbe = speedProbe,
                                subtitleProbeState = subProbeState,
                                torrentFileState = cardTorrentState,
                                onFetchTorrentFile = { force -> viewModel.fetchTorrentFileForStream(stream, forceRetry = force) },
                                onCancelTorrentFetch = { viewModel.cancelTorrentFileFetch(stream.resolvedInfoHash) },
                                onProbeSubtitles = { force -> viewModel.probeStreamSubtitles(stream, forceRefresh = force) },
                                onCancelSubtitleProbe = { viewModel.cancelSubtitleProbe(stream.id) },
                                onPlay = { playStreamAction(stream) },
                                onDownload = {
                                    requestDownload(viewModel.targetTitle) { target ->
                                        viewModel.enqueueStreamDownload(stream, target)
                                    }
                                },
                                onInspectPack = if (!stream.infoHash.isNullOrBlank()) {
                                    { viewModel.inspectPack(stream) }
                                } else null,
                                onPinPreferred = if (viewModel.mediaType == "series") {
                                    {
                                        if (isPinned) viewModel.clearPreferredSource()
                                        else viewModel.pinPreferredSource(stream)
                                    }
                                } else null,
                                onExternal = {
                                    ExternalPlayerHelper.launchExternalPlayer(context, stream.primaryUri, viewModel.targetTitle)
                                },
                                onCast = {
                                    ExternalPlayerHelper.shareOrCastStream(context, stream.primaryUri, viewModel.targetTitle)
                                }
                            )
                        }

                        item(key = "streams_bottom_spacer", contentType = "spacer") {
                            Spacer(modifier = Modifier.height(12.dp))
                        }
                    }
                }
            }
        }
    }

    // Season Pack Inspector Dialog (opened via "حلقات الحزمة" or "تصفح وتحميل الحلقات")
    when (val packState = packInspectorState) {
        is PackInspectorUiState.Hidden -> Unit
        is PackInspectorUiState.Loading -> {
            SeasonPackInspectorDialog(
                packTitle = packState.stream.filename ?: packState.stream.title.lineSequence().firstOrNull() ?: viewModel.mediaTitle,
                subtitleInfo = packState.stream.addonName,
                isLoading = true,
                errorMessage = null,
                files = emptyList(),
                activeFileIdx = packState.stream.fileIdx,
                activeSeason = viewModel.season,
                activeEpisode = viewModel.episode,
                onSelectFile = {},
                onDismiss = { viewModel.dismissPackInspector() }
            )
        }
        is PackInspectorUiState.Error -> {
            SeasonPackInspectorDialog(
                packTitle = packState.stream.filename ?: packState.stream.title.lineSequence().firstOrNull() ?: viewModel.mediaTitle,
                subtitleInfo = packState.stream.addonName,
                isLoading = false,
                errorMessage = packState.message,
                files = emptyList(),
                activeFileIdx = packState.stream.fileIdx,
                activeSeason = viewModel.season,
                activeEpisode = viewModel.episode,
                onSelectFile = {},
                onRetry = { viewModel.inspectPack(packState.stream, forceRefresh = true) },
                onDismiss = { viewModel.dismissPackInspector() }
            )
        }
        is PackInspectorUiState.Loaded -> {
            SeasonPackInspectorDialog(
                packTitle = packState.stream.filename ?: packState.stream.title.lineSequence().firstOrNull() ?: viewModel.mediaTitle,
                subtitleInfo = listOfNotNull(
                    packState.stream.addonName,
                    packState.stream.qualityBadge.takeIf { it.isNotBlank() },
                    packState.stream.codecTag
                ).joinToString(" • "),
                isLoading = false,
                errorMessage = null,
                files = packState.files,
                activeFileIdx = packState.stream.fileIdx,
                activeSeason = viewModel.season,
                activeEpisode = viewModel.episode,
                mediaDownloads = mediaDownloads,
                currentPackInfoHash = packState.stream.infoHash,
                onSelectFile = { packFile ->
                    viewModel.recordPlayedStream(packState.stream)
                    viewModel.dismissPackInspector()
                    onPlaySession(viewModel.buildSessionForPackFile(packState.stream, packFile))
                },
                onDownloadFile = { packFile ->
                    requestDownload(packFile.fileName) { target ->
                        viewModel.enqueuePackFileDownload(packState.stream, packFile, target)
                    }
                },
                onDownloadBatch = { selectedFiles ->
                    requestDownload("${viewModel.mediaTitle} (${selectedFiles.size})") { target ->
                        viewModel.enqueuePackBatchDownload(packState.stream, selectedFiles, target)
                        viewModel.dismissPackInspector()
                    }
                },
                onRetry = { viewModel.inspectPack(packState.stream, forceRefresh = true) },
                onDismiss = { viewModel.dismissPackInspector() }
            )
        }
    }

    val activeDownloadDispatch = pendingDownloadDispatch
    if (activeDownloadDispatch != null) {
        DownloadDestinationSheet(
            titleLabel = pendingDownloadLabel,
            routerSummary = routerDestination,
            isArabic = isAr,
            onSelectTarget = { target ->
                pendingDownloadDispatch = null
                activeDownloadDispatch(target)
            },
            onDismiss = { pendingDownloadDispatch = null }
        )
    }
}

@Composable
private fun PreferredSourceHeroCard(
    stream: ResolvedStream,
    matchReason: String,
    isAr: Boolean,
    subtitleProbeState: SubtitleProbeUiState,
    torrentFileState: TorrentFileUiState,
    onFetchTorrentFile: (forceRetry: Boolean) -> Unit,
    onCancelTorrentFetch: () -> Unit,
    onProbeSubtitles: (forceRefresh: Boolean) -> Unit,
    onCancelSubtitleProbe: () -> Unit,
    onPlayNow: () -> Unit,
    onDownload: () -> Unit,
    onInspectPack: (() -> Unit)?,
    onClearPin: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("preferred_source_hero_card"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.3.dp, GoldRating.copy(alpha = 0.78f)),
        tonalElevation = 3.dp
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Star,
                        contentDescription = null,
                        tint = GoldRating,
                        modifier = Modifier.size(17.dp)
                    )
                    Text(
                        text = if (isAr) "المصدر المفضّل" else "Preferred Source",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = GoldRating
                    )
                    BadgePill(
                        text = stream.qualityBadge,
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                    stream.codecTag?.let {
                        BadgePill(
                            text = it,
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                IconButton(
                    onClick = onClearPin,
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = if (isAr) "إلغاء المصدر المفضّل" else "Unpin source",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = matchReason,
                    style = MaterialTheme.typography.labelSmall,
                    color = EmeraldVerified,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!stream.resolvedInfoHash.isNullOrBlank()) {
                        TorrentFileTriggerChip(
                            streamId = "pref_${stream.id}",
                            state = torrentFileState,
                            isAr = isAr,
                            onFetchClick = onFetchTorrentFile,
                            onCancelClick = onCancelTorrentFetch
                        )
                    }
                    if (canProbeEmbeddedSubtitles(stream)) {
                        SubtitleProbeTriggerChip(
                            streamId = "pref_${stream.id}",
                            probeState = subtitleProbeState,
                            isAr = isAr,
                            onProbeClick = {
                                val isErr = subtitleProbeState is SubtitleProbeUiState.Error
                                onProbeSubtitles(isErr)
                            },
                            onCancelClick = onCancelSubtitleProbe
                        )
                    }
                }
            }

            Text(
                text = stream.filename?.takeIf { it.isNotBlank() } ?: stream.title.lineSequence().firstOrNull().orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            SubtitleProbeResultStrip(
                streamId = "pref_${stream.id}",
                probeState = subtitleProbeState,
                isAr = isAr,
                onRetry = { onProbeSubtitles(true) },
                onCancel = onCancelSubtitleProbe
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onPlayNow,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = GoldRating,
                        contentColor = Color.Black
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .testTag("play_preferred_source_button")
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isAr) "تشغيل فوري" else "Play Now",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                    )
                }
                if (onInspectPack != null) {
                    OutlinedButton(
                        onClick = onInspectPack,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.65f)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(42.dp)
                            .testTag("inspect_preferred_pack_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.FolderZip,
                            contentDescription = null,
                            tint = CyanAccent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isAr) "حلقات الحزمة" else "Pack Files",
                            style = MaterialTheme.typography.labelMedium,
                            color = CyanAccent
                        )
                    }
                }
                IconButton(
                    onClick = onDownload,
                    modifier = Modifier
                        .size(42.dp)
                        .testTag("download_preferred_source_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = if (isAr) "تنزيل" else "Download",
                        tint = EmeraldVerified,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EnhancedStreamCard(
    stream: ResolvedStream,
    isAr: Boolean,
    isSeries: Boolean,
    isSeasonPackMode: Boolean,
    isPinnedPreferred: Boolean,
    speedProbe: StreamSpeedProbeResult?,
    subtitleProbeState: SubtitleProbeUiState,
    torrentFileState: TorrentFileUiState,
    onFetchTorrentFile: (forceRetry: Boolean) -> Unit,
    onCancelTorrentFetch: () -> Unit,
    onProbeSubtitles: (forceRefresh: Boolean) -> Unit,
    onCancelSubtitleProbe: () -> Unit,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onInspectPack: (() -> Unit)?,
    onPinPreferred: (() -> Unit)?,
    onExternal: () -> Unit,
    onCast: () -> Unit
) {
    val primaryClick = if (isSeasonPackMode && onInspectPack != null) onInspectPack else onPlay
    val isTorrentFileReady = torrentFileState is TorrentFileUiState.Ready

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = primaryClick)
            .testTag("stream_card_${stream.id}"),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = if (isPinnedPreferred || stream.isVerifiedSeasonPack || isTorrentFileReady) 1.3.dp else 1.dp,
            color = when {
                isPinnedPreferred -> GoldRating.copy(alpha = 0.8f)
                isTorrentFileReady -> EmeraldVerified.copy(alpha = 0.72f)
                stream.isVerifiedSeasonPack -> CyanAccent.copy(alpha = 0.72f)
                stream.isDebridCached -> EmeraldVerified.copy(alpha = 0.5f)
                else -> GlassBorder
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(13.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Badges + Pin Star
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BadgePill(
                        text = stream.qualityBadge,
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                    if (isTorrentFileReady) {
                        val readyRec = (torrentFileState as TorrentFileUiState.Ready).record
                        val readyBadge = if (readyRec.videoFileCount >= 2) {
                            if (isAr) "⚡ .torrent جاهز (${readyRec.videoFileCount})" else "⚡ .torrent Ready (${readyRec.videoFileCount})"
                        } else {
                            if (isAr) "⚡ .torrent جاهز" else "⚡ .torrent Ready"
                        }
                        BadgePill(
                            text = readyBadge,
                            containerColor = EmeraldContainer,
                            contentColor = EmeraldVerified
                        )
                    }
                    if (stream.isVerifiedSeasonPack || stream.isSeasonPack) {
                        val packLabel = when {
                            stream.isVerifiedSeasonPack && stream.packEpisodeCountHint != null ->
                                if (isAr) "📦 موسم كامل (${stream.packEpisodeCountHint})" else "📦 Full Pack (${stream.packEpisodeCountHint})"
                            stream.isVerifiedSeasonPack ->
                                if (isAr) "📦 موسم كامل" else "📦 Full Season"
                            else ->
                                if (isAr) "📦 حزمة موسم" else "📦 Season Pack"
                        }
                        BadgePill(
                            text = packLabel,
                            containerColor = CyanAccent.copy(alpha = 0.18f),
                            contentColor = CyanAccent
                        )
                    }
                    stream.codecTag?.let { codec ->
                        BadgePill(
                            text = codec,
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.secondary
                        )
                    }
                    stream.dynamicRangeTag?.let { range ->
                        BadgePill(
                            text = range,
                            containerColor = if (range == "SDR") {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            } else {
                                GoldRating.copy(alpha = 0.2f)
                            },
                            contentColor = if (range == "SDR") {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                GoldRating
                            }
                        )
                    }
                    stream.audioTag?.let { audio ->
                        BadgePill(
                            text = audio,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = CyanAccent
                        )
                    }
                    if (stream.isDebridCached) {
                        BadgePill(
                            text = if (isAr) "⚡ فوري" else "⚡ Cached",
                            containerColor = EmeraldContainer,
                            contentColor = EmeraldVerified
                        )
                    } else if (!stream.infoHash.isNullOrBlank()) {
                        BadgePill(
                            text = "P2P",
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    BadgePill(
                        text = stream.addonName,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (isSeries && onPinPreferred != null) {
                    IconButton(
                        onClick = onPinPreferred,
                        modifier = Modifier
                            .size(34.dp)
                            .testTag("pin_stream_star_${stream.id}")
                    ) {
                        Icon(
                            imageVector = if (isPinnedPreferred) Icons.Filled.Star else Icons.Filled.StarBorder,
                            contentDescription = if (isAr) "تثبيت كمصدر مفضّل" else "Pin preferred source",
                            tint = if (isPinnedPreferred) GoldRating else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // Live Speed Pill (ONLY shown when user manually ran Speed Check)
            if (speedProbe != null) {
                SpeedProbeBadgePill(
                    result = speedProbe,
                    isAr = isAr
                )
            }

            // Title / Release info
            Text(
                text = stream.title,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )

            // Stats Row (Seeders + Size + Release Group) + Utility Chips (.torrent & Embedded Subtitles)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val effectiveSeeds = speedProbe?.liveSeeders ?: stream.seeders
                    if (effectiveSeeds > 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.People,
                                contentDescription = null,
                                tint = EmeraldVerified,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "$effectiveSeeds",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = EmeraldVerified
                            )
                        }
                    }
                    stream.fileSizeLabel?.takeIf { it.isNotBlank() }?.let { size ->
                        Text(
                            text = size,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    stream.releaseGroup?.takeIf { it.isNotBlank() }?.let { grp ->
                        Text(
                            text = "• $grp",
                            style = MaterialTheme.typography.labelSmall,
                            color = CyanAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!stream.resolvedInfoHash.isNullOrBlank()) {
                        TorrentFileTriggerChip(
                            streamId = stream.id,
                            state = torrentFileState,
                            isAr = isAr,
                            onFetchClick = onFetchTorrentFile,
                            onCancelClick = onCancelTorrentFetch
                        )
                    }
                    if (canProbeEmbeddedSubtitles(stream)) {
                        SubtitleProbeTriggerChip(
                            streamId = stream.id,
                            probeState = subtitleProbeState,
                            isAr = isAr,
                            onProbeClick = {
                                val isErr = subtitleProbeState is SubtitleProbeUiState.Error
                                onProbeSubtitles(isErr)
                            },
                            onCancelClick = onCancelSubtitleProbe
                        )
                    }
                }
            }

            // Expandable Isolated Embedded Subtitle Inspection Result Strip (0dp when Idle)
            SubtitleProbeResultStrip(
                streamId = stream.id,
                probeState = subtitleProbeState,
                isAr = isAr,
                onRetry = { onProbeSubtitles(true) },
                onCancel = onCancelSubtitleProbe
            )

            // Action Buttons Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isSeasonPackMode && onInspectPack != null) {
                    Button(
                        onClick = onInspectPack,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CyanAccent,
                            contentColor = Color.Black
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .testTag("browse_pack_primary_${stream.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.FolderZip,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (isAr) "تصفح وتحميل الحلقات" else "Browse & Download Episodes",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Button(
                        onClick = onPlay,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                    ) {
                        Icon(
                            imageVector = if (stream.isDebridCached) Icons.Filled.Bolt else Icons.Filled.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isAr) "تشغيل" else "Play",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    }

                    if (onInspectPack != null) {
                        OutlinedButton(
                            onClick = onInspectPack,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.55f)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier
                                .height(42.dp)
                                .testTag("inspect_pack_btn_${stream.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.FolderZip,
                                contentDescription = null,
                                tint = CyanAccent,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (isAr) "حلقات الحزمة" else "Pack",
                                style = MaterialTheme.typography.labelMedium,
                                color = CyanAccent
                            )
                        }
                    }
                }

                if (!isSeasonPackMode) {
                    IconButton(
                        onClick = onDownload,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("download_stream_btn_${stream.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = if (isAr) "تنزيل للمشاهدة بدون إنترنت" else "Download for offline",
                            tint = EmeraldVerified,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                }

                IconButton(
                    onClick = onExternal,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.OpenInNew,
                        contentDescription = if (isAr) "مشغل خارجي" else "External Player",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(19.dp)
                    )
                }

                IconButton(
                    onClick = onCast,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Cast,
                        contentDescription = if (isAr) "بث أو مشاركة" else "Cast/Share",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}

private fun canProbeEmbeddedSubtitles(stream: ResolvedStream): Boolean {
    if (stream.isWebEmbed || stream.isUncachedDebridDownload) return false
    val hasDirectHttp = !stream.url.isNullOrBlank() &&
        (stream.url.startsWith("http://", ignoreCase = true) || stream.url.startsWith("https://", ignoreCase = true))
    return hasDirectHttp || !stream.resolvedInfoHash.isNullOrBlank()
}

private fun streamsQualityRank(badge: String): Int = when (badge.uppercase()) {
    "4K" -> 5
    "1080P" -> 4
    "720P" -> 3
    "HD" -> 2
    "480P" -> 1
    else -> 0
}
