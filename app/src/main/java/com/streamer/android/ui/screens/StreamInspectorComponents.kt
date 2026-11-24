package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.streamer.android.data.model.BatchSpeedTestProgress
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.EmbeddedTrackInfo
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.data.model.StreamSpeedTier
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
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
                        "تحتوي هذه المصادر على جميع حلقات الموسم معاً — اضغط «تصفح الحلقات» لمشاهدة أو تنزيل أي حلقة أو الموسم بالكامل دفعة واحدة."
                    } else {
                        "Multi-episode season packs — tap Browse Episodes to watch or batch-download any episode or the full season."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * One-tap Batch Speed & Swarm Connectivity Testing HUD bar.
 * Works identically in both Episode Streams mode and Full Season Packs mode.
 */
@Composable
fun BatchSpeedTestBar(
    progress: BatchSpeedTestProgress,
    streamCount: Int,
    probedCount: Int,
    isAr: Boolean,
    onStartTest: () -> Unit,
    onCancelTest: () -> Unit,
    modifier: Modifier = Modifier
) {
    val inStage2 = progress.isRunning && progress.testedCount >= progress.totalCount && progress.deepTotalCount > 0
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("batch_speed_test_bar"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (progress.isRunning) {
                CyanAccent.copy(alpha = 0.65f)
            } else if (probedCount > 0) {
                EmeraldVerified.copy(alpha = 0.45f)
            } else {
                GlassBorder
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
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
                        tint = if (progress.isRunning) CyanAccent else EmeraldVerified,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = when {
                                    inStage2 && isAr ->
                                        "تحقق حي وترجمات (${progress.deepProbedCount}/${progress.deepTotalCount}) ⚡"
                                    inStage2 ->
                                        "Live verify & subs (${progress.deepProbedCount}/${progress.deepTotalCount}) ⚡"
                                    progress.isRunning && isAr ->
                                        "فحص ذكي للسرعة (${progress.testedCount}/${progress.totalCount})..."
                                    progress.isRunning ->
                                        "Smart speed scan (${progress.testedCount}/${progress.totalCount})..."
                                    probedCount > 0 && isAr ->
                                        "مرتّبة حسب الأسرع (TOPSIS ⚡)"
                                    probedCount > 0 ->
                                        "Ranked Speed-First (TOPSIS ⚡)"
                                    isAr ->
                                        "فحص ذكي للسرعة والترجمات"
                                    else ->
                                        "Smart Speed & Subtitles Check"
                                },
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (progress.isRunning || probedCount > 0) {
                                BadgePill(
                                    text = if (progress.isTurboActive) {
                                        if (isAr) "تيربو Wi-Fi" else "Wi-Fi Turbo"
                                    } else {
                                        if (isAr) "وضع البيانات" else "Cellular"
                                    },
                                    containerColor = if (progress.isTurboActive) {
                                        EmeraldContainer
                                    } else {
                                        GoldRating.copy(alpha = 0.16f)
                                    },
                                    contentColor = if (progress.isTurboActive) EmeraldVerified else GoldRating
                                )
                            }
                        }
                        Text(
                            text = when {
                                inStage2 && isAr ->
                                    "فحص القطعة الأولى والترجمات المدمجة وتجهيز التشغيل الفوري لأفضل ${progress.deepTotalCount} روابط"
                                inStage2 ->
                                    "Verifying Piece 0, embedded subs & warming top ${progress.deepTotalCount} streams"
                                progress.isRunning && isAr ->
                                    "فحص التراكرات (UDP/HTTP) وحساب السعة الحقيقية لكل رابط..."
                                progress.isRunning ->
                                    "Batch tracker scrape + headroom calculation..."
                                !progress.summaryMessage.isNullOrBlank() ->
                                    progress.summaryMessage
                                isAr ->
                                    "يفحص جميع المصادر ويكشف ترجمات أفضل الروابط ويجهزها للتشغيل الفوري"
                                else ->
                                    "Probes all sources, verifies top subtitles & pre-warms playback"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                if (progress.isRunning) {
                    OutlinedButton(
                        onClick = onCancelTest,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, CrimsonDead.copy(alpha = 0.6f)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(36.dp)
                            .testTag("cancel_speed_test_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Stop,
                            contentDescription = null,
                            tint = CrimsonDead,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isAr) "إيقاف" else "Stop",
                            style = MaterialTheme.typography.labelMedium,
                            color = CrimsonDead
                        )
                    }
                } else {
                    Button(
                        onClick = onStartTest,
                        enabled = streamCount > 0,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EmeraldVerified,
                            contentColor = Color.Black
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(36.dp)
                            .testTag("start_speed_test_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Bolt,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(
                            text = if (probedCount > 0) {
                                if (isAr) "إعادة الفحص" else "Re-test"
                            } else {
                                if (isAr) "فحص ذكي" else "Smart Test"
                            },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                }
            }

            if (progress.isRunning && progress.totalCount > 0) {
                val stage1Frac = (progress.testedCount.toFloat() / progress.totalCount.toFloat()).coerceIn(0f, 1f)
                val stage2Frac = if (progress.deepTotalCount > 0) {
                    (progress.deepProbedCount.toFloat() / progress.deepTotalCount.toFloat()).coerceIn(0f, 1f)
                } else 0f
                val combined = if (progress.deepTotalCount > 0) {
                    (stage1Frac * 0.45f + stage2Frac * 0.55f).coerceIn(0.06f, 1f)
                } else {
                    stage1Frac.coerceIn(0.06f, 1f)
                }
                LinearProgressIndicator(
                    progress = { combined },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = if (inStage2) EmeraldVerified else CyanAccent,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerLowest
                )
            }
        }
    }
}

/**
 * Live Speed & Connectivity Pill shown inside each stream card once tested.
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
            if (result.piece0Verified && result.verifiedPeerCount > 0) {
                if (isNotEmpty()) append(" • ")
                append(if (isAr) "${result.verifiedPeerCount} متصل ✓" else "${result.verifiedPeerCount} live ✓")
            } else {
                val seeds = result.liveSeeders
                if (seeds != null) {
                    if (isNotEmpty()) append(" • ")
                    append(if (isAr) "$seeds سيدر" else "$seeds seeds")
                }
            }
            if (result.speedBps > 32_768L) {
                val mbps = result.speedBps / (1024.0 * 1024.0)
                if (mbps >= 0.5) {
                    append(String.format(Locale.US, " • %.1f MB/s", mbps))
                }
            } else if (result.latencyMs in 1..9999) {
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
        if (result.isWarmReady && result.tier != StreamSpeedTier.DEAD) {
            Surface(
                color = EmeraldContainer,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.7f))
            ) {
                Text(
                    text = if (isAr) "جاهز فوراً ⚡" else "Instant ⚡",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.ExtraBold),
                    color = EmeraldVerified,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                )
            }
        }
    }
}

/**
 * Embedded Subtitle Languages Strip inside every Stream Card:
 * 1) Shows instant 0ms metadata language hints right away (Arabic highlighted in Emerald).
 * 2) Provides a one-tap "فحص الترجمات" real MKV/MP4 header probe button.
 * 3) Once verified from the real file header, shows a verified checkmark + container badge +
 *    all embedded subtitle languages (Arabic first) + clickable "+N" chip opening full tracks modal!
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EmbeddedSubtitlesStrip(
    stream: ResolvedStream,
    verifiedTracks: EmbeddedMediaTracks?,
    isInspecting: Boolean,
    errorNote: String?,
    isAr: Boolean,
    onInspectClick: () -> Unit,
    onOpenDetailsDialog: () -> Unit,
    modifier: Modifier = Modifier
) {
    val canRealProbe = !stream.infoHash.isNullOrBlank() ||
        (!stream.url.isNullOrBlank() && stream.url.startsWith("http", ignoreCase = true) && !stream.isWebEmbed)

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.72f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                verifiedTracks?.hasArabicSubtitle == true -> EmeraldVerified.copy(alpha = 0.6f)
                verifiedTracks?.isVerifiedFromHeader == true -> CyanAccent.copy(alpha = 0.4f)
                else -> GlassBorder.copy(alpha = 0.65f)
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (verifiedTracks?.isVerifiedFromHeader == true) {
                            Icons.Filled.CheckCircle
                        } else {
                            Icons.Filled.Subtitles
                        },
                        contentDescription = null,
                        tint = when {
                            verifiedTracks?.hasArabicSubtitle == true -> EmeraldVerified
                            verifiedTracks?.isVerifiedFromHeader == true -> CyanAccent
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = when {
                            verifiedTracks?.isVerifiedFromHeader == true -> {
                                val count = verifiedTracks.distinctSubtitleLanguages.size
                                if (isAr) {
                                    "ترجمات مدمجة موثّقة (${verifiedTracks.containerFormat} • $count)"
                                } else {
                                    "Verified embedded subs (${verifiedTracks.containerFormat} • $count)"
                                }
                            }
                            stream.hintedSubtitleLangs.isNotEmpty() -> {
                                if (isAr) "لغات من الوصف (اضغط للفحص الحقيقي)" else "Desc hints (tap to verify)"
                            }
                            else -> {
                                if (isAr) "الترجمات المدمجة داخل الملف" else "Embedded file subtitles"
                            }
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = when {
                            verifiedTracks?.hasArabicSubtitle == true -> EmeraldVerified
                            verifiedTracks?.isVerifiedFromHeader == true -> CyanAccent
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (canRealProbe) {
                    if (isInspecting) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                strokeWidth = 2.dp,
                                color = CyanAccent
                            )
                            Text(
                                text = if (isAr) "جاري قراءة الرأس..." else "Inspecting...",
                                style = MaterialTheme.typography.labelSmall,
                                color = CyanAccent
                            )
                        }
                    } else if (verifiedTracks?.isVerifiedFromHeader == true) {
                        Surface(
                            color = CyanAccent.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(7.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .clickable(onClick = onOpenDetailsDialog)
                                .testTag("open_tracks_dialog_${stream.id}")
                        ) {
                            Text(
                                text = if (isAr) "عرض الكل" else "Details",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = CyanAccent,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    } else {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(7.dp),
                            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .clickable(onClick = onInspectClick)
                                .testTag("inspect_subs_btn_${stream.id}")
                        ) {
                            Text(
                                text = if (isAr) "فحص الترجمات" else "Check Subs",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }

            // Chips content
            when {
                verifiedTracks?.isVerifiedFromHeader == true -> {
                    val distinctSubs = verifiedTracks.distinctSubtitleLanguages
                    if (distinctSubs.isEmpty()) {
                        Text(
                            text = if (isAr) {
                                val audioSummary = verifiedTracks.audioTracks
                                    .distinctBy { it.languageCode }
                                    .take(3)
                                    .joinToString("، ") { it.languageNameAr }
                                if (audioSummary.isNotBlank()) {
                                    "لا توجد ترجمات مدمجة • الصوت: $audioSummary"
                                } else {
                                    "لا توجد ترجمات مدمجة داخل هذا الملف (يمكن استخدام الترجمة الخارجية)"
                                }
                            } else {
                                "No embedded subtitle tracks in container (use external subtitles)"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        val visibleLangs = distinctSubs.take(5)
                        val remaining = (distinctSubs.size - visibleLangs.size).coerceAtLeast(0)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            visibleLangs.forEach { track ->
                                val baseLabel = if (isAr) track.languageNameAr else track.languageNameEn
                                val isFullArabic = track.isArabic && !track.isForced
                                val isForcedArabic = track.isArabic && track.isForced
                                val suffix = buildString {
                                    if (track.isForced) append(if (isAr) " (مُجبر)" else " (Forced)")
                                    if (track.isSidecarFile) append(if (isAr) " • مرفق" else " • Sidecar")
                                }
                                BadgePill(
                                    text = if (isFullArabic) "✓ $baseLabel$suffix" else "$baseLabel$suffix",
                                    containerColor = when {
                                        isFullArabic -> EmeraldContainer
                                        isForcedArabic -> GoldRating.copy(alpha = 0.18f)
                                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    contentColor = when {
                                        isFullArabic -> EmeraldVerified
                                        isForcedArabic -> GoldRating
                                        else -> MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }
                            if (remaining > 0) {
                                Surface(
                                    color = CyanAccent.copy(alpha = 0.16f),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(onClick = onOpenDetailsDialog)
                                ) {
                                    Text(
                                        text = if (isAr) "+$remaining لغة أخرى" else "+$remaining more",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = CyanAccent,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                stream.hintedSubtitleLangs.isNotEmpty() -> {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        stream.hintedSubtitleLangs.take(6).forEach { hint ->
                            val isArabicHint = hint.contains("العربية") || hint.equals("Arabic", ignoreCase = true)
                            BadgePill(
                                text = hint,
                                containerColor = if (isArabicHint) {
                                    EmeraldContainer.copy(alpha = 0.75f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                contentColor = if (isArabicHint) {
                                    EmeraldVerified
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }

            if (!errorNote.isNullOrBlank() && verifiedTracks == null) {
                Text(
                    text = errorNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = OrangeSlow,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * Full modal dialog listing every embedded subtitle track and audio track discovered in MKV/MP4 header.
 */
@Composable
fun EmbeddedTracksDetailDialog(
    streamTitle: String,
    tracks: EmbeddedMediaTracks,
    isAr: Boolean,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 580.dp)
                .testTag("embedded_tracks_dialog"),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.45f)),
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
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
                        Icon(
                            imageVector = Icons.Filled.Subtitles,
                            contentDescription = null,
                            tint = CyanAccent,
                            modifier = Modifier.size(22.dp)
                        )
                        Column {
                            Text(
                                text = if (isAr) "مسارات الملف المدمجة (${tracks.containerFormat})" else "Embedded Tracks (${tracks.containerFormat})",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = streamTitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Row {
                        IconButton(onClick = onRefresh) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = if (isAr) "إعادة الفحص" else "Re-inspect",
                                tint = CyanAccent
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = if (isAr) "إغلاق" else "Close"
                            )
                        }
                    }
                }

                HorizontalDivider(color = GlassBorder)

                LazyColumn(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        Text(
                            text = if (isAr) {
                                "الترجمات المدمجة (${tracks.subtitleTracks.size})"
                            } else {
                                "Embedded Subtitles (${tracks.subtitleTracks.size})"
                            },
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = EmeraldVerified
                        )
                    }

                    if (tracks.subtitleTracks.isEmpty()) {
                        item {
                            Text(
                                text = if (isAr) {
                                    "لا توجد ترجمات مدمجة داخل هذا الملف."
                                } else {
                                    "No embedded subtitles found in this file."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        items(tracks.subtitleTracks) { track ->
                            EmbeddedTrackRow(track = track, isAudio = false, isAr = isAr)
                        }
                    }

                    if (tracks.audioTracks.isNotEmpty()) {
                        item {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = if (isAr) {
                                    "مسارات الصوت المدمجة (${tracks.audioTracks.size})"
                                } else {
                                    "Embedded Audio (${tracks.audioTracks.size})"
                                },
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = CyanAccent
                            )
                        }
                        items(tracks.audioTracks) { track ->
                            EmbeddedTrackRow(track = track, isAudio = true, isAr = isAr)
                        }
                    }
                }

                Button(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isAr) "إغلاق" else "Close")
                }
            }
        }
    }
}

@Composable
private fun EmbeddedTrackRow(
    track: EmbeddedTrackInfo,
    isAudio: Boolean,
    isAr: Boolean
) {
    val highlightArabic = !isAudio && track.isArabic
    Surface(
        color = if (highlightArabic) EmeraldContainer.copy(alpha = 0.65f) else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (highlightArabic) EmeraldVerified.copy(alpha = 0.65f) else GlassBorder
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (isAudio) Icons.Filled.Audiotrack else Icons.Filled.Subtitles,
                contentDescription = null,
                tint = when {
                    highlightArabic -> EmeraldVerified
                    isAudio -> CyanAccent
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(16.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isAr) {
                        "${track.languageNameAr} (${track.languageNameEn})"
                    } else {
                        track.languageNameEn
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                    color = if (highlightArabic) EmeraldVerified else MaterialTheme.colorScheme.onSurface
                )
                track.trackName?.takeIf { it.isNotBlank() }?.let { name ->
                    Text(
                        text = name,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (track.isSidecarFile) {
                BadgePill(
                    text = if (isAr) "ملف مرفق" else "Sidecar",
                    containerColor = CyanAccent.copy(alpha = 0.16f),
                    contentColor = CyanAccent
                )
            }
            if (track.inferredByContent) {
                BadgePill(
                    text = if (isAr) "تحليل نصي" else "Sniffed",
                    containerColor = EmeraldContainer.copy(alpha = 0.7f),
                    contentColor = EmeraldVerified
                )
            }
            if (track.isHearingImpaired) {
                BadgePill(
                    text = "SDH",
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (track.isForced) {
                BadgePill(
                    text = if (isAr) "إجبارية" else "Forced",
                    containerColor = GoldRating.copy(alpha = 0.18f),
                    contentColor = GoldRating
                )
            }
            if (track.codec.isNotBlank()) {
                BadgePill(
                    text = track.codec,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = CyanAccent
                )
            }
        }
    }
}
