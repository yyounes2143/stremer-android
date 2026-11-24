package com.streamer.android.ui.screens

import android.content.res.Configuration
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.model.DownloadStatus
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import java.util.Locale

private enum class PackDownloadKind {
    SAME_SOURCE_DONE,
    SAME_SOURCE_ACTIVE,
    OTHER_SOURCE_DONE,
    OTHER_SOURCE_ACTIVE,
    NONE
}

private data class PackFileDownloadBadge(
    val kind: PackDownloadKind = PackDownloadKind.NONE,
    val sourceSummary: String = "",
    val progressPercent: Int = 0
)

private data class PendingDuplicateDownloadConfirm(
    val isBatch: Boolean,
    val allTargetFiles: List<TorrentPackFile>,
    val freshFiles: List<TorrentPackFile>,
    val duplicateDescriptions: List<String>
)

/**
 * Adaptive Portrait + Landscape Season Pack Episodes Table Dialog.
 * - Uses stable Configuration.ORIENTATION_LANDSCAPE + persistent search field node so IME keyboard never flickers or closes!
 * - Shows exact download state for every episode: downloaded from THIS source, downloading, or already downloaded from ANOTHER source (with confirmation warning).
 * - Jump-to-Episode search mode scrolls directly to the typed episode number while keeping surrounding episodes visible for quick multi-select batch downloading.
 */
@Composable
fun SeasonPackInspectorDialog(
    packTitle: String,
    subtitleInfo: String,
    isLoading: Boolean,
    errorMessage: String?,
    files: List<TorrentPackFile>,
    activeFileIdx: Int?,
    activeSeason: Int? = null,
    activeEpisode: Int? = null,
    mediaDownloads: List<DownloadItemEntity> = emptyList(),
    currentPackInfoHash: String? = null,
    onSelectFile: (TorrentPackFile) -> Unit,
    onDownloadFile: ((TorrentPackFile) -> Unit)? = null,
    onDownloadBatch: ((List<TorrentPackFile>) -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val isAr = LocalAppStrings.current.isArabic
    val configuration = LocalConfiguration.current
    // Stable orientation detection — NEVER uses maxHeight < 520.dp which flips when soft keyboard opens!
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    var searchQuery by remember { mutableStateOf("") }
    // false = Jump & Highlight (default: scrolls directly to episode while keeping neighbors for multi-select)
    // true = Strict Filter
    var filterModeOnly by remember { mutableStateOf(false) }
    var multiSelectMode by remember { mutableStateOf(false) }
    var selectedIndices by remember(files) { mutableStateOf<Set<Int>>(emptySet()) }
    var pendingConfirm by remember { mutableStateOf<PendingDuplicateDownloadConfirm?>(null) }

    val listState = rememberLazyListState()

    val effectivePackHash = remember(currentPackInfoHash, files) {
        (currentPackInfoHash ?: files.firstOrNull()?.infoHash).orEmpty().trim().lowercase(Locale.US)
    }

    // Compute cross-source download status map once per files/downloads update
    val downloadBadgeByFileIdx = remember(files, mediaDownloads, effectivePackHash) {
        files.associate { file ->
            file.fileIdx to resolvePackFileDownloadBadge(
                file = file,
                mediaDownloads = mediaDownloads,
                packHashLower = effectivePackHash
            )
        }
    }

    val sameSourceDoneCount = remember(downloadBadgeByFileIdx) {
        downloadBadgeByFileIdx.values.count { it.kind == PackDownloadKind.SAME_SOURCE_DONE }
    }
    val otherSourceDoneCount = remember(downloadBadgeByFileIdx) {
        downloadBadgeByFileIdx.values.count { it.kind == PackDownloadKind.OTHER_SOURCE_DONE }
    }

    val displayedFiles = remember(files, searchQuery, filterModeOnly) {
        val q = searchQuery.trim()
        if (!filterModeOnly || q.isBlank()) {
            files
        } else {
            val qLower = q.lowercase(Locale.US)
            val parsedTarget = parseEpisodeSearchQuery(q)
            files.filter { f ->
                val code = EpisodeFilenameParser.formatEpisodeCode(f.parsedSeason, f.parsedEpisode).orEmpty()
                val numMatch = parsedTarget != null &&
                    (parsedTarget.season == null || f.parsedSeason == parsedTarget.season) &&
                    (parsedTarget.episode == null || f.parsedEpisode == parsedTarget.episode)
                numMatch || f.fileName.lowercase(Locale.US).contains(qLower) || code.lowercase(Locale.US).contains(qLower)
            }
        }
    }

    val jumpMatchIndex = remember(displayedFiles, searchQuery, filterModeOnly, activeSeason) {
        val q = searchQuery.trim()
        if (filterModeOnly || q.isBlank() || displayedFiles.isEmpty()) -1
        else findBestEpisodeMatchIndex(displayedFiles, q, activeSeason)
    }
    val jumpMatchedFile = remember(displayedFiles, jumpMatchIndex) {
        displayedFiles.getOrNull(jumpMatchIndex)
    }

    // Smoothly scroll directly to the typed episode in Jump mode!
    LaunchedEffect(jumpMatchIndex, searchQuery, filterModeOnly) {
        if (!filterModeOnly && searchQuery.isNotBlank() && jumpMatchIndex >= 0) {
            listState.animateScrollToItem((jumpMatchIndex - 1).coerceAtLeast(0))
        }
    }

    // Auto-scroll gently to currently active episode when dialog first finishes loading
    var didInitialScroll by remember(files) { mutableStateOf(false) }
    LaunchedEffect(files, isLoading) {
        if (!isLoading && !didInitialScroll && files.isNotEmpty() && searchQuery.isBlank()) {
            val activeIdx = files.indexOfFirst { file ->
                (activeFileIdx != null && file.fileIdx == activeFileIdx) ||
                    (activeFileIdx == null && activeEpisode != null && file.parsedEpisode == activeEpisode &&
                        (activeSeason == null || file.parsedSeason == null || file.parsedSeason == activeSeason))
            }
            if (activeIdx > 2) {
                listState.scrollToItem((activeIdx - 1).coerceAtLeast(0))
            }
            didInitialScroll = true
        }
    }

    val totalBytes = remember(files) { files.sumOf { it.sizeBytes } }
    val selectedFiles = remember(files, selectedIndices) {
        files.filter { it.fileIdx in selectedIndices }
    }
    val selectedBytes = remember(selectedFiles) { selectedFiles.sumOf { it.sizeBytes } }

    fun requestSingleDownload(file: TorrentPackFile) {
        val cb = onDownloadFile ?: return
        val badge = downloadBadgeByFileIdx[file.fileIdx] ?: PackFileDownloadBadge()
        if (badge.kind == PackDownloadKind.OTHER_SOURCE_DONE || badge.kind == PackDownloadKind.SAME_SOURCE_DONE) {
            val epCode = EpisodeFilenameParser.formatEpisodeCode(file.parsedSeason, file.parsedEpisode)
                ?: file.fileName.take(28)
            val reason = if (badge.kind == PackDownloadKind.OTHER_SOURCE_DONE) {
                val srcSuffix = badge.sourceSummary.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                if (isAr) "$epCode — محمّلة من مصدر آخر$srcSuffix" else "$epCode — downloaded from another source$srcSuffix"
            } else {
                if (isAr) "$epCode — محمّلة مسبقاً من نفس هذا المصدر" else "$epCode — already downloaded from this source"
            }
            pendingConfirm = PendingDuplicateDownloadConfirm(
                isBatch = false,
                allTargetFiles = listOf(file),
                freshFiles = emptyList(),
                duplicateDescriptions = listOf(reason)
            )
        } else {
            cb(file)
        }
    }

    fun requestBatchDownload(targets: List<TorrentPackFile>) {
        val cb = onDownloadBatch ?: return
        val duplicates = mutableListOf<String>()
        val fresh = mutableListOf<TorrentPackFile>()
        for (f in targets) {
            val badge = downloadBadgeByFileIdx[f.fileIdx] ?: PackFileDownloadBadge()
            if (badge.kind == PackDownloadKind.OTHER_SOURCE_DONE || badge.kind == PackDownloadKind.SAME_SOURCE_DONE) {
                val epCode = EpisodeFilenameParser.formatEpisodeCode(f.parsedSeason, f.parsedEpisode)
                    ?: f.fileName.take(24)
                val desc = if (badge.kind == PackDownloadKind.OTHER_SOURCE_DONE) {
                    val srcSuffix = badge.sourceSummary.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                    if (isAr) "$epCode (من مصدر آخر$srcSuffix)" else "$epCode (other source$srcSuffix)"
                } else {
                    if (isAr) "$epCode (من نفس المصدر)" else "$epCode (same source)"
                }
                duplicates.add(desc)
            } else {
                fresh.add(f)
            }
        }
        if (duplicates.isNotEmpty()) {
            pendingConfirm = PendingDuplicateDownloadConfirm(
                isBatch = true,
                allTargetFiles = targets,
                freshFiles = fresh,
                duplicateDescriptions = duplicates
            )
        } else {
            cb(targets)
            multiSelectMode = false
            selectedIndices = emptySet()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.74f))
                .safeDrawingPadding()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            val widthFraction = if (isLandscape) 0.94f else 0.98f
            val heightFraction = if (isLandscape) 0.96f else 0.93f

            Surface(
                modifier = Modifier
                    .fillMaxWidth(widthFraction)
                    .fillMaxHeight(heightFraction)
                    .testTag("season_pack_inspector_dialog"),
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(if (isLandscape) 18.dp else 22.dp),
                border = BorderStroke(1.dp, GlassBorder),
                tonalElevation = 8.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            horizontal = 14.dp,
                            vertical = if (isLandscape) 8.dp else 12.dp
                        )
                ) {
                    // Header Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.size(if (isLandscape) 34.dp else 38.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Filled.FolderZip,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(if (isLandscape) 18.dp else 20.dp)
                                )
                            }
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Text(
                                    text = if (isAr) "ملفات حزمة التورنت" else "Torrent Pack",
                                    style = (if (isLandscape) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium)
                                        .copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!isLoading && errorMessage == null && files.isNotEmpty()) {
                                    BadgePill(
                                        text = if (isAr) "${files.size} ملف" else "${files.size}",
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    if (totalBytes > 0L) {
                                        BadgePill(
                                            text = EpisodeFilenameParser.formatFileSize(totalBytes),
                                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            contentColor = CyanAccent
                                        )
                                    }
                                }
                            }
                            Text(
                                text = listOfNotNull(
                                    packTitle.takeIf { it.isNotBlank() },
                                    subtitleInfo.takeIf { it.isNotBlank() }
                                ).joinToString(" • "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (onRetry != null && !isLoading) {
                            IconButton(
                                onClick = onRetry,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = if (isAr) "تحديث القائمة" else "Refresh",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, GlassBorder)
                        ) {
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .size(36.dp)
                                    .testTag("pack_inspector_close_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = if (isAr) "إغلاق" else "Close",
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    // Downloaded status summary strip + persistent Toolbar (NEVER unmounts search field on IME resize!)
                    if (!isLoading && errorMessage == null && files.isNotEmpty()) {
                        if (sameSourceDoneCount > 0 || otherSourceDoneCount > 0) {
                            Spacer(modifier = Modifier.height(5.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (sameSourceDoneCount > 0) {
                                    BadgePill(
                                        text = if (isAr) "محمّلة من هذا المصدر: $sameSourceDoneCount ✓" else "Downloaded here: $sameSourceDoneCount ✓",
                                        containerColor = EmeraldContainer.copy(alpha = 0.65f),
                                        contentColor = EmeraldVerified
                                    )
                                }
                                if (otherSourceDoneCount > 0) {
                                    BadgePill(
                                        text = if (isAr) "من مصدر آخر: $otherSourceDoneCount" else "Other source: $otherSourceDoneCount",
                                        containerColor = GoldRating.copy(alpha = 0.16f),
                                        contentColor = GoldRating
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Persistent Multi-Select Row (when batch downloads are enabled)
                        if (onDownloadBatch != null && files.size > 1) {
                            Surface(
                                color = EmeraldContainer.copy(alpha = 0.42f),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.35f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Checklist,
                                            contentDescription = null,
                                            tint = EmeraldVerified,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = if (multiSelectMode) {
                                                if (isAr) "تم تحديد ${selectedIndices.size} من ${files.size}" else "${selectedIndices.size}/${files.size} selected"
                                            } else {
                                                if (isAr) "تنزيل عدة حلقات معاً" else "Batch download"
                                            },
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = EmeraldVerified,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    PackMultiSelectControls(
                                        isAr = isAr,
                                        multiSelectMode = multiSelectMode,
                                        selectedCount = selectedIndices.size,
                                        totalFilteredCount = displayedFiles.size,
                                        onEnableMultiSelect = { multiSelectMode = true },
                                        onToggleSelectAll = {
                                            val allSel = selectedIndices.size == displayedFiles.size && displayedFiles.isNotEmpty()
                                            selectedIndices = if (allSel) emptySet() else displayedFiles.map { it.fileIdx }.toSet()
                                        },
                                        onCancelMultiSelect = {
                                            multiSelectMode = false
                                            selectedIndices = emptySet()
                                        }
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                        }

                        // SINGLE PERSISTENT Search & Jump-to-Episode Bar (never split across orientation branches!)
                        if (files.size > 2) {
                            CompactPackSearchField(
                                query = searchQuery,
                                onQueryChange = { searchQuery = it },
                                isFilterOnly = filterModeOnly,
                                onToggleMode = { filterModeOnly = !filterModeOnly },
                                isAr = isAr,
                                modifier = Modifier.fillMaxWidth()
                            )

                            // Instant Jump Status Bar when typing an episode number in Jump mode
                            if (!filterModeOnly && searchQuery.isNotBlank()) {
                                Spacer(modifier = Modifier.height(5.dp))
                                if (jumpMatchedFile != null) {
                                    val matchedCode = EpisodeFilenameParser.formatEpisodeCode(
                                        jumpMatchedFile.parsedSeason,
                                        jumpMatchedFile.parsedEpisode
                                    ) ?: "#${jumpMatchIndex + 1}"
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(CyanAccent.copy(alpha = 0.12f))
                                            .border(0.75.dp, CyanAccent.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = if (isAr) "تم الانتقال إلى $matchedCode" else "Jumped to $matchedCode",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = CyanAccent,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (onDownloadBatch != null && files.size > 1) {
                                            Surface(
                                                onClick = {
                                                    multiSelectMode = true
                                                    selectedIndices = selectedIndices + jumpMatchedFile.fileIdx
                                                },
                                                color = EmeraldContainer.copy(alpha = 0.7f),
                                                shape = RoundedCornerShape(8.dp),
                                                border = BorderStroke(0.75.dp, EmeraldVerified.copy(alpha = 0.55f)),
                                                modifier = Modifier.testTag("pack_jump_select_with_others")
                                            ) {
                                                Text(
                                                    text = if (isAr) "+ تحديد مع أخرى" else "+ Multi-select",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                    color = EmeraldVerified,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    Text(
                                        text = if (isAr) "لم يتم العثور على الحلقة \"$searchQuery\" في هذه الحزمة" else "No episode matching \"$searchQuery\"",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = GoldRating,
                                        modifier = Modifier.padding(horizontal = 4.dp)
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))
                    }

                    // Body
                    when {
                        isLoading -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                                    Text(
                                        text = if (isAr) {
                                            "جاري جلب قائمة الحلقات من بيانات التورنت..."
                                        } else {
                                            "Inspecting torrent metadata..."
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        errorMessage != null -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.padding(16.dp)
                                ) {
                                    Text(
                                        text = errorMessage,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                    if (onRetry != null) {
                                        OutlinedButton(onClick = onRetry) {
                                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(if (isAr) "إعادة المحاولة" else "Retry")
                                        }
                                    }
                                }
                            }
                        }

                        else -> {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                contentPadding = PaddingValues(bottom = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(if (isLandscape) 6.dp else 8.dp)
                            ) {
                                itemsIndexed(
                                    items = displayedFiles,
                                    key = { idx, f -> "pack_${idx}_${f.infoHash}_${f.fileIdx}" }
                                ) { idx, file ->
                                    val isCurrent = (activeFileIdx != null && file.fileIdx == activeFileIdx) ||
                                        (activeFileIdx == null && activeEpisode != null && file.parsedEpisode == activeEpisode &&
                                            (activeSeason == null || file.parsedSeason == null || file.parsedSeason == activeSeason))
                                    val isJumpHighlight = !filterModeOnly && idx == jumpMatchIndex
                                    val isChecked = file.fileIdx in selectedIndices
                                    val badge = downloadBadgeByFileIdx[file.fileIdx] ?: PackFileDownloadBadge()
                                    val epCode = EpisodeFilenameParser.formatEpisodeCode(file.parsedSeason, file.parsedEpisode)
                                        ?: "#${idx + 1}"
                                    val sizeLabel = EpisodeFilenameParser.formatFileSize(file.sizeBytes)

                                    val rowContainerColor = when {
                                        isChecked -> EmeraldContainer.copy(alpha = 0.48f)
                                        isJumpHighlight -> CyanAccent.copy(alpha = 0.16f)
                                        isCurrent -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                                        badge.kind == PackDownloadKind.SAME_SOURCE_DONE -> EmeraldContainer.copy(alpha = 0.22f)
                                        badge.kind == PackDownloadKind.OTHER_SOURCE_DONE -> GoldRating.copy(alpha = 0.10f)
                                        else -> MaterialTheme.colorScheme.surfaceContainer
                                    }
                                    val rowBorderColor = when {
                                        isJumpHighlight -> CyanAccent
                                        isChecked -> EmeraldVerified
                                        isCurrent -> EmeraldVerified
                                        badge.kind == PackDownloadKind.SAME_SOURCE_DONE -> EmeraldVerified.copy(alpha = 0.6f)
                                        badge.kind == PackDownloadKind.OTHER_SOURCE_DONE -> GoldRating.copy(alpha = 0.65f)
                                        else -> GlassBorder
                                    }
                                    val rowBorderWidth = if (isJumpHighlight || isCurrent || isChecked) 1.75.dp else 1.dp

                                    Surface(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable {
                                                if (multiSelectMode) {
                                                    selectedIndices = if (isChecked) selectedIndices - file.fileIdx
                                                    else selectedIndices + file.fileIdx
                                                } else {
                                                    onSelectFile(file)
                                                }
                                            }
                                            .testTag("pack_file_row_${file.fileIdx}"),
                                        color = rowContainerColor,
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(rowBorderWidth, rowBorderColor)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(
                                                horizontal = 10.dp,
                                                vertical = if (isLandscape) 6.dp else 8.dp
                                            ),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            if (multiSelectMode) {
                                                Checkbox(
                                                    checked = isChecked,
                                                    onCheckedChange = { checked ->
                                                        selectedIndices = if (checked) selectedIndices + file.fileIdx
                                                        else selectedIndices - file.fileIdx
                                                    },
                                                    modifier = Modifier.size(32.dp),
                                                    colors = CheckboxDefaults.colors(
                                                        checkedColor = EmeraldVerified,
                                                        checkmarkColor = Color.Black
                                                    )
                                                )
                                            }

                                            BadgePill(
                                                text = epCode,
                                                containerColor = when {
                                                    isJumpHighlight -> CyanAccent.copy(alpha = 0.25f)
                                                    isCurrent || badge.kind == PackDownloadKind.SAME_SOURCE_DONE -> EmeraldContainer
                                                    badge.kind == PackDownloadKind.OTHER_SOURCE_DONE -> GoldRating.copy(alpha = 0.22f)
                                                    else -> MaterialTheme.colorScheme.primaryContainer
                                                },
                                                contentColor = when {
                                                    isJumpHighlight -> CyanAccent
                                                    isCurrent || badge.kind == PackDownloadKind.SAME_SOURCE_DONE -> EmeraldVerified
                                                    badge.kind == PackDownloadKind.OTHER_SOURCE_DONE -> GoldRating
                                                    else -> MaterialTheme.colorScheme.onPrimaryContainer
                                                }
                                            )

                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(2.dp)
                                            ) {
                                                Text(
                                                    text = file.fileName,
                                                    style = MaterialTheme.typography.bodySmall.copy(
                                                        fontWeight = if (isCurrent || isJumpHighlight) FontWeight.Bold else FontWeight.Medium,
                                                        fontSize = if (isLandscape) 12.sp else 13.sp
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    if (sizeLabel.isNotBlank()) {
                                                        Text(
                                                            text = sizeLabel,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = CyanAccent,
                                                            maxLines = 1
                                                        )
                                                    }
                                                    if (isCurrent) {
                                                        Text(
                                                            text = if (isAr) "• الحالية" else "• Current",
                                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                            color = EmeraldVerified,
                                                            maxLines = 1
                                                        )
                                                    }
                                                    when (badge.kind) {
                                                        PackDownloadKind.SAME_SOURCE_DONE -> {
                                                            Text(
                                                                text = if (isAr) "• محمّلة ✓" else "• Downloaded ✓",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                                color = EmeraldVerified,
                                                                maxLines = 1
                                                            )
                                                        }
                                                        PackDownloadKind.SAME_SOURCE_ACTIVE -> {
                                                            val pct = if (badge.progressPercent > 0) " (${badge.progressPercent}%)" else ""
                                                            Text(
                                                                text = if (isAr) "• جاري التنزيل$pct" else "• Downloading$pct",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                                color = CyanAccent,
                                                                maxLines = 1
                                                            )
                                                        }
                                                        PackDownloadKind.OTHER_SOURCE_DONE -> {
                                                            Text(
                                                                text = if (isAr) "• محمّلة من مصدر آخر" else "• Other source ✓",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                                color = GoldRating,
                                                                maxLines = 1
                                                            )
                                                        }
                                                        PackDownloadKind.OTHER_SOURCE_ACTIVE -> {
                                                            Text(
                                                                text = if (isAr) "• تنزيل من مصدر آخر" else "• Downloading elsewhere",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                                color = GoldRating,
                                                                maxLines = 1
                                                            )
                                                        }
                                                        PackDownloadKind.NONE -> Unit
                                                    }
                                                }
                                                if (badge.kind == PackDownloadKind.OTHER_SOURCE_DONE && badge.sourceSummary.isNotBlank()) {
                                                    Text(
                                                        text = if (isAr) "المصدر المحمّل: ${badge.sourceSummary}" else "Saved from: ${badge.sourceSummary}",
                                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                        color = GoldRating.copy(alpha = 0.88f),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }

                                            if (!multiSelectMode) {
                                                if (onDownloadFile != null) {
                                                    val iconVec = when (badge.kind) {
                                                        PackDownloadKind.SAME_SOURCE_DONE -> Icons.Filled.CheckCircle
                                                        PackDownloadKind.OTHER_SOURCE_DONE -> Icons.Filled.Info
                                                        else -> Icons.Filled.Download
                                                    }
                                                    val iconTint = when (badge.kind) {
                                                        PackDownloadKind.SAME_SOURCE_DONE -> EmeraldVerified
                                                        PackDownloadKind.OTHER_SOURCE_DONE -> GoldRating
                                                        PackDownloadKind.SAME_SOURCE_ACTIVE -> CyanAccent
                                                        PackDownloadKind.OTHER_SOURCE_ACTIVE -> GoldRating
                                                        PackDownloadKind.NONE -> CyanAccent
                                                    }
                                                    IconButton(
                                                        onClick = { requestSingleDownload(file) },
                                                        modifier = Modifier
                                                            .size(38.dp)
                                                            .testTag("pack_download_btn_${file.fileIdx}")
                                                    ) {
                                                        Icon(
                                                            imageVector = iconVec,
                                                            contentDescription = if (isAr) "تنزيل الحلقة" else "Download episode",
                                                            tint = iconTint,
                                                            modifier = Modifier.size(20.dp)
                                                        )
                                                    }
                                                }
                                                Button(
                                                    onClick = { onSelectFile(file) },
                                                    shape = RoundedCornerShape(10.dp),
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                    modifier = Modifier.height(34.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Filled.PlayArrow,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(15.dp)
                                                    )
                                                    Spacer(modifier = Modifier.width(3.dp))
                                                    Text(
                                                        text = if (isAr) "تشغيل" else "Play",
                                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                        maxLines = 1,
                                                        softWrap = false
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Slim Floating Batch Download CTA Bar
                            if (multiSelectMode && selectedFiles.isNotEmpty() && onDownloadBatch != null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Button(
                                    onClick = { requestBatchDownload(selectedFiles) },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = EmeraldVerified,
                                        contentColor = Color.Black
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(if (isLandscape) 40.dp else 46.dp)
                                        .testTag("pack_batch_download_confirm_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.DownloadForOffline,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    val sizeTag = if (selectedBytes > 0L) " • ${EpisodeFilenameParser.formatFileSize(selectedBytes)}" else ""
                                    Text(
                                        text = if (isAr) {
                                            "تنزيل المحدد (${selectedFiles.size})$sizeTag"
                                        } else {
                                            "Download Selected (${selectedFiles.size})$sizeTag"
                                        },
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Confirmation AlertDialog when user chooses an episode already downloaded (from another source or same source)
    pendingConfirm?.let { confirm ->
        val previewList = confirm.duplicateDescriptions.take(5).joinToString("\n• ", prefix = "• ")
        val extraCount = (confirm.duplicateDescriptions.size - 5).coerceAtLeast(0)
        val extraLine = if (extraCount > 0) {
            if (isAr) "\n...و $extraCount حلقات أخرى" else "\n...and $extraCount more"
        } else ""

        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = if (isAr) "تنبيه: الحلقة محمّلة مسبقاً" else "Already Downloaded",
                    fontWeight = FontWeight.Bold,
                    color = GoldRating
                )
            },
            text = {
                Text(
                    text = if (isAr) {
                        "الحلقات التالية موجودة بالفعل على جهازك:\n\n$previewList$extraLine\n\nهل تريد تنزيل نسخة إضافية من هذا المصدر؟"
                    } else {
                        "The following episodes are already on your device:\n\n$previewList$extraLine\n\nDownload an extra copy from this source?"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (confirm.isBatch && confirm.freshFiles.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                onDownloadBatch?.invoke(confirm.freshFiles)
                                multiSelectMode = false
                                selectedIndices = emptySet()
                                pendingConfirm = null
                            }
                        ) {
                            Text(
                                text = if (isAr) "الجديدة فقط (${confirm.freshFiles.size})" else "New only (${confirm.freshFiles.size})",
                                color = EmeraldVerified,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Button(
                        onClick = {
                            if (confirm.isBatch) {
                                onDownloadBatch?.invoke(confirm.allTargetFiles)
                                multiSelectMode = false
                                selectedIndices = emptySet()
                            } else {
                                confirm.allTargetFiles.firstOrNull()?.let { onDownloadFile?.invoke(it) }
                            }
                            pendingConfirm = null
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GoldRating,
                            contentColor = Color.Black
                        )
                    ) {
                        Text(
                            text = if (isAr) "تنزيل الكل" else "Download Anyway",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) {
                    Text(if (isAr) "إلغاء" else "Cancel")
                }
            }
        )
    }
}

private data class ParsedEpisodeQuery(
    val season: Int? = null,
    val episode: Int? = null
)

private fun parseEpisodeSearchQuery(raw: String): ParsedEpisodeQuery? {
    val clean = raw.trim()
    if (clean.isEmpty()) return null

    // S01E22 or s1e5 or 1x22
    val seMatch = Regex("(?i)^s?(\\d{1,2})\\s*[ex]\\s*(\\d{1,4})$").matchEntire(clean)
    if (seMatch != null) {
        return ParsedEpisodeQuery(
            season = seMatch.groupValues[1].toIntOrNull(),
            episode = seMatch.groupValues[2].toIntOrNull()
        )
    }

    // Pure number or "E22" / "ep 22" / "حلقة 22"
    val epOnlyMatch = Regex("(?i)^(?:ep\\.?|e|#|حلقة|الحلقة)?\\s*(\\d{1,4})$").matchEntire(clean)
    if (epOnlyMatch != null) {
        return ParsedEpisodeQuery(
            season = null,
            episode = epOnlyMatch.groupValues[1].toIntOrNull()
        )
    }
    return null
}

private fun findBestEpisodeMatchIndex(
    files: List<TorrentPackFile>,
    rawQuery: String,
    preferredSeason: Int?
): Int {
    val q = rawQuery.trim()
    if (q.isEmpty()) return -1

    val parsed = parseEpisodeSearchQuery(q)
    if (parsed != null) {
        if (parsed.season != null && parsed.episode != null) {
            val exactSe = files.indexOfFirst {
                it.parsedSeason == parsed.season && it.parsedEpisode == parsed.episode
            }
            if (exactSe >= 0) return exactSe
        }
        if (parsed.episode != null) {
            val targetEp = parsed.episode
            // Prefer current active season if the pack has multiple seasons
            if (preferredSeason != null) {
                val sameSeasonIdx = files.indexOfFirst {
                    it.parsedSeason == preferredSeason && it.parsedEpisode == targetEp
                }
                if (sameSeasonIdx >= 0) return sameSeasonIdx
            }
            val anySeasonIdx = files.indexOfFirst { it.parsedEpisode == targetEp }
            if (anySeasonIdx >= 0) return anySeasonIdx

            // Fallback: match standalone number in filename
            val numRegex = Regex("(?<!\\d)0*$targetEp(?!\\d)")
            val nameIdx = files.indexOfFirst { numRegex.containsMatchIn(it.fileName) }
            if (nameIdx >= 0) return nameIdx
        }
    }

    val qLower = q.lowercase(Locale.US)
    return files.indexOfFirst { f ->
        val code = EpisodeFilenameParser.formatEpisodeCode(f.parsedSeason, f.parsedEpisode).orEmpty()
        code.lowercase(Locale.US).contains(qLower) || f.fileName.lowercase(Locale.US).contains(qLower)
    }
}

private fun resolvePackFileDownloadBadge(
    file: TorrentPackFile,
    mediaDownloads: List<DownloadItemEntity>,
    packHashLower: String
): PackFileDownloadBadge {
    val sameSourceMatches = if (packHashLower.isNotBlank()) {
        mediaDownloads.filter { d ->
            val dHash = d.infoHash?.trim()?.lowercase(Locale.US)
            dHash == packHashLower && (
                (d.fileIdx != null && d.fileIdx == file.fileIdx) ||
                    (file.parsedEpisode != null && d.episode == file.parsedEpisode &&
                        (file.parsedSeason == null || d.season == null || d.season == file.parsedSeason))
                )
        }
    } else {
        emptyList()
    }

    val otherSourceMatches = if (file.parsedEpisode != null) {
        mediaDownloads.filter { d ->
            val dHash = d.infoHash?.trim()?.lowercase(Locale.US).orEmpty()
            val isDifferentSource = packHashLower.isBlank() || dHash != packHashLower
            isDifferentSource &&
                d.episode == file.parsedEpisode &&
                (file.parsedSeason == null || d.season == null || d.season == file.parsedSeason)
        }
    } else {
        emptyList()
    }

    fun formatSource(d: DownloadItemEntity): String = listOfNotNull(
        d.qualityBadge.takeIf { it.isNotBlank() },
        d.addonName.takeIf { it.isNotBlank() },
        d.releaseGroup?.takeIf { it.isNotBlank() }
    ).joinToString(" • ")

    fun calcPercent(d: DownloadItemEntity): Int =
        if (d.totalBytes > 0L) ((d.downloadedBytes.toFloat() / d.totalBytes.toFloat()) * 100f).toInt().coerceIn(0, 99) else 0

    // 1) Completed from this exact torrent pack
    val sameDone = sameSourceMatches.firstOrNull { it.status == DownloadStatus.COMPLETED }
    if (sameDone != null || file.downloadStatus == DownloadStatus.COMPLETED) {
        return PackFileDownloadBadge(kind = PackDownloadKind.SAME_SOURCE_DONE)
    }

    // 2) Active download/queued from this exact torrent pack
    val sameActive = sameSourceMatches.firstOrNull {
        it.status == DownloadStatus.DOWNLOADING ||
            it.status == DownloadStatus.QUEUED ||
            it.status == DownloadStatus.EXPORTING ||
            it.status == DownloadStatus.PAUSED
    }
    if (sameActive != null) {
        return PackFileDownloadBadge(
            kind = PackDownloadKind.SAME_SOURCE_ACTIVE,
            progressPercent = calcPercent(sameActive)
        )
    }
    if (file.downloadStatus == DownloadStatus.DOWNLOADING || file.downloadStatus == DownloadStatus.QUEUED) {
        return PackFileDownloadBadge(kind = PackDownloadKind.SAME_SOURCE_ACTIVE)
    }

    // 3) Completed from ANOTHER source for the same series & episode!
    val otherDone = otherSourceMatches.firstOrNull { it.status == DownloadStatus.COMPLETED }
    if (otherDone != null) {
        return PackFileDownloadBadge(
            kind = PackDownloadKind.OTHER_SOURCE_DONE,
            sourceSummary = formatSource(otherDone)
        )
    }

    // 4) Currently downloading from another source
    val otherActive = otherSourceMatches.firstOrNull {
        it.status == DownloadStatus.DOWNLOADING ||
            it.status == DownloadStatus.QUEUED ||
            it.status == DownloadStatus.EXPORTING
    }
    if (otherActive != null) {
        return PackFileDownloadBadge(
            kind = PackDownloadKind.OTHER_SOURCE_ACTIVE,
            sourceSummary = formatSource(otherActive),
            progressPercent = calcPercent(otherActive)
        )
    }

    return PackFileDownloadBadge(kind = PackDownloadKind.NONE)
}

@Composable
private fun CompactPackSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    isFilterOnly: Boolean,
    onToggleMode: () -> Unit,
    isAr: Boolean,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .height(42.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, GlassBorder, RoundedCornerShape(11.dp))
            .padding(start = 10.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = Icons.Filled.Search,
            contentDescription = null,
            tint = CyanAccent,
            modifier = Modifier.size(17.dp)
        )
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    text = if (isAr) {
                        if (isFilterOnly) "تصفية برقم الحلقة أو الاسم..." else "اكتب رقم الحلقة للانتقال إليها (مثلاً 22)..."
                    } else {
                        if (isFilterOnly) "Filter episodes..." else "Type episode # to jump (e.g. 22)..."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 13.sp
                ),
                cursorBrush = SolidColor(CyanAccent),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("pack_search_input")
            )
        }
        if (query.isNotEmpty()) {
            IconButton(
                onClick = { onQueryChange("") },
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Clear,
                    contentDescription = if (isAr) "مسح" else "Clear",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
        Surface(
            onClick = onToggleMode,
            color = if (isFilterOnly) MaterialTheme.colorScheme.primaryContainer else CyanAccent.copy(alpha = 0.16f),
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(
                0.75.dp,
                if (isFilterOnly) MaterialTheme.colorScheme.primary else CyanAccent.copy(alpha = 0.55f)
            ),
            modifier = Modifier.testTag("pack_search_mode_toggle")
        ) {
            Text(
                text = if (isFilterOnly) {
                    if (isAr) "تصفية" else "Filter"
                } else {
                    if (isAr) "انتقال" else "Jump"
                },
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = if (isFilterOnly) MaterialTheme.colorScheme.onPrimaryContainer else CyanAccent,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun PackMultiSelectControls(
    isAr: Boolean,
    multiSelectMode: Boolean,
    selectedCount: Int,
    totalFilteredCount: Int,
    onEnableMultiSelect: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onCancelMultiSelect: () -> Unit
) {
    if (multiSelectMode) {
        val allSelected = selectedCount == totalFilteredCount && totalFilteredCount > 0
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Surface(
                color = EmeraldContainer.copy(alpha = 0.55f),
                shape = RoundedCornerShape(9.dp),
                border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.45f))
            ) {
                Text(
                    text = "$selectedCount/$totalFilteredCount",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = EmeraldVerified,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                )
            }
            TextButton(
                onClick = onToggleSelectAll,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(34.dp)
            ) {
                Text(
                    text = if (allSelected) (if (isAr) "إلغاء الكل" else "Clear") else (if (isAr) "تحديد الكل" else "All"),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = CyanAccent,
                    maxLines = 1,
                    softWrap = false
                )
            }
            TextButton(
                onClick = onCancelMultiSelect,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.height(34.dp)
            ) {
                Text(
                    text = if (isAr) "إلغاء" else "Cancel",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    } else {
        Surface(
            color = EmeraldContainer.copy(alpha = 0.45f),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, EmeraldVerified.copy(alpha = 0.45f)),
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onEnableMultiSelect)
                .testTag("pack_enable_multiselect_button")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Checklist,
                    contentDescription = null,
                    tint = EmeraldVerified,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = if (isAr) "تحديد متعدد" else "Multi-Select",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = EmeraldVerified,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}
