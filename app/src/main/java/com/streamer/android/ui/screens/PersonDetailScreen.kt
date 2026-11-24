package com.streamer.android.ui.screens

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.streamer.android.data.model.MediaItem
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.components.MediaPosterCard
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GlassOverlay
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.viewmodel.PersonDetailViewModel
import com.streamer.android.ui.viewmodel.PersonProfileUiState

@Composable
fun PersonDetailScreen(
    viewModel: PersonDetailViewModel,
    onBack: () -> Unit,
    onMediaClick: (MediaItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isFollowed by viewModel.isFollowed.collectAsStateWithLifecycle()
    val showArabicBio by viewModel.showArabicBio.collectAsStateWithLifecycle()

    // 0 = All, 1 = Movies, 2 = Series
    var selectedFilter by rememberSaveable { mutableIntStateOf(0) }
    var bioExpanded by rememberSaveable { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("person_detail_screen")
    ) {
        when (val state = uiState) {
            is PersonProfileUiState.Loading -> {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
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
                                    .testTag("person_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = strings.back,
                                    tint = Color.White
                                )
                            }
                        }
                    }
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                            Text(
                                text = if (isAr) "جاري تحميل ملف النجم وأعماله..." else "Loading profile & filmography...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            is PersonProfileUiState.Error -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(state.message, color = MaterialTheme.colorScheme.error)
                }
            }

            is PersonProfileUiState.Success -> {
                val profile = state.profile
                val isDirector = profile.role.equals("director", ignoreCase = true)
                val roleLabel = when {
                    isDirector && isAr -> "مخرج"
                    isDirector -> "Director"
                    isAr -> "ممثل / نجم"
                    else -> "Actor"
                }

                val moviesCount = remember(profile.works) { profile.works.count { it.type != "series" } }
                val seriesCount = remember(profile.works) { profile.works.count { it.type == "series" } }
                val filteredWorks = remember(profile.works, selectedFilter) {
                    when (selectedFilter) {
                        1 -> profile.works.filter { it.type != "series" }
                        2 -> profile.works.filter { it.type == "series" }
                        else -> profile.works
                    }
                }

                val hasBothBios = !profile.bioArabic.isNullOrBlank() &&
                    !profile.bioOriginal.isNullOrBlank() &&
                    profile.bioArabic != profile.bioOriginal
                val displayedBio = if (showArabicBio) {
                    profile.bioArabic?.takeIf { it.isNotBlank() } ?: profile.bioOriginal
                } else {
                    profile.bioOriginal?.takeIf { it.isNotBlank() } ?: profile.bioArabic
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 36.dp)
                ) {
                    item(key = "person_hero") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            (if (isDirector) GoldRating else MaterialTheme.colorScheme.primary).copy(alpha = 0.22f),
                                            MaterialTheme.colorScheme.background
                                        )
                                    )
                                )
                                .statusBarsPadding()
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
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
                                                .testTag("person_back_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                                contentDescription = strings.back,
                                                tint = Color.White
                                            )
                                        }
                                    }

                                    if (isFollowed) {
                                        OutlinedButton(
                                            onClick = viewModel::toggleFollow,
                                            shape = RoundedCornerShape(14.dp),
                                            border = BorderStroke(1.2.dp, EmeraldVerified),
                                            colors = ButtonDefaults.outlinedButtonColors(
                                                containerColor = EmeraldContainer.copy(alpha = 0.35f),
                                                contentColor = EmeraldVerified
                                            ),
                                            modifier = Modifier
                                                .height(44.dp)
                                                .testTag("person_follow_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = if (isAr) "تتابعه" else "Following",
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    } else {
                                        Button(
                                            onClick = viewModel::toggleFollow,
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier
                                                .height(44.dp)
                                                .testTag("person_follow_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.PersonAdd,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = if (isAr) "متابعة" else "Follow",
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(96.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                            .border(
                                                2.dp,
                                                if (isDirector) GoldRating.copy(alpha = 0.75f) else CyanAccent.copy(alpha = 0.65f),
                                                CircleShape
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (!profile.photoUrl.isNullOrBlank()) {
                                            AsyncImage(
                                                model = profile.photoUrl,
                                                contentDescription = profile.name,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Filled.Person,
                                                contentDescription = profile.name,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(44.dp)
                                            )
                                        }
                                    }

                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            BadgePill(
                                                text = roleLabel,
                                                containerColor = if (isDirector) GoldRating.copy(alpha = 0.22f) else MaterialTheme.colorScheme.primaryContainer,
                                                contentColor = if (isDirector) GoldRating else MaterialTheme.colorScheme.primary
                                            )
                                            if (profile.works.isNotEmpty()) {
                                                BadgePill(
                                                    text = if (isAr) "${profile.works.size} عمل" else "${profile.works.size} titles",
                                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }

                                        Text(
                                            text = profile.name,
                                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.ExtraBold),
                                            color = MaterialTheme.colorScheme.onBackground,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )

                                        profile.knownFor?.takeIf { it.isNotBlank() }?.let { kf ->
                                            Text(
                                                text = kf,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Biography Card (Arabic default with EN toggle)
                    if (!displayedBio.isNullOrBlank()) {
                        item(key = "person_bio") {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, GlassBorder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 6.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = if (isAr) "نبذة تعريفية" else "Biography",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        if (hasBothBios) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .clickable { viewModel.toggleBioLanguage() }
                                                    .testTag("person_bio_lang_toggle")
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Filled.Translate,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.size(14.dp)
                                                    )
                                                    Text(
                                                        text = if (showArabicBio) "EN" else "عربي",
                                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                        color = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    Text(
                                        text = displayedBio,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = if (bioExpanded) Int.MAX_VALUE else 4,
                                        overflow = TextOverflow.Ellipsis
                                    )

                                    if (displayedBio.length > 210) {
                                        Text(
                                            text = if (bioExpanded) {
                                                if (isAr) "عرض أقل" else "Show less"
                                            } else {
                                                if (isAr) "اقرأ المزيد" else "Read more"
                                            },
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .clickable { bioExpanded = !bioExpanded }
                                                .padding(vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Filmography Header + Filter Chips
                    item(key = "person_works_header") {
                        Spacer(modifier = Modifier.height(14.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = if (isAr) "الأعمال المتوفرة (${filteredWorks.size})" else "Filmography (${filteredWorks.size})",
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = selectedFilter == 0,
                                    onClick = { selectedFilter = 0 },
                                    label = { Text(if (isAr) "الكل (${profile.works.size})" else "All (${profile.works.size})") },
                                    modifier = Modifier.testTag("person_filter_all")
                                )
                                FilterChip(
                                    selected = selectedFilter == 1,
                                    onClick = { selectedFilter = 1 },
                                    label = { Text(if (isAr) "أفلام ($moviesCount)" else "Movies ($moviesCount)") },
                                    modifier = Modifier.testTag("person_filter_movies")
                                )
                                FilterChip(
                                    selected = selectedFilter == 2,
                                    onClick = { selectedFilter = 2 },
                                    label = { Text(if (isAr) "مسلسلات ($seriesCount)" else "Series ($seriesCount)") },
                                    modifier = Modifier.testTag("person_filter_series")
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                    }

                    if (filteredWorks.isEmpty()) {
                        item(key = "person_empty_works") {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, GlassBorder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Movie,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(34.dp)
                                    )
                                    Text(
                                        text = if (isAr) "لا توجد أعمال مطابقة لهذا التصفية حالياً" else "No matching works found for this filter",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    } else {
                        // 3-column poster grid rendered cleanly inside LazyColumn
                        val rows = filteredWorks.chunked(3)
                        items(rows.size, key = { idx -> "work_row_$idx" }) { rowIdx ->
                            val rowItems = rows[rowIdx]
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                rowItems.forEach { work ->
                                    MediaPosterCard(
                                        item = work,
                                        onClick = { onMediaClick(work) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                repeat(3 - rowItems.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
