package com.streamer.android.data.model

object AddonPresets {
    val testedStreamingAddons = listOf(
        AddonPreset(
            name = "Torrentio",
            category = "Streaming",
            description = "Popular torrent & Debrid stream provider (configure with Real-Debrid/AllDebrid).",
            manifestUrl = "https://torrentio.strem.fun/manifest.json",
            configureUrl = "https://torrentio.strem.fun/configure"
        ),
        AddonPreset(
            name = "MediaFusion",
            category = "Streaming",
            description = "Multi-source streaming, live sports, and Debrid resolver addon.",
            manifestUrl = "https://mediafusion.elfhosted.com/manifest.json",
            configureUrl = "https://mediafusion.elfhosted.com/configure"
        ),
        AddonPreset(
            name = "Jackettio",
            category = "Streaming",
            description = "ElfHosted Jackett-backed Debrid stream resolver.",
            manifestUrl = "https://jackettio.elfhosted.com/manifest.json",
            configureUrl = "https://jackettio.elfhosted.com/configure"
        ),
        AddonPreset(
            name = "Comet",
            category = "Streaming",
            description = "Fast Stremio Debrid & torrent stream resolver.",
            manifestUrl = "https://comet.elfhosted.com/manifest.json",
            configureUrl = "https://comet.elfhosted.com/configure"
        ),
        AddonPreset(
            name = "KnightCrawler",
            category = "Streaming",
            description = "ElfHosted torrent indexer & cached Debrid provider.",
            manifestUrl = "https://torrentio.elfhosted.com/manifest.json",
            configureUrl = "https://torrentio.elfhosted.com/configure"
        ),
        AddonPreset(
            name = "Easynews",
            category = "Streaming",
            description = "Direct HTTP Usenet video streams via Easynews.",
            manifestUrl = "https://ea627ddf0ee7-easynews.baby-beamup.club/manifest.json",
            configureUrl = "https://ea627ddf0ee7-easynews.baby-beamup.club/configure"
        )
    )

    val testedCatalogAddons = listOf(
        AddonPreset(
            name = "Cinemeta",
            category = "Catalog",
            description = "Official Stremio movies & TV shows catalog and IMDb metadata.",
            manifestUrl = CINEMETA_MANIFEST_URL,
            configureUrl = CINEMETA_BASE_URL
        ),
        AddonPreset(
            name = "Cyberflix Catalog",
            category = "Catalog",
            description = "Curated catalogs from Netflix, Disney+, Prime, Apple TV+, and Max.",
            manifestUrl = "https://cyberflix.elfhosted.com/manifest.json",
            configureUrl = "https://cyberflix.elfhosted.com/"
        ),
        AddonPreset(
            name = "Streaming Catalogs",
            category = "Catalog",
            description = "Trending catalogs grouped by major streaming networks.",
            manifestUrl = "https://7a82163c306e-stremio-netflix-catalog-addon.baby-beamup.club/manifest.json",
            configureUrl = "https://7a82163c306e-stremio-netflix-catalog-addon.baby-beamup.club/configure"
        ),
        AddonPreset(
            name = "Anime Kitsu",
            category = "Catalog",
            description = "Comprehensive anime catalog, episodes, and ratings from Kitsu.",
            manifestUrl = "https://anime-kitsu.strem.fun/manifest.json",
            configureUrl = "https://anime-kitsu.strem.fun/"
        ),
        AddonPreset(
            name = "The Movie Database (TMDB)",
            category = "Catalog",
            description = "TMDB trending, upcoming, and multi-language metadata.",
            manifestUrl = "https://94c8cb9f702d-tmdb-addon.baby-beamup.club/manifest.json",
            configureUrl = "https://94c8cb9f702d-tmdb-addon.baby-beamup.club/configure"
        ),
        AddonPreset(
            name = "OpenSubtitles v3",
            category = "Subtitles",
            description = "Multi-language subtitle tracks for movies and series.",
            manifestUrl = OPENSUBTITLES_MANIFEST_URL,
            configureUrl = "https://opensubtitles-v3.strem.io"
        )
    )

    val subtitleLanguages = listOf(
        "ara" to "العربية (Arabic)",
        "eng" to "الإنجليزية (English)",
        "spa" to "الإسبانية (Spanish)",
        "fra" to "الفرنسية (French)",
        "deu" to "الألمانية (German)",
        "por" to "البرتغالية (Portuguese)",
        "ita" to "الإيطالية (Italian)",
        "jpn" to "اليابانية (Japanese)",
        "kor" to "الكورية (Korean)",
        "tur" to "التركية (Turkish)"
    )
}
