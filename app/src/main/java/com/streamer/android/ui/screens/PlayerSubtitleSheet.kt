package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay5
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SubtitlesOff
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CairoFontFamily
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.theme.subtitleFontFamilyForId
import com.streamer.android.ui.theme.subtitleFontLabelForId
import java.util.Locale

data class EmbeddedTrackOption(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String,
    val language: String?
)

/**
 * Landscape-optimized, non-swipe-dismissible Cinema Subtitle Studio dialog.
 * Keeps headers ultra-compact so the scrollable list of subtitle tracks gets maximum screen height
 * even on short horizontal phone screens, and switches Sync/Style tabs to 2-column landscape layout.
 */
@Composable
fun PlayerSubtitleStudioSheet(
    availableSubtitles: List<SubtitleTrack>,
    embeddedTracks: List<EmbeddedTrackOption>,
    activeSubtitleId: String?,
    activeEmbeddedKey: String?,
    isLoadingSubtitle: Boolean,
    isRefreshingOnlineSubtitles: Boolean = false,
    subtitleStatusMessage: String?,
    subtitleDelayMs: Long,
    subtitleBottomPaddingDp: Float,
    subtitleFontSizeSp: Float,
    subtitleColorIndex: Int,
    subtitleBgOpacity: Float,
    subtitleBold: Boolean,
    subtitleFontId: Int = 0,
    subtitleOutlineWidth: Float = 2.6f,
    subtitleOutlineColorIndex: Int = 0,
    subtitleShadowBlur: Float = 4.0f,
    subtitleBgCornerRadiusDp: Float = 10f,
    onRefreshOnlineSubtitles: (() -> Unit)? = null,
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
    onChangeFontId: (Int) -> Unit = {},
    onChangeOutlineWidth: (Float) -> Unit = {},
    onChangeOutlineColorIndex: (Int) -> Unit = {},
    onChangeShadowBlur: (Float) -> Unit = {},
    onChangeBgCornerRadius: (Float) -> Unit = {},
    onApplyPreset: (Int) -> Unit = {},
    onOpenLiveSyncHud: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val isArabic = LocalAppStrings.current.isArabic
    var selectedTab by remember { mutableIntStateOf(0) }
    var subFilterQuery by remember { mutableStateOf("") }
    // 0 = All, 1 = Arabic only, 2 = SubSource only
    var quickSubFilter by remember { mutableIntStateOf(0) }

    val totalCount = availableSubtitles.size + embeddedTracks.size
    val tabs = if (isArabic) {
        listOf("المصادر ($totalCount)", "التوقيت والارتفاع", "المظهر والخط")
    } else {
        listOf("Tracks ($totalCount)", "Sync & Height", "Style")
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            val isLandscape = maxWidth > maxHeight
            val panelWidthFraction = if (isLandscape) 0.88f else 0.96f
            val panelHeightFraction = if (isLandscape) 0.94f else 0.86f

            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier
                    .fillMaxWidth(panelWidthFraction)
                    .fillMaxHeight(panelHeightFraction)
                    .testTag("subtitle_studio_sheet")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    // Ultra-compact single-row Top Bar: Title + Inline Pill Tabs + Close X
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (isArabic) "استوديو الترجمة" else "Subtitles",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )

                        if (isLandscape) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Row(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                tabs.forEachIndexed { idx, label ->
                                    CompactStudioTabPill(
                                        label = label,
                                        selected = selectedTab == idx,
                                        onClick = {
                                            when (idx) {
                                                1 -> onOpenLiveSyncHud(0)
                                                2 -> onOpenLiveSyncHud(1)
                                                else -> selectedTab = idx
                                            }
                                        },
                                        modifier = Modifier.testTag("sub_studio_tab_$idx")
                                    )
                                }
                            }
                        } else {
                            Spacer(modifier = Modifier.weight(1f))
                        }

                        if (onRefreshOnlineSubtitles != null) {
                            IconButton(
                                onClick = onRefreshOnlineSubtitles,
                                enabled = !isRefreshingOnlineSubtitles,
                                modifier = Modifier
                                    .size(38.dp)
                                    .testTag("sub_studio_refresh_online_button")
                            ) {
                                if (isRefreshingOnlineSubtitles) {
                                    CircularProgressIndicator(
                                        color = CyanAccent,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(18.dp)
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.Refresh,
                                        contentDescription = if (isArabic) "جلب ترجمات من الإنترنت" else "Fetch online subtitles",
                                        tint = CyanAccent
                                    )
                                }
                            }
                        }

                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .size(38.dp)
                                .testTag("sub_studio_close_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = if (isArabic) "إغلاق" else "Close",
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    if (!isLandscape) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            tabs.forEachIndexed { idx, label ->
                                CompactStudioTabPill(
                                    label = label,
                                    selected = selectedTab == idx,
                                    onClick = {
                                        when (idx) {
                                            1 -> onOpenLiveSyncHud(0)
                                            2 -> onOpenLiveSyncHud(1)
                                            else -> selectedTab = idx
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("sub_studio_tab_$idx")
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    HorizontalDivider(color = GlassBorder)
                    Spacer(modifier = Modifier.height(8.dp))

                    when (selectedTab) {
                        0 -> {
                            // TAB 0: Tracks List — Compact single toolbar + huge scrollable LazyColumn!
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                // Single compact horizontal bar: Search input + Local File + Off
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // Compact 40dp glass search field (instead of 64dp OutlinedTextField)
                                    Row(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(MaterialTheme.colorScheme.surfaceContainer)
                                            .border(1.dp, GlassBorder, RoundedCornerShape(12.dp))
                                            .padding(horizontal = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Search,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Box(modifier = Modifier.weight(1f)) {
                                            if (subFilterQuery.isEmpty()) {
                                                Text(
                                                    text = if (isArabic) "ابحث (عربي، SubSource، OpenSubtitles)..." else "Filter language or provider...",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            BasicTextField(
                                                value = subFilterQuery,
                                                onValueChange = { subFilterQuery = it },
                                                singleLine = true,
                                                textStyle = TextStyle(
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    fontSize = 13.sp,
                                                    fontFamily = CairoFontFamily
                                                ),
                                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                        if (subFilterQuery.isNotEmpty()) {
                                            Icon(
                                                imageVector = Icons.Filled.Clear,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .clickable { subFilterQuery = "" }
                                            )
                                        }
                                    }

                                    FilledTonalButton(
                                        onClick = onPickLocalSubtitleFile,
                                        contentPadding = PaddingValues(horizontal = 10.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .height(40.dp)
                                            .testTag("sub_local_file_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.FolderOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = if (isArabic) "ملف .srt" else "Local",
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1
                                        )
                                    }

                                    OutlinedButton(
                                        onClick = onDisableSubtitles,
                                        contentPadding = PaddingValues(horizontal = 10.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .height(40.dp)
                                            .testTag("sub_off_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.SubtitlesOff,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = if (isArabic) "إيقاف" else "Off",
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }
                                }

                                // Compact inline status + quick filter chips (All / Arabic / SubSource)
                                val hasArabic = remember(availableSubtitles) { availableSubtitles.any { it.isArabic } }
                                val hasSubSource = remember(availableSubtitles) {
                                    availableSubtitles.any { it.providerName.contains("SubSource", ignoreCase = true) }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    FilterChip(
                                        selected = quickSubFilter == 0,
                                        onClick = { quickSubFilter = 0 },
                                        label = { Text(if (isArabic) "الكل" else "All", style = MaterialTheme.typography.labelSmall) },
                                        modifier = Modifier.height(30.dp)
                                    )
                                    if (hasArabic) {
                                        FilterChip(
                                            selected = quickSubFilter == 1,
                                            onClick = { quickSubFilter = if (quickSubFilter == 1) 0 else 1 },
                                            label = { Text(if (isArabic) "عربي فقط" else "Arabic", style = MaterialTheme.typography.labelSmall) },
                                            modifier = Modifier.height(30.dp)
                                        )
                                    }
                                    if (hasSubSource) {
                                        FilterChip(
                                            selected = quickSubFilter == 2,
                                            onClick = { quickSubFilter = if (quickSubFilter == 2) 0 else 2 },
                                            label = { Text("SubSource", style = MaterialTheme.typography.labelSmall) },
                                            modifier = Modifier.height(30.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.weight(1f))
                                    if (isLoadingSubtitle) {
                                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    } else if (!subtitleStatusMessage.isNullOrBlank()) {
                                        Text(
                                            text = subtitleStatusMessage,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                val filteredSubs = remember(availableSubtitles, subFilterQuery, quickSubFilter) {
                                    val q = subFilterQuery.trim().lowercase(Locale.US)
                                    availableSubtitles.filter { sub ->
                                        val matchesQuick = when (quickSubFilter) {
                                            1 -> sub.isArabic
                                            2 -> sub.providerName.contains("SubSource", ignoreCase = true)
                                            else -> true
                                        }
                                        val matchesQuery = q.isBlank() ||
                                            sub.languageName.lowercase(Locale.US).contains(q) ||
                                            sub.languageCode.lowercase(Locale.US).contains(q) ||
                                            sub.providerName.lowercase(Locale.US).contains(q) ||
                                            (q.contains("عرب") && sub.isArabic)
                                        matchesQuick && matchesQuery
                                    }
                                }

                                // FULL-HEIGHT SCROLLABLE SUBTITLE LIST (weight(1f) fills all remaining space!)
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (embeddedTracks.isNotEmpty()) {
                                        item {
                                            Text(
                                                text = if (isArabic) "ترجمات مدمجة في الفيديو (${embeddedTracks.size})" else "Embedded Video Subtitles (${embeddedTracks.size})",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.secondary,
                                                modifier = Modifier.padding(vertical = 2.dp)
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
                                                text = if (isArabic) "ترجمات الإضافات (${filteredSubs.size})" else "Addon Subtitles (${filteredSubs.size})",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.secondary,
                                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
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
                                                    "لم يتم العثور على ترجمات مطابقة. يمكنك اختيار ملف .srt من هاتفك أو إضافة مفتاح SubSource API من الإعدادات."
                                                } else {
                                                    "No matching subtitles found. Load a local .srt file or configure SubSource API in Settings."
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
                            // TAB 1: Live Sync (Delay) & Vertical Height Position (2-column in landscape!)
                            val scrollState = rememberScrollState()
                            if (isLandscape) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .verticalScroll(scrollState),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    SyncDelayCard(
                                        isArabic = isArabic,
                                        subtitleDelayMs = subtitleDelayMs,
                                        onAdjustDelayMs = onAdjustDelayMs,
                                        onResetDelay = onResetDelay,
                                        modifier = Modifier.weight(1f)
                                    )
                                    VerticalPositionCard(
                                        isArabic = isArabic,
                                        subtitleBottomPaddingDp = subtitleBottomPaddingDp,
                                        onChangeBottomPadding = onChangeBottomPadding,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            } else {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .verticalScroll(scrollState),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    SyncDelayCard(
                                        isArabic = isArabic,
                                        subtitleDelayMs = subtitleDelayMs,
                                        onAdjustDelayMs = onAdjustDelayMs,
                                        onResetDelay = onResetDelay,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    VerticalPositionCard(
                                        isArabic = isArabic,
                                        subtitleBottomPaddingDp = subtitleBottomPaddingDp,
                                        onChangeBottomPadding = onChangeBottomPadding,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }

                        2 -> {
                            // TAB 2: Pro Subtitle Style Studio (Presets + 5 Arabic Fonts + Outline + Shadow + Box + Colors)
                            val scrollState = rememberScrollState()
                            val previewColor = subtitleColorForIndex(subtitleColorIndex)
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .verticalScroll(scrollState),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                // Live Cinema Preview over textured dark-to-bright scene gradient
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(74.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(
                                            Brush.horizontalGradient(
                                                colors = listOf(
                                                    Color(0xFF0E1320),
                                                    Color(0xFF28344A),
                                                    Color(0xFF475773),
                                                    Color(0xFF1A2233)
                                                )
                                            )
                                        )
                                        .border(1.dp, GlassBorder, RoundedCornerShape(14.dp))
                                        .padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    StyledSubtitleText(
                                        text = if (isArabic) "معاينة حية للترجمة العربية بالحدود والخط" else "Live Styled Subtitle Preview",
                                        fontId = subtitleFontId,
                                        fontSizeSp = subtitleFontSizeSp.coerceAtMost(26f),
                                        isBold = subtitleBold,
                                        textColor = previewColor,
                                        outlineWidth = subtitleOutlineWidth,
                                        outlineColorIndex = subtitleOutlineColorIndex,
                                        shadowBlur = subtitleShadowBlur,
                                        bgOpacity = subtitleBgOpacity,
                                        bgCornerRadiusDp = subtitleBgCornerRadiusDp
                                    )
                                }

                                // 1) One-Tap Cinema Presets
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = if (isArabic) "قوالب جاهزة بضغطة واحدة" else "Quick Cinema Presets",
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                        color = Color.White
                                    )
                                    val presets = if (isArabic) {
                                        listOf(
                                            0 to "سينمائي كلاسيكي",
                                            1 to "أصفر ذهبي",
                                            2 to "زجاجي شفاف",
                                            3 to "تباين عالٍ"
                                        )
                                    } else {
                                        listOf(
                                            0 to "Classic Cinema",
                                            1 to "Cinema Gold",
                                            2 to "Frosted Pill",
                                            3 to "High Contrast"
                                        )
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        presets.forEach { (presetId, label) ->
                                            val dotColor = when (presetId) {
                                                1 -> GoldRating
                                                2 -> CyanAccent
                                                3 -> EmeraldVerified
                                                else -> Color.White
                                            }
                                            Surface(
                                                onClick = { onApplyPreset(presetId) },
                                                color = MaterialTheme.colorScheme.surfaceContainer,
                                                shape = RoundedCornerShape(11.dp),
                                                border = BorderStroke(1.dp, GlassBorder),
                                                modifier = Modifier.testTag("sub_preset_$presetId")
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(8.dp)
                                                            .clip(CircleShape)
                                                            .background(dotColor)
                                                    )
                                                    Text(
                                                        text = label,
                                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                                        color = Color.White,
                                                        maxLines = 1,
                                                        softWrap = false
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                // 2) Bundled Arabic Font Selector (24 Arabic fonts with live typeface preview!)
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = if (isArabic) "نوع الخط العربي (${com.streamer.android.ui.theme.SubtitleFontCatalog.all.size} خطاً)" else "Arabic Font Family (${com.streamer.android.ui.theme.SubtitleFontCatalog.all.size})",
                                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                            color = Color.White
                                        )
                                        Text(
                                            text = subtitleFontLabelForId(subtitleFontId, isArabic),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        com.streamer.android.ui.theme.SubtitleFontCatalog.all.forEach { fontOpt ->
                                            val selected = subtitleFontId == fontOpt.id
                                            Surface(
                                                onClick = { onChangeFontId(fontOpt.id) },
                                                color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surfaceContainer,
                                                shape = RoundedCornerShape(12.dp),
                                                border = BorderStroke(
                                                    1.dp,
                                                    if (selected) MaterialTheme.colorScheme.primary else GlassBorder
                                                ),
                                                modifier = Modifier.testTag("sub_font_${fontOpt.id}")
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                                    horizontalAlignment = Alignment.CenterHorizontally
                                                ) {
                                                    Text(
                                                        text = if (isArabic) fontOpt.labelAr else fontOpt.labelEn,
                                                        fontFamily = fontOpt.fontFamily,
                                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                        fontSize = 14.sp,
                                                        color = if (selected) Color.White else Color.White.copy(alpha = 0.88f),
                                                        maxLines = 1,
                                                        softWrap = false
                                                    )
                                                    Text(
                                                        text = if (isArabic) fontOpt.styleTagAr else fontOpt.styleTagEn,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontSize = 10.sp,
                                                        color = if (selected) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.55f),
                                                        maxLines = 1,
                                                        softWrap = false
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                // 3) Granular Style Sliders & Color Controls (2 columns in landscape)
                                if (isLandscape) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            SubtitleSizeAndOutlineSliders(
                                                isArabic = isArabic,
                                                subtitleFontSizeSp = subtitleFontSizeSp,
                                                subtitleOutlineWidth = subtitleOutlineWidth,
                                                subtitleShadowBlur = subtitleShadowBlur,
                                                onChangeFontSize = onChangeFontSize,
                                                onChangeOutlineWidth = onChangeOutlineWidth,
                                                onChangeShadowBlur = onChangeShadowBlur
                                            )
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            SubtitleBoxAndColorsControls(
                                                isArabic = isArabic,
                                                subtitleBgOpacity = subtitleBgOpacity,
                                                subtitleBgCornerRadiusDp = subtitleBgCornerRadiusDp,
                                                subtitleColorIndex = subtitleColorIndex,
                                                subtitleOutlineColorIndex = subtitleOutlineColorIndex,
                                                subtitleBold = subtitleBold,
                                                onChangeBgOpacity = onChangeBgOpacity,
                                                onChangeBgCornerRadius = onChangeBgCornerRadius,
                                                onChangeColorIndex = onChangeColorIndex,
                                                onChangeOutlineColorIndex = onChangeOutlineColorIndex,
                                                onChangeBold = onChangeBold
                                            )
                                        }
                                    }
                                } else {
                                    SubtitleSizeAndOutlineSliders(
                                        isArabic = isArabic,
                                        subtitleFontSizeSp = subtitleFontSizeSp,
                                        subtitleOutlineWidth = subtitleOutlineWidth,
                                        subtitleShadowBlur = subtitleShadowBlur,
                                        onChangeFontSize = onChangeFontSize,
                                        onChangeOutlineWidth = onChangeOutlineWidth,
                                        onChangeShadowBlur = onChangeShadowBlur
                                    )
                                    SubtitleBoxAndColorsControls(
                                        isArabic = isArabic,
                                        subtitleBgOpacity = subtitleBgOpacity,
                                        subtitleBgCornerRadiusDp = subtitleBgCornerRadiusDp,
                                        subtitleColorIndex = subtitleColorIndex,
                                        subtitleOutlineColorIndex = subtitleOutlineColorIndex,
                                        subtitleBold = subtitleBold,
                                        onChangeBgOpacity = onChangeBgOpacity,
                                        onChangeBgCornerRadius = onChangeBgCornerRadius,
                                        onChangeColorIndex = onChangeColorIndex,
                                        onChangeOutlineColorIndex = onChangeOutlineColorIndex,
                                        onChangeBold = onChangeBold
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactStudioTabPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else GlassBorder),
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 12.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                ),
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SyncDelayCard(
    isArabic: Boolean,
    subtitleDelayMs: Long,
    onAdjustDelayMs: (Long) -> Unit,
    onResetDelay: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, GlassBorder),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isArabic) "تقديم / تأخير التوقيت" else "Subtitle Sync Delay",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (isArabic) "يتطبق فوراً بدون تقطيع" else "Applies live instantly",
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
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                listOf(-1000L to "-1s", -500L to "-0.5s", -100L to "-0.1s").forEach { (delta, lbl) ->
                    OutlinedButton(
                        onClick = { onAdjustDelayMs(delta) },
                        contentPadding = PaddingValues(horizontal = 2.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                    ) {
                        Text(lbl, style = MaterialTheme.typography.labelSmall)
                    }
                }
                IconButton(
                    onClick = onResetDelay,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .testTag("sub_delay_reset")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = if (isArabic) "إعادة ضبط" else "Reset",
                        modifier = Modifier.size(16.dp)
                    )
                }
                listOf(100L to "+0.1s", 500L to "+0.5s", 1000L to "+1s").forEach { (delta, lbl) ->
                    OutlinedButton(
                        onClick = { onAdjustDelayMs(delta) },
                        contentPadding = PaddingValues(horizontal = 2.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                    ) {
                        Text(lbl, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun VerticalPositionCard(
    isArabic: Boolean,
    subtitleBottomPaddingDp: Float,
    onChangeBottomPadding: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, GlassBorder),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isArabic) "ارتفاع الترجمة على الشاشة" else "Vertical Position",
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
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = { onChangeBottomPadding((subtitleBottomPaddingDp + 14f).coerceAtMost(180f)) },
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .testTag("sub_move_up_button")
                ) {
                    Icon(Icons.Filled.ArrowUpward, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(if (isArabic) "تطليع" else "Up", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = { onChangeBottomPadding((subtitleBottomPaddingDp - 14f).coerceAtLeast(12f)) },
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .testTag("sub_move_down_button")
                ) {
                    Icon(Icons.Filled.ArrowDownward, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(if (isArabic) "تنزيل" else "Down", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun SubtitleSizeAndOutlineSliders(
    isArabic: Boolean,
    subtitleFontSizeSp: Float,
    subtitleOutlineWidth: Float,
    subtitleShadowBlur: Float,
    onChangeFontSize: (Float) -> Unit,
    onChangeOutlineWidth: (Float) -> Unit,
    onChangeShadowBlur: (Float) -> Unit
) {
    Text(
        text = if (isArabic) "حجم الخط: ${subtitleFontSizeSp.toInt()}sp" else "Font Size: ${subtitleFontSizeSp.toInt()}sp",
        style = MaterialTheme.typography.titleSmall
    )
    Slider(
        value = subtitleFontSizeSp.coerceIn(13f, 40f),
        onValueChange = onChangeFontSize,
        valueRange = 13f..40f,
        modifier = Modifier.testTag("sub_size_slider")
    )

    Text(
        text = if (isArabic) {
            "سمك حدود النص (Outline): ${String.format(Locale.US, "%.1f", subtitleOutlineWidth)}"
        } else {
            "Text Outline Stroke: ${String.format(Locale.US, "%.1f", subtitleOutlineWidth)}"
        },
        style = MaterialTheme.typography.titleSmall
    )
    Slider(
        value = subtitleOutlineWidth.coerceIn(0f, 6f),
        onValueChange = onChangeOutlineWidth,
        valueRange = 0f..6f,
        modifier = Modifier.testTag("sub_outline_slider")
    )

    Text(
        text = if (isArabic) "ظل النص: ${subtitleShadowBlur.toInt()}" else "Drop Shadow: ${subtitleShadowBlur.toInt()}",
        style = MaterialTheme.typography.titleSmall
    )
    Slider(
        value = subtitleShadowBlur.coerceIn(0f, 12f),
        onValueChange = onChangeShadowBlur,
        valueRange = 0f..12f,
        modifier = Modifier.testTag("sub_shadow_slider")
    )
}

@Composable
private fun SubtitleBoxAndColorsControls(
    isArabic: Boolean,
    subtitleBgOpacity: Float,
    subtitleBgCornerRadiusDp: Float,
    subtitleColorIndex: Int,
    subtitleOutlineColorIndex: Int,
    subtitleBold: Boolean,
    onChangeBgOpacity: (Float) -> Unit,
    onChangeBgCornerRadius: (Float) -> Unit,
    onChangeColorIndex: (Int) -> Unit,
    onChangeOutlineColorIndex: (Int) -> Unit,
    onChangeBold: (Boolean) -> Unit
) {
    Text(
        text = if (isArabic) "شفافية الخلفية: ${(subtitleBgOpacity * 100).toInt()}%" else "Background Opacity: ${(subtitleBgOpacity * 100).toInt()}%",
        style = MaterialTheme.typography.titleSmall
    )
    Slider(
        value = subtitleBgOpacity.coerceIn(0f, 0.92f),
        onValueChange = onChangeBgOpacity,
        valueRange = 0f..0.92f
    )

    if (subtitleBgOpacity > 0.02f) {
        Text(
            text = if (isArabic) "تدوير زوايا الخلفية: ${subtitleBgCornerRadiusDp.toInt()}dp" else "Box Corner Radius: ${subtitleBgCornerRadiusDp.toInt()}dp",
            style = MaterialTheme.typography.titleSmall
        )
        Slider(
            value = subtitleBgCornerRadiusDp.coerceIn(0f, 22f),
            onValueChange = onChangeBgCornerRadius,
            valueRange = 0f..22f
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (isArabic) "لون النص" else "Text Color",
            style = MaterialTheme.typography.titleSmall
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                0 to Color.White,
                1 to GoldRating,
                2 to CyanAccent,
                3 to Color(0xFF9AF5C4),
                4 to Color(0xFFFFB86C)
            ).forEach { (idx, color) ->
                Box(
                    modifier = Modifier
                        .size(28.dp)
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
            text = if (isArabic) "لون الحدود" else "Outline Color",
            style = MaterialTheme.typography.titleSmall
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                0 to Color.Black,
                1 to Color(0xFF0A1432),
                2 to Color(0xFF2B3040)
            ).forEach { (idx, color) ->
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(color)
                        .border(
                            width = if (subtitleOutlineColorIndex == idx) 3.dp else 1.2.dp,
                            color = if (subtitleOutlineColorIndex == idx) CyanAccent else Color.White.copy(alpha = 0.4f),
                            shape = CircleShape
                        )
                        .clickable { onChangeOutlineColorIndex(idx) }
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
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .border(
                width = 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else GlassBorder,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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
    3 -> Color(0xFF9AF5C4)
    4 -> Color(0xFFFFB86C)
    else -> Color.White
}

/**
 * Unified, compact, semi-transparent side HUD for BOTH:
 * - Tab 0: Live Subtitle Timing (Sync) & Vertical Height
 * - Tab 1: Live Subtitle Style & Font (Presets, 5 Fonts, Size, Colors, Outline, Shadow, Background)
 *
 * Rendered directly on top of the video WITHOUT any dark scrim so the user watches the live video
 * and sees every timing, height, font, color, and box change in real time without obstruction!
 */
@Composable
fun LiveSubtitleSyncHeightHud(
    isPlaying: Boolean,
    isExternalSubtitleActive: Boolean,
    subtitleDelayMs: Long,
    subtitleBottomPaddingDp: Float,
    initialTab: Int = 0,
    onActiveTabChanged: (Int) -> Unit = {},
    subtitleFontSizeSp: Float = 21f,
    subtitleColorIndex: Int = 0,
    subtitleBgOpacity: Float = 0.35f,
    subtitleBold: Boolean = true,
    subtitleFontId: Int = 0,
    subtitleOutlineWidth: Float = 2.6f,
    subtitleOutlineColorIndex: Int = 0,
    subtitleShadowBlur: Float = 4.0f,
    subtitleBgCornerRadiusDp: Float = 10f,
    onTogglePlayPause: () -> Unit,
    onRewind5s: () -> Unit,
    onFlipSide: () -> Unit,
    onOpenTracksStudio: () -> Unit,
    onAdjustDelayMs: (Long) -> Unit,
    onResetDelay: () -> Unit,
    onChangeBottomPadding: (Float) -> Unit,
    onChangeFontSize: (Float) -> Unit = {},
    onChangeColorIndex: (Int) -> Unit = {},
    onChangeBgOpacity: (Float) -> Unit = {},
    onChangeBold: (Boolean) -> Unit = {},
    onChangeFontId: (Int) -> Unit = {},
    onChangeOutlineWidth: (Float) -> Unit = {},
    onChangeOutlineColorIndex: (Int) -> Unit = {},
    onChangeShadowBlur: (Float) -> Unit = {},
    onChangeBgCornerRadius: (Float) -> Unit = {},
    onApplyPreset: (Int) -> Unit = {},
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isArabic = LocalAppStrings.current.isArabic
    val scrollState = rememberScrollState()
    var activeTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 1)) }

    Surface(
        color = Color(0xAA0B0E17),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
        modifier = modifier
            .width(272.dp)
            .testTag("live_subtitle_sync_hud")
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(scrollState)
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Compact Top Mini-Controls: Play/Pause, -5s, Flip Side, Open Tracks, Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onTogglePlayPause,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f))
                            .testTag("hud_play_pause_button")
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = onRewind5s,
                        modifier = Modifier
                            .size(34.dp)
                            .testTag("hud_rewind_5s_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Replay5,
                            contentDescription = "-5s",
                            tint = Color.White,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    IconButton(
                        onClick = onFlipSide,
                        modifier = Modifier
                            .size(34.dp)
                            .testTag("hud_flip_side_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.SwapHoriz,
                            contentDescription = if (isArabic) "نقل للجهة الأخرى" else "Switch side",
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = onOpenTracksStudio,
                        modifier = Modifier
                            .size(34.dp)
                            .testTag("hud_open_tracks_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Subtitles,
                            contentDescription = if (isArabic) "مصادر الترجمة" else "Subtitle tracks",
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }

                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("hud_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = if (isArabic) "إغلاق" else "Close",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Unified 2-Tab Switcher: Timing & Height | Style & Font
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(11.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                listOf(
                    0 to (if (isArabic) "التوقيت والارتفاع" else "Sync & Height"),
                    1 to (if (isArabic) "المظهر والخط" else "Style & Font")
                ).forEach { (tabIdx, label) ->
                    val selected = activeTab == tabIdx
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                activeTab = tabIdx
                                onActiveTabChanged(tabIdx)
                            }
                            .testTag("hud_tab_$tabIdx")
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                ),
                                color = if (selected) Color.White else Color.White.copy(alpha = 0.78f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = Color.White.copy(alpha = 0.14f))

            if (activeTab == 0) {
                // TAB 0: Live Subtitle Timing Sync & Vertical Height
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isArabic) "التوقيت" else "Sync Delay",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val delaySec = subtitleDelayMs / 1000.0
                        val sign = if (subtitleDelayMs > 0) "+" else ""
                        BadgePill(
                            text = String.format(Locale.US, "%s%.1fs", sign, delaySec),
                            containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.30f),
                            contentColor = Color.White
                        )
                        if (subtitleDelayMs != 0L) {
                            IconButton(
                                onClick = onResetDelay,
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.14f))
                                    .testTag("hud_delay_reset_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = "Reset delay",
                                    tint = Color.White,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }

                if (!isExternalSubtitleActive) {
                    Text(
                        text = if (isArabic) "توقيت الترجمة يعمل مع الترجمات الخارجية (إضافات / .srt)" else "Timing works with external (.srt/addon) subtitles",
                        style = MaterialTheme.typography.labelSmall,
                        color = GoldRating.copy(alpha = 0.9f),
                        lineHeight = 14.sp
                    )
                }

                // Fine Timing Row: -0.5s, -0.1s, +0.1s, +0.5s
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(
                        -500L to "-0.5",
                        -100L to "-0.1",
                        100L to "+0.1",
                        500L to "+0.5"
                    ).forEach { (delta, lbl) ->
                        HudStepChip(
                            label = lbl,
                            accent = delta > 0L,
                            onClick = { onAdjustDelayMs(delta) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // Coarse Timing Row: -5s, -1s, +1s, +5s
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(
                        -5000L to "-5s",
                        -1000L to "-1s",
                        1000L to "+1s",
                        5000L to "+5s"
                    ).forEach { (delta, lbl) ->
                        HudStepChip(
                            label = lbl,
                            accent = delta > 0L,
                            onClick = { onAdjustDelayMs(delta) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                HorizontalDivider(color = Color.White.copy(alpha = 0.14f))

                // Live Vertical Height Position
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isArabic) "الارتفاع" else "Height",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                    BadgePill(
                        text = "${subtitleBottomPaddingDp.toInt()} dp",
                        containerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.28f),
                        contentColor = Color.White
                    )
                }

                Slider(
                    value = subtitleBottomPaddingDp.coerceIn(12f, 220f),
                    onValueChange = onChangeBottomPadding,
                    valueRange = 12f..220f,
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(28.dp)
                        .testTag("hud_height_slider")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        color = Color.White.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onChangeBottomPadding((subtitleBottomPaddingDp + 10f).coerceAtMost(220f)) }
                            .testTag("hud_height_up_button")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ArrowUpward,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = if (isArabic) "أعلى" else "Up",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White
                            )
                        }
                    }
                    Surface(
                        color = Color.White.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onChangeBottomPadding((subtitleBottomPaddingDp - 10f).coerceAtLeast(12f)) }
                            .testTag("hud_height_down_button")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ArrowDownward,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = if (isArabic) "أسفل" else "Down",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White
                            )
                        }
                    }
                }
            } else {
                // TAB 1: Live Subtitle Style & Font (Non-blocking Side HUD!)
                // 1) Quick One-Tap Presets (2x2 compact grid)
                Text(
                    text = if (isArabic) "قوالب سريعة" else "Presets",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = Color.White.copy(alpha = 0.9f)
                )
                val presets = if (isArabic) {
                    listOf(0 to "كلاسيكي", 1 to "ذهبي", 2 to "زجاجي", 3 to "تباين عالٍ")
                } else {
                    listOf(0 to "Classic", 1 to "Gold", 2 to "Frosted", 3 to "Contrast")
                }
                presets.chunked(2).forEach { rowPresets ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        rowPresets.forEach { (presetId, label) ->
                            val dotColor = when (presetId) {
                                1 -> GoldRating
                                2 -> CyanAccent
                                3 -> EmeraldVerified
                                else -> Color.White
                            }
                            Surface(
                                color = Color.White.copy(alpha = 0.11f),
                                shape = RoundedCornerShape(9.dp),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .clickable { onApplyPreset(presetId) }
                                    .testTag("hud_preset_$presetId")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(dotColor)
                                    )
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }

                // 2) Bundled Arabic Fonts horizontal selector (all 24 Arabic fonts)
                Text(
                    text = if (isArabic) "نوع الخط (${com.streamer.android.ui.theme.SubtitleFontCatalog.all.size})" else "Font (${com.streamer.android.ui.theme.SubtitleFontCatalog.all.size})",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = Color.White.copy(alpha = 0.9f)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    com.streamer.android.ui.theme.SubtitleFontCatalog.all.forEach { fontOpt ->
                        val selected = subtitleFontId == fontOpt.id
                        Surface(
                            color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.10f),
                            shape = RoundedCornerShape(9.dp),
                            border = BorderStroke(
                                1.dp,
                                if (selected) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.18f)
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .clickable { onChangeFontId(fontOpt.id) }
                                .testTag("hud_font_${fontOpt.id}")
                        ) {
                            Text(
                                text = if (isArabic) fontOpt.labelAr else fontOpt.labelEn,
                                fontFamily = fontOpt.fontFamily,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                fontSize = 12.5.sp,
                                color = Color.White,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }

                HorizontalDivider(color = Color.White.copy(alpha = 0.12f))

                // 3) Size + Bold toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isArabic) "الحجم: ${subtitleFontSizeSp.toInt()}sp" else "Size: ${subtitleFontSizeSp.toInt()}sp",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                    Surface(
                        color = if (subtitleBold) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.10f),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(
                            1.dp,
                            if (subtitleBold) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.2f)
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onChangeBold(!subtitleBold) }
                            .testTag("hud_bold_toggle")
                    ) {
                        Text(
                            text = if (isArabic) "عريض B" else "Bold B",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.ExtraBold),
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                Slider(
                    value = subtitleFontSizeSp.coerceIn(13f, 40f),
                    onValueChange = onChangeFontSize,
                    valueRange = 13f..40f,
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp)
                        .testTag("hud_size_slider")
                )

                // 4) Text Color & Outline Color Swatches
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isArabic) "لون النص" else "Color",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            0 to Color.White,
                            1 to GoldRating,
                            2 to CyanAccent,
                            3 to Color(0xFF9AF5C4),
                            4 to Color(0xFFFFB86C)
                        ).forEach { (idx, color) ->
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(color)
                                    .border(
                                        width = if (subtitleColorIndex == idx) 2.5.dp else 1.dp,
                                        color = if (subtitleColorIndex == idx) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.35f),
                                        shape = CircleShape
                                    )
                                    .clickable { onChangeColorIndex(idx) }
                                    .testTag("hud_text_color_$idx")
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
                        text = if (isArabic) "لون الحدود" else "Outline",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            0 to Color.Black,
                            1 to Color(0xFF0A1432),
                            2 to Color(0xFF2B3040)
                        ).forEach { (idx, color) ->
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(color)
                                    .border(
                                        width = if (subtitleOutlineColorIndex == idx) 2.5.dp else 1.dp,
                                        color = if (subtitleOutlineColorIndex == idx) CyanAccent else Color.White.copy(alpha = 0.4f),
                                        shape = CircleShape
                                    )
                                    .clickable { onChangeOutlineColorIndex(idx) }
                                    .testTag("hud_outline_color_$idx")
                            )
                        }
                    }
                }

                // 5) Outline Width, Shadow Blur, Background Opacity & Corner Radius
                HudCompactSliderRow(
                    label = if (isArabic) "سمك الحدود" else "Stroke",
                    valueLabel = String.format(Locale.US, "%.1f", subtitleOutlineWidth),
                    value = subtitleOutlineWidth.coerceIn(0f, 6f),
                    range = 0f..6f,
                    onValueChange = onChangeOutlineWidth
                )

                HudCompactSliderRow(
                    label = if (isArabic) "الظل" else "Shadow",
                    valueLabel = "${subtitleShadowBlur.toInt()}",
                    value = subtitleShadowBlur.coerceIn(0f, 12f),
                    range = 0f..12f,
                    onValueChange = onChangeShadowBlur
                )

                HudCompactSliderRow(
                    label = if (isArabic) "شفافية الخلفية" else "Background",
                    valueLabel = "${(subtitleBgOpacity * 100).toInt()}%",
                    value = subtitleBgOpacity.coerceIn(0f, 0.92f),
                    range = 0f..0.92f,
                    onValueChange = onChangeBgOpacity
                )

                if (subtitleBgOpacity > 0.02f) {
                    HudCompactSliderRow(
                        label = if (isArabic) "زوايا الخلفية" else "Corners",
                        valueLabel = "${subtitleBgCornerRadiusDp.toInt()}dp",
                        value = subtitleBgCornerRadiusDp.coerceIn(0f, 22f),
                        range = 0f..22f,
                        onValueChange = onChangeBgCornerRadius
                    )
                }
            }
        }
    }
}

@Composable
private fun HudCompactSliderRow(
    label: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White.copy(alpha = 0.88f)
            )
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = CyanAccent
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = Color.White.copy(alpha = 0.24f)
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp)
        )
    }
}

@Composable
private fun HudStepChip(
    label: String,
    accent: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (accent) MaterialTheme.colorScheme.primary.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.12f),
        shape = RoundedCornerShape(9.dp),
        border = BorderStroke(
            1.dp,
            if (accent) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.18f)
        ),
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = Color.White,
                maxLines = 1
            )
        }
    }
}
