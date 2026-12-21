package com.streamer.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SubtitlesOff
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.streamer.android.data.model.BatchArabicScanState
import com.streamer.android.data.probe.subtitle.SubtitleProbeUiState
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import java.util.Locale

/**
 * Compact per-stream manual button that triggers the 100% isolated embedded-subtitle probe
 * for ONE stream card only (never runs automatically, never touches playback/download engines).
 */
@Composable
fun SubtitleProbeTriggerChip(
    streamId: String,
    probeState: SubtitleProbeUiState,
    isAr: Boolean,
    onProbeClick: () -> Unit,
    onCancelClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isLoading = probeState is SubtitleProbeUiState.Loading
    val loaded = probeState as? SubtitleProbeUiState.Loaded
    val isError = probeState is SubtitleProbeUiState.Error

    val borderColor = when {
        isLoading -> CyanAccent
        loaded?.tracks?.hasFullArabicSubtitle == true -> EmeraldVerified.copy(alpha = 0.8f)
        loaded?.tracks?.hasArabicSubtitle == true -> GoldRating.copy(alpha = 0.8f)
        loaded != null -> CyanAccent.copy(alpha = 0.6f)
        isError -> GoldRating.copy(alpha = 0.65f)
        else -> CyanAccent.copy(alpha = 0.45f)
    }

    val containerColor = when {
        isLoading -> CyanAccent.copy(alpha = 0.14f)
        loaded?.tracks?.hasFullArabicSubtitle == true -> EmeraldContainer
        loaded?.tracks?.hasArabicSubtitle == true -> GoldRating.copy(alpha = 0.14f)
        loaded != null -> MaterialTheme.colorScheme.surfaceContainerHigh
        isError -> GoldRating.copy(alpha = 0.12f)
        else -> CyanAccent.copy(alpha = 0.08f)
    }

    val contentColor = when {
        isLoading -> CyanAccent
        loaded?.tracks?.hasFullArabicSubtitle == true -> EmeraldVerified
        loaded?.tracks?.hasArabicSubtitle == true -> GoldRating
        loaded != null -> CyanAccent
        isError -> GoldRating
        else -> CyanAccent
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(10.dp))
            .clickable {
                if (isLoading) onCancelClick() else onProbeClick()
            }
            .testTag("probe_subs_btn_$streamId")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            when {
                isLoading -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(13.dp),
                        strokeWidth = 2.dp,
                        color = CyanAccent
                    )
                    Text(
                        text = if (isAr) "إلغاء" else "Stop",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = CyanAccent
                    )
                }
                loaded?.tracks?.hasFullArabicSubtitle == true -> {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = if (isAr) "ترجمة عربية مدمجة" else "Arabic embedded",
                        tint = EmeraldVerified,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (isAr) "عربي مدمج" else "AR Sub",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = EmeraldVerified
                    )
                }
                loaded != null -> {
                    Icon(
                        imageVector = if (loaded.tracks.subtitleTracks.isNotEmpty()) {
                            Icons.Filled.Subtitles
                        } else {
                            Icons.Filled.SubtitlesOff
                        },
                        contentDescription = if (isAr) "إعادة فحص الترجمات" else "Re-check subtitles",
                        tint = contentColor,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (loaded.tracks.subtitleTracks.isNotEmpty()) {
                            val count = loaded.tracks.distinctSubtitleLanguages.size
                            if (isAr) "$count لغات" else "$count langs"
                        } else {
                            if (isAr) "بلا ترجمة" else "No subs"
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = contentColor
                    )
                }
                isError -> {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = if (isAr) "إعادة فحص الترجمات" else "Retry subtitle check",
                        tint = GoldRating,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (isAr) "إعادة الفحص" else "Retry",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = GoldRating
                    )
                }
                else -> {
                    Icon(
                        imageVector = Icons.Filled.Subtitles,
                        contentDescription = if (isAr) "فحص الترجمات المدمجة" else "Check embedded subtitles",
                        tint = CyanAccent,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (isAr) "ترجمات مدمجة" else "Subs",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = CyanAccent
                    )
                }
            }
        }
    }
}

/**
 * Expandable per-card result strip displaying verified embedded (and sidecar) subtitle languages
 * discovered by the isolated 64 KB container header prober.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubtitleProbeResultStrip(
    streamId: String,
    probeState: SubtitleProbeUiState,
    isAr: Boolean,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = probeState !is SubtitleProbeUiState.Idle,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier.fillMaxWidth()
    ) {
        when (probeState) {
            is SubtitleProbeUiState.Idle -> Unit

            is SubtitleProbeUiState.Loading -> {
                val accentColor = if (probeState.isRescueStage) GoldRating else CyanAccent
                Surface(
                    color = accentColor.copy(alpha = 0.09f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, accentColor.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("probe_subs_loading_$streamId")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = accentColor
                            )
                            Text(
                                text = if (isAr) probeState.stageLabelAr else probeState.stageLabelEn,
                                style = MaterialTheme.typography.labelSmall,
                                color = accentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (probeState.connectedPeers > 0) {
                                val peerText = if (probeState.connectedSeeds > 0) {
                                    if (isAr) "${probeState.connectedSeeds} مصدر • ${probeState.connectedPeers} أقران"
                                    else "${probeState.connectedSeeds}S / ${probeState.connectedPeers}P"
                                } else {
                                    if (isAr) "${probeState.connectedPeers} أقران"
                                    else "${probeState.connectedPeers} peers"
                                }
                                BadgePill(
                                    text = peerText,
                                    containerColor = accentColor.copy(alpha = 0.16f),
                                    contentColor = accentColor
                                )
                            }
                        }
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = if (isAr) "إلغاء" else "Cancel",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(start = 6.dp)
                                .size(18.dp)
                                .clickable(onClick = onCancel)
                        )
                    }
                }
            }

            is SubtitleProbeUiState.Error -> {
                Surface(
                    color = GoldRating.copy(alpha = 0.1f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, GoldRating.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("probe_subs_error_$streamId")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.WarningAmber,
                                contentDescription = null,
                                tint = GoldRating,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = if (isAr) probeState.messageAr else probeState.messageEn,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = if (isAr) "إعادة" else "Retry",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = GoldRating,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(onClick = onRetry)
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            is SubtitleProbeUiState.Loaded -> {
                val tracks = probeState.tracks
                val distinctSubs = tracks.distinctSubtitleLanguages
                val hasFullAr = tracks.hasFullArabicSubtitle
                val hasForcedAr = tracks.hasForcedOnlyArabic
                val elapsedLabel = when {
                    probeState.fromCache || probeState.elapsedMs <= 0L -> if (isAr) "فوري • محفوظ" else "cached"
                    else -> {
                        val sec = String.format(Locale.US, "%.1f", probeState.elapsedMs / 1000.0)
                        if (isAr) "${sec}ث" else "${sec}s"
                    }
                }

                val borderColor = when {
                    hasFullAr -> EmeraldVerified.copy(alpha = 0.6f)
                    hasForcedAr -> GoldRating.copy(alpha = 0.55f)
                    else -> GlassBorder
                }
                val bgColor = when {
                    hasFullAr -> EmeraldContainer.copy(alpha = 0.65f)
                    hasForcedAr -> GoldRating.copy(alpha = 0.1f)
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f)
                }

                Surface(
                    color = bgColor,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.9.dp, borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("probe_subs_result_$streamId")
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val headerText = when {
                                hasFullAr -> {
                                    val arTrack = tracks.subtitleTracks.firstOrNull { it.isArabic && !it.isForced }
                                    val codecSuffix = arTrack?.codec?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                                    val sidecarSuffix = if (arTrack?.isSidecarFile == true) {
                                        if (isAr) " • ملف مرفق" else " • sidecar"
                                    } else ""
                                    if (isAr) "✓ الترجمة العربية مدمجة$codecSuffix$sidecarSuffix"
                                    else "✓ Arabic subtitle embedded$codecSuffix$sidecarSuffix"
                                }
                                hasForcedAr -> {
                                    if (isAr) "العربية موجودة (مؤثرات/إجبارية فقط)"
                                    else "Arabic present (Forced/Signs only)"
                                }
                                distinctSubs.isNotEmpty() -> {
                                    if (isAr) "لا توجد عربية مدمجة (${distinctSubs.size} لغات أخرى)"
                                    else "No Arabic embedded (${distinctSubs.size} other languages)"
                                }
                                else -> {
                                    if (isAr) "لا توجد ترجمة مدمجة داخل هذا الملف"
                                    else "No embedded subtitles in this file"
                                }
                            }

                            Text(
                                text = headerText,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = when {
                                    hasFullAr -> EmeraldVerified
                                    hasForcedAr -> GoldRating
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )

                            Text(
                                text = "${tracks.containerFormat} • $elapsedLabel",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 6.dp)
                            )
                        }

                        if (distinctSubs.isNotEmpty()) {
                            val maxVisible = 7
                            val shown = distinctSubs.take(maxVisible)
                            val overflow = (distinctSubs.size - maxVisible).coerceAtLeast(0)

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                shown.forEach { sub ->
                                    val baseLabel = if (isAr) sub.languageNameAr else sub.languageNameEn
                                    val tagText = buildString {
                                        append(baseLabel)
                                        if (sub.isForced) append(if (isAr) " (مؤثرات)" else " (Forced)")
                                        else if (sub.isSidecarFile) append(if (isAr) " (ملف)" else " (File)")
                                    }
                                    val pillBg = when {
                                        sub.isArabic && !sub.isForced -> EmeraldVerified.copy(alpha = 0.22f)
                                        sub.isArabic -> GoldRating.copy(alpha = 0.22f)
                                        else -> MaterialTheme.colorScheme.surfaceContainerLowest
                                    }
                                    val pillFg = when {
                                        sub.isArabic && !sub.isForced -> EmeraldVerified
                                        sub.isArabic -> GoldRating
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    BadgePill(
                                        text = tagText,
                                        containerColor = pillBg,
                                        contentColor = pillFg
                                    )
                                }
                                if (overflow > 0) {
                                    BadgePill(
                                        text = if (isAr) "+$overflow لغات أخرى" else "+$overflow more",
                                        containerColor = Color.Transparent,
                                        contentColor = CyanAccent
                                    )
                                }
                            }
                        } else if (tracks.audioTracks.isNotEmpty()) {
                            val audioLangs = tracks.audioTracks
                                .distinctBy { it.languageCode }
                                .take(4)
                                .joinToString(" • ") { if (isAr) it.languageNameAr else it.languageNameEn }
                            Text(
                                text = if (isAr) "مسارات الصوت المدمجة: $audioLangs" else "Embedded audio: $audioLangs",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Live progress banner shown while parallel embedded-Arabic subtitle scanning is active
 * (or displaying concise verified count + rescan option while the Arabic filter is enabled).
 */
@Composable
fun BatchArabicScanProgressStrip(
    scanState: BatchArabicScanState,
    visibleArabicCount: Int,
    isAr: Boolean,
    onStopScan: () -> Unit,
    onRescanDeep: () -> Unit,
    onDisableFilter: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (scanState.isScanning) {
            EmeraldContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (scanState.isScanning) EmeraldVerified.copy(alpha = 0.7f) else EmeraldVerified.copy(alpha = 0.45f)
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("batch_arabic_scan_strip")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    if (scanState.isScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = EmeraldVerified
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = EmeraldVerified,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val headline = if (scanState.isScanning) {
                            if (isAr) {
                                "جاري فحص الترجمة العربية: ${scanState.completedCount} / ${scanState.totalCandidates}"
                            } else {
                                "Scanning Arabic subs: ${scanState.completedCount} / ${scanState.totalCandidates}"
                            }
                        } else {
                            if (isAr) {
                                "ترجمة عربية مدمجة: $visibleArabicCount رابط"
                            } else {
                                "Embedded Arabic: $visibleArabicCount streams"
                            }
                        }
                        Text(
                            text = headline,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = EmeraldVerified,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subline = when {
                            scanState.isScanning && scanState.activeRescueCount > 0 -> {
                                if (isAr) {
                                    "تم العثور على $visibleArabicCount • محرك احتياطي نشط (${scanState.activeRescueCount})"
                                } else {
                                    "Found $visibleArabicCount • Fallback engine active (${scanState.activeRescueCount})"
                                }
                            }
                            scanState.isScanning -> {
                                if (isAr) {
                                    "تم العثور على $visibleArabicCount • فحص أصلي عبر uTP / DHT"
                                } else {
                                    "Found $visibleArabicCount • Native uTP / DHT scan"
                                }
                            }
                            scanState.wasCancelled -> {
                                if (isAr) {
                                    "توقّف الفحص عند ${scanState.completedCount} / ${scanState.totalCandidates}"
                                } else {
                                    "Stopped at ${scanState.completedCount} / ${scanState.totalCandidates}"
                                }
                            }
                            else -> {
                                val secs = String.format(Locale.US, "%.1f", scanState.elapsedMs / 1000.0)
                                if (isAr) {
                                    "فُحص ${scanState.completedCount} رابطاً خلال ${secs}ث"
                                } else {
                                    "Checked ${scanState.completedCount} streams in ${secs}s"
                                }
                            }
                        }
                        Text(
                            text = subline,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (scanState.isScanning) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(0.9.dp, GoldRating.copy(alpha = 0.65f)),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onStopScan)
                            .testTag("stop_batch_arabic_scan_button")
                    ) {
                        Text(
                            text = if (isAr) "إيقاف" else "Stop",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = GoldRating,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                } else {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            color = CyanAccent.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(0.9.dp, CyanAccent.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onRescanDeep)
                                .testTag("rescan_batch_arabic_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = if (isAr) "إعادة الفحص" else "Rescan",
                                tint = CyanAccent,
                                modifier = Modifier.padding(6.dp).size(16.dp)
                            )
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(0.9.dp, GlassBorder),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onDisableFilter)
                                .testTag("close_arabic_filter_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = if (isAr) "إغلاق الفلتر" else "Clear filter",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(6.dp).size(16.dp)
                            )
                        }
                    }
                }
            }

            if (scanState.isScanning) {
                LinearProgressIndicator(
                    progress = { scanState.progressFraction.coerceAtLeast(0.05f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = EmeraldVerified,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerLowest
                )
            }
        }
    }
}

/**
 * Informative M3 state card shown when the "عربي مدمج" filter is active and 0 Arabic-subtitled
 * streams are currently in the list (either still scanning live OR completed with 0 matches).
 */
@Composable
fun ArabicFilterEmptyStateCard(
    scanState: BatchArabicScanState,
    totalStreamsCount: Int,
    isAr: Boolean,
    onStopScan: () -> Unit,
    onShowAllStreams: () -> Unit,
    onRescanDeep: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(
            1.dp,
            if (scanState.isScanning) EmeraldVerified.copy(alpha = 0.55f) else GlassBorder
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("arabic_filter_empty_card")
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (scanState.isScanning) {
                CircularProgressIndicator(
                    color = EmeraldVerified,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(34.dp)
                )
                Text(
                    text = if (isAr) {
                        "جاري فحص جميع الروابط بالتوازي..."
                    } else {
                        "Scanning all streams in parallel..."
                    },
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = if (isAr) {
                        "تم فحص ${scanState.completedCount} من أصل ${scanState.totalCandidates} رابط — سيظهر أي رابط بترجمة عربية مدمجة فور اكتشافه."
                    } else {
                        "Checked ${scanState.completedCount} of ${scanState.totalCandidates} streams — each Arabic-subtitled link appears immediately when found."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                LinearProgressIndicator(
                    progress = { scanState.progressFraction.coerceAtLeast(0.06f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = EmeraldVerified,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
                Spacer(modifier = Modifier.height(2.dp))
                OutlinedButton(
                    onClick = {
                        onStopScan()
                        onShowAllStreams()
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.testTag("cancel_arabic_scan_show_all_btn")
                ) {
                    Text(if (isAr) "إيقاف وعرض جميع الروابط ($totalStreamsCount)" else "Stop & Show All ($totalStreamsCount)")
                }
            } else {
                Icon(
                    imageVector = Icons.Filled.SubtitlesOff,
                    contentDescription = null,
                    tint = GoldRating,
                    modifier = Modifier.size(36.dp)
                )
                Text(
                    text = if (isAr) {
                        "لم يتم العثور على روابط بترجمة عربية مدمجة"
                    } else {
                        "No streams with embedded Arabic subtitles found"
                    },
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = if (isAr) {
                        "تم فحص ${scanState.completedCount} من ${scanState.totalCandidates} رابطاً. يمكنك عرض جميع الروابط واستخدام الترجمات الخارجية تلقائياً داخل المشغّل."
                    } else {
                        "Checked ${scanState.completedCount} of ${scanState.totalCandidates} streams. You can view all streams and load external Arabic subtitles inside the player."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onShowAllStreams,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EmeraldVerified,
                            contentColor = Color.Black
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("arabic_empty_show_all_btn")
                    ) {
                        Text(
                            text = if (isAr) "عرض الكل ($totalStreamsCount)" else "Show All ($totalStreamsCount)",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                    OutlinedButton(
                        onClick = onRescanDeep,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("arabic_empty_rescan_btn")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (isAr) " إعادة الفحص" else " Rescan",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
        }
    }
}
