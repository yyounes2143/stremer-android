package com.streamer.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.streamer.android.data.download.StorageAccessStatus
import com.streamer.android.ui.theme.AmberWarning
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CinemaSurface
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CrimsonError
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.theme.ObsidianBg
import com.streamer.android.ui.theme.SlateText

/**
 * Circular Play / Action button wrapped in a sleek Canvas watch-progress arc ring:
 * - Unwatched (0%): subtle circular track + crisp icon.
 * - Partially watched (1%..89%): luminous Cyan -> Emerald progress arc sweeping clockwise from 12 o'clock.
 * - Watched (>= 90%): full EmeraldVerified ring + overlapping green checkmark badge at the corner.
 */
@Composable
fun WatchProgressPlayButton(
    progressFraction: Float,
    isWatched: Boolean,
    hasMultipleVersions: Boolean = false,
    centerIcon: ImageVector? = null,
    contentDescription: String = "تشغيل",
    size: Dp = 46.dp,
    modifier: Modifier = Modifier
) {
    val clamped = progressFraction.coerceIn(0f, 1f)
    val sweepAngle = when {
        isWatched -> 360f
        clamped > 0f -> (clamped * 360f).coerceAtLeast(14f)
        else -> 0f
    }

    val iconTint = when {
        hasMultipleVersions -> GoldRating
        isWatched -> EmeraldVerified
        clamped > 0f -> CyanAccent
        else -> Color.White
    }

    val bgColor = when {
        hasMultipleVersions -> GoldRating.copy(alpha = 0.16f)
        isWatched -> EmeraldVerified.copy(alpha = 0.16f)
        clamped > 0f -> CyanAccent.copy(alpha = 0.14f)
        else -> CinemaIndigo.copy(alpha = 0.22f)
    }

    val resolvedIcon = centerIcon ?: if (hasMultipleVersions) Icons.Filled.Layers else Icons.Filled.PlayArrow

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        // Circular background fill inside the ring
        Box(
            modifier = Modifier
                .size(size - 6.dp)
                .clip(CircleShape)
                .background(bgColor),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = resolvedIcon,
                contentDescription = contentDescription,
                tint = iconTint,
                modifier = Modifier.size((size.value * 0.50f).dp)
            )
        }

        // Progress Ring Canvas
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 3.2.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
            val topLeft = Offset(inset, inset)

            // Base circular track
            drawArc(
                color = if (hasMultipleVersions && sweepAngle == 0f) {
                    GoldRating.copy(alpha = 0.35f)
                } else {
                    GlassBorder.copy(alpha = 0.38f)
                },
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx)
            )

            // Active watch progress sweep
            if (sweepAngle > 0f) {
                if (isWatched) {
                    drawArc(
                        color = EmeraldVerified,
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )
                } else {
                    drawArc(
                        brush = Brush.sweepGradient(
                            colors = listOf(CyanAccent, EmeraldVerified, CyanAccent)
                        ),
                        startAngle = -90f,
                        sweepAngle = sweepAngle,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )
                }
            }
        }

        // Overlapping green checkmark badge when watched (>= 90%)
        if (isWatched) {
            Surface(
                shape = CircleShape,
                color = EmeraldVerified,
                border = BorderStroke(1.5.dp, ObsidianBg),
                modifier = Modifier
                    .size(17.dp)
                    .align(Alignment.BottomEnd)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = "تمت المشاهدة",
                        tint = Color.Black,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
    }
}

/**
 * Compact horizontal visualizer for multi-segment parallel HTTP downloads (up to 16 parallel chunks).
 * Shows each active chunk filling independently in real time.
 */
@Composable
fun DownloadSegmentsBar(
    segmentProgress: List<Float>,
    activeSegments: Int,
    totalSegments: Int,
    modifier: Modifier = Modifier
) {
    if (totalSegments <= 1 && segmentProgress.isEmpty()) return
    val slots = if (segmentProgress.isNotEmpty()) {
        segmentProgress
    } else {
        List(totalSegments.coerceIn(1, 16)) { 0f }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Bolt,
                    contentDescription = null,
                    tint = CyanAccent,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = "تنزيل مجزّأ سريع ($activeSegments/$totalSegments أجزاء نشطة)",
                    style = MaterialTheme.typography.labelSmall,
                    color = CyanAccent,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 10.sp
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(5.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            slots.forEach { frac ->
                val clamped = frac.coerceIn(0f, 1f)
                val barColor = if (clamped >= 0.99f) EmeraldVerified else CyanAccent
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(CinemaSurfaceVariant)
                ) {
                    if (clamped > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(clamped)
                                .height(5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(barColor)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Play-compliant Save Folder & Write Access Setup Dialog shown:
 * 1) On first launch / after opening this update if storage isn't confirmed or SAF permission was revoked.
 * 2) Immediately before any download starts if write access is unconfirmed or revoked.
 */
@Composable
fun StoragePermissionSetupDialog(
    status: StorageAccessStatus,
    isTriggeredByDownload: Boolean,
    pendingDownloadCount: Int,
    currentFolderLabel: String,
    onPickCustomFolder: () -> Unit,
    onUseDefaultDownloads: () -> Unit,
    onDismiss: () -> Unit
) {
    val isRevoked = status == StorageAccessStatus.CUSTOM_PERMISSION_REVOKED
    val accent = if (isRevoked) AmberWarning else CyanAccent

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .testTag("storage_permission_setup_dialog"),
            shape = RoundedCornerShape(24.dp),
            color = CinemaSurface,
            border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header icon + title
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = accent.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
                        modifier = Modifier.size(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isRevoked) Icons.Filled.Warning else Icons.Filled.CreateNewFolder,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(25.dp)
                            )
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isRevoked) {
                                "إعادة منح صلاحية مجلد الحفظ"
                            } else {
                                "تحديد مجلد حفظ التنزيلات"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Text(
                            text = if (isTriggeredByDownload && pendingDownloadCount > 0) {
                                "سيبدأ التنزيل فوراً بعد تأكيد مكان الحفظ"
                            } else {
                                "خطوة سريعة لضمان اكتمال التنزيلات حتى 100%"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Clear explanation card
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = CinemaSurfaceVariant.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, GlassBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (isRevoked) {
                                "تم إلغاء صلاحية الكتابة للمجلد السابق ($currentFolderLabel) من النظام. اختر المجلد مجدداً لمنح صلاحية الحفظ، أو اعتمد المجلد الافتراضي لمنع توقف التنزيلات عند 95%."
                            } else {
                                "لتفادي توقف التنزيل عند الحفظ (95%) على الأجهزة الجديدة أو بعد التحديث، يرجى اختيار مجلد الحفظ ومنح صلاحية الكتابة، أو اعتماد مجلد Downloads/Streamer الافتراضي الذي يعمل تلقائياً بدون صلاحيات إضافية."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.90f),
                            lineHeight = 19.sp
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = null,
                                tint = EmeraldVerified,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = "آمن ومتوافق مع أندرويد • يمكنك تغييره لاحقاً من الإعدادات",
                                style = MaterialTheme.typography.labelSmall,
                                color = SlateText
                            )
                        }
                    }
                }

                // Primary CTA: Pick custom folder & grant SAF write permission
                Button(
                    onClick = onPickCustomFolder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("storage_setup_pick_folder_button"),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CinemaIndigo,
                        contentColor = Color.White
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "اختيار مجلد الحفظ ومنح الصلاحية",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                }

                // Secondary CTA: Confirm default Downloads/Streamer via MediaStore
                OutlinedButton(
                    onClick = onUseDefaultDownloads,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("storage_setup_use_default_button"),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.6f))
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = EmeraldVerified,
                        modifier = Modifier.size(19.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "اعتماد Downloads/Streamer الافتراضي",
                        color = EmeraldVerified,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }

                // Dismiss button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("storage_setup_dismiss_button")
                    ) {
                        Text(
                            text = if (isTriggeredByDownload) "إلغاء" else "لاحقاً",
                            color = SlateText,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

/**
 * Formats remaining playback milliseconds into a clean Arabic label (e.g. "متبقي 18 د" or "متبقي 1 س 12 د").
 */
fun formatRemainingMinutes(remainingMs: Long): String {
    if (remainingMs <= 0L) return ""
    val totalMinutes = ((remainingMs + 30_000L) / 60_000L).coerceAtLeast(1L)
    return if (totalMinutes < 60L) {
        "متبقي $totalMinutes د"
    } else {
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        if (mins == 0L) "متبقي $hours س" else "متبقي $hours س $mins د"
    }
}
