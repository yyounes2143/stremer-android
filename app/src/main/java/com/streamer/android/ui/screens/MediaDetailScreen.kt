package com.streamer.android.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.streamer.android.R
import com.streamer.android.data.model.EpisodeItem
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.PersonCredit
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.components.MediaPosterCard
import com.streamer.android.ui.components.RatingBadge
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.navigation.StreamsRoute
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GlassOverlay
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.viewmodel.DetailUiState
import com.streamer.android.ui.viewmodel.MediaDetailViewModel
import java.net.URLEncoder

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MediaDetailScreen(
    viewModel: MediaDetailViewModel,
    onBack: () -> Unit,
    onOpenStreams: (StreamsRoute) -> Unit,
    onMediaClick: (MediaItem) -> Unit,
    onPersonClick: (PersonCredit) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic
    val detailState by viewModel.detailState.collectAsStateWithLifecycle()
    val isFavorite by viewModel.isFavorite.collectAsStateWithLifecycle()
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val preferredSource by viewModel.preferredSource.collectAsStateWithLifecycle()
    val showArabicDetails by viewModel.showArabicDetails.collectAsStateWithLifecycle()
    val localizedContent by viewModel.localizedContent.collectAsStateWithLifecycle()
    val isLocalizingArabic by viewModel.isLocalizingArabic.collectAsStateWithLifecycle()
    val peopleCredits by viewModel.peopleCredits.collectAsStateWithLifecycle()
    val similarItems by viewModel.similarItems.collectAsStateWithLifecycle()
    val isLoadingSimilar by viewModel.isLoadingSimilar.collectAsStateWithLifecycle()

    val launchTrailer: (String, String?, String?) -> Unit = { title, year, youtubeId ->
        val trailerUri = if (!youtubeId.isNullOrBlank()) {
            Uri.parse("https://www.youtube.com/watch?v=$youtubeId")
        } else {
            val query = URLEncoder.encode(
                listOfNotNull(title, year, "official trailer").joinToString(" "),
                "UTF-8"
            )
            Uri.parse("https://www.youtube.com/results?search_query=$query")
        }
        val intent = Intent(Intent.ACTION_VIEW, trailerUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            Toast.makeText(
                context,
                if (isAr) "تعذر فتح التريلر على جهازك" else "Unable to open trailer",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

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
                val streamLookupMediaId = item.imdbId?.takeIf { it.startsWith("tt", ignoreCase = true) } ?: item.id
                val seasons = remember(detail.episodes, preferences.seasonZeroMode) {
                    val allRaw = detail.episodes.map { it.season }.distinct().sorted()
                    val regular = allRaw.filter { it > 0 }
                    val hasZero = 0 in allRaw
                    when {
                        regular.isEmpty() -> allRaw // Edge fallback: show only has Season 0
                        preferences.seasonZeroMode.equals("SPECIALS_END", ignoreCase = true) && hasZero ->
                            regular + 0
                        else -> regular // Default HIDE: Season 0 completely hidden, always starts at Season 1!
                    }
                }
                val defaultInitialSeason = remember(seasons, detail.initialSelectedSeason) {
                    val preferred = detail.initialSelectedSeason
                    if (preferred != null && preferred in seasons) preferred
                    else seasons.firstOrNull { it > 0 } ?: seasons.firstOrNull() ?: 1
                }
                var selectedSeason by rememberSaveable(seasons, defaultInitialSeason) {
                    mutableIntStateOf(defaultInitialSeason)
                }
                LaunchedEffect(seasons, defaultInitialSeason) {
                    if (seasons.isNotEmpty() && selectedSeason !in seasons) {
                        selectedSeason = defaultInitialSeason
                    }
                }

                LaunchedEffect(selectedSeason, showArabicDetails) {
                    if (seasons.isNotEmpty() && showArabicDetails) {
                        viewModel.translateSeasonEpisodesIfNeeded(selectedSeason)
                    }
                }

                val displayedDescription = if (showArabicDetails) {
                    localizedContent?.descriptionArabic?.takeIf { it.isNotBlank() } ?: item.description
                } else {
                    item.description
                }
                val displayedGenres = if (showArabicDetails && !localizedContent?.genresArabic.isNullOrEmpty()) {
                    localizedContent?.genresArabic.orEmpty()
                } else {
                    item.genres
                }
                val displayedRuntime = if (showArabicDetails) {
                    localizedContent?.runtimeArabic ?: detail.runtime
                } else {
                    detail.runtime
                }
                val arabicSubtitleTitle = if (showArabicDetails) {
                    localizedContent?.titleArabic?.takeIf {
                        it.isNotBlank() && !it.equals(item.title, ignoreCase = true)
                    }
                } else null

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 36.dp)
                ) {
                    item(key = "detail_hero") {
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
                                        val isEpisodicMedia = item.type.equals("series", ignoreCase = true) ||
                                            item.type.equals("anime", ignoreCase = true)
                                        BadgePill(
                                            text = if (isEpisodicMedia) strings.seriesBadge else strings.movieBadge,
                                            containerColor = MaterialTheme.colorScheme.primary,
                                            contentColor = MaterialTheme.colorScheme.onPrimary
                                        )
                                        item.rating?.takeIf { it.isNotBlank() }?.let {
                                            RatingBadge(rating = it)
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = arabicSubtitleTitle ?: item.title,
                                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.ExtraBold),
                                        color = MaterialTheme.colorScheme.onBackground,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (arabicSubtitleTitle != null) {
                                        Text(
                                            text = item.title,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    val subMeta = listOfNotNull(
                                        item.year?.takeIf { it.isNotBlank() },
                                        displayedRuntime?.takeIf { it.isNotBlank() }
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

                    item(key = "detail_meta") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            // Primary Action Row: Play / Find Streams + Watch Official Trailer
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val isEpisodic = item.type.equals("series", ignoreCase = true) ||
                                    item.type.equals("anime", ignoreCase = true)
                                if (!isEpisodic || detail.episodes.isEmpty()) {
                                    Button(
                                        onClick = {
                                            onOpenStreams(
                                                StreamsRoute(
                                                    mediaType = item.type,
                                                    mediaId = streamLookupMediaId,
                                                    targetId = streamLookupMediaId,
                                                    mediaTitle = item.title,
                                                    targetTitle = item.title,
                                                    episodeId = "",
                                                    season = -1,
                                                    episode = -1,
                                                    posterUrl = item.posterUrl.orEmpty()
                                                )
                                            )
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier
                                            .weight(1.35f)
                                            .height(50.dp)
                                            .testTag("resolve_streams_button")
                                    ) {
                                        Icon(imageVector = Icons.Filled.PlayArrow, contentDescription = null)
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = strings.findStreams,
                                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                OutlinedButton(
                                    onClick = {
                                        launchTrailer(item.title, item.year, detail.trailerYoutubeId)
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.6f)),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = CyanAccent.copy(alpha = 0.08f),
                                        contentColor = CyanAccent
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(50.dp)
                                        .testTag("detail_trailer_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.OndemandVideo,
                                        contentDescription = null,
                                        modifier = Modifier.size(19.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (isAr) "شاهد التريلر" else "Trailer",
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                        maxLines = 1
                                    )
                                }
                            }

                            // Synopsis Section with Default Arabic + Instant EN Toggle
                            if (!displayedDescription.isNullOrBlank()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = if (isAr) "القصة" else "Overview",
                                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                                color = MaterialTheme.colorScheme.onBackground
                                            )
                                            if (isLocalizingArabic && showArabicDetails) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(14.dp),
                                                    strokeWidth = 2.dp,
                                                    color = CyanAccent
                                                )
                                            }
                                        }

                                        Surface(
                                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            shape = RoundedCornerShape(10.dp),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { viewModel.toggleDetailLanguage() }
                                                .testTag("detail_language_toggle")
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Translate,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                                Text(
                                                    text = if (showArabicDetails) "EN عرض الأصل" else "عربي",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                    }

                                    Text(
                                        text = displayedDescription,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            if (displayedGenres.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    displayedGenres.take(6).forEach { genre ->
                                        AssistChip(
                                            onClick = {},
                                            label = { Text(genre, style = MaterialTheme.typography.labelMedium) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Interactive Cast & Directors Carousel (Tap any person -> PersonDetailScreen!)
                    if (peopleCredits.isNotEmpty()) {
                        item(key = "detail_cast_directors") {
                            Spacer(modifier = Modifier.height(20.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    text = if (isAr) "طاقم العمل والمخرجون" else "Cast & Directors",
                                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onBackground,
                                    modifier = Modifier.padding(horizontal = 20.dp)
                                )
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = 20.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    itemsIndexed(
                                        peopleCredits,
                                        key = { idx, person -> "person_${idx}_${person.role}_${person.name}" }
                                    ) { _, person ->
                                        PersonCreditCard(
                                            person = person,
                                            isArabic = isAr,
                                            onClick = { onPersonClick(person) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Series Episodes Section
                    if (detail.episodes.isNotEmpty()) {
                        item(key = "episodes_header") {
                            Spacer(modifier = Modifier.height(22.dp))
                            Text(
                                text = strings.episodes,
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.padding(horizontal = 20.dp)
                            )

                            preferredSource?.let { pref ->
                                Spacer(modifier = Modifier.height(10.dp))
                                Surface(
                                    color = GoldRating.copy(alpha = 0.12f),
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, GoldRating.copy(alpha = 0.45f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 20.dp)
                                        .testTag("detail_preferred_source_banner")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Star,
                                            contentDescription = null,
                                            tint = GoldRating,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = if (isAr) "المصدر المفضّل محفوظ لهذا المسلسل" else "Preferred source saved for this series",
                                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                                color = GoldRating
                                            )
                                            val summary = listOfNotNull(
                                                pref.addonName.takeIf { it.isNotBlank() },
                                                pref.qualityBadge.takeIf { it.isNotBlank() },
                                                pref.releaseGroup?.takeIf { it.isNotBlank() },
                                                pref.codecTag?.takeIf { it.isNotBlank() }
                                            ).joinToString(" • ")
                                            if (summary.isNotBlank()) {
                                                Text(
                                                    text = summary,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = viewModel::clearPreferredSource,
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Close,
                                                contentDescription = if (isAr) "إلغاء المصدر المفضل" else "Clear preferred source",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 20.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(seasons, key = { "season_$it" }) { season ->
                                    val chipLabel = if (season == 0) {
                                        if (isAr) "حلقات خاصة" else "Specials"
                                    } else {
                                        strings.seasonLabel(season)
                                    }
                                    FilterChip(
                                        selected = selectedSeason == season,
                                        onClick = { selectedSeason = season },
                                        label = { Text(chipLabel) },
                                        modifier = Modifier.testTag("season_chip_$season")
                                    )
                                }
                            }

                            val selectedSeasonEps = detail.episodes
                                .filter { it.season == selectedSeason }
                                .sortedBy { it.episode }

                            // Full Season Pack Sources shortcut (zero clutter, keeps individual episode list untouched!)
                            if (selectedSeason > 0 && selectedSeasonEps.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                val sampleIds = remember(selectedSeasonEps) {
                                    val todayIso = java.time.LocalDate.now().toString()
                                    val airedEps = selectedSeasonEps.filter { ep ->
                                        val rel = ep.released?.take(10)
                                        rel.isNullOrBlank() || rel <= todayIso
                                    }.ifEmpty { selectedSeasonEps }

                                    val picked = when {
                                        airedEps.size >= 3 -> listOf(
                                            airedEps.first().id,
                                            airedEps[airedEps.size / 2].id,
                                            airedEps.last().id
                                        )
                                        airedEps.size == 2 -> listOf(airedEps[0].id, airedEps[1].id)
                                        else -> listOfNotNull(airedEps.firstOrNull()?.id)
                                    }
                                    picked.distinct().joinToString("|")
                                }
                                Surface(
                                    color = CyanAccent.copy(alpha = 0.10f),
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.48f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 20.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable {
                                            val firstEp = selectedSeasonEps.first()
                                            val packHeaderTitle = if (isAr) {
                                                "${item.title} • حزم الموسم $selectedSeason الكامل"
                                            } else {
                                                "${item.title} • Season $selectedSeason Full Packs"
                                            }
                                            onOpenStreams(
                                                StreamsRoute(
                                                    mediaType = item.type,
                                                    mediaId = streamLookupMediaId,
                                                    targetId = firstEp.id,
                                                    mediaTitle = item.title,
                                                    targetTitle = packHeaderTitle,
                                                    episodeId = firstEp.id,
                                                    season = selectedSeason,
                                                    episode = firstEp.episode,
                                                    posterUrl = item.posterUrl.orEmpty(),
                                                    seasonPackMode = true,
                                                    seasonSampleEpisodeIds = sampleIds
                                                )
                                            )
                                        }
                                        .testTag("open_full_season_packs_button")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Surface(
                                            color = CyanAccent.copy(alpha = 0.20f),
                                            shape = RoundedCornerShape(9.dp),
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    imageVector = Icons.Filled.FolderZip,
                                                    contentDescription = null,
                                                    tint = CyanAccent,
                                                    modifier = Modifier.size(19.dp)
                                                )
                                            }
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = if (isAr) {
                                                    "حزم الموسم $selectedSeason الكامل"
                                                } else {
                                                    "Season $selectedSeason Full Packs"
                                                },
                                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                                color = CyanAccent,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = if (isAr) {
                                                    "عرض مصادر التورنت التي تجمع كل حلقات الموسم (${selectedSeasonEps.size} حلقة) مع فحص السرعة والترجمة"
                                                } else {
                                                    "View multi-episode season packs (${selectedSeasonEps.size} eps) with speed & subtitle check"
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                            contentDescription = null,
                                            tint = CyanAccent,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                        }

                        val seasonEpisodes = detail.episodes.filter { it.season == selectedSeason }
                        val epArabicMap = localizedContent?.episodeOverviewsArabic.orEmpty()
                        itemsIndexed(
                            items = seasonEpisodes,
                            key = { idx, ep -> "ep_${idx}_${ep.season}_${ep.episode}_${ep.id}" }
                        ) { _, ep ->
                            val epOverview = if (showArabicDetails) {
                                epArabicMap[ep.id]
                                    ?: epArabicMap["S${ep.season}E${ep.episode}"]
                                    ?: ep.overview
                            } else {
                                ep.overview
                            }
                            EpisodeRow(
                                episode = ep,
                                overviewOverride = epOverview,
                                onClick = {
                                    onOpenStreams(
                                        StreamsRoute(
                                            mediaType = item.type,
                                            mediaId = streamLookupMediaId,
                                            targetId = ep.id,
                                            mediaTitle = item.title,
                                            targetTitle = "${item.title} • S${ep.season}E${ep.episode}",
                                            episodeId = ep.id,
                                            season = ep.season,
                                            episode = ep.episode,
                                            posterUrl = item.posterUrl.orEmpty()
                                        )
                                    )
                                }
                            )
                        }
                    }

                    // Similar & Related Recommendations Carousel
                    if (isLoadingSimilar || similarItems.isNotEmpty()) {
                        item(key = "detail_similar_works") {
                            Spacer(modifier = Modifier.height(26.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 20.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (isAr) "أعمال مشابهة وذات صلة" else "Similar & Related",
                                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onBackground
                                    )
                                    if (isLoadingSimilar) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }

                                if (similarItems.isNotEmpty()) {
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = 20.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier.testTag("detail_similar_row")
                                    ) {
                                        itemsIndexed(
                                            items = similarItems,
                                            key = { idx, similar -> "sim_${idx}_${similar.type}_${similar.id}" }
                                        ) { _, similar ->
                                            MediaPosterCard(
                                                item = similar,
                                                onClick = { onMediaClick(similar) }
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
private fun PersonCreditCard(
    person: PersonCredit,
    isArabic: Boolean,
    onClick: () -> Unit
) {
    val isDirector = person.role.equals("director", ignoreCase = true)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            1.dp,
            if (isDirector) GoldRating.copy(alpha = 0.45f) else GlassBorder
        ),
        modifier = Modifier
            .width(102.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag("person_credit_card_${person.name}")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(62.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .border(
                        1.5.dp,
                        if (isDirector) GoldRating.copy(alpha = 0.7f) else CyanAccent.copy(alpha = 0.5f),
                        CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (!person.photoUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = person.photoUrl,
                        contentDescription = person.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    val initials = person.name
                        .split(" ")
                        .filter { it.isNotBlank() }
                        .take(2)
                        .joinToString("") { it.first().uppercase() }
                    if (initials.isNotBlank()) {
                        Text(
                            text = initials,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = if (isDirector) GoldRating else CyanAccent
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Person,
                            contentDescription = person.name,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }

            Text(
                text = person.name,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.height(32.dp)
            )

            Surface(
                color = if (isDirector) GoldRating.copy(alpha = 0.18f) else CyanAccent.copy(alpha = 0.14f),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = when {
                        isDirector && isArabic -> "مخرج"
                        isDirector -> "Director"
                        isArabic -> "ممثل"
                        else -> "Actor"
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = if (isDirector) GoldRating else CyanAccent,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: EpisodeItem,
    overviewOverride: String? = episode.overview,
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
                overviewOverride?.takeIf { it.isNotBlank() }?.let { overview ->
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
