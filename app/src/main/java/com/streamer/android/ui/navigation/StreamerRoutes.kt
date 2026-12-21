package com.streamer.android.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
object HomeRoute

@Serializable
object DiscoverRoute

@Serializable
object LibraryRoute

@Serializable
object DownloadsRoute

@Serializable
data class DownloadedSeriesRoute(
    val mediaId: String,
    val mediaTitle: String,
    val posterUrl: String = ""
)

@Serializable
object SettingsRoute

@Serializable
data class MediaDetailRoute(
    val type: String,
    val id: String,
    val title: String,
    val posterUrl: String = "",
    val sourceAddonUrl: String = ""
)

@Serializable
data class StreamsRoute(
    val mediaType: String,
    val mediaId: String,
    val targetId: String,
    val mediaTitle: String,
    val targetTitle: String,
    val episodeId: String = "",
    val season: Int = -1,
    val episode: Int = -1,
    val posterUrl: String = "",
    val seasonPackMode: Boolean = false,
    val seasonSampleEpisodeIds: String = ""
)

@Serializable
object PlayerRoute

@Serializable
object StremioAddonsRoute

@Serializable
object UniversalResolversRoute

@Serializable
data class PersonDetailRoute(
    val name: String,
    val role: String = "actor",
    val photoUrl: String = ""
)

@Serializable
object AnimeReleasesRoute

@Serializable
data class RouterStorageRoute(
    val openSetupDirectly: Boolean = false
)


