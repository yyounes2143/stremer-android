package com.streamer.android.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
object HomeRoute

@Serializable
object DiscoverRoute

@Serializable
object LibraryRoute

@Serializable
object SettingsRoute

@Serializable
data class MediaDetailRoute(
    val type: String,
    val id: String,
    val title: String,
    val posterUrl: String = ""
)

@Serializable
object PlayerRoute

@Serializable
object StremioAddonsRoute

@Serializable
object UniversalResolversRoute
