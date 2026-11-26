package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.streamer.android.data.model.BatchSpeedTestProgress
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.data.model.StreamSpeedTier
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GoldRating
import java.util.Locale

private val OrangeSlow = Color(0xFFFF8C42)
private val CrimsonDead = Color(0xFFEF4444)

/**
 * Compact informational banner shown at the top of Full Season Packs mode.
 */
@Composable
fun SeasonPackModeHeroBanner(
    seasonNumber: Int,
    packCount: Int,
    isAr: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("season_pack_mode_banner"),
        color = CyanAccent.copy(alpha = 0.11f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.FolderZip,
                contentDescription = null,
                tint = CyanAccent,
                modifier = Modifier.size(22.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (isAr) {
                        "حزم الموسم $seasonNumber الكاملة ($packCount حزمة)"
                    } else {
                        "Season $seasonNumber Full Packs ($packCount packs)"
                    },
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = CyanAccent
                )
                Text(
                    text = if (isAr) {
                        "اضغط «تصفح وتحميل الحلقات» لمشاهدة أو تنزيل أي حلقة أو الموسم بالكامل."
                    } else {
                        "Tap Browse Episodes to watch or batch-download any episode or the full season."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Slim inline progress strip shown ONLY while a user-initiated manual speed check is running.
 */
@Composable
fun ManualSpeedProgressStrip(
    progress: BatchSpeedTestProgress,
    isAr: Boolean,
    onCancelTest: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("manual_speed_progress_strip"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Speed,
                        contentDescription = null,
                        tint = CyanAccent,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (isAr) {
                            "جاري فحص السرعة (${progress.testedCount}/${progress.totalCount})..."
                        } else {
                            "Checking speed (${progress.testedCount}/${progress.totalCount})..."
                        },
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = onCancelTest,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, CrimsonDead.copy(alpha = 0.6f)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(32.dp)
                        .testTag("cancel_speed_test_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = null,
                        tint = CrimsonDead,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = if (isAr) "إيقاف" else "Stop",
                        style = MaterialTheme.typography.labelSmall,
                        color = CrimsonDead
                    )
                }
            }
            if (progress.totalCount > 0) {
                val frac = (progress.testedCount.toFloat() / progress.totalCount.toFloat()).coerceIn(0.06f, 1f)
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = CyanAccent,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerLowest
                )
            }
        }
    }
}

/**
 * Live Speed & Connectivity Pill shown inside each stream card once manually tested.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpeedProbeBadgePill(
    result: StreamSpeedProbeResult,
    isAr: Boolean,
    modifier: Modifier = Modifier
) {
    val (accentColor, bgColor, tierLabel) = when (result.tier) {
        StreamSpeedTier.EXCELLENT -> Triple(
            EmeraldVerified,
            EmeraldContainer,
            if (isAr) "ممتاز" else "Excellent"
        )
        StreamSpeedTier.GOOD -> Triple(
            CyanAccent,
            CyanAccent.copy(alpha = 0.16f),
            if (isAr) "قوي" else "Strong"
        )
        StreamSpeedTier.FAIR -> Triple(
            GoldRating,
            GoldRating.copy(alpha = 0.18f),
            if (isAr) "متوسط" else "Fair"
        )
        StreamSpeedTier.SLOW -> Triple(
            OrangeSlow,
            OrangeSlow.copy(alpha = 0.18f),
            if (isAr) "بطيء" else "Slow"
        )
        StreamSpeedTier.DEAD -> Triple(
            CrimsonDead,
            CrimsonDead.copy(alpha = 0.18f),
            if (isAr) "ضعيف/متوقف" else "Dead/Slow"
        )
    }

    val topsisInt = result.topsisScore.toInt().coerceIn(0, 100)
    val metricDetail = buildString {
        if (topsisInt > 0 && result.tier != StreamSpeedTier.DEAD) {
            append("$topsisInt%")
        }
        val hr = result.headroomRatio
        if (hr != null && hr >= 0.3 && result.tier != StreamSpeedTier.DEAD) {
            if (isNotEmpty()) append(" • ")
            append(String.format(Locale.US, "%.1f×", hr))
        }
        if (result.isDirectHttp) {
            val effectiveBps = if (result.tailGoodputBps > 0L) result.tailGoodputBps else result.speedBps
            if (effectiveBps > 0L) {
                val mbps = effectiveBps / (1024.0 * 1024.0)
                if (isNotEmpty()) append(" • ")
                append(
                    if (mbps >= 1.0) String.format(Locale.US, "%.1f MB/s", mbps)
                    else "${(effectiveBps / 1024L).coerceAtLeast(1L)} KB/s"
                )
            }
            val ttfb = if (result.serverTtfbMs > 0L) result.serverTtfbMs else result.latencyMs
            if (ttfb in 1..25000) {
                if (isNotEmpty()) append(" • ")
                append("${ttfb}ms")
            }
        } else {
            val seeds = result.liveSeeders
            if (seeds != null) {
                if (isNotEmpty()) append(" • ")
                append(if (isAr) "$seeds سيدر" else "$seeds seeds")
            }
            if (result.latencyMs in 1..9999) {
                append(" • ${result.latencyMs}ms")
            }
        }
    }

    val fullText = if (metricDetail.isNotBlank()) "⚡ $tierLabel • $metricDetail" else "⚡ $tierLabel"

    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Surface(
            color = bgColor,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, accentColor.copy(alpha = 0.55f))
        ) {
            Text(
                text = fullText,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = accentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

/**
 * Compact Spotlight Hero Card shown inside the scrollable Streams list ONLY after the user
 * manually triggers the speed check ("فحص الأسرع ⚡").
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FastestReadySpotlightCard(
    stream: ResolvedStream,
    probeResult: StreamSpeedProbeResult,
    torrServeActive: Boolean,
    isAr: Boolean,
    onPlayNow: () -> Unit,
    onDownloadNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isTorrent = !stream.infoHash.isNullOrBlank() &&
        (stream.url.isNullOrBlank() || stream.url.startsWith("magnet:", ignoreCase = true))

    val accentBrush = Brush.linearGradient(
        colors = listOf(
            EmeraldVerified.copy(alpha = 0.16f),
            CyanAccent.copy(alpha = 0.08f),
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
        )
    )

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.2.dp, EmeraldVerified.copy(alpha = 0.55f)),
        tonalElevation = 2.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("fastest_spotlight_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(accentBrush)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Bolt,
                        contentDescription = null,
                        tint = EmeraldVerified,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (isAr) "أسرع رابط جاهز الآن" else "Fastest Ready Stream",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                        color = EmeraldVerified
                    )
                }

                val engineTag = when {
                    !isTorrent -> if (isAr) "بث مباشر HTTP ⚡" else "Direct HTTP ⚡"
                    torrServeActive -> "TorrServer ⚡"
                    else -> if (isAr) "محرك احتياطي" else "Fallback P2P"
                }
                BadgePill(
                    text = engineTag,
                    containerColor = EmeraldVerified.copy(alpha = 0.18f),
                    contentColor = EmeraldVerified
                )
            }

            Text(
                text = stream.filename?.takeIf { it.isNotBlank() }
                    ?: stream.title.lineSequence().firstOrNull().orEmpty(),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (stream.qualityBadge.isNotBlank()) {
                    BadgePill(
                        text = stream.qualityBadge,
                        containerColor = GoldRating.copy(alpha = 0.18f),
                        contentColor = GoldRating
                    )
                }
                SpeedProbeBadgePill(result = probeResult, isAr = isAr)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onPlayNow,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = EmeraldVerified,
                        contentColor = Color(0xFF04140B)
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1.3f)
                        .heightIn(min = 48.dp)
                        .testTag("fastest_spotlight_play_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (isAr) "تشغيل فوري ⚡" else "Play Fastest ⚡",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1
                    )
                }

                OutlinedButton(
                    onClick = onDownloadNow,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.65f)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("fastest_spotlight_download_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = null,
                        tint = CyanAccent,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (isAr) "تنزيل سريع" else "Fast Download",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = CyanAccent,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
