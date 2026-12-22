package com.streamer.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.core.content.ContextCompat
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.MediaItem
import com.streamer.android.ui.i18n.ArabicStrings
import com.streamer.android.ui.i18n.EnglishStrings
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.navigation.AnimeReleasesRoute
import com.streamer.android.ui.navigation.DiscoverRoute
import com.streamer.android.ui.navigation.DownloadedSeriesRoute
import com.streamer.android.ui.navigation.DownloadsRoute
import com.streamer.android.ui.navigation.HomeRoute
import com.streamer.android.ui.navigation.LibraryRoute
import com.streamer.android.ui.navigation.MediaDetailRoute
import com.streamer.android.ui.navigation.PersonDetailRoute
import com.streamer.android.ui.navigation.PlayerRoute
import com.streamer.android.ui.navigation.RouterStorageRoute
import com.streamer.android.ui.navigation.SettingsRoute
import com.streamer.android.ui.navigation.StreamsRoute
import com.streamer.android.ui.navigation.StremioAddonsRoute
import com.streamer.android.ui.navigation.UniversalResolversRoute
import com.streamer.android.ui.screens.DiscoverScreen
import com.streamer.android.ui.screens.DownloadedSeriesScreen
import com.streamer.android.ui.screens.DownloadsScreen
import com.streamer.android.ui.screens.HomeScreen
import com.streamer.android.ui.screens.LibraryScreen
import com.streamer.android.ui.screens.MediaDetailScreen
import com.streamer.android.ui.screens.PersonDetailScreen
import com.streamer.android.ui.screens.PlayerScreen
import com.streamer.android.ui.screens.RecentAnimeReleasesScreen
import com.streamer.android.ui.screens.RouterStorageScreen
import com.streamer.android.ui.screens.SettingsScreen
import com.streamer.android.ui.screens.StreamsScreen
import com.streamer.android.ui.screens.StremioAddonsScreen
import com.streamer.android.ui.screens.UniversalResolversScreen
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.StreamerTheme
import com.streamer.android.ui.components.StoragePermissionSetupDialog
import com.streamer.android.ui.viewmodel.AnimeReleasesViewModel
import com.streamer.android.ui.viewmodel.DiscoverViewModel
import com.streamer.android.ui.viewmodel.DownloadsViewModel
import com.streamer.android.ui.viewmodel.HomeViewModel
import com.streamer.android.ui.viewmodel.LibraryViewModel
import com.streamer.android.ui.viewmodel.MediaDetailViewModel
import com.streamer.android.ui.viewmodel.PersonDetailViewModel
import com.streamer.android.ui.viewmodel.RouterStorageViewModel
import com.streamer.android.ui.viewmodel.SettingsViewModel
import com.streamer.android.ui.viewmodel.StreamsViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val pendingAddonLink = MutableStateFlow<String?>(null)

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        handleIncomingIntent(intent)

        val repository = (application as StreamerApp).repository

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            val prefs by repository.preferencesFlow.collectAsStateWithLifecycle(
                initialValue = UserPreferences()
            )
            val pendingLink by pendingAddonLink.asStateFlow().collectAsStateWithLifecycle()
            val isArabic = prefs.appLanguage == "ar"
            val strings = if (isArabic) ArabicStrings else EnglishStrings
            val layoutDir = if (isArabic) LayoutDirection.Rtl else LayoutDirection.Ltr

            CompositionLocalProvider(
                LocalAppStrings provides strings,
                LocalLayoutDirection provides layoutDir
            ) {
                StreamerTheme {
                    StreamerRootApp(
                        repository = repository,
                        currentPrefs = prefs,
                        useNavRail = windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact,
                        pendingStremioLink = pendingLink,
                        onConsumedStremioLink = { pendingAddonLink.value = null }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val dataString = intent?.dataString ?: return
        if (dataString.startsWith("stremio://", ignoreCase = true) ||
            dataString.endsWith("/manifest.json", ignoreCase = true)
        ) {
            pendingAddonLink.value = dataString
        }
    }
}

private val BTIH_REGEX = Regex("btih:([a-fA-F0-9]{40})")

private data class TopLevelNavItem(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val route: Any,
    val testTag: String
)

@Composable
private fun StreamerRootApp(
    repository: com.streamer.android.data.repository.StreamerRepository,
    currentPrefs: UserPreferences,
    useNavRail: Boolean,
    pendingStremioLink: String?,
    onConsumedStremioLink: () -> Unit
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDest = backStackEntry?.destination

    // Auto-install stremio:// deep links clicked from the browser
    LaunchedEffect(pendingStremioLink) {
        val link = pendingStremioLink ?: return@LaunchedEffect
        onConsumedStremioLink()
        val result = repository.installAddonByUrl(link)
        result.onSuccess { addon ->
            val msg = if (strings.isArabic) {
                "تم تثبيت الإضافة بنجاح: ${addon.name}"
            } else {
                "Installed addon: ${addon.name}"
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            navController.navigate(StremioAddonsRoute)
        }.onFailure { err ->
            val msg = if (strings.isArabic) {
                "تعذر تثبيت الإضافة: ${err.localizedMessage ?: "رابط غير صالح"}"
            } else {
                "Failed to install addon: ${err.localizedMessage}"
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    val downloadTelemetry by repository.downloadTelemetryFlow.collectAsStateWithLifecycle()
    val activeDownloadBadgeCount = downloadTelemetry.activeCount + downloadTelemetry.queuedCount
    val downloadsVm: DownloadsViewModel = viewModel(factory = DownloadsViewModel.factory(repository))
    val coroutineScope = rememberCoroutineScope()

    val storagePromptState by repository.storagePromptState.collectAsStateWithLifecycle()

    // Check download folder write permission on fresh launch / update
    LaunchedEffect(Unit) {
        repository.checkStorageOnAppLaunch()
    }

    val storageFolderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            val label = repository.downloadStorageManager.extractDisplayNameFromTreeUri(treeUri)
            coroutineScope.launch {
                repository.confirmCustomDownloadFolderAndResumePending(treeUri.toString(), label)
                Toast.makeText(
                    context,
                    if (strings.isArabic) "تم اعتماد مجلد الحفظ ومنح الصلاحية: $label" else "Save folder confirmed: $label",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // Request POST_NOTIFICATIONS on Android 13+ when entering Downloads tab or starting a download
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* handled gracefully whether granted or denied */ }

    val isOnDownloadsRoute = currentDest?.hasRoute<DownloadsRoute>() == true
    val activePlaybackSession by repository.activePlaybackSession.collectAsStateWithLifecycle()
    val isInOfflineDownloadsZone = androidx.compose.runtime.remember(currentDest, activePlaybackSession) {
        val inDownloadsUi = currentDest?.hasRoute<DownloadsRoute>() == true ||
            currentDest?.hasRoute<DownloadedSeriesRoute>() == true
        val inOfflinePlayer = currentDest?.hasRoute<PlayerRoute>() == true &&
            activePlaybackSession?.let { s ->
                s.isLocalOffline ||
                    s.streamUrl.startsWith("content://", ignoreCase = true) ||
                    s.streamUrl.startsWith("file://", ignoreCase = true)
            } == true
        inDownloadsUi || inOfflinePlayer
    }
    LaunchedEffect(isInOfflineDownloadsZone) {
        repository.setOfflineDownloadsZone(isInOfflineDownloadsZone)
    }

    var askedNotifOnceOnDownloads by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(activeDownloadBadgeCount > 0, isOnDownloadsRoute) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val shouldPrompt = activeDownloadBadgeCount > 0 || (isOnDownloadsRoute && !askedNotifOnceOnDownloads)
            if (shouldPrompt) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    if (isOnDownloadsRoute) askedNotifOnceOnDownloads = true
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    val downloadsTabLabel = if (strings.isArabic) "التنزيلات" else "Downloads"
    val topLevelItems = remember(strings, downloadsTabLabel) {
        listOf(
            TopLevelNavItem(strings.navHome, Icons.Filled.Home, Icons.Outlined.Home, HomeRoute, "nav_home"),
            TopLevelNavItem(strings.navDiscover, Icons.Filled.Search, Icons.Outlined.Search, DiscoverRoute, "nav_discover"),
            TopLevelNavItem(strings.navLibrary, Icons.Filled.Bookmarks, Icons.Outlined.Bookmarks, LibraryRoute, "nav_library"),
            TopLevelNavItem(downloadsTabLabel, Icons.Filled.Download, Icons.Outlined.Download, DownloadsRoute, "nav_downloads"),
            TopLevelNavItem(strings.navSettings, Icons.Filled.Settings, Icons.Outlined.Settings, SettingsRoute, "nav_settings")
        )
    }

    val showTopLevelChrome = currentDest?.let { dest ->
        dest.hasRoute<HomeRoute>() ||
            dest.hasRoute<DiscoverRoute>() ||
            dest.hasRoute<LibraryRoute>() ||
            dest.hasRoute<DownloadsRoute>() ||
            dest.hasRoute<SettingsRoute>()
    } ?: true

    val navigateToTopLevel: (Any) -> Unit = { target ->
        navController.navigate(target) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val openMediaDetail: (MediaItem) -> Unit = { item ->
        navController.navigate(
            MediaDetailRoute(
                type = item.type,
                id = item.id,
                title = item.title,
                posterUrl = item.posterUrl.orEmpty(),
                sourceAddonUrl = item.sourceAddonUrl
            )
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showTopLevelChrome && !useNavRail) {
                Column {
                    HorizontalDivider(thickness = 0.75.dp, color = GlassBorder)
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        tonalElevation = 0.dp
                    ) {
                        topLevelItems.forEach { item ->
                            val selected = when (item.route) {
                                HomeRoute -> currentDest?.hasRoute<HomeRoute>() == true
                                DiscoverRoute -> currentDest?.hasRoute<DiscoverRoute>() == true
                                LibraryRoute -> currentDest?.hasRoute<LibraryRoute>() == true
                                DownloadsRoute -> currentDest?.hasRoute<DownloadsRoute>() == true
                                SettingsRoute -> currentDest?.hasRoute<SettingsRoute>() == true
                                else -> false
                            }
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateToTopLevel(item.route) },
                                icon = {
                                    if (item.route == DownloadsRoute && activeDownloadBadgeCount > 0) {
                                        BadgedBox(
                                            badge = {
                                                Badge {
                                                    Text("$activeDownloadBadgeCount")
                                                }
                                            }
                                        ) {
                                            Icon(
                                                imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                                contentDescription = item.label
                                            )
                                        }
                                    } else {
                                        Icon(
                                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                            contentDescription = item.label
                                        )
                                    }
                                },
                                label = { Text(item.label, maxLines = 1) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(item.testTag)
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (showTopLevelChrome && useNavRail) {
                NavigationRail(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ) {
                    topLevelItems.forEach { item ->
                        val selected = when (item.route) {
                            HomeRoute -> currentDest?.hasRoute<HomeRoute>() == true
                            DiscoverRoute -> currentDest?.hasRoute<DiscoverRoute>() == true
                            LibraryRoute -> currentDest?.hasRoute<LibraryRoute>() == true
                            DownloadsRoute -> currentDest?.hasRoute<DownloadsRoute>() == true
                            SettingsRoute -> currentDest?.hasRoute<SettingsRoute>() == true
                            else -> false
                        }
                        NavigationRailItem(
                            selected = selected,
                            onClick = { navigateToTopLevel(item.route) },
                            icon = {
                                if (item.route == DownloadsRoute && activeDownloadBadgeCount > 0) {
                                    BadgedBox(badge = { Badge { Text("$activeDownloadBadgeCount") } }) {
                                        Icon(
                                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                            contentDescription = item.label
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = item.label
                                    )
                                }
                            },
                            label = { Text(item.label) },
                            modifier = Modifier.testTag(item.testTag)
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                NavHost(
                    navController = navController,
                    startDestination = HomeRoute
                ) {
                    composable<HomeRoute> {
                        val vm: HomeViewModel = viewModel(factory = HomeViewModel.Factory(repository))
                        HomeScreen(
                            viewModel = vm,
                            onMediaClick = openMediaDetail,
                            onResumeHistory = { entry ->
                                val isMagnet = entry.streamUrl.startsWith("magnet:", ignoreCase = true)
                                val hashFromMagnet = if (isMagnet) {
                                    BTIH_REGEX.find(entry.streamUrl)?.groupValues?.getOrNull(1)
                                } else null
                                repository.startPlaybackSession(
                                    com.streamer.android.data.model.PlaybackSession(
                                        streamUrl = entry.streamUrl,
                                        infoHash = hashFromMagnet,
                                        magnetUrl = if (isMagnet) entry.streamUrl else null,
                                        isWebEmbed = false,
                                        title = entry.title,
                                        mediaId = entry.mediaId,
                                        mediaType = entry.type,
                                        episodeId = entry.episodeId.orEmpty(),
                                        subtitleLabel = entry.subtitle.orEmpty(),
                                        posterUrl = entry.posterUrl.orEmpty(),
                                        startPositionMs = entry.positionMs
                                    )
                                )
                                navController.navigate(PlayerRoute)
                            },
                            onOpenPlayer = { navController.navigate(PlayerRoute) },
                            onOpenAddons = { navController.navigate(StremioAddonsRoute) },
                            onOpenAnimeReleases = { navController.navigate(AnimeReleasesRoute) }
                        )
                    }

                    composable<AnimeReleasesRoute> {
                        val vm: AnimeReleasesViewModel = viewModel(factory = AnimeReleasesViewModel.Factory(repository))
                        RecentAnimeReleasesScreen(
                            viewModel = vm,
                            onBack = { navController.popBackStack() },
                            onMediaClick = openMediaDetail
                        )
                    }

                    composable<DiscoverRoute> {
                        val vm: DiscoverViewModel = viewModel(factory = DiscoverViewModel.Factory(repository))
                        DiscoverScreen(
                            viewModel = vm,
                            onMediaClick = openMediaDetail
                        )
                    }

                    composable<LibraryRoute> {
                        val vm: LibraryViewModel = viewModel(factory = LibraryViewModel.Factory(repository))
                        LibraryScreen(
                            viewModel = vm,
                            onMediaClick = openMediaDetail,
                            onResumeHistory = { entry ->
                                val isMagnet = entry.streamUrl.startsWith("magnet:", ignoreCase = true)
                                val hashFromMagnet = if (isMagnet) {
                                    BTIH_REGEX.find(entry.streamUrl)?.groupValues?.getOrNull(1)
                                } else null
                                repository.startPlaybackSession(
                                    com.streamer.android.data.model.PlaybackSession(
                                        streamUrl = entry.streamUrl,
                                        infoHash = hashFromMagnet,
                                        magnetUrl = if (isMagnet) entry.streamUrl else null,
                                        isWebEmbed = false,
                                        title = entry.title,
                                        mediaId = entry.mediaId,
                                        mediaType = entry.type,
                                        episodeId = entry.episodeId.orEmpty(),
                                        subtitleLabel = entry.subtitle.orEmpty(),
                                        posterUrl = entry.posterUrl.orEmpty(),
                                        startPositionMs = entry.positionMs
                                    )
                                )
                                navController.navigate(PlayerRoute)
                            },
                            onPersonClick = { person ->
                                navController.navigate(
                                    PersonDetailRoute(
                                        name = person.name,
                                        role = person.role,
                                        photoUrl = person.photoUrl.orEmpty()
                                    )
                                )
                            }
                        )
                    }

                    composable<DownloadsRoute> {
                        DownloadsScreen(
                            viewModel = downloadsVm,
                            onOpenSeries = { mediaId, mediaTitle, posterUrl ->
                                navController.navigate(
                                    DownloadedSeriesRoute(
                                        mediaId = mediaId,
                                        mediaTitle = mediaTitle,
                                        posterUrl = posterUrl
                                    )
                                )
                            },
                            onOpenPlayer = { navController.navigate(PlayerRoute) }
                        )
                    }

                    composable<DownloadedSeriesRoute> { entry ->
                        val route = entry.toRoute<DownloadedSeriesRoute>()
                        DownloadedSeriesScreen(
                            mediaId = route.mediaId,
                            mediaTitle = route.mediaTitle,
                            posterUrl = route.posterUrl,
                            viewModel = downloadsVm,
                            onBack = { navController.popBackStack() },
                            onOpenPlayer = { navController.navigate(PlayerRoute) },
                            onOpenSeriesDetails = {
                                navController.navigate(
                                    MediaDetailRoute(
                                        type = "series",
                                        id = route.mediaId,
                                        title = route.mediaTitle,
                                        posterUrl = route.posterUrl
                                    )
                                )
                            }
                        )
                    }

                    composable<SettingsRoute> {
                        val vm: SettingsViewModel = viewModel(factory = SettingsViewModel.Factory(repository))
                        SettingsScreen(
                            viewModel = vm,
                            onOpenStremioAddons = { navController.navigate(StremioAddonsRoute) },
                            onOpenUniversalResolvers = { navController.navigate(UniversalResolversRoute) },
                            onOpenRouterStorage = { openSetup ->
                                navController.navigate(RouterStorageRoute(openSetupDirectly = openSetup))
                            }
                        )
                    }

                    composable<RouterStorageRoute> { entry ->
                        val route = entry.toRoute<RouterStorageRoute>()
                        val vm: RouterStorageViewModel = viewModel(
                            factory = RouterStorageViewModel.Factory(
                                repository = repository,
                                openSetupDirectly = route.openSetupDirectly
                            )
                        )
                        RouterStorageScreen(
                            viewModel = vm,
                            onBack = { navController.popBackStack() },
                            onOpenPlayer = { navController.navigate(PlayerRoute) }
                        )
                    }

                    composable<MediaDetailRoute> { entry ->
                        val route = entry.toRoute<MediaDetailRoute>()
                        val vm: MediaDetailViewModel = viewModel(
                            factory = MediaDetailViewModel.Factory(
                                repository = repository,
                                mediaType = route.type,
                                mediaId = route.id,
                                initialTitle = route.title,
                                initialPosterUrl = route.posterUrl,
                                preferredSourceAddonUrl = route.sourceAddonUrl
                            )
                        )
                        MediaDetailScreen(
                            viewModel = vm,
                            onBack = { navController.popBackStack() },
                            onOpenStreams = { streamsRoute ->
                                navController.navigate(streamsRoute)
                            },
                            onMediaClick = openMediaDetail,
                            onPersonClick = { person ->
                                navController.navigate(
                                    PersonDetailRoute(
                                        name = person.name,
                                        role = person.role,
                                        photoUrl = person.photoUrl.orEmpty()
                                    )
                                )
                            }
                        )
                    }

                    composable<PersonDetailRoute> { entry ->
                        val route = entry.toRoute<PersonDetailRoute>()
                        val vm: PersonDetailViewModel = viewModel(
                            factory = PersonDetailViewModel.Factory(
                                repository = repository,
                                personName = route.name,
                                roleHint = route.role,
                                initialPhotoUrl = route.photoUrl
                            )
                        )
                        PersonDetailScreen(
                            viewModel = vm,
                            onBack = { navController.popBackStack() },
                            onMediaClick = openMediaDetail
                        )
                    }

                    composable<StreamsRoute> { entry ->
                        val route = entry.toRoute<StreamsRoute>()
                        val sampleIds = route.seasonSampleEpisodeIds
                            .split("|")
                            .map { it.trim() }
                            .filter { it.isNotBlank() }
                        val vm: StreamsViewModel = viewModel(
                            factory = StreamsViewModel.Factory(
                                repository = repository,
                                mediaType = route.mediaType,
                                mediaId = route.mediaId,
                                targetId = route.targetId,
                                mediaTitle = route.mediaTitle,
                                targetTitle = route.targetTitle,
                                episodeId = route.episodeId,
                                season = route.season.takeIf { it > 0 },
                                episode = route.episode.takeIf { it > 0 },
                                posterUrl = route.posterUrl,
                                seasonPackMode = route.seasonPackMode,
                                seasonSampleEpisodeIds = sampleIds
                            )
                        )
                        StreamsScreen(
                            viewModel = vm,
                            onBack = { navController.popBackStack() },
                            onPlaySession = { session ->
                                repository.startPlaybackSession(session)
                                navController.navigate(PlayerRoute)
                            },
                            onOpenAddons = { navController.navigate(StremioAddonsRoute) }
                        )
                    }

                    composable<PlayerRoute> {
                        val activeSession by repository.activePlaybackSession.collectAsStateWithLifecycle()
                        val session = activeSession
                        if (session != null) {
                            PlayerScreen(
                                repository = repository,
                                session = session,
                                onBack = { navController.popBackStack() }
                            )
                        }
                    }

                    composable<StremioAddonsRoute> {
                        val vm: SettingsViewModel = viewModel(factory = SettingsViewModel.Factory(repository))
                        StremioAddonsScreen(
                            viewModel = vm,
                            onBack = { navController.popBackStack() }
                        )
                    }

                    composable<UniversalResolversRoute> {
                        val vm: SettingsViewModel = viewModel(factory = SettingsViewModel.Factory(repository))
                        UniversalResolversScreen(
                            viewModel = vm,
                            onBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }
    }

    if (storagePromptState.isVisible) {
        val currentFolderLabel = repository.downloadStorageManager.getFriendlyFolderLabel(
            currentPrefs.customDownloadTreeUri,
            currentPrefs.customDownloadDisplayName
        )
        StoragePermissionSetupDialog(
            status = storagePromptState.status,
            isTriggeredByDownload = storagePromptState.isTriggeredByDownload,
            pendingDownloadCount = storagePromptState.pendingDownloadCount,
            currentFolderLabel = currentFolderLabel,
            onPickCustomFolder = { storageFolderPickerLauncher.launch(null) },
            onUseDefaultDownloads = {
                coroutineScope.launch {
                    repository.confirmDefaultDownloadFolderAndResumePending()
                    Toast.makeText(
                        context,
                        if (strings.isArabic) {
                            "تم اعتماد مجلد Downloads/Streamer الافتراضي بنجاح"
                        } else {
                            "Default Downloads/Streamer folder confirmed"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onDismiss = { repository.dismissStoragePrompt() }
        )
    }
}
