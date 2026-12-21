package com.streamer.android.data.model

enum class DiscoverContentType(
    val key: String,
    val labelAr: String,
    val labelEn: String
) {
    ALL("all", "الكل", "All"),
    MOVIE("movie", "أفلام", "Movies"),
    SERIES("series", "مسلسلات", "TV Series"),
    ANIME("anime", "أنمي", "Anime"),
    CARTOON("cartoon", "كرتون", "Cartoons")
}

enum class DiscoverRegion(
    val key: String,
    val labelAr: String,
    val labelEn: String,
    val justWatchStorefront: String,
    val justWatchProductionCountries: List<String>
) {
    ALL("all", "الكل", "All Regions", "US", emptyList()),
    US("US", "أمريكا", "USA", "US", listOf("US")),
    KR("KR", "كوريا الجنوبية", "South Korea", "KR", listOf("KR")),
    JP("JP", "اليابان", "Japan", "JP", listOf("JP")),
    GB("GB", "المملكة المتحدة", "UK", "GB", listOf("GB")),
    AR("AR", "عربي", "Arabic", "EG", listOf("EG", "SA", "LB", "SY", "AE", "MA", "JO", "KW", "TN", "IQ")),
    TR("TR", "تركيا", "Turkey", "TR", listOf("TR")),
    FR("FR", "فرنسا", "France", "FR", listOf("FR")),
    ES("ES", "إسبانيا", "Spain", "ES", listOf("ES")),
    IN("IN", "الهند", "India", "IN", listOf("IN")),
    CN("CN", "الصين", "China", "HK", listOf("CN", "HK", "TW"))
}

enum class DiscoverGenre(
    val key: String,
    val labelAr: String,
    val labelEn: String,
    val cinemetaGenre: String?,
    val justWatchCode: String?
) {
    ALL("all", "الكل", "All Genres", null, null),
    ACTION("action", "أكشن", "Action", "Action", "act"),
    DRAMA("drama", "دراما", "Drama", "Drama", "drm"),
    THRILLER("thriller", "إثارة", "Thriller", "Thriller", "trl"),
    SCI_FI("scifi", "خيال علمي", "Sci-Fi", "Sci-Fi", "scf"),
    FANTASY("fantasy", "فانتازيا", "Fantasy", "Fantasy", "fnt"),
    COMEDY("comedy", "كوميديا", "Comedy", "Comedy", "cmy"),
    HORROR("horror", "رعب", "Horror", "Horror", "hrr"),
    ROMANCE("romance", "رومانسي", "Romance", "Romance", "rma"),
    CRIME("crime", "جريمة", "Crime", "Crime", "crm"),
    MYSTERY("mystery", "غموض", "Mystery", "Mystery", "trl"),
    ADVENTURE("adventure", "مغامرة", "Adventure", "Adventure", "act"),
    DOCUMENTARY("documentary", "وثائقي", "Documentary", "Documentary", "doc"),
    HISTORY("history", "تاريخي", "History", "History", "hst"),
    FAMILY("family", "عائلي", "Family", "Family", "fml")
}

enum class DiscoverSort(
    val key: String,
    val labelAr: String,
    val labelEn: String,
    val justWatchSortBy: String,
    val cinemetaCatalogId: String
) {
    POPULAR("popular", "الأكثر شهرة", "Most Popular", "POPULAR", "top"),
    TRENDING("trending", "الرائج الآن", "Trending", "TRENDING", "top"),
    NEWEST("newest", "الأحدث", "Newest", "RELEASE_YEAR", "year"),
    TOP_RATED("top_rated", "الأعلى تقييماً", "Top Rated", "IMDB_SCORE", "imdbRating")
}

data class DiscoverFilterState(
    val contentType: DiscoverContentType = DiscoverContentType.ALL,
    val region: DiscoverRegion = DiscoverRegion.ALL,
    val genre: DiscoverGenre = DiscoverGenre.ALL,
    val sortBy: DiscoverSort = DiscoverSort.POPULAR,
    val isFilterExpanded: Boolean = true
) {
    val activeFilterCount: Int
        get() {
            var count = 0
            if (contentType != DiscoverContentType.ALL) count++
            if (region != DiscoverRegion.ALL) count++
            if (genre != DiscoverGenre.ALL) count++
            if (sortBy != DiscoverSort.POPULAR) count++
            return count
        }

    val isDefault: Boolean
        get() = activeFilterCount == 0

    val cacheKey: String
        get() = "${contentType.key}|${region.key}|${genre.key}|${sortBy.key}"
}

data class DiscoverPageResult(
    val items: List<MediaItem>,
    val page: Int,
    val hasMore: Boolean,
    val nextCursor: String? = null,
    val sourceBadge: String = ""
)

data class ProgressiveSearchUpdate(
    val query: String,
    val items: List<MediaItem>,
    val isComplete: Boolean,
    val resolvedArabicQueries: List<String> = emptyList()
)
