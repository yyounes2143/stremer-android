package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.model.DownloadStatus
import com.streamer.android.ui.theme.AmberWarning
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CrimsonError
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.SlateText
import com.streamer.android.ui.viewmodel.ActiveDownloadUiItem
import com.streamer.android.ui.viewmodel.RouterScreenTab
import com.streamer.android.ui.viewmodel.RouterStorageUiState
import com.streamer.android.ui.viewmodel.RouterStorageViewModel
import java.util.Locale

@Composable
fun RouterHddDownloadsTab(
    state: RouterStorageUiState,
    viewModel: RouterStorageViewModel,
    isArabic: Boolean,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier
) {
    var pendingDeleteItem by remember { mutableStateOf<DownloadItemEntity?>(null) }

    val activeItems = state.routerActiveDownloads
    val completedItems = state.routerCompletedDownloads
    val totalSpeedBps = activeItems.sumOf { if (it.status == DownloadStatus.DOWNLOADING) it.speedBps else 0L }

    if (activeItems.isEmpty() && completedItems.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(24.dp)
                .testTag("router_downloads_empty_state"),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = CinemaSurfaceVariant,
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(58.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(EmeraldContainer.copy(alpha = 0.6f))
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CloudDownload,
                            contentDescription = null,
                            tint = EmeraldVerified,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Text(
                        text = if (isArabic) "لا توجد تنزيلات على القرص بعد" else "No Router HDD Downloads Yet",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = if (state.downloadEnabled) {
                            if (isArabic) {
                                "التنزيل المباشر للقرص مفعّل ✓\nاضغط على زر التنزيل لأي فيلم أو مسلسل أو تورنت واختر «قرص الراوتر HDD» للبث المباشر بدون استهلاك مساحة الهاتف."
                            } else {
                                "Direct HDD downloads are enabled ✓\nTap Download on any movie, series, or torrent and pick Router HDD (0 MB phone storage)."
                            }
                        } else {
                            if (isArabic) {
                                "افتح أي مجلد في تبويب «تصفح القرص» واضغط «تعيين هذا المجلد للتنزيل» لتفعيل التنزيل المباشر إلى قرص HDD."
                            } else {
                                "Open a folder in Browse HDD and tap 'Set as Download Folder' to enable direct HDD downloads."
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = SlateText
                    )
                    if (!state.downloadEnabled) {
                        Button(
                            onClick = { viewModel.selectTab(RouterScreenTab.BROWSER) },
                            colors = ButtonDefaults.buttonColors(containerColor = CinemaIndigo),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (isArabic) "اختيار مجلد الحفظ من المتصفح" else "Pick Folder in Browser",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    } else {
        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .testTag("router_downloads_tab"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Summary Telemetry Header Card
            item(key = "hdd_dl_summary") {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = EmeraldContainer.copy(alpha = 0.36f),
                    border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.55f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(EmeraldVerified.copy(alpha = 0.18f))
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Storage,
                                contentDescription = null,
                                tint = EmeraldVerified,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (isArabic) "تنزيل مباشر عبر الرام (0 MB هاتف)" else "Direct RAM-to-HDD (0 MB Phone)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            val folderLabel = state.downloadFolderPath.ifBlank { "/" }
                            Text(
                                text = if (isArabic) {
                                    "المجلد: /$folderLabel • مكتمل: ${completedItems.size} • جاري: ${activeItems.size}"
                                } else {
                                    "Folder: /$folderLabel • Done: ${completedItems.size} • Active: ${activeItems.size}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = CyanAccent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (totalSpeedBps > 0L) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = CyanAccent.copy(alpha = 0.18f),
                                border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.6f))
                            ) {
                                Text(
                                    text = formatHddSpeed(totalSpeedBps),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = CyanAccent,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Active / Queued / Paused / Failed HDD Transfers
            if (activeItems.isNotEmpty()) {
                item(key = "hdd_active_header") {
                    Text(
                        text = if (isArabic) "التنزيلات الجارية على القرص (${activeItems.size})" else "Active HDD Transfers (${activeItems.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = CyanAccent
                    )
                }

                items(items = activeItems, key = { "hdd_active_${it.entity.id}" }) { item ->
                    RouterActiveDownloadCard(
                        item = item,
                        isArabic = isArabic,
                        onPause = { viewModel.pauseRouterDownload(item.entity.id) },
                        onResume = { viewModel.resumeRouterDownload(item.entity.id) },
                        onRetry = { viewModel.retryRouterDownload(item.entity.id) },
                        onCancel = { pendingDeleteItem = item.entity }
                    )
                }
            }

            // Completed HDD Library
            if (completedItems.isNotEmpty()) {
                item(key = "hdd_completed_header") {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isArabic) "الملفات المكتملة على قرص HDD (${completedItems.size})" else "Completed on Router HDD (${completedItems.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = EmeraldVerified
                    )
                }

                items(items = completedItems, key = { "hdd_done_${it.id}" }) { item ->
                    RouterCompletedDownloadCard(
                        item = item,
                        isOpening = state.openingDownloadId == item.id,
                        isArabic = isArabic,
                        onPlay = { viewModel.playCompletedRouterDownload(item, onReadyToPlay = onOpenPlayer) },
                        onDelete = { pendingDeleteItem = item }
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }

    pendingDeleteItem?.let { itemToDelete ->
        val isComplete = itemToDelete.status == DownloadStatus.COMPLETED
        AlertDialog(
            onDismissRequest = { pendingDeleteItem = null },
            title = {
                Text(
                    text = if (isComplete) {
                        if (isArabic) "حذف الملف من قرص الراوتر؟" else "Delete from Router HDD?"
                    } else {
                        if (isArabic) "إلغاء وحذف التنزيل؟" else "Cancel & Clean Transfer?"
                    },
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = if (isArabic) {
                        "سيتم حذف «${itemToDelete.mediaTitle}» وملفاته المؤقتة والترجمة من قرص الراوتر HDD مباشرة."
                    } else {
                        "This will delete '${itemToDelete.mediaTitle}' and its sidecar/part files directly from your Router HDD."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteRouterDownload(itemToDelete.id)
                        pendingDeleteItem = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = CrimsonError)
                ) {
                    Text(if (isArabic) "حذف نهائي" else "Delete", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteItem = null }) {
                    Text(if (isArabic) "إلغاء" else "Cancel")
                }
            }
        )
    }
}

@Composable
private fun RouterActiveDownloadCard(
    item: ActiveDownloadUiItem,
    isArabic: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit
) {
    val entity = item.entity
    val isDownloading = item.status == DownloadStatus.DOWNLOADING
    val isFailed = item.status == DownloadStatus.FAILED
    val isPaused = item.status == DownloadStatus.PAUSED
    val protoBadge = entity.remoteProtocol?.ifBlank { "HDD" } ?: "HDD"

    val epLabel = if (entity.season != null && entity.episode != null) {
        String.format(Locale.US, "S%02dE%02d", entity.season, entity.episode)
    } else null

    val statusText = when {
        item.isWaitingForNetwork && isDownloading ->
            if (isArabic) "بانتظار عودة شبكة Wi-Fi / الراوتر..." else "Waiting for Wi-Fi / Router..."
        isDownloading ->
            if (isArabic) "جاري الكتابة المباشرة للقرص..." else "Streaming directly to HDD..."
        item.status == DownloadStatus.QUEUED ->
            if (isArabic) "في قائمة الانتظار" else "Queued"
        isPaused ->
            if (isArabic) "متوقف مؤقتاً (الاستئناف محفوظ)" else "Paused (Resume ready)"
        isFailed ->
            entity.errorMessage?.ifBlank { null } ?: (if (isArabic) "فشل التنزيل" else "Transfer failed")
        else -> item.status
    }

    val borderColor = when {
        isFailed -> CrimsonError.copy(alpha = 0.65f)
        isDownloading -> CyanAccent.copy(alpha = 0.55f)
        else -> GlassBorder
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("router_active_dl_${entity.id}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = buildString {
                            append(entity.mediaTitle)
                            if (epLabel != null) append(" • $epLabel")
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        HddBadgeChip(text = "$protoBadge ⚡", color = CyanAccent)
                        HddBadgeChip(
                            text = if (isArabic) "0 MB هاتف" else "0 MB Phone",
                            color = EmeraldVerified
                        )
                        if (entity.qualityBadge.isNotBlank()) {
                            HddBadgeChip(text = entity.qualityBadge, color = AmberWarning)
                        }
                        if (item.activeSegments > 1 && isDownloading) {
                            HddBadgeChip(text = "${item.activeSegments}x", color = CinemaIndigo)
                        }
                    }
                }

                // Pause / Resume / Retry + Delete controls (48dp touch targets)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when {
                        isDownloading || item.status == DownloadStatus.QUEUED -> {
                            IconButton(
                                onClick = onPause,
                                modifier = Modifier.testTag("router_dl_pause_${entity.id}")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Pause,
                                    contentDescription = if (isArabic) "إيقاف مؤقت" else "Pause",
                                    tint = AmberWarning
                                )
                            }
                        }
                        isFailed -> {
                            IconButton(
                                onClick = onRetry,
                                modifier = Modifier.testTag("router_dl_retry_${entity.id}")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = if (isArabic) "إعادة المحاولة" else "Retry",
                                    tint = CyanAccent
                                )
                            }
                        }
                        else -> {
                            IconButton(
                                onClick = onResume,
                                modifier = Modifier.testTag("router_dl_resume_${entity.id}")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = if (isArabic) "استئناف" else "Resume",
                                    tint = EmeraldVerified
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("router_dl_cancel_${entity.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteOutline,
                            contentDescription = if (isArabic) "حذف" else "Delete",
                            tint = CrimsonError
                        )
                    }
                }
            }

            if (item.totalBytes > 0L) {
                LinearProgressIndicator(
                    progress = { item.progressFraction },
                    color = if (isFailed) CrimsonError else if (isPaused) AmberWarning else CyanAccent,
                    trackColor = CinemaSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                )
            } else if (isDownloading) {
                LinearProgressIndicator(
                    color = CyanAccent,
                    trackColor = CinemaSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = buildString {
                        append(formatHddSize(item.downloadedBytes))
                        if (item.totalBytes > 0L) {
                            append(" / ")
                            append(formatHddSize(item.totalBytes))
                            append(" (${item.progressPercent}%)")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (item.seeds > 0 || item.peers > 0) {
                        Text(
                            text = "S:${item.seeds} P:${item.peers}",
                            style = MaterialTheme.typography.labelSmall,
                            color = EmeraldVerified
                        )
                    }
                    if (isDownloading && item.speedBps > 0L) {
                        Text(
                            text = formatHddSpeed(item.speedBps),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = CyanAccent
                        )
                    }
                    item.etaSeconds?.takeIf { isDownloading && it > 0L }?.let { eta ->
                        Text(
                            text = formatHddEta(eta),
                            style = MaterialTheme.typography.labelSmall,
                            color = SlateText
                        )
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (isFailed) Icons.Filled.Warning else Icons.Filled.Bolt,
                    contentDescription = null,
                    tint = if (isFailed) CrimsonError else SlateText,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isFailed) CrimsonError else SlateText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun RouterCompletedDownloadCard(
    item: DownloadItemEntity,
    isOpening: Boolean,
    isArabic: Boolean,
    onPlay: () -> Unit,
    onDelete: () -> Unit
) {
    val epLabel = if (item.season != null && item.episode != null) {
        String.format(Locale.US, "S%02dE%02d", item.season, item.episode)
    } else null

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("router_completed_dl_${item.id}")
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(width = 56.dp, height = 78.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(CinemaSurfaceVariant)
            ) {
                if (item.posterUrl.isNotBlank()) {
                    AsyncImage(
                        model = item.posterUrl,
                        contentDescription = item.mediaTitle,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Storage,
                        contentDescription = null,
                        tint = EmeraldVerified,
                        modifier = Modifier.size(26.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = buildString {
                        append(item.mediaTitle)
                        if (epLabel != null) append(" • $epLabel")
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HddBadgeChip(
                        text = item.remoteProtocol?.ifBlank { "HDD" } ?: "HDD",
                        color = CyanAccent
                    )
                    if (item.qualityBadge.isNotBlank()) {
                        HddBadgeChip(text = item.qualityBadge, color = AmberWarning)
                    }
                    if (item.totalBytes > 0L) {
                        HddBadgeChip(text = formatHddSize(item.totalBytes), color = EmeraldVerified)
                    }
                }
                item.remoteRelativePath?.takeIf { it.isNotBlank() }?.let { path ->
                    Text(
                        text = "/$path",
                        style = MaterialTheme.typography.labelSmall,
                        color = SlateText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = CinemaIndigo,
                    modifier = Modifier.size(44.dp)
                ) {
                    IconButton(
                        onClick = onPlay,
                        enabled = !isOpening,
                        modifier = Modifier.testTag("router_dl_play_${item.id}")
                    ) {
                        if (isOpening) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = if (isArabic) "تشغيل من القرص" else "Play from HDD",
                                tint = Color.White
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("router_dl_delete_${item.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = if (isArabic) "حذف من القرص" else "Delete from HDD",
                        tint = CrimsonError,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun HddBadgeChip(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(0.75.dp, color.copy(alpha = 0.42f))
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = color,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

private fun formatHddSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

private fun formatHddSpeed(bps: Long): String {
    if (bps <= 0L) return "0 B/s"
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bps >= mb -> String.format(Locale.US, "%.1f MB/s", bps / mb)
        bps >= kb -> String.format(Locale.US, "%.0f KB/s", bps / kb)
        else -> "$bps B/s"
    }
}

private fun formatHddEta(seconds: Long): String {
    val h = seconds / 3600L
    val m = (seconds % 3600L) / 60L
    val s = seconds % 60L
    return when {
        h > 0L -> String.format(Locale.US, "%dh %02dm", h, m)
        m > 0L -> String.format(Locale.US, "%dm %02ds", m, s)
        else -> "${s}s"
    }
}
