package com.streamer.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.NorthWest
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.streamer.android.data.model.DiscoverContentType
import com.streamer.android.data.model.DiscoverFilterState
import com.streamer.android.data.model.DiscoverGenre
import com.streamer.android.data.model.DiscoverRegion
import com.streamer.android.data.model.DiscoverSort
import com.streamer.android.data.model.MediaItem
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.theme.CinemaElevated
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CinemaIndigoContainer
import com.streamer.android.ui.theme.CinemaSurface
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GlassOverlay
import com.streamer.android.ui.theme.GoldRating

@Composable
internal fun DiscoverMultiRowFilterPanel(
    filterState: DiscoverFilterState,
    isAr: Boolean,
    onSelectType: (DiscoverContentType) -> Unit,
    onSelectRegion: (DiscoverRegion) -> Unit,
    onSelectGenre: (DiscoverGenre) -> Unit,
    onSelectSort: (DiscoverSort) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = filterState.isFilterExpanded,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier
    ) {
        Surface(
            color = CinemaSurface.copy(alpha = 0.92f),
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, GlassBorder),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .testTag("discover_filter_panel")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Row 1: Primary Content Type (HiTV-inspired bold pill bar)
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items(
                        items = DiscoverContentType.entries,
                        key = { "type_${it.key}" },
                        contentType = { "type_pill" }
                    ) { type ->
                        val selected = filterState.contentType == type
                        DiscoverPrimaryTypePill(
                            label = if (isAr) type.labelAr else type.labelEn,
                            selected = selected,
                            onClick = { onSelectType(type) },
                            modifier = Modifier.testTag("discover_type_${type.key}")
                        )
                    }
                }

                // Row 2: Region / Origin
                DiscoverFilterStripRow(
                    rowLabel = if (isAr) "المنطقة" else "Region",
                    items = DiscoverRegion.entries,
                    selectedItem = filterState.region,
                    labelFor = { if (isAr) it.labelAr else it.labelEn },
                    keyFor = { "region_${it.key}" },
                    tagFor = { "discover_region_${it.key}" },
                    onSelect = onSelectRegion
                )

                // Row 3: Genre
                DiscoverFilterStripRow(
                    rowLabel = if (isAr) "الفئة" else "Genre",
                    items = DiscoverGenre.entries,
                    selectedItem = filterState.genre,
                    labelFor = { if (isAr) it.labelAr else it.labelEn },
                    keyFor = { "genre_${it.key}" },
                    tagFor = { "discover_genre_${it.key}" },
                    onSelect = onSelectGenre
                )

                // Row 4: Sort + Quick Reset
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    item(key = "sort_label", contentType = "filter_label") {
                        Text(
                            text = if (isAr) "الترتيب" else "Sort",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 4.dp)
                        )
                    }
                    items(
                        items = DiscoverSort.entries,
                        key = { "sort_${it.key}" },
                        contentType = { "sort_pill" }
                    ) { sort ->
                        val selected = filterState.sortBy == sort
                        DiscoverSecondaryPill(
                            label = if (isAr) sort.labelAr else sort.labelEn,
                            selected = selected,
                            accentCyan = true,
                            onClick = { onSelectSort(sort) },
                            modifier = Modifier.testTag("discover_sort_${sort.key}")
                        )
                    }
                    if (!filterState.isDefault) {
                        item(key = "reset_filters_chip", contentType = "reset_chip") {
                            Surface(
                                onClick = onReset,
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                                modifier = Modifier
                                    .heightIn(min = 34.dp)
                                    .testTag("discover_reset_filters_button")
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.RestartAlt,
                                        contentDescription = if (isAr) "إعادة ضبط الفلاتر" else "Reset filters",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = if (isAr) "إعادة ضبط" else "Reset",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.error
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
private fun DiscoverPrimaryTypePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (selected) CinemaIndigoContainer else Color.Transparent,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) CinemaIndigo else GlassBorder.copy(alpha = 0.35f)
        ),
        modifier = modifier.heightIn(min = 38.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                ),
                color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun <T> DiscoverFilterStripRow(
    rowLabel: String,
    items: List<T>,
    selectedItem: T,
    labelFor: (T) -> String,
    keyFor: (T) -> String,
    tagFor: (T) -> String,
    onSelect: (T) -> Unit
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        item(key = "${rowLabel}_header", contentType = "filter_label") {
            Text(
                text = rowLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 4.dp)
            )
        }
        items(items, key = keyFor, contentType = { "filter_pill" }) { entry ->
            DiscoverSecondaryPill(
                label = labelFor(entry),
                selected = entry == selectedItem,
                accentCyan = false,
                onClick = { onSelect(entry) },
                modifier = Modifier.testTag(tagFor(entry))
            )
        }
    }
}

@Composable
private fun DiscoverSecondaryPill(
    label: String,
    selected: Boolean,
    accentCyan: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val selectedBg = if (accentCyan) CyanAccent.copy(alpha = 0.16f) else CinemaElevated
    val selectedBorder = if (accentCyan) CyanAccent.copy(alpha = 0.65f) else CinemaIndigo.copy(alpha = 0.70f)
    val selectedText = if (accentCyan) CyanAccent else Color.White

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (selected) selectedBg else Color.Transparent,
        border = if (selected) BorderStroke(1.dp, selectedBorder) else null,
        modifier = modifier.heightIn(min = 34.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                ),
                color = if (selected) selectedText else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun ActiveFilterSummaryBar(
    filterState: DiscoverFilterState,
    isAr: Boolean,
    onExpand: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val chips = buildList {
        if (filterState.contentType != DiscoverContentType.ALL) {
            add(if (isAr) filterState.contentType.labelAr else filterState.contentType.labelEn)
        }
        if (filterState.region != DiscoverRegion.ALL) {
            add(if (isAr) filterState.region.labelAr else filterState.region.labelEn)
        }
        if (filterState.genre != DiscoverGenre.ALL) {
            add(if (isAr) filterState.genre.labelAr else filterState.genre.labelEn)
        }
        if (filterState.sortBy != DiscoverSort.POPULAR) {
            add(if (isAr) filterState.sortBy.labelAr else filterState.sortBy.labelEn)
        }
    }.distinct()
    if (chips.isEmpty()) return

    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        items(
            items = chips,
            key = { label -> "active_chip_$label" },
            contentType = { "active_chip" }
        ) { label ->
            Surface(
                onClick = onExpand,
                shape = CircleShape,
                color = CinemaIndigoContainer.copy(alpha = 0.75f),
                border = BorderStroke(1.dp, CinemaIndigo.copy(alpha = 0.55f))
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
        item(key = "collapsed_reset", contentType = "reset_chip") {
            Surface(
                onClick = onReset,
                shape = CircleShape,
                color = CinemaSurfaceVariant,
                border = BorderStroke(1.dp, GlassBorder)
            ) {
                Text(
                    text = if (isAr) "مسح الكل" else "Clear",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}

@Composable
internal fun DiscoverGridPosterCard(
    item: MediaItem,
    isAr: Boolean,
    showTypeBadge: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag("discover_card_${item.id}")
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(14.dp))
                .background(CinemaSurfaceVariant)
                .border(1.dp, GlassBorder, RoundedCornerShape(14.dp))
        ) {
            if (!item.posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = item.posterUrl,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(CinemaSurfaceVariant, CinemaSurface)
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (item.type == "series") Icons.Filled.Tv else Icons.Filled.Movie,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(30.dp)
                    )
                }
            }

            // Subtle bottom gradient inside poster for legibility
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f))
                        )
                    )
            )

            // Type badge (TopStart) when viewing "All"
            if (showTypeBadge) {
                Surface(
                    color = GlassOverlay,
                    shape = RoundedCornerShape(7.dp),
                    border = BorderStroke(0.75.dp, GlassBorder),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                ) {
                    Text(
                        text = if (item.type == "series") {
                            if (isAr) "مسلسل" else "TV"
                        } else {
                            if (isAr) "فيلم" else "Film"
                        },
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
            }

            // Gold star rating badge (TopEnd)
            item.rating?.takeIf { it.isNotBlank() && it != "0" && it != "0.0" }?.let { rating ->
                Surface(
                    color = GlassOverlay,
                    shape = RoundedCornerShape(7.dp),
                    border = BorderStroke(0.75.dp, GoldRating.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Star,
                            contentDescription = null,
                            tint = GoldRating,
                            modifier = Modifier.size(10.dp)
                        )
                        Text(
                            text = rating.take(3),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            ),
                            color = GoldRating
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Original title (always preserved as requested)
        Text(
            text = item.title,
            style = MaterialTheme.typography.bodySmall.copy(
                fontWeight = FontWeight.SemiBold,
                lineHeight = 15.sp
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp)
        )

        // Release year (+ subtle Arabic match caption if found via Arabic search)
        val metaLine = buildString {
            item.year?.takeIf { it.isNotBlank() }?.let { append(it.take(4)) }
            item.arabicTitle?.takeIf { it.isNotBlank() && !it.equals(item.title, ignoreCase = true) }?.let { ar ->
                if (isNotEmpty()) append(" · ")
                append(ar)
            }
        }
        if (metaLine.isNotBlank()) {
            Text(
                text = metaLine,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 2.dp, vertical = 1.dp)
            )
        }
    }
}

@Composable
internal fun DiscoverSuggestionsDropdown(
    visible: Boolean,
    suggestions: List<MediaItem>,
    isAr: Boolean,
    onDismiss: () -> Unit,
    onOpenItem: (MediaItem) -> Unit,
    onFillQuery: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible && suggestions.isNotEmpty(),
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .testTag("search_suggestions_panel"),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, GlassBorder),
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isAr) "اقتراحات فورية" else "Instant Suggestions",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = CyanAccent
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = if (isAr) "إخفاء الاقتراحات" else "Hide suggestions",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                HorizontalDivider(color = GlassBorder)

                val uniqueSuggestions = androidx.compose.runtime.remember(suggestions) {
                    suggestions.distinctBy { "${it.sourceAddonUrl}:${it.type}:${it.id}" }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                ) {
                    itemsIndexed(
                        items = uniqueSuggestions,
                        key = { _, item -> "sugg_${item.sourceAddonUrl}_${item.type}_${item.id}" },
                        contentType = { _, _ -> "suggestion_row" }
                    ) { idx, item ->
                        DiscoverSuggestionRow(
                            item = item,
                            isAr = isAr,
                            onOpenItem = { onOpenItem(item) },
                            onFillQuery = { onFillQuery(item.title) }
                        )
                        if (idx < uniqueSuggestions.lastIndex) {
                            HorizontalDivider(
                                color = GlassBorder.copy(alpha = 0.45f),
                                modifier = Modifier.padding(horizontal = 12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscoverSuggestionRow(
    item: MediaItem,
    isAr: Boolean,
    onOpenItem: () -> Unit,
    onFillQuery: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenItem)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!item.posterUrl.isNullOrBlank()) {
            AsyncImage(
                model = item.posterUrl,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(width = 36.dp, height = 52.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(CinemaSurfaceVariant)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = 52.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(CinemaSurfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (item.type == "series") Icons.Filled.Tv else Icons.Filled.Movie,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                BadgePill(
                    text = if (item.type == "series") {
                        if (isAr) "مسلسل" else "Series"
                    } else {
                        if (isAr) "فيلم" else "Movie"
                    },
                    containerColor = CinemaIndigoContainer.copy(alpha = 0.75f),
                    contentColor = Color.White
                )
                item.year?.takeIf { it.isNotBlank() }?.let { yr ->
                    Text(
                        text = yr.take(4),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                item.arabicTitle?.takeIf { it.isNotBlank() && !it.equals(item.title, ignoreCase = true) }?.let { ar ->
                    Text(
                        text = "· $ar",
                        style = MaterialTheme.typography.labelSmall,
                        color = CyanAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        IconButton(
            onClick = onFillQuery,
            modifier = Modifier.size(40.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.NorthWest,
                contentDescription = if (isAr) "إكمال البحث" else "Fill search",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
internal fun DiscoverPosterSkeletonCard(modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(14.dp))
                .background(CinemaSurfaceVariant.copy(alpha = 0.75f))
                .border(1.dp, GlassBorder.copy(alpha = 0.3f), RoundedCornerShape(14.dp))
        )
        Spacer(modifier = Modifier.height(7.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.85f)
                .height(11.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(CinemaSurfaceVariant.copy(alpha = 0.65f))
        )
        Spacer(modifier = Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.45f)
                .height(9.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(CinemaSurfaceVariant.copy(alpha = 0.45f))
        )
    }
}

@Composable
internal fun DiscoverStateMessageBox(
    title: String,
    subtitle: String,
    actionLabel: String,
    isError: Boolean = false,
    onAction: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = CinemaSurface,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(
                1.dp,
                if (isError) MaterialTheme.colorScheme.error.copy(alpha = 0.4f) else GlassBorder
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(24.dp)
            ) {
                Icon(
                    imageVector = if (isError) Icons.Filled.Refresh else Icons.Filled.TravelExplore,
                    contentDescription = null,
                    tint = if (isError) MaterialTheme.colorScheme.error else CinemaIndigo,
                    modifier = Modifier.size(40.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(4.dp))
                if (isError) {
                    Button(
                        onClick = onAction,
                        colors = ButtonDefaults.buttonColors(containerColor = CinemaIndigo),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("discover_retry_button")
                    ) {
                        Text(actionLabel)
                    }
                } else {
                    OutlinedButton(
                        onClick = onAction,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, CinemaIndigo.copy(alpha = 0.7f)),
                        modifier = Modifier.testTag("discover_empty_action_button")
                    ) {
                        Text(actionLabel, color = Color.White)
                    }
                }
            }
        }
    }
}
