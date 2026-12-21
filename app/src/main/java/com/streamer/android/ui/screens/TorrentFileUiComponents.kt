package com.streamer.android.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.streamer.android.data.torrent.TorrentFetchStage
import com.streamer.android.ui.theme.AmberWarning
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.viewmodel.BatchTorrentFetchState
import com.streamer.android.ui.viewmodel.TorrentFileUiState

/**
 * Tactile per-card button for acquiring and caching a cryptographically verified `.torrent` file.
 * Automatically transitions across Idle -> Fetching (Mirrors / Peers) -> Ready ⚡ -> Unavailable (Retry).
 */
@Composable
fun TorrentFileTriggerChip(
    streamId: String,
    state: TorrentFileUiState,
    isAr: Boolean,
    onFetchClick: (forceRetry: Boolean) -> Unit,
    onCancelClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = when (state) {
        is TorrentFileUiState.Idle -> CyanAccent.copy(alpha = 0.13f)
        is TorrentFileUiState.Fetching -> CyanAccent.copy(alpha = 0.20f)
        is TorrentFileUiState.Ready -> EmeraldContainer
        is TorrentFileUiState.Unavailable -> AmberWarning.copy(alpha = 0.15f)
    }
    val borderColor = when (state) {
        is TorrentFileUiState.Idle -> CyanAccent.copy(alpha = 0.55f)
        is TorrentFileUiState.Fetching -> CyanAccent
        is TorrentFileUiState.Ready -> EmeraldVerified
        is TorrentFileUiState.Unavailable -> AmberWarning.copy(alpha = 0.65f)
    }
    val contentColor = when (state) {
        is TorrentFileUiState.Idle -> CyanAccent
        is TorrentFileUiState.Fetching -> CyanAccent
        is TorrentFileUiState.Ready -> EmeraldVerified
        is TorrentFileUiState.Unavailable -> AmberWarning
    }
    val desc = when (state) {
        is TorrentFileUiState.Idle -> if (isAr) "جلب ملف .torrent لتسريع التشغيل والتحميل" else "Fetch .torrent file for faster playback"
        is TorrentFileUiState.Fetching -> if (isAr) "إلغاء جلب ملف .torrent" else "Cancel .torrent fetch"
        is TorrentFileUiState.Ready -> if (isAr) "ملف .torrent جاهز ومخزن" else ".torrent file ready and cached"
        is TorrentFileUiState.Unavailable -> if (isAr) "إعادة محاولة جلب ملف .torrent" else "Retry fetching .torrent file"
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(
            width = if (state is TorrentFileUiState.Ready) 1.2.dp else 1.dp,
            color = borderColor
        ),
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .semantics { contentDescription = desc }
            .clickable {
                when (state) {
                    is TorrentFileUiState.Idle -> onFetchClick(false)
                    is TorrentFileUiState.Fetching -> onCancelClick()
                    is TorrentFileUiState.Ready -> Unit
                    is TorrentFileUiState.Unavailable -> onFetchClick(true)
                }
            }
            .testTag("fetch_torrent_btn_$streamId")
    ) {
        AnimatedContent(
            targetState = state,
            label = "torrent_file_chip_anim"
        ) { target ->
            Row(
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                when (target) {
                    is TorrentFileUiState.Idle -> {
                        Icon(
                            imageVector = Icons.Filled.FileDownload,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (isAr) "جلب .torrent" else "Get .torrent",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = contentColor,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    is TorrentFileUiState.Fetching -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.8.dp,
                            color = contentColor
                        )
                        val stageText = when (target.stage) {
                            TorrentFetchStage.CHECKING_CACHE -> if (isAr) "فحص..." else "Cache..."
                            TorrentFetchStage.RACING_MIRRORS -> if (isAr) "مرايا .torrent..." else "Mirrors..."
                            TorrentFetchStage.PEER_METADATA_RESCUE -> if (isAr) "جلب من الأقران..." else "Peers..."
                        }
                        Text(
                            text = stageText,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = contentColor,
                            maxLines = 1,
                            softWrap = false
                        )
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = null,
                            tint = contentColor.copy(alpha = 0.8f),
                            modifier = Modifier.size(12.dp)
                        )
                    }
                    is TorrentFileUiState.Ready -> {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(14.dp)
                        )
                        val readyText = if (target.record.videoFileCount >= 2) {
                            if (isAr) ".torrent جاهز (${target.record.videoFileCount}) ⚡" else ".torrent Ready (${target.record.videoFileCount}) ⚡"
                        } else {
                            if (isAr) ".torrent جاهز ⚡" else ".torrent Ready ⚡"
                        }
                        Text(
                            text = readyText,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = contentColor,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    is TorrentFileUiState.Unavailable -> {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = if (isAr) "إعادة .torrent" else "Retry .torrent",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = contentColor,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

/**
 * Slim live progress strip shown at the top of the streams list while batch `.torrent` acquisition runs.
 */
@Composable
fun BatchTorrentFetchProgressStrip(
    state: BatchTorrentFetchState,
    isAr: Boolean,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress = if (state.totalCandidates > 0) {
        (state.completedCount.toFloat() / state.totalCandidates.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Surface(
        color = CyanAccent.copy(alpha = 0.11f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.55f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("batch_torrent_progress_strip")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = CyanAccent
                    )
                    Text(
                        text = if (isAr) {
                            "جاري جلب ملفات .torrent (${state.completedCount}/${state.totalCandidates}) • جاهز: ${state.readyCount} ⚡"
                        } else {
                            "Fetching .torrent files (${state.completedCount}/${state.totalCandidates}) • Ready: ${state.readyCount} ⚡"
                        },
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = CyanAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TextButton(
                    onClick = onCancel,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(30.dp)
                        .testTag("cancel_batch_torrent_button")
                ) {
                    Text(
                        text = if (isAr) "إيقاف" else "Stop",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = AmberWarning
                    )
                }
            }
            LinearProgressIndicator(
                progress = { progress },
                color = EmeraldVerified,
                trackColor = CyanAccent.copy(alpha = 0.22f),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(4.dp))
            )
        }
    }
}

/**
 * Non-blocking slim pill indicating additional Stremio addons are still streaming in while
 * fast-addon links are already interactive below.
 */
@Composable
fun ProgressiveSourcesLoadingStrip(
    pendingAddonCount: Int,
    isAr: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, CyanAccent.copy(alpha = 0.35f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("progressive_sources_loading_strip")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(13.dp),
                strokeWidth = 1.8.dp,
                color = CyanAccent
            )
            Icon(
                imageVector = Icons.Filled.Bolt,
                contentDescription = null,
                tint = EmeraldVerified,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = if (isAr) {
                    "تم عرض أسرع المصادر — جاري استكمال $pendingAddonCount إضافات أخرى..."
                } else {
                    "Fastest sources ready — loading $pendingAddonCount more addons..."
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
