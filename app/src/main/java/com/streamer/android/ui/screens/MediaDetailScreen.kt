package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.streamer.android.R
import com.streamer.android.data.model.EpisodeItem
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.components.RatingBadge
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GlassOverlay
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.util.ExternalPlayerHelper
import com.streamer.android.ui.viewmodel.DetailUiState
import com.streamer.android.ui.viewmodel.MediaDetailViewModel

private enum class StreamSortMode {
    SEEDERS,
    QUALITY,
    SMALLEST,
    LARGEST
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MediaDetailScreen(
    viewModel: MediaDetailViewModel,
    onBack: () -> Unit,
    onPlayStream: (PlaybackSession) -> Unit,
    onOpenAddons: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val detailState by viewModel.detailState.collectAsStateWithLifecycle()
    val isFavorite by viewModel.isFavorite.collectAsStateWithLifecycle()
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val streams by viewModel.streams.collectAsStateWithLifecycle()
    val isLoadingStreams by viewModel.isLoadingStreams.collectAsStateWithLifecycle()
    val streamTargetTitle by viewModel.activeStreamTargetTitle.collectAsStateWithLifecycle()
    val activeEpisodeId by viewModel.activeEpisodeId.collectAsStateWithLifecycle()
    val subtitles by viewModel.subtitles.collectAsStateWithLifecycle()

    var showStreamsSheet by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("media_detail_screen")
    ) {
        when (val state = detailState) {
            is DetailUiState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }

            is DetailUiState.Error -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(state.message, color = MaterialTheme.colorScheme.error)
                }
            }

            is DetailUiState.Success -> {
                val detail = state.detail
                val item = detail.item
                val seasons = remember(detail.episodes) {
                    detail.episodes.map { it.season }.distinct().sorted()
                }
                var selectedSeason by rememberSaveable(seasons) {
                    mutableIntStateOf(seasons.firstOrNull() ?: 1)
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 36.dp)
                ) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(350.dp)
                        ) {
                            if (!item.backgroundUrl.isNullOrBlank()) {
                                AsyncImage(
                                    model = item.backgroundUrl,
                                    contentDescription = "${item.title} backdrop",
                                    placeholder = painterResource(R.drawable.img_hero_cinema),
                                    error = painterResource(R.drawable.img_hero_cinema),
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Image(
                                    painter = painterResource(R.drawable.img_hero_cinema),
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }

                            val bg = MaterialTheme.colorScheme.background
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            colorStops = arrayOf(
                                                0.0f to bg.copy(alpha = 0.45f),
                                                0.35f to bg.copy(alpha = 0.15f),
                                                0.75f to bg.copy(alpha = 0.85f),
                                                1.0f to bg
                                            )
                                        )
                                    )
                            )

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Surface(
                                    color = GlassOverlay,
                                    shape = CircleShape,
                                    border = BorderStroke(1.dp, GlassBorder)
                                ) {
                                    IconButton(
                                        onClick = onBack,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("detail_back_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = strings.back,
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
                                        onClick = viewModel::toggleFavorite,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("detail_favorite_button")
                                    ) {
                                        Icon(
                                            imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                            contentDescription = if (isFavorite) strings.removeFromFavoritesDesc else strings.addToFavoritesDesc,
                                            tint = if (isFavorite) MaterialTheme.colorScheme.primary else Color.White
                                        )
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(horizontal = 20.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.Bottom
                            ) {
                                if (!item.posterUrl.isNullOrBlank()) {
                                    AsyncImage(
                                        model = item.posterUrl,
                                        contentDescription = item.title,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(width = 100.dp, height = 148.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .border(1.dp, GlassBorder, RoundedCornerShape(14.dp))
                                    )
                                    Spacer(modifier = Modifier.width(16.dp))
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        BadgePill(
                                            text = if (item.type == "series") strings.seriesBadge else strings.movieBadge,
                                            containerColor = MaterialTheme.colorScheme.primary,
                                            contentColor = MaterialTheme.colorScheme.onPrimary
                                        )
                                        item.rating?.takeIf { it.isNotBlank() }?.let {
                                            RatingBadge(rating = it)
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.ExtraBold),
                                        color = MaterialTheme.colorScheme.onBackground,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subMeta = listOfNotNull(
                                        item.year?.takeIf { it.isNotBlank() },
                                        detail.runtime?.takeIf { it.isNotBlank() }
                                    ).joinToString(" • ")
                                    if (subMeta.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = subMeta,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            if (item.type != "series" || detail.episodes.isEmpty()) {
                                Button(
                                    onClick = {
                                        viewModel.resolveStreamsFor(item.id, item.title)
                                        showStreamsSheet = true
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(52.dp)
                                        .testTag("resolve_streams_button")
                                ) {
                                    Icon(imageVector = Icons.Filled.PlayArrow, contentDescription = null)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = strings.findStreams,
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                                    )
                                }
                            }

                            item.description?.takeIf { it.isNotBlank() }?.let { desc ->
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (item.genres.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    item.genres.take(6).forEach { genre ->
                                        AssistChip(
                                            onClick = {},
                                            label = { Text(genre, style = MaterialTheme.typography.labelMedium) }
                                        )
                                    }
                                }
                            }

                            if (detail.cast.isNotEmpty()) {
                                Text(
                                    text = strings.castPrefix(detail.cast.take(5).joinToString(", ")),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    if (detail.episodes.isNotEmpty()) {
                        item {
                            Spacer(modifier = Modifier.height(22.dp))
                            Text(
                                text = strings.episodes,
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.padding(horizontal = 20.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 20.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(seasons) { season ->
                                    FilterChip(
                                        selected = selectedSeason == season,
                                        onClick = { selectedSeason = season },
                                        label = { Text(strings.seasonLabel(season)) },
                                        modifier = Modifier.testTag("season_chip_$season")
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                        }

                        val seasonEpisodes = detail.episodes.filter { it.season == selectedSeason }
                        items(seasonEpisodes, key = { it.id }) { ep ->
                            EpisodeRow(
                                episode = ep,
                                onClick = {
                                    viewModel.resolveStreamsFor(
                                        targetId = ep.id,
                                        targetTitle = "${item.title} • S${ep.season}E${ep.episode}",
                                        episodeId = ep.id
                                    )
                                    showStreamsSheet = true
                                }
                            )
                        }
                    }
                }

                if (showStreamsSheet) {
                    ModalBottomSheet(
                        onDismissRequest = { showStreamsSheet = false },
                        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        StreamsBottomSheetContent(
                            targetTitle = streamTargetTitle ?: item.title,
                            isLoading = isLoadingStreams,
                            streams = streams,
                            subtitleCount = subtitles.size,
                            preferExternalPlayer = preferences.preferExternalPlayer,
                            onPlayBuiltIn = { stream ->
                                showStreamsSheet = false
                                onPlayStream(
                                    PlaybackSession(
                                        streamUrl = stream.primaryUri,
                                        infoHash = stream.infoHash,
                                        fileIdx = stream.fileIdx,
                                        magnetUrl = stream.magnetUrl,
                                        sources = stream.sources,
                                        proxyHeaders = stream.proxyHeaders,
                                        isWebEmbed = stream.isWebEmbed,
                                        title = item.title,
                                        mediaId = item.id,
                                        mediaType = item.type,
                                        episodeId = activeEpisodeId,
                                        subtitleLabel = if (activeEpisodeId.isNotBlank()) streamTargetTitle.orEmpty() else stream.addonName,
                                        posterUrl = item.posterUrl.orEmpty()
                                    )
                                )
                            },
                            onOpenExternal = { stream ->
                                val targetUri = stream.primaryUri
                                ExternalPlayerHelper.launchExternalPlayer(
                                    context = context,
                                    streamUrl = targetUri,
                                    title = streamTargetTitle ?: item.title
                                )
                            },
                            onCastOrShare = { stream ->
                                val targetUri = stream.primaryUri
                                ExternalPlayerHelper.shareOrCastStream(
                                    context = context,
                                    streamUrl = targetUri,
                                    title = streamTargetTitle ?: item.title
                                )
                            },
                            onOpenAddons = {
                                showStreamsSheet = false
                                onOpenAddons()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: EpisodeItem,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 5.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag("episode_row_${episode.season}_${episode.episode}"),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, GlassBorder)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!episode.thumbnailUrl.isNullOrBlank()) {
                AsyncImage(
                    model = episode.thumbnailUrl,
                    contentDescription = episode.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(width = 110.dp, height = 66.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
                Spacer(modifier = Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "E${episode.episode} • ${episode.title}",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                episode.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = overview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                shape = CircleShape,
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "Find streams for episode",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StreamsBottomSheetContent(
    targetTitle: String,
    isLoading: Boolean,
    streams: List<ResolvedStream>,
    subtitleCount: Int,
    preferExternalPlayer: Boolean,
    onPlayBuiltIn: (ResolvedStream) -> Unit,
    onOpenExternal: (ResolvedStream) -> Unit,
    onCastOrShare: (ResolvedStream) -> Unit,
    onOpenAddons: () -> Unit
) {
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic

    var searchQuery by remember { mutableStateOf("") }
    var selectedQuality by remember { mutableStateOf<String?>(null) }
    var selectedCodec by remember { mutableStateOf<String?>(null) }
    var selectedRange by remember { mutableStateOf<String?>(null) }
    var onlyDebrid by remember { mutableStateOf(false) }
    var selectedAddon by remember { mutableStateOf<String?>(null) }
    var sortMode by remember { mutableStateOf(StreamSortMode.SEEDERS) }

    val availableAddons = remember(streams) {
        streams.map { it.addonName }.distinct().filter { it.isNotBlank() }
    }

    val filteredStreams by remember(
        streams,
        searchQuery,
        selectedQuality,
        selectedCodec,
        selectedRange,
        onlyDebrid,
        selectedAddon,
        sortMode
    ) {
        derivedStateOf {
            val tokens = searchQuery.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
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
                    "HDR/DV" -> stream.dynamicRangeTag in listOf("HDR", "HDR10", "HDR10+", "DV")
                    else -> true
                }
                val matchesDebrid = !onlyDebrid || stream.isDebridCached
                val matchesAddon = selectedAddon == null || stream.addonName == selectedAddon

                matchesSearch && matchesQuality && matchesCodec && matchesRange && matchesDebrid && matchesAddon
            }

            when (sortMode) {
                StreamSortMode.SEEDERS -> filtered.sortedWith(
                    compareByDescending<ResolvedStream> { it.isDebridCached }
                        .thenByDescending { it.seeders ?: -1 }
                        .thenByDescending { qualityRank(it.qualityBadge) }
                )
                StreamSortMode.QUALITY -> filtered.sortedWith(
                    compareByDescending<ResolvedStream> { qualityRank(it.qualityBadge) }
                        .thenByDescending { it.seeders ?: -1 }
                )
                StreamSortMode.SMALLEST -> filtered.sortedBy {
                    it.sizeBytes ?: Long.MAX_VALUE
                }
                StreamSortMode.LARGEST -> filtered.sortedByDescending {
                    it.sizeBytes ?: -1L
                }
            }
        }
    }

    val hasActiveFilters = searchQuery.isNotBlank() ||
        selectedQuality != null ||
        selectedCodec != null ||
        selectedRange != null ||
        onlyDebrid ||
        selectedAddon != null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp)
            .padding(bottom = 24.dp)
    ) {
        // Header Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = strings.availableStreams,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = targetTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (subtitleCount > 0) {
                Surface(
                    color = EmeraldContainer,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Subtitles,
                            contentDescription = null,
                            tint = EmeraldVerified,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = strings.subtitlesCount(subtitleCount),
                            style = MaterialTheme.typography.labelMedium,
                            color = EmeraldVerified
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    Text(
                        text = strings.queryingStreams,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else if (streams.isEmpty()) {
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
                        imageVector = Icons.Filled.Extension,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(38.dp)
                    )
                    Text(
                        text = strings.noStreamingAddonsTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = strings.noStreamingAddonsDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onOpenAddons,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("sheet_open_addons_button")
                    ) {
                        Text(strings.configureStremioAddons)
                    }
                }
            }
        } else {
            // LIVE STREAM SEARCH BAR (e.g. HEVC, SDR, 1080p, REMUX, YTS)
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = {
                    Text(
                        text = if (isAr) {
                            "ابحث في الروابط... مثلاً HEVC أو SDR أو 1080p أو REMUX"
                        } else {
                            "Search streams... e.g. HEVC, SDR, 1080p, REMUX"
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
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Filled.Clear,
                                contentDescription = if (isAr) "مسح البحث" else "Clear search"
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("streams_search_input")
            )

            Spacer(modifier = Modifier.height(8.dp))

            // QUICK FILTER CHIPS ROW (4K, 1080p, 720p, HEVC, SDR, HDR/DV, Debrid)
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                item {
                    FilterChip(
                        selected = selectedQuality == "4K",
                        onClick = { selectedQuality = if (selectedQuality == "4K") null else "4K" },
                        label = { Text("4K") },
                        modifier = Modifier.testTag("filter_chip_4k")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedQuality == "1080p",
                        onClick = { selectedQuality = if (selectedQuality == "1080p") null else "1080p" },
                        label = { Text("1080p") },
                        modifier = Modifier.testTag("filter_chip_1080p")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedQuality == "720p",
                        onClick = { selectedQuality = if (selectedQuality == "720p") null else "720p" },
                        label = { Text("720p") },
                        modifier = Modifier.testTag("filter_chip_720p")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedCodec == "HEVC",
                        onClick = { selectedCodec = if (selectedCodec == "HEVC") null else "HEVC" },
                        label = { Text("HEVC / x265") },
                        modifier = Modifier.testTag("filter_chip_hevc")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedCodec == "H.264",
                        onClick = { selectedCodec = if (selectedCodec == "H.264") null else "H.264" },
                        label = { Text("H.264 / x264") },
                        modifier = Modifier.testTag("filter_chip_h264")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedRange == "SDR",
                        onClick = { selectedRange = if (selectedRange == "SDR") null else "SDR" },
                        label = { Text("SDR") },
                        modifier = Modifier.testTag("filter_chip_sdr")
                    )
                }
                item {
                    FilterChip(
                        selected = selectedRange == "HDR/DV",
                        onClick = { selectedRange = if (selectedRange == "HDR/DV") null else "HDR/DV" },
                        label = { Text("HDR / DV") },
                        modifier = Modifier.testTag("filter_chip_hdr")
                    )
                }
                item {
                    FilterChip(
                        selected = onlyDebrid,
                        onClick = { onlyDebrid = !onlyDebrid },
                        label = { Text("Debrid ⚡") },
                        modifier = Modifier.testTag("filter_chip_debrid")
                    )
                }
            }

            // ADDON SOURCE + SORT CHIPS ROW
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
                        StreamSortMode.SEEDERS to (if (isAr) "الأكثر سيدرز" else "Seeders"),
                        StreamSortMode.QUALITY to (if (isAr) "الأعلى جودة" else "Quality"),
                        StreamSortMode.SMALLEST to (if (isAr) "الأصغر حجماً" else "Smallest"),
                        StreamSortMode.LARGEST to (if (isAr) "الأكبر حجماً" else "Largest")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        sortLabels.forEach { (mode, label) ->
                            FilterChip(
                                selected = sortMode == mode,
                                onClick = { sortMode = mode },
                                label = { Text(label, style = MaterialTheme.typography.labelMedium) }
                            )
                        }
                    }
                }
                if (availableAddons.size > 1) {
                    items(availableAddons) { addonName ->
                        FilterChip(
                            selected = selectedAddon == addonName,
                            onClick = {
                                selectedAddon = if (selectedAddon == addonName) null else addonName
                            },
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
                        onClick = {
                            searchQuery = ""
                            selectedQuality = null
                            selectedCodec = null
                            selectedRange = null
                            onlyDebrid = false
                            selectedAddon = null
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = if (isAr) "إعادة ضبط الفلاتر" else "Reset filters",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }

            if (filteredStreams.isEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, GlassBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (isAr) "لا توجد روابط مطابقة للبحث أو الفلاتر" else "No streams match your search or filters",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        OutlinedButton(
                            onClick = {
                                searchQuery = ""
                                selectedQuality = null
                                selectedCodec = null
                                selectedRange = null
                                onlyDebrid = false
                                selectedAddon = null
                            }
                        ) {
                            Text(if (isAr) "عرض جميع الروابط (${streams.size})" else "Show all streams (${streams.size})")
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 240.dp, max = 440.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredStreams, key = { it.id }) { stream ->
                        StreamCardItem(
                            stream = stream,
                            isAr = isAr,
                            onPrimaryClick = {
                                if (preferExternalPlayer && !stream.isWebEmbed && !stream.primaryUri.startsWith("magnet:")) {
                                    onOpenExternal(stream)
                                } else {
                                    onPlayBuiltIn(stream)
                                }
                            },
                            onPlayBuiltIn = { onPlayBuiltIn(stream) },
                            onOpenExternal = { onOpenExternal(stream) },
                            onCastOrShare = { onCastOrShare(stream) }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StreamCardItem(
    stream: ResolvedStream,
    isAr: Boolean,
    onPrimaryClick: () -> Unit,
    onPlayBuiltIn: () -> Unit,
    onOpenExternal: () -> Unit,
    onCastOrShare: () -> Unit
) {
    val strings = LocalAppStrings.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (stream.isDebridCached) EmeraldVerified.copy(alpha = 0.45f) else GlassBorder
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onPrimaryClick)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Rich Parsed Metadata Pills
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                BadgePill(
                    text = stream.qualityBadge,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )

                if (stream.isDebridCached) {
                    Surface(
                        color = EmeraldContainer,
                        shape = RoundedCornerShape(7.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Bolt,
                                contentDescription = null,
                                tint = EmeraldVerified,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = strings.debridCachedBadge,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = EmeraldVerified
                            )
                        }
                    }
                } else if (stream.infoHash != null) {
                    val seederCount = stream.seeders
                    val seederBg = if ((seederCount ?: 0) >= 15) EmeraldContainer else MaterialTheme.colorScheme.surfaceContainerHigh
                    val seederFg = if ((seederCount ?: 0) >= 15) EmeraldVerified else CyanAccent
                    Surface(
                        color = seederBg,
                        shape = RoundedCornerShape(7.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.People,
                                contentDescription = null,
                                tint = seederFg,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = if (seederCount != null) "$seederCount" else "P2P",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = seederFg
                            )
                        }
                    }
                }

                stream.codecTag?.let { codec ->
                    BadgePill(
                        text = codec,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.secondary
                    )
                }

                stream.dynamicRangeTag?.let { range ->
                    val isHdr = range != "SDR"
                    BadgePill(
                        text = range,
                        containerColor = if (isHdr) Color(0xFF2B2212) else MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = if (isHdr) GoldRating else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                stream.audioTag?.let { audio ->
                    BadgePill(
                        text = audio,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                stream.sourceTag?.let { src ->
                    BadgePill(
                        text = src,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                stream.fileSizeLabel?.takeIf { it.isNotBlank() }?.let { size ->
                    BadgePill(
                        text = size,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            // Stream Name / Description
            Text(
                text = stream.title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )

            // Addon Tag + Action Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onPlayBuiltIn,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.height(40.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isAr) "تشغيل" else strings.play,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenExternal,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, GlassBorder),
                        modifier = Modifier.height(40.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(strings.externalPlayerBtn, style = MaterialTheme.typography.labelMedium)
                    }
                    IconButton(
                        onClick = onCastOrShare,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Cast,
                            contentDescription = strings.openInExternalPlayer,
                            tint = MaterialTheme.colorScheme.secondary
                        )
                    }
                }

                Text(
                    text = stream.addonName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun qualityRank(badge: String): Int = when (badge.uppercase()) {
    "4K" -> 5
    "1440P" -> 4
    "1080P" -> 3
    "720P" -> 2
    "480P" -> 1
    else -> 0
}
