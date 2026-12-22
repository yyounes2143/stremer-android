package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streamer.android.data.model.DiscoverContentType
import com.streamer.android.data.model.MediaItem
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CinemaIndigoContainer
import com.streamer.android.ui.theme.CinemaSurface
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.viewmodel.DiscoverViewModel

private val QUICK_SEARCH_CHIPS_AR = listOf(
    "صراع العروش",
    "اختلال ضال",
    "لعبة الحبار",
    "هجوم العمالقة",
    "الفأر",
    "إنترستيلر",
    "Dune",
    "Solo Leveling"
)

private val QUICK_SEARCH_CHIPS_EN = listOf(
    "Game of Thrones",
    "Breaking Bad",
    "Squid Game",
    "Attack on Titan",
    "Interstellar",
    "Dune",
    "Solo Leveling",
    "Severance"
)

@Composable
fun DiscoverScreen(
    viewModel: DiscoverViewModel,
    onMediaClick: (MediaItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic
    val focusManager = LocalFocusManager.current

    val query by viewModel.query.collectAsStateWithLifecycle()
    val filterState by viewModel.filterState.collectAsStateWithLifecycle()
    val discoverItems by viewModel.discoverItems.collectAsStateWithLifecycle()
    val isDiscoverLoading by viewModel.isDiscoverLoading.collectAsStateWithLifecycle()
    val isDiscoverLoadingMore by viewModel.isDiscoverLoadingMore.collectAsStateWithLifecycle()
    val discoverHasMore by viewModel.discoverHasMore.collectAsStateWithLifecycle()
    val discoverError by viewModel.discoverError.collectAsStateWithLifecycle()
    val discoverSourceBadge by viewModel.discoverSourceBadge.collectAsStateWithLifecycle()

    val searchResults by viewModel.searchResults.collectAsStateWithLifecycle()
    val isSearching by viewModel.isSearching.collectAsStateWithLifecycle()
    val isSearchRefining by viewModel.isSearchRefining.collectAsStateWithLifecycle()
    val searchError by viewModel.searchError.collectAsStateWithLifecycle()
    val resolvedArabicQueries by viewModel.resolvedArabicQueries.collectAsStateWithLifecycle()

    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val showSuggestions by viewModel.showSuggestions.collectAsStateWithLifecycle()
    val recentSearches by viewModel.recentSearches.collectAsStateWithLifecycle()

    val isSearchMode = query.isNotBlank()
    val gridState = rememberLazyGridState()

    // Scroll back to top whenever filter selection changes in browse mode
    LaunchedEffect(filterState.cacheKey, isSearchMode) {
        if (!isSearchMode) {
            gridState.scrollToItem(0)
        }
    }

    // Infinite scroll trigger near the bottom of the Discover grid
    val shouldLoadMore by remember(isSearchMode, discoverHasMore, isDiscoverLoading, isDiscoverLoadingMore) {
        derivedStateOf {
            if (isSearchMode || !discoverHasMore || isDiscoverLoading || isDiscoverLoadingMore) {
                false
            } else {
                val layoutInfo = gridState.layoutInfo
                val totalCount = layoutInfo.totalItemsCount
                val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                totalCount >= 9 && lastVisible >= totalCount - 6
            }
        }
    }

    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) {
            viewModel.loadNextDiscoverPage()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 14.dp)
            .testTag("discover_screen")
    ) {
        Spacer(modifier = Modifier.height(8.dp))

        // Top persistent Search Bar + Collapsible Filter Drawer Toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = viewModel::onQueryChange,
                modifier = Modifier
                    .weight(1f)
                    .testTag("global_search_input"),
                placeholder = {
                    Text(
                        text = if (isAr) "ابحث بالعربي أو الإنجليزي (مثل: صراع العروش)" else "Search in English or Arabic...",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = strings.globalSearchTitle,
                        tint = CinemaIndigo
                    )
                },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(
                            onClick = { viewModel.onQueryChange("") },
                            modifier = Modifier.testTag("clear_search_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Clear,
                                contentDescription = strings.clear,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        focusManager.clearFocus()
                        viewModel.submitSearch()
                    }
                ),
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CinemaSurface,
                    unfocusedContainerColor = CinemaSurface,
                    focusedBorderColor = CinemaIndigo,
                    unfocusedBorderColor = GlassBorder
                )
            )

            // Filter Drawer Toggle Button with active count badge (min 48dp touch target)
            Box {
                Surface(
                    onClick = {
                        focusManager.clearFocus()
                        viewModel.toggleFilterPanel()
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = if (filterState.isFilterExpanded || !filterState.isDefault) {
                        CinemaIndigoContainer
                    } else {
                        CinemaSurface
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (filterState.isFilterExpanded || !filterState.isDefault) {
                            CinemaIndigo
                        } else {
                            GlassBorder
                        }
                    ),
                    modifier = Modifier
                        .size(52.dp)
                        .testTag("discover_filter_toggle_button")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (filterState.isFilterExpanded) {
                                Icons.Filled.ExpandLess
                            } else {
                                Icons.Filled.Tune
                            },
                            contentDescription = if (isAr) "إظهار أو إخفاء الفلاتر" else "Toggle filters",
                            tint = if (filterState.isFilterExpanded || !filterState.isDefault) {
                                Color.White
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }

                if (filterState.activeFilterCount > 0) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(2.dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(CyanAccent),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = filterState.activeFilterCount.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.ExtraBold
                            ),
                            color = Color.Black
                        )
                    }
                }
            }
        }

        // Non-blocking progress bar during Wave 2 search refinement or initial browse loading
        if ((isSearchMode && isSearchRefining) || (!isSearchMode && isDiscoverLoading && discoverItems.isNotEmpty())) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 5.dp)
                    .height(2.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = CinemaIndigo,
                trackColor = CinemaSurfaceVariant
            )
        }

        // Instant Autocomplete Dropdown (shown while typing)
        DiscoverSuggestionsDropdown(
            visible = showSuggestions && isSearchMode,
            suggestions = suggestions,
            isAr = isAr,
            onDismiss = viewModel::dismissSuggestions,
            onOpenItem = { item ->
                focusManager.clearFocus()
                viewModel.recordRecentSearch(item.title)
                viewModel.dismissSuggestions()
                onMediaClick(item)
            },
            onFillQuery = { title ->
                focusManager.clearFocus()
                viewModel.onSuggestionFillQuery(title)
            }
        )

        // Collapsible Multi-Row Filter Drawer (Content Type, Region, Genre, Sort, Reset)
        DiscoverMultiRowFilterPanel(
            filterState = filterState,
            isAr = isAr,
            onSelectType = viewModel::onContentTypeSelected,
            onSelectRegion = viewModel::onRegionSelected,
            onSelectGenre = viewModel::onGenreSelected,
            onSelectSort = viewModel::onSortSelected,
            onReset = viewModel::resetFilters
        )

        // Collapsed Active Filters Summary Strip
        if (!filterState.isFilterExpanded && !filterState.isDefault) {
            ActiveFilterSummaryBar(
                filterState = filterState,
                isAr = isAr,
                onExpand = { viewModel.setFilterExpanded(true) },
                onReset = viewModel::resetFilters
            )
        }

        // Compact Recent + Trending Quick-Search Strip when filter drawer is collapsed (gives full room to posters when open)
        if (!isSearchMode && !filterState.isFilterExpanded) {
            QuickSearchChipsStrip(
                recentSearches = recentSearches,
                isAr = isAr,
                onChipClick = { term ->
                    focusManager.clearFocus()
                    viewModel.onQuickSearchChipClick(term)
                },
                onClearRecent = viewModel::clearRecentSearches
            )
        } else if (isSearchMode && resolvedArabicQueries.isNotEmpty()) {
            // Subtle Arabic bridge hint chip showing the matched original title(s)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 2.dp)
                    .testTag("arabic_resolution_banner")
            ) {
                Icon(
                    imageVector = Icons.Filled.Translate,
                    contentDescription = null,
                    tint = CyanAccent,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = if (isAr) {
                        "نتائج مطابقة لـ: ${resolvedArabicQueries.take(2).joinToString(" · ")}"
                    } else {
                        "Matched titles: ${resolvedArabicQueries.take(2).joinToString(" · ")}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = CyanAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Subtle section metadata row (count + source badge)
        if (!isSearchMode && discoverItems.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isAr) {
                        "${filterState.contentType.labelAr} · ${filterState.sortBy.labelAr}"
                    } else {
                        "${filterState.contentType.labelEn} · ${filterState.sortBy.labelEn}"
                    },
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (discoverSourceBadge.isNotBlank()) {
                    Text(
                        text = discoverSourceBadge,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = CyanAccent.copy(alpha = 0.85f)
                    )
                }
            }
        } else {
            Spacer(modifier = Modifier.height(6.dp))
        }

        // Main Responsive Content Area (3 columns on compact phones, adaptive 4-6 on tablets/foldables)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            val columnCount = when {
                maxWidth >= 840.dp -> 6
                maxWidth >= 600.dp -> 4
                else -> 3
            }

            if (isSearchMode) {
                when {
                    isSearching && searchResults.isEmpty() -> {
                        DiscoverSkeletonGrid(columns = columnCount)
                    }

                    searchError != null && searchResults.isEmpty() -> {
                        DiscoverStateMessageBox(
                            title = if (isAr) "تعذر إكمال البحث" else "Search failed",
                            subtitle = searchError.orEmpty(),
                            actionLabel = strings.retry,
                            isError = true,
                            onAction = viewModel::retrySearch
                        )
                    }

                    searchResults.isEmpty() -> {
                        DiscoverStateMessageBox(
                            title = strings.noResultsFor(query),
                            subtitle = if (isAr) {
                                "جرّب كتابة الاسم بشكل مختلف أو اختصر الكلمة (مثل: صراع أو Game of Thrones)"
                            } else {
                                "Try another spelling or a shorter keyword."
                            },
                            actionLabel = if (isAr) "مسح البحث" else "Clear search",
                            onAction = { viewModel.onQueryChange("") }
                        )
                    }

                    else -> {
                        val uniqueSearchResults = remember(searchResults) {
                            searchResults.distinctBy { "${it.sourceAddonUrl}:${it.type}:${it.id}" }
                        }
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(columnCount),
                            contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("search_results_grid")
                        ) {
                            items(
                                items = uniqueSearchResults,
                                key = { item -> "search_${item.sourceAddonUrl}_${item.type}_${item.id}" },
                                contentType = { "discover_poster_card" }
                            ) { item ->
                                DiscoverGridPosterCard(
                                    item = item,
                                    isAr = isAr,
                                    showTypeBadge = true,
                                    onClick = {
                                        focusManager.clearFocus()
                                        viewModel.recordRecentSearch(query.trim())
                                        viewModel.dismissSuggestions()
                                        onMediaClick(item)
                                    }
                                )
                            }
                        }
                    }
                }
            } else {
                when {
                    isDiscoverLoading && discoverItems.isEmpty() -> {
                        DiscoverSkeletonGrid(columns = columnCount)
                    }

                    discoverError != null && discoverItems.isEmpty() -> {
                        DiscoverStateMessageBox(
                            title = if (isAr) "تعذر تحميل الأعمال" else "Failed to load catalog",
                            subtitle = discoverError.orEmpty(),
                            actionLabel = strings.retry,
                            isError = true,
                            onAction = viewModel::retryDiscover
                        )
                    }

                    discoverItems.isEmpty() -> {
                        DiscoverStateMessageBox(
                            title = if (isAr) "لا توجد أعمال مطابقة لهذه الفلاتر" else "No titles match these filters",
                            subtitle = if (isAr) {
                                "جرّب توسيع المنطقة أو الفئة أو إعادة ضبط الفلاتر لعرض جميع الأعمال."
                            } else {
                                "Try relaxing the region or genre filter, or reset all filters."
                            },
                            actionLabel = if (isAr) "إعادة ضبط الفلاتر" else "Reset filters",
                            onAction = viewModel::resetFilters
                        )
                    }

                    else -> {
                        val showTypeBadge = filterState.contentType == DiscoverContentType.ALL
                        val uniqueDiscoverItems = remember(discoverItems) {
                            discoverItems.distinctBy { "${it.sourceAddonUrl}:${it.type}:${it.id}" }
                        }
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(columnCount),
                            state = gridState,
                            contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("discover_results_grid")
                        ) {
                            items(
                                items = uniqueDiscoverItems,
                                key = { item -> "disc_${item.sourceAddonUrl}_${item.type}_${item.id}" },
                                contentType = { "discover_poster_card" }
                            ) { item ->
                                DiscoverGridPosterCard(
                                    item = item,
                                    isAr = isAr,
                                    showTypeBadge = showTypeBadge,
                                    onClick = {
                                        focusManager.clearFocus()
                                        onMediaClick(item)
                                    }
                                )
                            }

                            if (isDiscoverLoadingMore) {
                                item(
                                    key = "discover_load_more_spinner",
                                    span = { GridItemSpan(maxLineSpan) },
                                    contentType = "load_more_spinner"
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(
                                            color = CinemaIndigo,
                                            strokeWidth = 2.5.dp,
                                            modifier = Modifier.size(26.dp)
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
private fun QuickSearchChipsStrip(
    recentSearches: List<String>,
    isAr: Boolean,
    onChipClick: (String) -> Unit,
    onClearRecent: () -> Unit
) {
    val defaultTerms = if (isAr) QUICK_SEARCH_CHIPS_AR else QUICK_SEARCH_CHIPS_EN
    val uniqueRecent = remember(recentSearches) {
        recentSearches.take(5).distinctBy { it.lowercase() }
    }
    val quickTerms = remember(defaultTerms, recentSearches) {
        defaultTerms.filterNot { term ->
            recentSearches.any { it.equals(term, ignoreCase = true) }
        }.distinctBy { it.lowercase() }.take(6)
    }
    val hasRecent = uniqueRecent.isNotEmpty()

    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (hasRecent) {
            items(
                items = uniqueRecent,
                key = { term -> "recent_${term.lowercase()}" },
                contentType = { "recent_chip" }
            ) { term ->
                Surface(
                    onClick = { onChipClick(term) },
                    shape = CircleShape,
                    color = CinemaSurfaceVariant,
                    border = BorderStroke(1.dp, GlassBorder)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = term,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                    }
                }
            }
            item(key = "clear_recent_chip", contentType = "clear_chip") {
                Surface(
                    onClick = onClearRecent,
                    shape = CircleShape,
                    color = Color.Transparent,
                    border = BorderStroke(1.dp, GlassBorder.copy(alpha = 0.5f))
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteSweep,
                            contentDescription = if (isAr) "مسح السجل" else "Clear history",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }

        items(
            items = quickTerms,
            key = { term -> "quick_${term.lowercase()}" },
            contentType = { "quick_chip" }
        ) { term ->
            Surface(
                onClick = { onChipClick(term) },
                shape = CircleShape,
                color = CinemaSurface,
                border = BorderStroke(1.dp, GlassBorder.copy(alpha = 0.65f))
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.LocalFireDepartment,
                        contentDescription = null,
                        tint = CyanAccent,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = term,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscoverSkeletonGrid(columns: Int) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        userScrollEnabled = false,
        modifier = Modifier.fillMaxSize()
    ) {
        items(
            count = columns * 4,
            key = { "skel_$it" },
            contentType = { "skeleton_card" }
        ) {
            DiscoverPosterSkeletonCard()
        }
    }
}
