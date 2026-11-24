package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Extension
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
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.ui.components.BadgePill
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
import kotlinx.coroutines.delay

/**
 * Independent full-screen Streams Page that lives on the Navigation Backstack.
 * Supports BOTH normal Episode/Movie Streams Mode AND dedicated Full Season Packs Mode,
 * plus one-tap Batch Speed & Connectivity Testing and real MKV/MP4 Embedded Subtitle Inspection.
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
    val streams by viewModel.streams.collectAsStateWithLifecycle()
    val subtitles by viewModel.subtitles.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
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
    val onlySeasonPacks by viewModel.onlySeasonPacks.collectAsStateWithLifecycle()
    val onlyArabicEmbedded by viewModel.onlyArabicEmbedded.collectAsStateWithLifecycle()
    val selectedAddon by viewModel.selectedAddon.collectAsStateWithLifecycle()
    val sortMode by viewModel.sortMode.collectAsStateWithLifecycle()

    val speedResults by viewModel.speedResults.collectAsStateWithLifecycle()
    val speedTestProgress by viewModel.speedTestProgress.collectAsStateWithLifecycle()
    val embeddedTracksMap by viewModel.embeddedTracksMap.collectAsStateWithLifecycle()
    val inspectingTrackIds by viewModel.inspectingTrackIds.collectAsStateWithLifecycle()
    val trackInspectErrors by viewModel.trackInspectErrors.collectAsStateWithLifecycle()

    var activeTracksDialogStream by remember { mutableStateOf<ResolvedStream?>(null) }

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

    val arabicEmbeddedCount = remember(streams, embeddedTracksMap) {
        streams.count { st ->
            embeddedTracksMap[st.id]?.hasFullArabicSubtitle == true ||
                st.hintedSubtitleLangs.any { it.contains("العربية") || it.equals("Arabic", true) }
        }
    }

    val filteredStreams by remember(
        streams,
        searchQuery,
        selectedQuality,
        selectedCodec,
        selectedRange,
        onlyDebrid,
        onlySeasonPacks,
        onlyArabicEmbedded,
        selectedAddon,
        sortMode,
        speedResults,
        embeddedTracksMap
    ) {
        derivedStateOf {
            val tokens = searchQuery.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
            val filtered = streams.filter { stream ->
                val verifiedTracks = embeddedTracksMap[stream.id]
                val extraSubSearch = verifiedTracks?.let { tracks ->
                    tracks.subtitleTracks.joinToString(" ") {
                        "${it.languageCode} ${it.languageNameAr} ${it.languageNameEn}"
                    }.lowercase()
                }.orEmpty()

                val matchesSearch = tokens.isEmpty() || tokens.all { token ->
                    stream.searchableText.contains(token) || extraSubSearch.contains(token)
                }
                val matchesQuality = selectedQuality == null ||
                    stream.qualityBadge.equals(selectedQuality, ignoreCase = true)
                val matchesCodec = selectedCodec == null ||
                    stream.codecTag?.equals(selectedCodec, ignoreCase = true) == true
                val matchesRange = when (selectedRange) {
                    null -> true
                    "SDR" -> stream.dynamicRangeTag.equals("SDR", ignoreCase = true)
                    "HDR/DV" -> stream.dynamicRangeTag in listOf("HDR", "HDR10", "HDR10+", "DV", "DV/HDR")
                    else -> true
                }
                val matchesDebrid = !onlyDebrid || stream.isDebridCached
                val matchesPack = !onlySeasonPacks || stream.isSeasonPack || stream.isVerifiedSeasonPack
                val matchesArabic = !onlyArabicEmbedded ||
                    verifiedTracks?.hasFullArabicSubtitle == true ||
                    stream.hintedSubtitleLangs.any { it.contains("العربية") || it.equals("Arabic", true) }
                val matchesAddon = selectedAddon == null || stream.addonName == selectedAddon

                matchesSearch && matchesQuality && matchesCodec && matchesRange &&
                    matchesDebrid && matchesPack && matchesArabic && matchesAddon
            }

            when (sortMode) {
                StreamsSortMode.FASTEST -> filtered.sortedWith(
                    compareByDescending<ResolvedStream> { speedResults[it.id] != null }
                        .thenByDescending { speedResults[it.id]?.topsisScore ?: -1.0 }
                        .thenByDescending { speedResults[it.id]?.isWarmReady == true }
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
                        .thenByDescending { speedResults[it.id]?.topsisScore ?: it.seeders.toDouble() }
                )
                StreamsSortMode.SMALLEST -> filtered.sortedBy {
                    it.sizeBytes.takeIf { s -> s > 0L } ?: Long.MAX_VALUE
                }
                StreamsSortMode.LARGEST -> filtered.sortedByDescending { it.sizeBytes }
            }
        }
    }

    val hasActiveFilters = searchQuery.isNotBlank() ||
        selectedQuality != null ||
        selectedCodec != null ||
        selectedRange != null ||
        onlyDebrid ||
        onlySeasonPacks ||
        onlyArabicEmbedded ||
        selectedAddon != null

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
                                    "${viewModel.mediaTitle} • ${streams.size} حزمة متاحة"
                                } else {
                                    "${viewModel.mediaTitle} • ${streams.size} packs"
                                }
                            } else if (isAr) {
                                "${streams.size} مصدر متاح • ${subtitles.size} ترجمة"
                            } else {
                                "${streams.size} streams • ${subtitles.size} subtitles"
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
                    if (subtitles.isNotEmpty() && !viewModel.seasonPackMode) {
                        Surface(
                            color = EmeraldContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.padding(end = 4.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Subtitles,
                                    contentDescription = null,
                                    tint = EmeraldVerified,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "${subtitles.size}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = EmeraldVerified
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = { viewModel.loadStreams() },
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
                .padding(horizontal = 16.dp)
        ) {
            // Toast-like inline status banner
            statusBanner?.let { banner ->
                Spacer(modifier = Modifier.height(6.dp))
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

            Spacer(modifier = Modifier.height(8.dp))

            // Full Season Packs Mode Hero Banner
            if (viewModel.seasonPackMode && viewModel.season != null) {
                SeasonPackModeHeroBanner(
                    seasonNumber = viewModel.season,
                    packCount = streams.size,
                    isAr = isAr
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            // ONE-TAP BATCH SPEED & SWARM HEALTH TESTER (works in BOTH Episode & Full Season Pack modes!)
            if (streams.isNotEmpty()) {
                BatchSpeedTestBar(
                    progress = speedTestProgress,
                    streamCount = filteredStreams.size.coerceAtLeast(streams.size),
                    probedCount = speedResults.size,
                    isAr = isAr,
                    onStartTest = {
                        val targets = if (filteredStreams.isNotEmpty()) filteredStreams else streams
                        viewModel.startBatchSpeedTest(targets)
                    },
                    onCancelTest = { viewModel.cancelBatchSpeedTest() }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            // PINNED "SAME PREFERRED SOURCE" SMART BANNER (for Series / Anime in episode mode)
            val match = preferredMatch
            if (match != null && !viewModel.seasonPackMode) {
                val (prefStream, reason) = match
                PreferredSourceHeroCard(
                    stream = prefStream,
                    matchReason = reason,
                    isAr = isAr,
                    onPlayNow = { playStreamAction(prefStream) },
                    onDownload = { viewModel.enqueueStreamDownload(prefStream) },
                    onInspectPack = if (!prefStream.infoHash.isNullOrBlank()) {
                        { viewModel.inspectPack(prefStream) }
                    } else null,
                    onClearPin = { viewModel.clearPreferredSource() }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            // LIVE STREAM SEARCH BAR
            OutlinedTextField(
                value = searchQuery,
                onValueChange = viewModel::setSearchQuery,
                placeholder = {
                    Text(
                        text = if (isAr) {
                            "ابحث في الروابط... HEVC، 1080p، عربي، حزمة..."
                        } else {
                            "Search streams... HEVC, 1080p, Arabic, Pack..."
                        },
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
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("streams_search_input")
            )

            Spacer(modifier = Modifier.height(6.dp))

            // QUICK FILTER CHIPS ROW (Arabic Embedded + Full Packs + Qualities)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                item {
                    FilterChip(
                        selected = onlyArabicEmbedded,
                        onClick = { viewModel.toggleOnlyArabicEmbedded() },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Subtitles,
                                contentDescription = null,
                                tint = if (onlyArabicEmbedded) EmeraldVerified else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        label = {
                            Text(
                                text = if (isAr) {
                                    if (arabicEmbeddedCount > 0) "عربي مدمج ($arabicEmbeddedCount)" else "عربي مدمج"
                                } else {
                                    if (arabicEmbeddedCount > 0) "Arabic Subs ($arabicEmbeddedCount)" else "Arabic Subs"
                                }
                            )
                        },
                        modifier = Modifier.testTag("filter_chip_arabic_embedded")
                    )
                }
                if (viewModel.mediaType == "series" && !viewModel.seasonPackMode) {
                    item {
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
                item {
                    FilterChip(
                        selected = selectedQuality == "4K",
                        onClick = { viewModel.toggleQuality("4K") },
                        label = { Text("4K") },
                        modifier = Modifier.testTag("filter_chip_4k")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedQuality == "1080p",
                        onClick = { viewModel.toggleQuality("1080p") },
                        label = { Text("1080p") },
                        modifier = Modifier.testTag("filter_chip_1080p")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedQuality == "720p",
                        onClick = { viewModel.toggleQuality("720p") },
                        label = { Text("720p") },
                        modifier = Modifier.testTag("filter_chip_720p")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedCodec == "HEVC",
                        onClick = { viewModel.toggleCodec("HEVC") },
                        label = { Text("HEVC / x265") },
                        modifier = Modifier.testTag("filter_chip_hevc")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedCodec == "H.264",
                        onClick = { viewModel.toggleCodec("H.264") },
                        label = { Text("H.264 / x264") },
                        modifier = Modifier.testTag("filter_chip_h264")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedRange == "SDR",
                        onClick = { viewModel.toggleRange("SDR") },
                        label = { Text("SDR") },
                        modifier = Modifier.testTag("filter_chip_sdr")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedRange == "HDR/DV",
                        onClick = { viewModel.toggleRange("HDR/DV") },
                        label = { Text("HDR / DV") },
                        modifier = Modifier.testTag("filter_chip_hdr")
                    )
                }
                item {
                    FilterChip(
                        selected = onlyDebrid,
                        onClick = { viewModel.toggleOnlyDebrid() },
                        label = { Text("Debrid ⚡") },
                        modifier = Modifier.testTag("filter_chip_debrid")
                    )
                }
            }

            // SORT & ADDON CHIPS ROW (with FASTEST ⚡ first!)
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                item {
                    Icon(
                        imageVector = Icons.Filled.Sort,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                item {
                    val sortLabels = listOf(
                        StreamsSortMode.FASTEST to (if (isAr) "الأسرع ⚡" else "Fastest ⚡"),
                        StreamsSortMode.SEEDERS to (if (isAr) "الأكثر سيدرز" else "Seeders"),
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
                    items(availableAddons) { addonName ->
                        FilterChip(
                            selected = selectedAddon == addonName,
                            onClick = { viewModel.toggleAddon(addonName) },
                            label = { Text(addonName, style = MaterialTheme.typography.labelMedium) }
                        )
                    }
                }
            }

            // Results Count + Clear Filters
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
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
                            text = if (isAr) "إعادة ضبط الفلاتر" else "Reset filters",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }

            // Main Streams List Area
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
                                    if (isAr) "جاري البحث عن حزم الموسم الكامل ومطابقتها عبر الإضافات..."
                                    else "Discovering full season packs across your addons..."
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
                            .weight(1f),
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
                                        if (isAr) "قد يكون الموسم لا يزال يُعرض أسبوعياً أو لم تصدر له حزمة تورنت مجمّعة بعد. يمكنك الرجوع وفتح مصادر كل حلقة على حدة."
                                        else "This season may still be airing or has no multi-episode packs yet. You can still browse each episode's individual streams."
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
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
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

                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentPadding = PaddingValues(bottom = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        itemsIndexed(
                            items = filteredStreams,
                            key = { idx, s -> "stream_${idx}_${s.id}" }
                        ) { _, stream ->
                            val isPinned = preferredSource != null && (
                                (!stream.infoHash.isNullOrBlank() && stream.infoHash.equals(preferredSource?.infoHash, ignoreCase = true)) ||
                                    (!stream.bingeGroup.isNullOrBlank() && stream.bingeGroup.equals(preferredSource?.bingeGroup, ignoreCase = true))
                                )

                            val speedProbe = speedResults[stream.id]
                            val verifiedTracks = embeddedTracksMap[stream.id]
                            val isInspectingTracks = stream.id in inspectingTrackIds
                            val inspectError = trackInspectErrors[stream.id]

                            EnhancedStreamCard(
                                stream = stream,
                                isAr = isAr,
                                isSeries = viewModel.mediaType == "series",
                                isSeasonPackMode = viewModel.seasonPackMode,
                                isPinnedPreferred = isPinned,
                                speedProbe = speedProbe,
                                verifiedTracks = verifiedTracks,
                                isInspectingTracks = isInspectingTracks,
                                trackInspectError = inspectError,
                                onPlay = { playStreamAction(stream) },
                                onDownload = { viewModel.enqueueStreamDownload(stream) },
                                onInspectPack = if (!stream.infoHash.isNullOrBlank()) {
                                    { viewModel.inspectPack(stream) }
                                } else null,
                                onInspectEmbeddedSubs = { viewModel.inspectEmbeddedTracks(stream) },
                                onOpenTracksDialog = { activeTracksDialogStream = stream },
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
                    }
                }
            }
        }
    }

    // Embedded Tracks Detail Modal
    activeTracksDialogStream?.let { stream ->
        val tracks = embeddedTracksMap[stream.id]
        if (tracks != null) {
            EmbeddedTracksDetailDialog(
                streamTitle = stream.filename ?: stream.title.lineSequence().firstOrNull() ?: viewModel.targetTitle,
                tracks = tracks,
                isAr = isAr,
                onRefresh = {
                    activeTracksDialogStream = null
                    viewModel.inspectEmbeddedTracks(stream, forceRefresh = true)
                },
                onDismiss = { activeTracksDialogStream = null }
            )
        }
    }

    // Season Pack Inspector Dialog (opened via "حلقات الحزمة" or "تصفح الحلقات")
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
                    viewModel.enqueuePackFileDownload(packState.stream, packFile)
                },
                onDownloadBatch = { selectedFiles ->
                    viewModel.enqueuePackBatchDownload(packState.stream, selectedFiles)
                    viewModel.dismissPackInspector()
                },
                onRetry = { viewModel.inspectPack(packState.stream, forceRefresh = true) },
                onDismiss = { viewModel.dismissPackInspector() }
            )
        }
    }
}

@Composable
private fun PreferredSourceHeroCard(
    stream: ResolvedStream,
    matchReason: String,
    isAr: Boolean,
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
        border = BorderStroke(1.5.dp, GoldRating.copy(alpha = 0.85f)),
        tonalElevation = 4.dp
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
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Star,
                        contentDescription = null,
                        tint = GoldRating,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (isAr) "نفس المصدر المفضّل" else "Same Preferred Source",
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

            Text(
                text = matchReason,
                style = MaterialTheme.typography.labelMedium,
                color = EmeraldVerified
            )

            Text(
                text = stream.filename?.takeIf { it.isNotBlank() } ?: stream.title.lineSequence().firstOrNull().orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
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
                        .height(40.dp)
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
                            .height(40.dp)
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
                        .size(40.dp)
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
    verifiedTracks: EmbeddedMediaTracks?,
    isInspectingTracks: Boolean,
    trackInspectError: String?,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onInspectPack: (() -> Unit)?,
    onInspectEmbeddedSubs: () -> Unit,
    onOpenTracksDialog: () -> Unit,
    onPinPreferred: (() -> Unit)?,
    onExternal: () -> Unit,
    onCast: () -> Unit
) {
    val primaryClick = if (isSeasonPackMode && onInspectPack != null) onInspectPack else onPlay

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = primaryClick)
            .testTag("stream_card_${stream.id}"),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = if (isPinnedPreferred || stream.isVerifiedSeasonPack) 1.4.dp else 1.dp,
            color = when {
                isPinnedPreferred -> GoldRating.copy(alpha = 0.8f)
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
                    if (stream.isVerifiedSeasonPack || stream.isSeasonPack) {
                        val packLabel = when {
                            stream.isVerifiedSeasonPack && stream.packEpisodeCountHint != null ->
                                if (isAr) "📦 موسم كامل ✓ (${stream.packEpisodeCountHint})" else "📦 Full Pack ✓ (${stream.packEpisodeCountHint})"
                            stream.isVerifiedSeasonPack ->
                                if (isAr) "📦 موسم كامل ✓" else "📦 Full Season ✓"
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

            // Live Speed & Connectivity Pill (shown when batch speed test has probed this source)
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
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )

            // Embedded Subtitles Strip (instant description hints + one-tap true MKV/MP4 header inspector!)
            EmbeddedSubtitlesStrip(
                stream = stream,
                verifiedTracks = verifiedTracks,
                isInspecting = isInspectingTracks,
                errorNote = trackInspectError,
                isAr = isAr,
                onInspectClick = onInspectEmbeddedSubs,
                onOpenDetailsDialog = onOpenTracksDialog
            )

            // Stats Row (Seeders + Size + Release Group)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant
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

            // Action Buttons Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isSeasonPackMode && onInspectPack != null) {
                    // In Full Season Packs mode, primary CTA opens the Pack Inspector to watch/download any or all episodes!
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
                            .height(40.dp)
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
                            .height(40.dp)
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
                                .height(40.dp)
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
                            .size(38.dp)
                            .testTag("download_stream_btn_${stream.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = if (isAr) "تنزيل للمشاهدة بدون إنترنت" else "Download for offline",
                            tint = EmeraldVerified,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                IconButton(
                    onClick = onExternal,
                    modifier = Modifier.size(38.dp)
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
                    modifier = Modifier.size(38.dp)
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

private fun streamsQualityRank(badge: String): Int = when (badge.uppercase()) {
    "4K" -> 5
    "1080P" -> 4
    "720P" -> 3
    "HD" -> 2
    "480P" -> 1
    else -> 0
}
