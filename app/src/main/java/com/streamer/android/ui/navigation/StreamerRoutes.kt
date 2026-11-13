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
data class PlayerRoute(
    val streamUrl: String,
    val title: String,
    val mediaId: String,
    val mediaType: String,
    val episodeId: String = "",
    val subtitleLabel: String = "",
    val posterUrl: String = "",
    val startPositionMs: Long = 0L
)

@Serializable
object StremioAddonsRoute

@Serializable
object UniversalResolversRoute
