package com.streamer.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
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
import com.streamer.android.ui.navigation.DiscoverRoute
import com.streamer.android.ui.navigation.HomeRoute
import com.streamer.android.ui.navigation.LibraryRoute
import com.streamer.android.ui.navigation.MediaDetailRoute
import com.streamer.android.ui.navigation.PlayerRoute
import com.streamer.android.ui.navigation.SettingsRoute
import com.streamer.android.ui.navigation.StremioAddonsRoute
import com.streamer.android.ui.navigation.UniversalResolversRoute
import com.streamer.android.ui.screens.DiscoverScreen
import com.streamer.android.ui.screens.HomeScreen
import com.streamer.android.ui.screens.LibraryScreen
import com.streamer.android.ui.screens.MediaDetailScreen
import com.streamer.android.ui.screens.PlayerScreen
import com.streamer.android.ui.screens.SettingsScreen
import com.streamer.android.ui.screens.StremioAddonsScreen
import com.streamer.android.ui.screens.UniversalResolversScreen
import com.streamer.android.ui.theme.StreamerTheme
import com.streamer.android.ui.viewmodel.DiscoverViewModel
import com.streamer.android.ui.viewmodel.HomeViewModel
import com.streamer.android.ui.viewmodel.LibraryViewModel
import com.streamer.android.ui.viewmodel.MediaDetailViewModel
import com.streamer.android.ui.viewmodel.SettingsViewModel

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        val repository = (application as StreamerApp).repository

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            val prefs by repository.preferencesFlow.collectAsStateWithLifecycle(
                initialValue = UserPreferences()
            )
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
                        useNavRail = windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact
                    )
                }
            }
        }
    }
}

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
    useNavRail: Boolean
) {
    val strings = LocalAppStrings.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDest = backStackEntry?.destination

    val topLevelItems = listOf(
        TopLevelNavItem(strings.navHome, Icons.Filled.Home, Icons.Outlined.Home, HomeRoute, "nav_home"),
        TopLevelNavItem(strings.navDiscover, Icons.Filled.Search, Icons.Outlined.Search, DiscoverRoute, "nav_discover"),
        TopLevelNavItem(strings.navLibrary, Icons.Filled.Bookmarks, Icons.Outlined.Bookmarks, LibraryRoute, "nav_library"),
        TopLevelNavItem(strings.navSettings, Icons.Filled.Settings, Icons.Outlined.Settings, SettingsRoute, "nav_settings")
    )

    val showTopLevelChrome = currentDest?.let { dest ->
        dest.hasRoute<HomeRoute>() ||
            dest.hasRoute<DiscoverRoute>() ||
            dest.hasRoute<LibraryRoute>() ||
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
                posterUrl = item.posterUrl.orEmpty()
            )
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showTopLevelChrome && !useNavRail) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ) {
                    topLevelItems.forEach { item ->
                        val selected = when (item.route) {
                            HomeRoute -> currentDest?.hasRoute<HomeRoute>() == true
                            DiscoverRoute -> currentDest?.hasRoute<DiscoverRoute>() == true
                            LibraryRoute -> currentDest?.hasRoute<LibraryRoute>() == true
                            SettingsRoute -> currentDest?.hasRoute<SettingsRoute>() == true
                            else -> false
                        }
                        NavigationBarItem(
                            selected = selected,
                            onClick = { navigateToTopLevel(item.route) },
                            icon = {
                                Icon(
                                    imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                    contentDescription = item.label
                                )
                            },
                            label = { Text(item.label) },
                            modifier = Modifier.testTag(item.testTag)
                        )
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
                            SettingsRoute -> currentDest?.hasRoute<SettingsRoute>() == true
                            else -> false
                        }
                        NavigationRailItem(
                            selected = selected,
                            onClick = { navigateToTopLevel(item.route) },
                            icon = {
                                Icon(
                                    imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                    contentDescription = item.label
                                )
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
                                navController.navigate(
                                    PlayerRoute(
                                        streamUrl = entry.streamUrl,
                                        title = entry.title,
                                        mediaId = entry.mediaId,
                                        mediaType = entry.type,
                                        episodeId = entry.episodeId.orEmpty(),
                                        subtitleLabel = entry.subtitle.orEmpty(),
                                        posterUrl = entry.posterUrl.orEmpty(),
                                        startPositionMs = entry.positionMs
                                    )
                                )
                            },
                            onOpenAddons = { navController.navigate(StremioAddonsRoute) }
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
                                navController.navigate(
                                    PlayerRoute(
                                        streamUrl = entry.streamUrl,
                                        title = entry.title,
                                        mediaId = entry.mediaId,
                                        mediaType = entry.type,
                                        episodeId = entry.episodeId.orEmpty(),
                                        subtitleLabel = entry.subtitle.orEmpty(),
                                        posterUrl = entry.posterUrl.orEmpty(),
                                        startPositionMs = entry.positionMs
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
                            onOpenUniversalResolvers = { navController.navigate(UniversalResolversRoute) }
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
                                initialPosterUrl = route.posterUrl
                            )
                        )
                        MediaDetailScreen(
                            viewModel = vm,
                            onBack = { navController.popBackStack() },
                            onPlayStream = { streamUrl, title, mediaId, mediaType, episodeId, subtitleLabel, posterUrl ->
                                navController.navigate(
                                    PlayerRoute(
                                        streamUrl = streamUrl,
                                        title = title,
                                        mediaId = mediaId,
                                        mediaType = mediaType,
                                        episodeId = episodeId,
                                        subtitleLabel = subtitleLabel,
                                        posterUrl = posterUrl
                                    )
                                )
                            },
                            onOpenAddons = { navController.navigate(StremioAddonsRoute) }
                        )
                    }

                    composable<PlayerRoute> { entry ->
                        val route = entry.toRoute<PlayerRoute>()
                        PlayerScreen(
                            repository = repository,
                            streamUrl = route.streamUrl,
                            title = route.title,
                            mediaId = route.mediaId,
                            mediaType = route.mediaType,
                            episodeId = route.episodeId,
                            subtitleLabel = route.subtitleLabel,
                            posterUrl = route.posterUrl,
                            startPositionMs = route.startPositionMs,
                            onBack = { navController.popBackStack() }
                        )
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
}
