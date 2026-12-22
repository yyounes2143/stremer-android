package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.streamer.android.data.model.EpisodeReleaseCardItem
import com.streamer.android.data.model.MediaItem
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.viewmodel.AnimeReleasesViewModel
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun RecentAnimeReleasesScreen(
    viewModel: AnimeReleasesViewModel,
    onBack: () -> Unit,
    onMediaClick: (MediaItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val animePurple = Color(0xFFA855F7)

    val filteredItems = remember(state.items, state.searchQuery, state.onlyInLibrary) {
        val q = state.searchQuery.trim()
        state.items.filter { ep ->
            if (state.onlyInLibrary && !ep.isFromLibrary) return@filter false
            if (q.isBlank()) return@filter true
            ep.title.contains(q, ignoreCase = true) ||
                (ep.secondaryTitle?.contains(q, ignoreCase = true) == true) ||
                ep.episodeCode.contains(q, ignoreCase = true) ||
                ep.episode.toString() == q
        }
    }

    // Group strictly preserving newest-to-oldest order
    val groupedByDate = remember(filteredItems) {
        val map = LinkedHashMap<String, MutableList<EpisodeReleaseCardItem>>()
        filteredItems.forEach { ep ->
            val key = ep.releasedDate?.take(10) ?: "unknown"
            map.getOrPut(key) { mutableListOf() }.add(ep)
        }
        map.entries.map { it.key to it.value.toList() }
    }

    // Automatic infinite scroll when reaching near bottom
    val shouldLoadMore by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val total = layoutInfo.totalItemsCount
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 0 && lastVisible >= total - 5
        }
    }

    LaunchedEffect(shouldLoadMore, state.hasMore, state.isLoadingMore, state.isInitialLoading) {
        if (shouldLoadMore && state.hasMore && !state.isLoadingMore && !state.isInitialLoading) {
            viewModel.loadNextPage()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        modifier = modifier
            .fillMaxSize()
            .testTag("recent_anime_releases_screen")
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .statusBarsPadding()
                .navigationBarsPadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 760.dp)
            ) {
                // Header bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, GlassBorder)
                        ) {
                            IconButton(
                                onClick = onBack,
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("anime_releases_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = if (isAr) "رجوع" else "Back",
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isAr) "أحدث حلقات الأنمي" else "Latest Anime Releases",
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.ExtraBold),
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (isAr) {
                                    "مرتبة من الأحدث للأقدم • آخر ${state.selectedDaysRange} يوماً"
                                } else {
                                    "Newest to oldest • past ${state.selectedDaysRange} days"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = CircleShape,
                        border = BorderStroke(1.dp, GlassBorder)
                    ) {
                        IconButton(
                            onClick = viewModel::refresh,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("anime_releases_refresh_button")
                        ) {
                            if (state.isInitialLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = animePurple
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = if (isAr) "تحديث" else "Refresh",
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                // Search bar (like SearchScreen)
                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = viewModel::updateSearchQuery,
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = if (isAr) "ابحث باسم الأنمي داخل الحلقات المضافة…" else "Filter recent anime episodes…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = null,
                            tint = animePurple
                        )
                    },
                    trailingIcon = {
                        if (state.searchQuery.isNotEmpty()) {
                            IconButton(
                                onClick = { viewModel.updateSearchQuery("") },
                                modifier = Modifier.testTag("anime_releases_clear_search")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = if (isAr) "مسح" else "Clear",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = animePurple,
                        unfocusedBorderColor = GlassBorder,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f),
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.7f)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .testTag("anime_releases_search_input")
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Time range & Library filter chips
                val rangeOptions = remember(isAr) {
                    listOf(
                        60 to (if (isAr) "حتى شهرين" else "2 Months"),
                        30 to (if (isAr) "آخر شهر" else "30 Days"),
                        7 to (if (isAr) "آخر أسبوع" else "7 Days"),
                        1 to (if (isAr) "آخر 24 ساعة" else "Last 24h")
                    )
                }

                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.testTag("anime_releases_filter_row")
                ) {
                    items(
                        items = rangeOptions,
                        key = { it.first },
                        contentType = { "range_chip" }
                    ) { (days, label) ->
                        val selected = state.selectedDaysRange == days
                        Surface(
                            color = if (selected) animePurple.copy(alpha = 0.22f)
                            else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                            shape = RoundedCornerShape(20.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (selected) animePurple else GlassBorder
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .clickable { viewModel.selectDaysRange(days) }
                                .testTag("anime_range_chip_$days")
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                ),
                                color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)
                            )
                        }
                    }

                    item(key = "library_only_chip", contentType = "library_chip") {
                        val selected = state.onlyInLibrary
                        Surface(
                            color = if (selected) EmeraldVerified.copy(alpha = 0.22f)
                            else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                            shape = RoundedCornerShape(20.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (selected) EmeraldVerified else GlassBorder
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .clickable { viewModel.toggleOnlyInLibrary() }
                                .testTag("anime_library_only_chip")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Bookmarks,
                                    contentDescription = null,
                                    tint = if (selected) EmeraldVerified else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = if (isAr) "في مكتبتي" else "In Library",
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                    ),
                                    color = if (selected) EmeraldVerified else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Main vertical feed
                when {
                    state.isInitialLoading -> {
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
                                CircularProgressIndicator(color = animePurple)
                                Text(
                                    text = if (isAr) "جاري جلب أحدث حلقات الأنمي…" else "Loading recent anime releases…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    filteredItems.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(horizontal = 24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Schedule,
                                    contentDescription = null,
                                    tint = animePurple.copy(alpha = 0.8f),
                                    modifier = Modifier.size(44.dp)
                                )
                                Text(
                                    text = if (state.searchQuery.isNotBlank() || state.onlyInLibrary) {
                                        if (isAr) "لا توجد حلقات مطابقة لبحثك في الحلقات المحمّلة حالياً"
                                        else "No matching episodes in the loaded releases"
                                    } else {
                                        if (isAr) "لم يتم العثور على حلقات أنمي في هذه الفترة"
                                        else "No anime episodes found in this time range"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (state.hasMore) {
                                    OutlinedButton(
                                        onClick = viewModel::loadNextPage,
                                        modifier = Modifier.testTag("anime_releases_load_more_empty")
                                    ) {
                                        Text(if (isAr) "تحميل حلقات أقدم" else "Load older episodes")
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
                                .weight(1f)
                                .testTag("anime_releases_list"),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            groupedByDate.forEach { (dateKey, dayEpisodes) ->
                                val uniqueDayEpisodes = dayEpisodes.distinctBy {
                                    "${it.sourceAddonUrl}:${it.mediaId}:${it.episode}:${it.airingAtEpochSec ?: 0L}"
                                }
                                item(key = "header_$dateKey", contentType = "date_header") {
                                    DateGroupHeader(
                                        dateIso = dateKey,
                                        daysAgo = uniqueDayEpisodes.firstOrNull()?.daysSinceRelease,
                                        count = uniqueDayEpisodes.size,
                                        isArabic = isAr,
                                        accentColor = animePurple
                                    )
                                }

                                items(
                                    items = uniqueDayEpisodes,
                                    key = { ep -> "rel_${ep.sourceAddonUrl}_${ep.mediaId}_${ep.episode}_${ep.airingAtEpochSec ?: 0L}" },
                                    contentType = { "anime_release_row" }
                                ) { ep ->
                                    RecentAnimeReleaseRowCard(
                                        item = ep,
                                        isArabic = isAr,
                                        accentColor = if (ep.isFromLibrary) EmeraldVerified else animePurple,
                                        onClick = { onMediaClick(ep.toMediaItem()) }
                                    )
                                }
                            }

                            item(key = "pagination_footer", contentType = "pagination_footer") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 18.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    when {
                                        state.isLoadingMore -> {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    strokeWidth = 2.dp,
                                                    color = animePurple
                                                )
                                                Text(
                                                    text = if (isAr) "جاري تحميل حلقات أقدم…" else "Loading older episodes…",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }

                                        state.hasMore -> {
                                            OutlinedButton(
                                                onClick = viewModel::loadNextPage,
                                                shape = RoundedCornerShape(14.dp),
                                                border = BorderStroke(1.dp, animePurple.copy(alpha = 0.55f)),
                                                modifier = Modifier.testTag("anime_releases_load_more_button")
                                            ) {
                                                Text(
                                                    text = if (isAr) "تحميل المزيد من الحلقات الأقدم" else "Load More Older Episodes",
                                                    color = Color.White,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                        }

                                        else -> {
                                            Text(
                                                text = if (isAr) {
                                                    "تم عرض جميع حلقات الأنمي خلال آخر ${state.selectedDaysRange} يوماً (${state.items.size} حلقة)"
                                                } else {
                                                    "Reached end of past ${state.selectedDaysRange} days (${state.items.size} episodes)"
                                                },
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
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
}

@Composable
private fun DateGroupHeader(
    dateIso: String,
    daysAgo: Long?,
    count: Int,
    isArabic: Boolean,
    accentColor: Color
) {
    val label = remember(dateIso, daysAgo, isArabic) {
        val parsed = runCatching { LocalDate.parse(dateIso) }.getOrNull()
        val locale = if (isArabic) Locale("ar") else Locale.ENGLISH
        val dayName = parsed?.dayOfWeek?.getDisplayName(TextStyle.FULL, locale)
        when (daysAgo) {
            0L -> if (isArabic) "اليوم • $dateIso" else "Today • $dateIso"
            1L -> if (isArabic) "أمس • $dateIso" else "Yesterday • $dateIso"
            else -> if (dayName != null) "$dayName • $dateIso" else dateIso
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(3.5.dp)
                    .height(16.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(accentColor)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground
            )
        }
        Surface(
            color = accentColor.copy(alpha = 0.14f),
            shape = RoundedCornerShape(8.dp)
        ) {
            Text(
                text = if (isArabic) "$count حلقة" else "$count eps",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = accentColor,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
    }
}

@Composable
private fun RecentAnimeReleaseRowCard(
    item: EpisodeReleaseCardItem,
    isArabic: Boolean,
    accentColor: Color,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.90f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (item.isFromLibrary) EmeraldVerified.copy(alpha = 0.42f) else GlassBorder
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(98.dp)
            .testTag("recent_anime_row_${item.mediaId}_${item.episode}")
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(68.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                val imageModel = item.posterUrl ?: item.backdropUrl
                if (!imageModel.isNullOrBlank()) {
                    AsyncImage(
                        model = imageModel,
                        contentDescription = "${item.title} ${item.episodeCode}",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.Movie,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color(0xCC06080F))
                            )
                        )
                )
                Surface(
                    color = accentColor.copy(alpha = 0.94f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 5.dp)
                ) {
                    Text(
                        text = item.episodeCode,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.ExtraBold),
                        color = Color.White,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(horizontal = 13.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!item.secondaryTitle.isNullOrBlank()) {
                        Text(
                            text = item.secondaryTitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!item.airTimeLabel.isNullOrBlank()) {
                            Surface(
                                color = accentColor.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Schedule,
                                        contentDescription = null,
                                        tint = accentColor,
                                        modifier = Modifier.size(11.dp)
                                    )
                                    Text(
                                        text = item.airTimeLabel,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = accentColor
                                    )
                                }
                            }
                        }

                        if (item.isFromLibrary) {
                            Surface(
                                color = EmeraldVerified.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = if (isArabic) "في مكتبتك" else "Library",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = EmeraldVerified,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.5.dp)
                                )
                            }
                        }
                    }

                    item.rating?.takeIf { it.isNotBlank() }?.let { score ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Star,
                                contentDescription = null,
                                tint = GoldRating,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = score,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}
