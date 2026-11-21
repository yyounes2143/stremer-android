package com.streamer.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SubtitlesOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CairoFontFamily
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import java.util.Locale

data class EmbeddedTrackOption(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String,
    val language: String?
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerSubtitleStudioSheet(
    availableSubtitles: List<SubtitleTrack>,
    embeddedTracks: List<EmbeddedTrackOption>,
    activeSubtitleId: String?,
    activeEmbeddedKey: String?,
    isLoadingSubtitle: Boolean,
    subtitleStatusMessage: String?,
    subtitleDelayMs: Long,
    subtitleBottomPaddingDp: Float,
    subtitleFontSizeSp: Float,
    subtitleColorIndex: Int,
    subtitleBgOpacity: Float,
    subtitleBold: Boolean,
    onSelectAddonSubtitle: (SubtitleTrack) -> Unit,
    onSelectEmbeddedTrack: (EmbeddedTrackOption) -> Unit,
    onDisableSubtitles: () -> Unit,
    onPickLocalSubtitleFile: () -> Unit,
    onAdjustDelayMs: (Long) -> Unit,
    onResetDelay: () -> Unit,
    onChangeBottomPadding: (Float) -> Unit,
    onChangeFontSize: (Float) -> Unit,
    onChangeColorIndex: (Int) -> Unit,
    onChangeBgOpacity: (Float) -> Unit,
    onChangeBold: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val isArabic = LocalAppStrings.current.isArabic
    var selectedTab by remember { mutableIntStateOf(0) }
    var subFilterQuery by remember { mutableStateOf("") }

    val tabs = if (isArabic) {
        listOf("المصادر (${availableSubtitles.size + embeddedTracks.size})", "التوقيت والارتفاع", "المظهر والخط")
    } else {
        listOf("Tracks (${availableSubtitles.size + embeddedTracks.size})", "Sync & Height", "Style")
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("subtitle_studio_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isArabic) "استوديو الترجمة" else "Subtitle Studio",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = if (isArabic) "إغلاق" else "Close"
                    )
                }
            }

            SecondaryTabRow(
                selectedTabIndex = selectedTab,
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                tabs.forEachIndexed { idx, label ->
                    Tab(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        text = {
                            Text(
                                text = label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelLarge
                            )
                        },
                        modifier = Modifier.testTag("sub_studio_tab_$idx")
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            when (selectedTab) {
                0 -> {
                    // Tab 1: Subtitle tracks (Stremio addons + embedded + local file)
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onDisableSubtitles,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .testTag("sub_off_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.SubtitlesOff,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (isArabic) "إيقاف" else "Off")
                            }
                            FilledTonalButton(
                                onClick = onPickLocalSubtitleFile,
                                modifier = Modifier
                                    .weight(1.3f)
                                    .height(44.dp)
                                    .testTag("sub_local_file_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isArabic) "ملف من الهاتف (.srt)" else "Local .srt/.vtt",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (isLoadingSubtitle) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text(
                                    text = if (isArabic) "جاري تحميل ملف الترجمة..." else "Loading subtitle...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        } else if (!subtitleStatusMessage.isNullOrBlank()) {
                            Text(
                                text = subtitleStatusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }

                        if (availableSubtitles.size > 4) {
                            OutlinedTextField(
                                value = subFilterQuery,
                                onValueChange = { subFilterQuery = it },
                                placeholder = {
                                    Text(
                                        if (isArabic) "ابحث عن اللغة أو المصدر (عربي، OpenSubtitles، SubDL)..."
                                        else "Filter language or addon..."
                                    )
                                },
                                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        val filteredSubs = remember(availableSubtitles, subFilterQuery) {
                            val q = subFilterQuery.trim().lowercase(Locale.US)
                            if (q.isBlank()) availableSubtitles
                            else availableSubtitles.filter { sub ->
                                sub.languageName.lowercase(Locale.US).contains(q) ||
                                    sub.languageCode.lowercase(Locale.US).contains(q) ||
                                    sub.providerName.lowercase(Locale.US).contains(q) ||
                                    (q.contains("عرب") && sub.isArabic)
                            }
                        }

                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = 250.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (embeddedTracks.isNotEmpty()) {
                                item {
                                    Text(
                                        text = if (isArabic) "ترجمات مدمجة في الفيديو" else "Embedded Video Subtitles",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.padding(vertical = 4.dp)
                                    )
                                }
                                items(embeddedTracks, key = { "emb_${it.groupIndex}_${it.trackIndex}" }) { track ->
                                    val key = "${track.groupIndex}:${track.trackIndex}"
                                    val selected = activeEmbeddedKey == key
                                    SubtitleTrackRow(
                                        title = track.label,
                                        subtitle = if (isArabic) "مدمج داخل الملف" else "Embedded",
                                        isArabicHighlight = track.language?.startsWith("ar", true) == true,
                                        selected = selected,
                                        onClick = { onSelectEmbeddedTrack(track) }
                                    )
                                }
                            }

                            if (filteredSubs.isNotEmpty()) {
                                item {
                                    Text(
                                        text = if (isArabic) "ترجمات إضافات Stremio (OpenSubtitles / SubDL)" else "Stremio Addon Subtitles",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.padding(top = 6.dp, bottom = 4.dp)
                                    )
                                }
                                items(filteredSubs, key = { it.id }) { sub ->
                                    SubtitleTrackRow(
                                        title = sub.languageName,
                                        subtitle = sub.providerName,
                                        isArabicHighlight = sub.isArabic,
                                        selected = activeSubtitleId == sub.id,
                                        onClick = { onSelectAddonSubtitle(sub) }
                                    )
                                }
                            } else if (embeddedTracks.isEmpty()) {
                                item {
                                    Text(
                                        text = if (isArabic) {
                                            "لم يتم العثور على ترجمات بعد. يمكنك اختيار ملف .srt من هاتفك أو التحقق من تفعيل OpenSubtitles v3 و SubDL."
                                        } else {
                                            "No subtitles returned yet. You can load a local .srt file or enable OpenSubtitles v3 / SubDL."
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(vertical = 16.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                1 -> {
                    // Tab 2: Live Sync (Delay) & Vertical Height Position
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        // Sync / Delay card
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, GlassBorder, RoundedCornerShape(16.dp))
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(
                                            text = if (isArabic) "تقديم / تأخير التوقيت (Sync)" else "Subtitle Timing Delay",
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = if (isArabic) "يتطبق فوراً بدون تقطيع الفيديو" else "Applies live without reloading video",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    val delaySec = subtitleDelayMs / 1000.0
                                    val sign = if (subtitleDelayMs > 0) "+" else ""
                                    BadgePill(
                                        text = String.format(Locale.US, "%s%.1fs", sign, delaySec),
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.primary
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    listOf(-1000L to "-1s", -500L to "-0.5s", -100L to "-0.1s").forEach { (delta, lbl) ->
                                        OutlinedButton(
                                            onClick = { onAdjustDelayMs(delta) },
                                            contentPadding = PaddingValues(horizontal = 4.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(40.dp)
                                        ) {
                                            Text(lbl, style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    IconButton(
                                        onClick = onResetDelay,
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                            .testTag("sub_delay_reset")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Refresh,
                                            contentDescription = if (isArabic) "إعادة ضبط" else "Reset",
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    listOf(100L to "+0.1s", 500L to "+0.5s", 1000L to "+1s").forEach { (delta, lbl) ->
                                        OutlinedButton(
                                            onClick = { onAdjustDelayMs(delta) },
                                            contentPadding = PaddingValues(horizontal = 4.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(40.dp)
                                        ) {
                                            Text(lbl, style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                        }

                        // Vertical Height Position card
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, GlassBorder, RoundedCornerShape(16.dp))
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
                                        text = if (isArabic) "ارتفاع مكان الترجمة (تطليع / تنزيل)" else "Subtitle Vertical Position",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    BadgePill(
                                        text = "${subtitleBottomPaddingDp.toInt()} dp",
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.secondary
                                    )
                                }

                                Slider(
                                    value = subtitleBottomPaddingDp,
                                    onValueChange = onChangeBottomPadding,
                                    valueRange = 12f..180f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = MaterialTheme.colorScheme.primary,
                                        activeTrackColor = MaterialTheme.colorScheme.primary
                                    ),
                                    modifier = Modifier.testTag("sub_height_slider")
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    FilledTonalButton(
                                        onClick = { onChangeBottomPadding((subtitleBottomPaddingDp + 14f).coerceAtMost(180f)) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(42.dp)
                                            .testTag("sub_move_up_button")
                                    ) {
                                        Icon(Icons.Filled.ArrowUpward, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(if (isArabic) "تطليع للأعلى" else "Move Up")
                                    }
                                    OutlinedButton(
                                        onClick = { onChangeBottomPadding((subtitleBottomPaddingDp - 14f).coerceAtLeast(12f)) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(42.dp)
                                            .testTag("sub_move_down_button")
                                    ) {
                                        Icon(Icons.Filled.ArrowDownward, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(if (isArabic) "تنزيل للأسفل" else "Move Down")
                                    }
                                }
                            }
                        }
                    }
                }

                2 -> {
                    // Tab 3: Subtitle Appearance (Font size, Color, Background opacity, Bold + Live Preview)
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        // Mini live preview box
                        val previewColor = subtitleColorForIndex(subtitleColorIndex)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(68.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.Black),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black.copy(alpha = subtitleBgOpacity))
                                    .padding(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = if (isArabic) "معاينة شكل الترجمة العربية على الشاشة" else "Live Subtitle Style Preview",
                                    color = previewColor,
                                    fontFamily = CairoFontFamily,
                                    fontSize = subtitleFontSizeSp.coerceAtMost(24f).sp,
                                    fontWeight = if (subtitleBold) FontWeight.Bold else FontWeight.Medium,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (isArabic) "حجم الخط: ${subtitleFontSizeSp.toInt()}sp" else "Font Size: ${subtitleFontSizeSp.toInt()}sp",
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                        Slider(
                            value = subtitleFontSizeSp,
                            onValueChange = onChangeFontSize,
                            valueRange = 14f..34f,
                            modifier = Modifier.testTag("sub_size_slider")
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (isArabic) "شفافية الخلفية: ${(subtitleBgOpacity * 100).toInt()}%" else "Background Opacity: ${(subtitleBgOpacity * 100).toInt()}%",
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                        Slider(
                            value = subtitleBgOpacity,
                            onValueChange = onChangeBgOpacity,
                            valueRange = 0f..0.9f
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (isArabic) "لون النص" else "Text Color",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                listOf(
                                    0 to Color.White,
                                    1 to GoldRating,
                                    2 to CyanAccent
                                ).forEach { (idx, color) ->
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(color)
                                            .border(
                                                width = if (subtitleColorIndex == idx) 3.dp else 1.dp,
                                                color = if (subtitleColorIndex == idx) MaterialTheme.colorScheme.primary else GlassBorder,
                                                shape = CircleShape
                                            )
                                            .clickable { onChangeColorIndex(idx) }
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (isArabic) "خط عريض (Bold)" else "Bold Text",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Switch(checked = subtitleBold, onCheckedChange = onChangeBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubtitleTrackRow(
    title: String,
    subtitle: String,
    isArabicHighlight: Boolean,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
        else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(
                width = 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else GlassBorder,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (isArabicHighlight) {
                        BadgePill(
                            text = "AR",
                            containerColor = EmeraldContainer,
                            contentColor = EmeraldVerified
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (selected) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

fun subtitleColorForIndex(index: Int): Color = when (index) {
    1 -> GoldRating
    2 -> CyanAccent
    else -> Color.White
}
