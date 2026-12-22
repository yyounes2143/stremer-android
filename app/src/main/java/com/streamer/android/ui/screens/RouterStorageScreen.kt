package com.streamer.android.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streamer.android.data.nas.RouterFileItem
import com.streamer.android.data.nas.RouterPathUtils
import com.streamer.android.data.nas.RouterProtocol
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.AmberWarning
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CinemaIndigoContainer
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CrimsonError
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.ObsidianBg
import com.streamer.android.ui.theme.SlateText
import com.streamer.android.ui.viewmodel.RouterFileFilter
import com.streamer.android.ui.viewmodel.RouterFileSort
import com.streamer.android.ui.viewmodel.RouterScreenTab
import com.streamer.android.ui.viewmodel.RouterStorageUiState
import com.streamer.android.ui.viewmodel.RouterStorageViewModel
import java.util.Locale

@Composable
fun RouterStorageScreen(
    viewModel: RouterStorageViewModel,
    onBack: () -> Unit,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val isArabic = strings.isArabic
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // Navigate up folder tree before exiting screen when browsing subfolders
    BackHandler {
        if (!viewModel.navigateUp()) {
            onBack()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("router_storage_screen")
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(
                onClick = {
                    if (!viewModel.navigateUp()) onBack()
                },
                modifier = Modifier.testTag("router_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = if (isArabic) "رجوع" else "Back",
                    tint = Color.White
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isArabic) "اتصال سحابي" else "Cloud Connection",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val endpoint = state.toConfig().displayEndpoint
                Text(
                    text = if (endpoint.isNotBlank()) {
                        "${state.protocol.displayName} • $endpoint • RAM ${state.bufferSizeMb}MB"
                    } else {
                        if (isArabic) "بث مباشر فائق السرعة عبر الشبكة المحلية" else "Ultra-fast LAN SMB/FTP streaming"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.isSavedConfigured) EmeraldVerified else SlateText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Quick protocol switcher pill when browsing
            if (state.isSavedConfigured && state.activeTab == RouterScreenTab.BROWSER) {
                val nextProto = if (state.protocol == RouterProtocol.SMB) RouterProtocol.FTP else RouterProtocol.SMB
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = CinemaSurfaceVariant,
                    border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { viewModel.quickSwitchProtocolAndRefresh(nextProto) }
                        .testTag("router_quick_protocol_switch")
                ) {
                    Text(
                        text = state.protocol.key,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = CyanAccent,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                    )
                }
            }
        }

        // Segmented Mode Tabs: Browser vs HDD Downloads vs Setup
        val activeHddCount = state.routerActiveDownloads.size
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            RouterTopTabButton(
                label = if (isArabic) "تصفح القرص" else "Browse",
                icon = Icons.Filled.FolderOpen,
                selected = state.activeTab == RouterScreenTab.BROWSER,
                onClick = { viewModel.selectTab(RouterScreenTab.BROWSER) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("router_tab_browser")
            )
            RouterTopTabButton(
                label = if (activeHddCount > 0) {
                    if (isArabic) "التنزيلات ($activeHddCount)" else "HDD ($activeHddCount)"
                } else {
                    if (isArabic) "تنزيلات القرص" else "Downloads"
                },
                icon = Icons.Filled.CloudDownload,
                selected = state.activeTab == RouterScreenTab.DOWNLOADS,
                onClick = { viewModel.selectTab(RouterScreenTab.DOWNLOADS) },
                modifier = Modifier
                    .weight(1.1f)
                    .testTag("router_tab_downloads")
            )
            RouterTopTabButton(
                label = if (isArabic) "الإعدادات" else "Setup",
                icon = Icons.Filled.Settings,
                selected = state.activeTab == RouterScreenTab.SETUP,
                onClick = { viewModel.selectTab(RouterScreenTab.SETUP) },
                modifier = Modifier
                    .weight(0.9f)
                    .testTag("router_tab_setup")
            )
        }

        // Transient action feedback toast banner
        state.actionToast?.let { msg ->
            val isOk = msg.contains("✓")
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (isOk) EmeraldContainer.copy(alpha = 0.65f) else AmberWarning.copy(alpha = 0.16f),
                border = BorderStroke(1.dp, if (isOk) EmeraldVerified else AmberWarning),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (isOk) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                        contentDescription = null,
                        tint = if (isOk) EmeraldVerified else AmberWarning,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = viewModel::clearActionToast, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = null, tint = SlateText, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        HorizontalDivider(color = GlassBorder.copy(alpha = 0.55f))

        when (state.activeTab) {
            RouterScreenTab.SETUP -> RouterStorageSetupTab(
                state = state,
                viewModel = viewModel,
                isArabic = isArabic,
                modifier = Modifier.weight(1f)
            )
            RouterScreenTab.DOWNLOADS -> RouterHddDownloadsTab(
                state = state,
                viewModel = viewModel,
                isArabic = isArabic,
                onOpenPlayer = onOpenPlayer,
                modifier = Modifier.weight(1f)
            )
            RouterScreenTab.BROWSER -> RouterFileBrowserTab(
                state = state,
                viewModel = viewModel,
                isArabic = isArabic,
                onOpenPlayer = onOpenPlayer,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun RouterTopTabButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) CinemaIndigo.copy(alpha = 0.22f) else CinemaSurfaceVariant,
        border = BorderStroke(1.dp, if (selected) CinemaIndigo else GlassBorder),
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) CyanAccent else SlateText,
                modifier = Modifier.size(17.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) Color.White else SlateText,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun RouterFileBrowserTab(
    state: RouterStorageUiState,
    viewModel: RouterStorageViewModel,
    isArabic: Boolean,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val displayedItems = remember(state.items, state.searchQuery, state.filterMode, state.sortMode) {
        state.filteredAndSortedItems
    }
    val breadcrumbs = remember(state.currentPath) {
        val norm = RouterPathUtils.normalizeRelativePath(state.currentPath)
        if (norm.isEmpty()) emptyList() else norm.split('/')
    }
    val hasPinnedShare = state.protocol == RouterProtocol.SMB && state.shareName.isNotBlank()
    val canNavigateUp = breadcrumbs.isNotEmpty() || hasPinnedShare
    val configHost = state.toConfig().sanitizedHost

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("router_browser_tab")
    ) {
        // Breadcrumb Navigation Bar + Up + Refresh
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (canNavigateUp) {
                Surface(
                    shape = CircleShape,
                    color = CinemaSurfaceVariant,
                    border = BorderStroke(1.dp, GlassBorder),
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .clickable { viewModel.navigateUp() }
                        .testTag("router_up_folder_button")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.ArrowUpward,
                            contentDescription = if (isArabic) "المجلد الأعلى" else "Parent folder",
                            tint = CyanAccent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                BreadcrumbChip(
                    label = "HDD",
                    isActive = breadcrumbs.isEmpty() && !hasPinnedShare,
                    onClick = {
                        if (hasPinnedShare) {
                            viewModel.exitToAllShares()
                        } else {
                            viewModel.loadDirectory("")
                        }
                    }
                )
                if (hasPinnedShare) {
                    Text(text = "/", color = SlateText, style = MaterialTheme.typography.labelMedium)
                    BreadcrumbChip(
                        label = state.shareName,
                        isActive = breadcrumbs.isEmpty(),
                        onClick = { viewModel.loadDirectory("") }
                    )
                }
                breadcrumbs.forEachIndexed { idx, segment ->
                    Text(text = "/", color = SlateText, style = MaterialTheme.typography.labelMedium)
                    val pathUpToHere = breadcrumbs.take(idx + 1).joinToString("/")
                    BreadcrumbChip(
                        label = segment,
                        isActive = idx == breadcrumbs.lastIndex,
                        onClick = { viewModel.loadDirectory(pathUpToHere) }
                    )
                }
            }

            Surface(
                shape = CircleShape,
                color = CinemaSurfaceVariant,
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .clickable { viewModel.loadDirectory(state.currentPath) }
                    .testTag("router_refresh_button")
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = if (isArabic) "تحديث" else "Refresh",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        // Direct-to-HDD Download Folder Assignment Strip
        val normCurrent = RouterPathUtils.normalizeRelativePath(state.currentPath)
        val normDownloadTarget = RouterPathUtils.normalizeRelativePath(state.downloadFolderPath)
        val isAtVirtualSmbRoot = state.protocol == RouterProtocol.SMB &&
            state.shareName.isBlank() && normCurrent.isBlank()
        val isCurrentDownloadFolder = state.downloadEnabled &&
            !isAtVirtualSmbRoot &&
            normCurrent.equals(normDownloadTarget, ignoreCase = true)

        Surface(
            shape = RoundedCornerShape(13.dp),
            color = if (isCurrentDownloadFolder) EmeraldContainer.copy(alpha = 0.45f) else CinemaSurfaceVariant,
            border = BorderStroke(
                1.dp,
                if (isCurrentDownloadFolder) EmeraldVerified.copy(alpha = 0.7f) else CyanAccent.copy(alpha = 0.4f)
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (isCurrentDownloadFolder) Icons.Filled.CheckCircle else Icons.Filled.CloudDownload,
                    contentDescription = null,
                    tint = if (isCurrentDownloadFolder) EmeraldVerified else CyanAccent,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            isCurrentDownloadFolder ->
                                if (isArabic) "مجلد التنزيل المباشر النشط ✓" else "Active Direct Download Folder ✓"
                            isAtVirtualSmbRoot ->
                                if (isArabic) "افتح مجلد المشاركة لتعيينه للتنزيل" else "Open a share folder to set download target"
                            else ->
                                if (isArabic) "التنزيل المباشر إلى هذا المجلد (0 MB هاتف)" else "Direct download into this folder (0 MB phone)"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (isCurrentDownloadFolder) EmeraldVerified else Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (isCurrentDownloadFolder) {
                            if (isArabic) "أفلامك ومسلسلاتك وتورنتك ستُحفظ هنا مباشرة" else "Movies, series & torrents save directly here"
                        } else if (state.downloadEnabled && normDownloadTarget.isNotBlank()) {
                            if (isArabic) "المجلد الحالي للحفظ: /$normDownloadTarget" else "Current save folder: /$normDownloadTarget"
                        } else {
                            if (isArabic) "Movies / Series + الترجمة تلقائياً داخل المجلد" else "Auto-organizes Movies / Series + subtitles"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = SlateText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (isCurrentDownloadFolder) {
                    OutlinedButton(
                        onClick = { viewModel.selectTab(RouterScreenTab.DOWNLOADS) },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("router_open_hdd_downloads_shortcut")
                    ) {
                        Text(
                            text = if (isArabic) "التنزيلات" else "Queue",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else if (!isAtVirtualSmbRoot) {
                    Button(
                        onClick = { viewModel.setCurrentFolderAsDownloadTarget() },
                        enabled = !state.isTestingWrite,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EmeraldVerified,
                            contentColor = Color(0xFF042117)
                        ),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("router_set_download_folder_button")
                    ) {
                        if (state.isTestingWrite) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF042117)
                            )
                        } else {
                            Text(
                                text = if (isArabic) "تعيين للتنزيل" else "Set Target",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Search & Filter/Sort Bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = viewModel::setSearchQuery,
                placeholder = {
                    Text(
                        if (isArabic) "ابحث داخل هذا المجلد (${state.videoCountInDir} فيديو • ${state.folderCountInDir} مجلد)..."
                        else "Search folder (${state.videoCountInDir} videos • ${state.folderCountInDir} folders)..."
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = SlateText
                    )
                },
                trailingIcon = {
                    if (state.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setSearchQuery("") }) {
                            Icon(Icons.Filled.Close, contentDescription = null, tint = SlateText)
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("router_browser_search_input")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterPill(
                    label = if (isArabic) "الكل" else "All",
                    selected = state.filterMode == RouterFileFilter.ALL,
                    onClick = { viewModel.setFilterMode(RouterFileFilter.ALL) }
                )
                FilterPill(
                    label = if (isArabic) "فيديو (${state.videoCountInDir})" else "Videos (${state.videoCountInDir})",
                    selected = state.filterMode == RouterFileFilter.VIDEOS,
                    onClick = { viewModel.setFilterMode(RouterFileFilter.VIDEOS) }
                )
                FilterPill(
                    label = if (isArabic) "مجلدات" else "Folders",
                    selected = state.filterMode == RouterFileFilter.FOLDERS,
                    onClick = { viewModel.setFilterMode(RouterFileFilter.FOLDERS) }
                )
                Spacer(modifier = Modifier.weight(1f))
                val nextSort = when (state.sortMode) {
                    RouterFileSort.NAME -> RouterFileSort.NEWEST
                    RouterFileSort.NEWEST -> RouterFileSort.LARGEST
                    RouterFileSort.LARGEST -> RouterFileSort.NAME
                }
                val sortLabel = when (state.sortMode) {
                    RouterFileSort.NAME -> if (isArabic) "الاسم" else "Name"
                    RouterFileSort.NEWEST -> if (isArabic) "الأحدث" else "Newest"
                    RouterFileSort.LARGEST -> if (isArabic) "الحجم" else "Size"
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = CinemaSurfaceVariant,
                    border = BorderStroke(1.dp, GlassBorder),
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { viewModel.setSortMode(nextSort) }
                        .testTag("router_sort_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.SwapVert,
                            contentDescription = null,
                            tint = CyanAccent,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = sortLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                    }
                }
            }
        }

        // Playback error banner if opening stream failed
        state.playbackError?.let { errMsg ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = CrimsonError.copy(alpha = 0.16f),
                border = BorderStroke(1.dp, CrimsonError.copy(alpha = 0.65f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = CrimsonError, modifier = Modifier.size(18.dp))
                    Text(
                        text = errMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = viewModel::dismissPlaybackError, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = null, tint = SlateText, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        when {
            state.isLoadingDir -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(color = CyanAccent)
                        Text(
                            text = if (isArabic) "جاري قراءة ملفات القرص الصلب..." else "Loading Router HDD files...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = SlateText
                        )
                    }
                }
            }

            state.browserError != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = CinemaSurfaceVariant,
                        border = BorderStroke(1.dp, CrimsonError.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = AmberWarning,
                                modifier = Modifier.size(38.dp)
                            )
                            Text(
                                text = if (isArabic) "تعذر الاتصال بقرص الراوتر" else "Cannot Reach Router HDD",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = state.browserError,
                                style = MaterialTheme.typography.bodySmall,
                                color = SlateText
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = { viewModel.loadDirectory(state.currentPath) },
                                    colors = ButtonDefaults.buttonColors(containerColor = CinemaIndigo)
                                ) {
                                    Text(if (isArabic) "إعادة المحاولة" else "Retry")
                                }
                                OutlinedButton(onClick = { viewModel.selectTab(RouterScreenTab.SETUP) }) {
                                    Text(if (isArabic) "تعديل الإعدادات" else "Edit Settings")
                                }
                            }
                        }
                    }
                }
            }

            displayedItems.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Storage,
                            contentDescription = null,
                            tint = SlateText,
                            modifier = Modifier.size(44.dp)
                        )
                        Text(
                            text = if (state.searchQuery.isNotBlank()) {
                                if (isArabic) "لا توجد نتائج مطابقة للبحث" else "No matching files found"
                            } else {
                                if (isArabic) "هذا المجلد فارغ" else "This folder is empty"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White
                        )
                    }
                }
            }

            else -> {
                val videoPathsWithSubs = remember(state.items) {
                    val subtitleFiles = state.items.filter { it.isSubtitle }
                    if (subtitleFiles.isEmpty()) {
                        emptySet()
                    } else {
                        val videoFiles = state.items.filter { it.isVideo }
                        val singleVideo = videoFiles.size == 1
                        val subBases = subtitleFiles.map { it.baseNameWithoutExtension.lowercase(java.util.Locale.US) }
                        buildSet(videoFiles.size) {
                            for (video in videoFiles) {
                                val vBase = video.baseNameWithoutExtension.lowercase(java.util.Locale.US)
                                val hasMatch = singleVideo || subBases.any { subBase ->
                                    subBase == vBase ||
                                        subBase.startsWith("$vBase.") ||
                                        subBase.startsWith("$vBase ") ||
                                        subBase.startsWith("${vBase}_") ||
                                        subBase.startsWith("$vBase-")
                                }
                                if (hasMatch) add(video.fullPath)
                            }
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("router_files_list"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(
                        items = displayedItems,
                        key = { "${it.isDirectory}:${it.fullPath}" }
                    ) { item ->
                        val hasSidecarSub = item.isVideo && item.fullPath in videoPathsWithSubs
                        val progress = remember(item.fullPath, state.watchProgressByMediaId, state.protocol, configHost) {
                            if (item.isVideo) {
                                state.watchProgressByMediaId[item.stableMediaId(state.protocol, configHost)]
                            } else null
                        }
                        val isOpening = state.openingVideoPath == item.fullPath

                        RouterFileRowCard(
                            item = item,
                            hasSidecarSub = hasSidecarSub,
                            watchProgress = progress,
                            isOpening = isOpening,
                            isArabic = isArabic,
                            onClick = {
                                when {
                                    item.isDirectory -> viewModel.openFolder(item)
                                    item.isVideo -> viewModel.openVideoFile(item, onReadyToPlay = onOpenPlayer)
                                }
                            }
                        )
                    }
                    item { Spacer(modifier = Modifier.height(20.dp)) }
                }
            }
        }
    }
}

@Composable
private fun RouterFileRowCard(
    item: RouterFileItem,
    hasSidecarSub: Boolean,
    watchProgress: Float?,
    isOpening: Boolean,
    isArabic: Boolean,
    onClick: () -> Unit
) {
    val isPlayable = item.isVideo
    val accentBg = when {
        item.isDirectory -> CinemaIndigoContainer.copy(alpha = 0.7f)
        isPlayable -> CyanAccent.copy(alpha = 0.16f)
        item.isSubtitle -> EmeraldContainer.copy(alpha = 0.65f)
        else -> CinemaSurfaceVariant
    }
    val iconTint = when {
        item.isDirectory -> CinemaIndigo
        isPlayable -> CyanAccent
        item.isSubtitle -> EmeraldVerified
        else -> SlateText
    }
    val iconVector = when {
        item.isDirectory -> Icons.Filled.Folder
        isPlayable -> Icons.Filled.Movie
        item.isSubtitle -> Icons.Filled.Subtitles
        else -> Icons.Filled.InsertDriveFile
    }

    Surface(
        shape = RoundedCornerShape(15.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = 1.dp,
            color = if (isPlayable) CyanAccent.copy(alpha = 0.25f) else GlassBorder
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(15.dp))
            .clickable(enabled = item.isDirectory || isPlayable, onClick = onClick)
            .testTag(if (item.isDirectory) "router_folder_${item.name}" else "router_file_${item.name}")
    ) {
        Column(modifier = Modifier.padding(13.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accentBg)
                ) {
                    if (isOpening) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                            color = CyanAccent
                        )
                    } else {
                        Icon(
                            imageVector = iconVector,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (!item.isDirectory) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                        ) {
                            if (item.sizeBytes > 0L) {
                                SmallTagChip(text = formatFileSize(item.sizeBytes), color = SlateText)
                            }
                            if (item.extension.isNotBlank()) {
                                SmallTagChip(text = item.extension.uppercase(Locale.US), color = CyanAccent)
                            }
                            item.qualityBadge?.let {
                                SmallTagChip(text = it, color = AmberWarning)
                            }
                            item.dynamicRangeBadge?.let {
                                SmallTagChip(text = it, color = CinemaIndigo)
                            }
                            item.codecBadge?.let {
                                SmallTagChip(text = it, color = CyanAccent)
                            }
                            item.episodeCodeBadge?.let {
                                SmallTagChip(text = it, color = EmeraldVerified)
                            }
                            if (hasSidecarSub) {
                                SmallTagChip(
                                    text = if (isArabic) "ترجمة مرفقة ✓" else "Sub ✓",
                                    color = EmeraldVerified
                                )
                            }
                        }
                    } else {
                        Text(
                            text = if (isArabic) "مجلد • اضغط للفتح" else "Folder • Tap to open",
                            style = MaterialTheme.typography.bodySmall,
                            color = SlateText
                        )
                    }
                }

                if (item.isDirectory) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = SlateText
                    )
                } else if (isPlayable) {
                    Surface(
                        shape = CircleShape,
                        color = CinemaIndigo.copy(alpha = 0.22f),
                        border = BorderStroke(1.dp, CinemaIndigo.copy(alpha = 0.6f)),
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = if (isArabic) "تشغيل" else "Play",
                                tint = Color.White,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                    }
                }
            }

            if (watchProgress != null && watchProgress > 0.01f) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { watchProgress.coerceIn(0f, 1f) },
                    color = CyanAccent,
                    trackColor = CinemaSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.5.dp)
                        .clip(RoundedCornerShape(4.dp))
                )
            }
        }
    }
}

@Composable
private fun BreadcrumbChip(
    label: String,
    isActive: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isActive) CinemaIndigo.copy(alpha = 0.25f) else CinemaSurfaceVariant,
        border = BorderStroke(1.dp, if (isActive) CinemaIndigo else GlassBorder),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
            color = if (isActive) Color.White else SlateText,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun FilterPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) EmeraldContainer else CinemaSurfaceVariant,
        border = BorderStroke(1.dp, if (selected) EmeraldVerified else GlassBorder),
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) EmeraldVerified else SlateText,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun SmallTagChip(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(0.75.dp, color.copy(alpha = 0.4f))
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

private fun formatFileSize(bytes: Long): String {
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
