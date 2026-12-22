package com.streamer.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.EpisodeReleaseCardItem
import com.streamer.android.data.model.LibraryUpdateFilter
import com.streamer.android.data.model.MediaItem
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.components.ContinueWatchingCard
import com.streamer.android.ui.components.EpisodeReleaseUpdateCard
import com.streamer.android.ui.components.HeroBannerSection
import com.streamer.android.ui.components.MediaPosterCard
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GlassOverlay
import com.streamer.android.ui.viewmodel.HomeCatalogUiState
import com.streamer.android.ui.viewmodel.HomeViewModel

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onMediaClick: (MediaItem) -> Unit,
    onResumeHistory: (WatchHistoryEntity) -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenAddons: () -> Unit,
    onOpenAnimeReleases: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val continueItems by viewModel.continueWatchingItems.collectAsStateWithLifecycle()
    val installedAddons by viewModel.installedAddons.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()

    val todayAnimeSchedule by viewModel.todayAnimeSchedule.collectAsStateWithLifecycle()
    val todayAnimeEpisodes = todayAnimeSchedule.airedToday
    val isLoadingTodayAnime by viewModel.isLoadingTodayAnime.collectAsStateWithLifecycle()
    val libraryUpdates by viewModel.libraryUpdates.collectAsStateWithLifecycle()
    val isLoadingLibraryUpdates by viewModel.isLoadingLibraryUpdates.collectAsStateWithLifecycle()
    val libraryFilter by viewModel.libraryUpdateFilter.collectAsStateWithLifecycle()
    val librarySeriesCount by viewModel.librarySeriesCount.collectAsStateWithLifecycle()

    var librarySectionExpanded by rememberSaveable { mutableStateOf(true) }
    var todayAnimeSectionExpanded by rememberSaveable { mutableStateOf(true) }

    val filteredLibraryUpdates = remember(libraryUpdates, libraryFilter) {
        when (libraryFilter) {
            LibraryUpdateFilter.ALL -> libraryUpdates
            LibraryUpdateFilter.SERIES -> libraryUpdates.filter { !it.isAnime }
            LibraryUpdateFilter.ANIME -> libraryUpdates.filter { it.isAnime }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("home_screen"),
        contentPadding = PaddingValues(bottom = 28.dp)
    ) {
        item(key = "home_hero", contentType = "hero") {
            val successState = uiState as? HomeCatalogUiState.Success
            Box {
                HeroBannerSection(
                    featured = successState?.featured,
                    featuredItems = successState?.featuredItems.orEmpty(),
                    onPlayClick = onMediaClick,
                    onDetailsClick = onMediaClick
                )

                // Floating frosted glass cinema top bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = GlassOverlay,
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, GlassBorder)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                            Text(
                                text = strings.brandName,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                                color = Color.White
                            )
                            BadgePill(
                                text = strings.addonsCountBadge(installedAddons.count { it.isEnabled }),
                                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            color = GlassOverlay,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, GlassBorder)
                        ) {
                            IconButton(
                                onClick = onOpenAddons,
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("home_addons_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Extension,
                                    contentDescription = strings.stremioAddonsBtn,
                                    tint = Color.White
                                )
                            }
                        }

                        Surface(
                            color = GlassOverlay,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, GlassBorder)
                        ) {
                            IconButton(
                                onClick = { viewModel.loadHome(isUserRefresh = true) },
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("home_refresh_button")
                            ) {
                                if (isRefreshing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.Refresh,
                                        contentDescription = strings.retry,
                                        tint = Color.White
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 1) Continue Watching
        if (continueItems.isNotEmpty()) {
            item(key = "home_continue_watching", contentType = "continue_watching") {
                val uniqueContinueItems = remember(continueItems) { continueItems.distinctBy { it.key } }
                Spacer(modifier = Modifier.height(22.dp))
                SectionHeader(title = strings.continueWatching, subtitle = strings.continueWatchingSub)
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(
                        items = uniqueContinueItems,
                        key = { it.key },
                        contentType = { "continue_card" }
                    ) { item ->
                        val previewEntry = item.toWatchHistoryPreview()
                        ContinueWatchingCard(
                            entry = previewEntry,
                            isOfflineDownload = item.isOfflineDownload,
                            onClick = {
                                val offlineDl = item.offlineDownload
                                if (offlineDl != null) {
                                    viewModel.prepareOfflineResume(offlineDl) {
                                        onOpenPlayer()
                                    }
                                } else {
                                    onResumeHistory(previewEntry)
                                }
                            },
                            onOpenDetails = {
                                onMediaClick(
                                    MediaItem(
                                        id = item.mediaId,
                                        type = item.type,
                                        title = item.title,
                                        posterUrl = item.posterUrl,
                                        backgroundUrl = null,
                                        year = null,
                                        rating = null,
                                        description = null
                                    )
                                )
                            },
                            onRemove = { viewModel.removeFromContinueWatching(item) }
                        )
                    }
                }
            }
        }

        // 2) Collapsible Library New Episodes Section (Only Unwatched New Episodes of Followed Series & Anime)
        item(key = "home_library_updates", contentType = "library_updates") {
            Spacer(modifier = Modifier.height(18.dp))
            CollapsibleLibraryNewEpisodesSection(
                isArabic = isAr,
                expanded = librarySectionExpanded,
                onToggleExpanded = { librarySectionExpanded = !librarySectionExpanded },
                updates = filteredLibraryUpdates,
                totalUpdatesCount = libraryUpdates.size,
                librarySeriesCount = librarySeriesCount,
                isLoading = isLoadingLibraryUpdates,
                selectedFilter = libraryFilter,
                onSelectFilter = viewModel::setLibraryUpdateFilter,
                onRefresh = viewModel::refreshLibraryUpdates,
                onEpisodeCardClick = { card -> onMediaClick(card.toMediaItem()) }
            )
        }

        // 3) Collapsible Last 24h Anime Episodes Section + "View More" -> 60-day searchable release archive
        item(key = "home_today_anime", contentType = "today_anime") {
            Spacer(modifier = Modifier.height(18.dp))
            CollapsibleTodayAnimeSection(
                isArabic = isAr,
                expanded = todayAnimeSectionExpanded,
                onToggleExpanded = { todayAnimeSectionExpanded = !todayAnimeSectionExpanded },
                episodes = todayAnimeEpisodes,
                isLoading = isLoadingTodayAnime,
                onRefresh = viewModel::refreshTodayAnime,
                onViewMore = onOpenAnimeReleases,
                onEpisodeCardClick = { card -> onMediaClick(card.toMediaItem()) }
            )
        }

        when (val state = uiState) {
            is HomeCatalogUiState.Loading -> {
                item(key = "home_loading", contentType = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                            Text(
                                text = strings.loadingCatalogs,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            is HomeCatalogUiState.Error -> {
                item(key = "home_error", contentType = "error") {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.large,
                        border = BorderStroke(1.dp, GlassBorder)
                    ) {
                        Column(
                            modifier = Modifier.padding(22.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(36.dp)
                            )
                            Text(
                                text = if (strings.isArabic) strings.catalogLoadError else state.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(
                                    onClick = { viewModel.loadHome() },
                                    modifier = Modifier.testTag("home_retry_button")
                                ) {
                                    Text(strings.retry)
                                }
                                OutlinedButton(onClick = onOpenAddons) {
                                    Text(strings.stremioAddonsBtn)
                                }
                            }
                        }
                    }
                }
            }

            is HomeCatalogUiState.Success -> {
                val uniqueSections = state.sections.distinctBy { "${it.addonName}:${it.type}:${it.id}" }
                items(
                    items = uniqueSections,
                    key = { section -> "sec_${section.addonName}_${section.type}_${section.id}" },
                    contentType = { "catalog_section" }
                ) { section ->
                    Spacer(modifier = Modifier.height(24.dp))
                    val localizedTitle = if (strings.isArabic) {
                        when {
                            section.title.contains("Popular", true) && section.type == "movie" -> "أفلام شائعة"
                            section.title.contains("Popular", true) && section.type == "series" -> "مسلسلات شائعة"
                            section.title.contains("Trending", true) && section.type == "movie" -> "أفلام رائجة الآن"
                            section.title.contains("Trending", true) && section.type == "series" -> "مسلسلات رائجة الآن"
                            section.title.contains("Featured", true) && section.type == "movie" -> "أفلام مميزة"
                            section.title.contains("Featured", true) && section.type == "series" -> "مسلسلات مميزة"
                            else -> section.title
                        }
                    } else section.title
                    SectionHeader(
                        title = localizedTitle,
                        subtitle = section.addonName
                    )
                    val uniqueItems = remember(section.items) {
                        section.items.distinctBy { "${it.sourceAddonUrl}:${it.type}:${it.id}" }
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(
                            items = uniqueItems,
                            key = { item -> "home_${section.addonName}_${section.id}_${item.sourceAddonUrl}_${item.type}_${item.id}" },
                            contentType = { "poster_card" }
                        ) { item ->
                            MediaPosterCard(
                                item = item,
                                onClick = { onMediaClick(item) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsibleSectionBar(
    title: String,
    accentColor: Color,
    countBadge: String?,
    expanded: Boolean,
    isLoading: Boolean,
    showRefresh: Boolean,
    onToggleExpanded: () -> Unit,
    onRefresh: () -> Unit,
    toggleTestTag: String,
    refreshTestTag: String,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    actionTestTag: String = ""
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "section_chevron_rotation"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggleExpanded)
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag(toggleTestTag),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(accentColor)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1
            )
            if (!countBadge.isNullOrBlank()) {
                Surface(
                    color = accentColor.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(0.5.dp, accentColor.copy(alpha = 0.40f))
                ) {
                    Text(
                        text = countBadge,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = accentColor,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (!actionLabel.isNullOrBlank() && onActionClick != null) {
                Surface(
                    onClick = onActionClick,
                    color = accentColor.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f)),
                    modifier = if (actionTestTag.isNotBlank()) Modifier.testTag(actionTestTag) else Modifier
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
            if (showRefresh) {
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier
                        .size(40.dp)
                        .testTag(refreshTestTag)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = accentColor
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Refresh",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(20.dp)
                        .rotate(chevronRotation)
                )
            }
        }
    }
}

@Composable
private fun CollapsibleLibraryNewEpisodesSection(
    isArabic: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    updates: List<EpisodeReleaseCardItem>,
    totalUpdatesCount: Int,
    librarySeriesCount: Int,
    isLoading: Boolean,
    selectedFilter: LibraryUpdateFilter,
    onSelectFilter: (LibraryUpdateFilter) -> Unit,
    onRefresh: () -> Unit,
    onEpisodeCardClick: (EpisodeReleaseCardItem) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_library_updates_section"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CollapsibleSectionBar(
            title = if (isArabic) "جديد ما تتابعه" else "Your New Episodes",
            accentColor = EmeraldVerified,
            countBadge = if (totalUpdatesCount > 0) "$totalUpdatesCount" else null,
            expanded = expanded,
            isLoading = isLoading,
            showRefresh = librarySeriesCount > 0,
            onToggleExpanded = onToggleExpanded,
            onRefresh = onRefresh,
            toggleTestTag = "home_library_updates_toggle",
            refreshTestTag = "home_library_updates_refresh_button"
        )

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (totalUpdatesCount > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val filters = listOf(
                            LibraryUpdateFilter.ALL to (if (isArabic) "الكل ($totalUpdatesCount)" else "All ($totalUpdatesCount)"),
                            LibraryUpdateFilter.SERIES to (if (isArabic) "مسلسلات" else "Series"),
                            LibraryUpdateFilter.ANIME to (if (isArabic) "أنمي" else "Anime")
                        )
                        filters.forEach { (filter, label) ->
                            val active = selectedFilter == filter
                            Surface(
                                onClick = { onSelectFilter(filter) },
                                shape = RoundedCornerShape(10.dp),
                                color = if (active) EmeraldVerified.copy(alpha = 0.20f) else MaterialTheme.colorScheme.surfaceContainer,
                                border = BorderStroke(
                                    1.dp,
                                    if (active) EmeraldVerified.copy(alpha = 0.65f) else GlassBorder
                                ),
                                modifier = Modifier.testTag("library_updates_filter_${filter.name.lowercase()}")
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                                    ),
                                    color = if (active) EmeraldVerified else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }

                when {
                    librarySeriesCount == 0 -> {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                            border = BorderStroke(1.dp, GlassBorder)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Bookmarks,
                                    contentDescription = null,
                                    tint = EmeraldVerified,
                                    modifier = Modifier.size(22.dp)
                                )
                                Text(
                                    text = if (isArabic) {
                                        "أضف مسلسلاتك أو الأنمي إلى المكتبة لتظهر حلقاتها الجديدة غير المشاهدة هنا تلقائياً."
                                    } else {
                                        "Add series or anime to your Library to see unwatched new episodes here."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    isLoading && updates.isEmpty() -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = EmeraldVerified
                            )
                            Text(
                                text = if (isArabic) "جاري فحص الحلقات الجديدة في مكتبتك…" else "Checking your Library for new episodes…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    updates.isEmpty() -> {
                        Text(
                            text = if (isArabic) {
                                if (totalUpdatesCount == 0) "أنت مواكب لكل الحلقات النازلة في مكتبتك حالياً ✓"
                                else "لا توجد حلقات جديدة غير مشاهدة في هذا التصنيف."
                            } else {
                                if (totalUpdatesCount == 0) "You're all caught up on your Library ✓"
                                else "No unwatched episodes in this category."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                    }

                    else -> {
                        val uniqueUpdates = remember(updates) {
                            updates.distinctBy { "${it.sourceAddonUrl}:${it.mediaId}:${it.episodeCode}" }
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.testTag("home_library_updates_row")
                        ) {
                            items(
                                items = uniqueUpdates,
                                key = { ep -> "lib_ep_${ep.sourceAddonUrl}_${ep.mediaId}_${ep.episodeCode}" },
                                contentType = { "episode_release_card" }
                            ) { ep ->
                                EpisodeReleaseUpdateCard(
                                    item = ep,
                                    onClick = { onEpisodeCardClick(ep) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsibleTodayAnimeSection(
    isArabic: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    episodes: List<EpisodeReleaseCardItem>,
    isLoading: Boolean,
    onRefresh: () -> Unit,
    onViewMore: () -> Unit,
    onEpisodeCardClick: (EpisodeReleaseCardItem) -> Unit
) {
    val animePurple = Color(0xFFA855F7)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_today_anime_section"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CollapsibleSectionBar(
            title = if (isArabic) "حلقات الأنمي (24 ساعة)" else "Anime (Last 24h)",
            accentColor = animePurple,
            countBadge = if (episodes.isNotEmpty()) "${episodes.size}" else null,
            expanded = expanded,
            isLoading = isLoading,
            showRefresh = true,
            onToggleExpanded = onToggleExpanded,
            onRefresh = onRefresh,
            toggleTestTag = "home_today_anime_toggle",
            refreshTestTag = "home_today_anime_refresh_button",
            actionLabel = if (isArabic) "عرض المزيد" else "See More",
            onActionClick = onViewMore,
            actionTestTag = "home_anime_view_more_button"
        )

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            when {
                isLoading && episodes.isEmpty() -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = animePurple
                        )
                        Text(
                            text = if (isArabic) "جاري تحميل حلقات الأنمي لآخر 24 ساعة…" else "Loading anime episodes from the last 24h…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                episodes.isEmpty() -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (isArabic) {
                                "لا توجد حلقات أنمي جديدة خلال آخر 24 ساعة."
                            } else {
                                "No new anime episodes in the last 24 hours."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_today_anime_empty_text")
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = onViewMore,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, animePurple.copy(alpha = 0.5f)),
                            modifier = Modifier.testTag("home_anime_empty_view_more_button")
                        ) {
                            Text(
                                text = if (isArabic) "تصفح آخر شهرين" else "Browse 2 Months",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = Color.White
                            )
                        }
                    }
                }

                else -> {
                    val uniqueEpisodes = remember(episodes) {
                        episodes.distinctBy { "${it.sourceAddonUrl}:${it.mediaId}:${it.episode}" }
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.testTag("home_today_anime_row")
                    ) {
                        items(
                            items = uniqueEpisodes,
                            key = { ep -> "today_anime_${ep.sourceAddonUrl}_${ep.mediaId}_${ep.episode}" },
                            contentType = { "episode_release_card" }
                        ) { ep ->
                            EpisodeReleaseUpdateCard(
                                item = ep,
                                onClick = { onEpisodeCardClick(ep) }
                            )
                        }

                        // Trailing "View More (Up to 2 Months)" card at the end of the 24h carousel
                        item(key = "today_anime_view_more_card", contentType = "view_more_card") {
                            Surface(
                                onClick = onViewMore,
                                color = animePurple.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, animePurple.copy(alpha = 0.45f)),
                                modifier = Modifier
                                    .width(146.dp)
                                    .height(100.dp)
                                    .testTag("home_anime_view_more_card")
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.Center,
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = if (isArabic) "عرض المزيد" else "View More",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                                        color = Color.White
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = if (isArabic) "حتى آخر شهرين" else "Up to 2 months",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = animePurple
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

@Composable
private fun SectionHeader(
    title: String,
    subtitle: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.primary)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground
            )
        }
        if (!subtitle.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}
