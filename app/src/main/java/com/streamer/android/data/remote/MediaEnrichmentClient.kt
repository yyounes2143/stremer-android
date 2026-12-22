package com.streamer.android.data.remote

import com.streamer.android.data.model.CINEMETA_BASE_URL
import com.streamer.android.data.model.EpisodeItem
import com.streamer.android.data.model.LocalizedMediaContent
import com.streamer.android.data.model.MediaDetail
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.PersonCredit
import com.streamer.android.data.model.PersonProfile
import com.streamer.android.data.model.StremioCatalogResponse
import com.streamer.android.data.model.StremioMetaResponse
import com.streamer.android.data.power.putBounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class PersonSnapshot(
    val name: String,
    val imdbId: String? = null,
    val photoUrl: String? = null,
    val knownFor: String? = null
)

/**
 * Enriches movies, series, and people with:
 * 1) Arabic-first metadata (native TMDB Arabic addon + cached free translation fallback + Arabic genres/runtime)
 * 2) Similar & related works discovery based on shared genres, directors, and ratings
 * 3) Real actor/director portraits, Wikipedia Arabic/English biographies, and full filmographies
 */
class MediaEnrichmentClient(
    baseClient: OkHttpClient,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
) {
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val translationCache = ConcurrentHashMap<String, String>()
    private val localizationCache = ConcurrentHashMap<String, LocalizedMediaContent>()
    private val similarCache = ConcurrentHashMap<String, List<MediaItem>>()
    private val personSnapshotCache = ConcurrentHashMap<String, PersonSnapshot>()
    private val personProfileCache = ConcurrentHashMap<String, PersonProfile>()

    fun clearCaches() {
        translationCache.clear()
        localizationCache.clear()
        similarCache.clear()
        personSnapshotCache.clear()
        personProfileCache.clear()
    }

    suspend fun localizeDetailToArabic(detail: MediaDetail): LocalizedMediaContent = withContext(Dispatchers.IO) {
        val cacheKey = "${detail.item.type}:${detail.item.id}"
        localizationCache[cacheKey]?.let { return@withContext it }

        val arabicGenres = detail.item.genres.map { localizeGenreToArabic(it) }
        val arabicRuntime = detail.runtime?.let { localizeRuntimeToArabic(it) }

        var arabicTitle: String? = null
        var arabicDesc: String? = null
        val arabicEpOverviews = mutableMapOf<String, String>()

        // 1) Try native Arabic metadata from public Stremio TMDB addon (ar-SA)
        val tmdbArabicMeta = fetchTmdbAddonArabicMeta(detail.item.type, detail.item.id)
        if (tmdbArabicMeta != null) {
            if (!tmdbArabicMeta.name.isNullOrBlank() && containsArabic(tmdbArabicMeta.name)) {
                arabicTitle = tmdbArabicMeta.name.trim()
            }
            if (!tmdbArabicMeta.description.isNullOrBlank() && containsArabic(tmdbArabicMeta.description)) {
                arabicDesc = tmdbArabicMeta.description.trim()
            }
            tmdbArabicMeta.videos.forEach { v ->
                val ov = v.overview?.trim()
                if (!ov.isNullOrBlank() && containsArabic(ov)) {
                    if (v.id.isNotBlank()) arabicEpOverviews[v.id] = ov
                    if (v.season != null && v.episode != null) {
                        arabicEpOverviews["S${v.season}E${v.episode}"] = ov
                    }
                }
            }
        }

        // 2) Fallback: instant free translation of original description to natural Arabic
        val rawDesc = detail.item.description?.trim()
        if (arabicDesc.isNullOrBlank() && !rawDesc.isNullOrBlank()) {
            arabicDesc = if (containsArabic(rawDesc)) rawDesc else translateEnToAr(rawDesc)
        }

        val localized = LocalizedMediaContent(
            titleArabic = arabicTitle,
            descriptionArabic = arabicDesc,
            genresArabic = arabicGenres,
            runtimeArabic = arabicRuntime,
            episodeOverviewsArabic = arabicEpOverviews
        )
        localizationCache.putBounded(cacheKey, localized, MAX_LOCALIZATION_CACHE)
        localized
    }

    suspend fun translateEpisodesToArabic(
        episodes: List<EpisodeItem>,
        existingMap: Map<String, String>
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val result = existingMap.toMutableMap()
        val toTranslate = episodes
            .filter { ep ->
                val ov = ep.overview?.trim()
                val key = "S${ep.season}E${ep.episode}"
                !ov.isNullOrBlank() &&
                    !containsArabic(ov) &&
                    !result.containsKey(ep.id) &&
                    !result.containsKey(key)
            }
            .take(12)

        if (toTranslate.isEmpty()) return@withContext result

        val sem = Semaphore(6)
        coroutineScope {
            toTranslate.map { ep ->
                async {
                    sem.withPermit {
                        val translated = translateEnToAr(ep.overview.orEmpty())
                        if (!translated.isNullOrBlank()) {
                            synchronized(result) {
                                result[ep.id] = translated
                                result["S${ep.season}E${ep.episode}"] = translated
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        result
    }

    suspend fun fetchSimilarMedia(detail: MediaDetail): List<MediaItem> = withContext(Dispatchers.IO) {
        val cacheKey = "${detail.item.type}:${detail.item.id}"
        similarCache[cacheKey]?.let { return@withContext it }

        val type = if (detail.item.type == "series") "series" else "movie"
        val primaryGenres = detail.item.genres
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(2)
        val leadDirector = detail.directors.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }
        val leadActor = detail.cast.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }

        val candidateBuckets = coroutineScope {
            val jobs = mutableListOf<kotlinx.coroutines.Deferred<Pair<Int, List<MediaItem>>>>()

            primaryGenres.forEachIndexed { idx, genre ->
                jobs += async {
                    val weight = if (idx == 0) 4 else 2
                    weight to fetchCinemetaCatalog("$CINEMETA_BASE_URL/catalog/$type/top/genre=${encodeSegment(genre)}.json")
                }
            }
            if (leadDirector != null) {
                jobs += async {
                    5 to fetchCinemetaCatalog("$CINEMETA_BASE_URL/catalog/$type/top/search=${encodeSegment(leadDirector)}.json")
                }
            }
            if (primaryGenres.isEmpty() && leadActor != null) {
                jobs += async {
                    3 to fetchCinemetaCatalog("$CINEMETA_BASE_URL/catalog/$type/top/search=${encodeSegment(leadActor)}.json")
                }
            }
            if (jobs.isEmpty()) {
                jobs += async {
                    1 to fetchCinemetaCatalog("$CINEMETA_BASE_URL/catalog/$type/top.json")
                }
            }
            jobs.awaitAll()
        }

        val targetGenresLower = detail.item.genres.map { it.lowercase(Locale.US) }.toSet()
        val scoreMap = LinkedHashMap<String, Pair<Double, MediaItem>>()

        candidateBuckets.forEach { (bucketWeight, items) ->
            items.forEach { candidate ->
                if (candidate.id == detail.item.id || candidate.id.isBlank()) return@forEach
                if (candidate.posterUrl.isNullOrBlank()) return@forEach

                val overlap = candidate.genres.count { it.lowercase(Locale.US) in targetGenresLower }
                val ratingBoost = (candidate.rating?.toDoubleOrNull() ?: 6.0) * 0.45
                val score = bucketWeight.toDouble() + (overlap * 3.0) + ratingBoost

                val prev = scoreMap[candidate.id]
                if (prev == null) {
                    scoreMap[candidate.id] = score to candidate
                } else {
                    // Reward items appearing in multiple matching genre/director buckets!
                    scoreMap[candidate.id] = (prev.first + bucketWeight.toDouble() + 1.5) to prev.second
                }
            }
        }

        val ranked = scoreMap.values
            .sortedByDescending { it.first }
            .map { it.second }
            .take(16)

        if (ranked.isNotEmpty()) {
            similarCache.putBounded(cacheKey, ranked, MAX_SIMILAR_CACHE)
        }
        ranked
    }

    suspend fun enrichPeopleCredits(
        directors: List<String>,
        cast: List<String>
    ): List<PersonCredit> = withContext(Dispatchers.IO) {
        val baseList = buildList {
            directors.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(3).forEach { name ->
                add(PersonCredit(name = name, role = "director"))
            }
            val addedDirectors = map { it.name.lowercase(Locale.US) }.toSet()
            cast.map { it.trim() }.filter { it.isNotBlank() && it.lowercase(Locale.US) !in addedDirectors }
                .distinct()
                .take(10)
                .forEach { name ->
                    add(PersonCredit(name = name, role = "actor"))
                }
        }
        if (baseList.isEmpty()) return@withContext emptyList()

        val sem = Semaphore(6)
        coroutineScope {
            baseList.map { person ->
                async {
                    sem.withPermit {
                        val snap = fetchPersonSnapshot(person.name)
                        person.copy(
                            photoUrl = snap?.photoUrl,
                            knownFor = snap?.knownFor
                        )
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun fetchPersonProfile(
        name: String,
        roleHint: String = "actor",
        initialPhotoUrl: String? = null
    ): PersonProfile = withContext(Dispatchers.IO) {
        val cleanName = name.trim()
        val cacheKey = cleanName.lowercase(Locale.US)
        personProfileCache[cacheKey]?.let { cached ->
            return@withContext if (cached.photoUrl.isNullOrBlank() && !initialPhotoUrl.isNullOrBlank()) {
                cached.copy(photoUrl = initialPhotoUrl)
            } else {
                cached
            }
        }

        coroutineScope {
            val snapJob = async { fetchPersonSnapshot(cleanName) }
            val arWikiJob = async { fetchWikipediaSummary("ar", cleanName) }
            val enWikiJob = async { fetchWikipediaSummary("en", cleanName) }
            val moviesJob = async {
                fetchCinemetaCatalog("$CINEMETA_BASE_URL/catalog/movie/top/search=${encodeSegment(cleanName)}.json")
            }
            val seriesJob = async {
                fetchCinemetaCatalog("$CINEMETA_BASE_URL/catalog/series/top/search=${encodeSegment(cleanName)}.json")
            }

            val snap = snapJob.await()
            val arWiki = arWikiJob.await()
            val enWiki = enWikiJob.await()
            val movies = moviesJob.await()
            val series = seriesJob.await()

            val bestPhoto = snap?.photoUrl
                ?: initialPhotoUrl?.takeIf { it.isNotBlank() }
                ?: arWiki?.thumbnailUrl
                ?: enWiki?.thumbnailUrl

            val bioOriginal = enWiki?.extract?.takeIf { it.isNotBlank() }
            var bioArabic = arWiki?.extract?.takeIf { it.isNotBlank() && containsArabic(it) }
            if (bioArabic.isNullOrBlank() && !bioOriginal.isNullOrBlank()) {
                bioArabic = translateEnToAr(bioOriginal)
            }

            val mergedWorks = LinkedHashMap<String, MediaItem>()
            (movies + series).forEach { item ->
                if (item.id.isNotBlank() && !mergedWorks.containsKey(item.id)) {
                    mergedWorks[item.id] = item
                }
            }

            // If Cinemeta returned few items, also resolve the person's IMDb "knownFor" title
            val knownForRaw = snap?.knownFor?.trim()
            if (mergedWorks.size < 6 && !knownForRaw.isNullOrBlank()) {
                val knownTitle = knownForRaw
                    .substringAfter(",", missingDelimiterValue = "")
                    .replace(Regex("""\(\d{4}\)"""), "")
                    .trim()
                if (knownTitle.length >= 2) {
                    val extraMovies = fetchCinemetaCatalog(
                        "$CINEMETA_BASE_URL/catalog/movie/top/search=${encodeSegment(knownTitle)}.json"
                    ).take(3)
                    val extraSeries = fetchCinemetaCatalog(
                        "$CINEMETA_BASE_URL/catalog/series/top/search=${encodeSegment(knownTitle)}.json"
                    ).take(3)
                    (extraMovies + extraSeries).forEach { item ->
                        if (item.id.isNotBlank() && !mergedWorks.containsKey(item.id)) {
                            mergedWorks[item.id] = item
                        }
                    }
                }
            }

            val sortedWorks = mergedWorks.values.sortedWith(
                compareByDescending<MediaItem> { !it.posterUrl.isNullOrBlank() }
                    .thenByDescending { it.rating?.toDoubleOrNull() ?: 0.0 }
                    .thenByDescending { it.year?.take(4)?.toIntOrNull() ?: 0 }
            )

            val profile = PersonProfile(
                name = cleanName,
                role = roleHint.ifBlank { "actor" },
                photoUrl = bestPhoto,
                imdbId = snap?.imdbId,
                knownFor = knownForRaw,
                bioArabic = bioArabic,
                bioOriginal = bioOriginal,
                works = sortedWorks
            )
            personProfileCache.putBounded(cacheKey, profile, MAX_PERSON_PROFILE_CACHE)
            profile
        }
    }

    suspend fun fetchPersonSnapshot(name: String): PersonSnapshot? = withContext(Dispatchers.IO) {
        val clean = name.trim()
        if (clean.isBlank()) return@withContext null
        val key = clean.lowercase(Locale.US)
        personSnapshotCache[key]?.let { return@withContext it }

        runCatching {
            val encoded = URLEncoder.encode(clean.lowercase(Locale.US), "UTF-8").replace("+", "%20")
            val url = "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json"
            val body = executeGet(url) ?: return@runCatching null
            val root = json.parseToJsonElement(body).jsonObject
            val list = root["d"]?.jsonArray ?: return@runCatching null

            val people = list.mapNotNull { el ->
                val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (!id.startsWith("nm")) return@mapNotNull null
                val label = obj["l"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val rawImg = runCatching {
                    obj["i"]?.jsonObject?.get("imageUrl")?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                val img = rawImg?.replace("_V1_.jpg", "_V1_UX320_.jpg")
                val knownFor = obj["s"]?.jsonPrimitive?.contentOrNull
                PersonSnapshot(name = label, imdbId = id, photoUrl = img, knownFor = knownFor)
            }

            val exact = people.firstOrNull { it.name.equals(clean, ignoreCase = true) }
                ?: people.firstOrNull { !it.photoUrl.isNullOrBlank() }
                ?: people.firstOrNull()

            if (exact != null) {
                personSnapshotCache.putBounded(key, exact, MAX_PERSON_SNAPSHOT_CACHE)
            }
            exact
        }.getOrNull()
    }

    private data class WikiSummary(
        val extract: String?,
        val thumbnailUrl: String?
    )

    private fun fetchWikipediaSummary(lang: String, personName: String): WikiSummary? {
        return runCatching {
            val slug = URLEncoder.encode(personName.trim().replace(" ", "_"), "UTF-8")
            val url = "https://$lang.wikipedia.org/api/rest_v1/page/summary/$slug"
            val body = executeGet(url) ?: return@runCatching null
            val obj = json.parseToJsonElement(body).jsonObject
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: ""
            if (type.equals("disambiguation", ignoreCase = true)) return@runCatching null
            val extract = obj["extract"]?.jsonPrimitive?.contentOrNull?.trim()
            val thumb = runCatching {
                obj["thumbnail"]?.jsonObject?.get("source")?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            if (extract.isNullOrBlank() && thumb.isNullOrBlank()) null
            else WikiSummary(extract = extract, thumbnailUrl = thumb)
        }.getOrNull()
    }

    private fun fetchTmdbAddonArabicMeta(type: String, id: String): com.streamer.android.data.model.StremioMeta? {
        return runCatching {
            val encodedConfig = "%7B%22language%22%3A%22ar-SA%22%7D"
            val url = "https://94c8cb9f702d-tmdb-addon.baby-beamup.club/$encodedConfig/meta/${encodeSegment(type)}/${encodeSegment(id)}.json"
            val body = executeGet(url) ?: return@runCatching null
            json.decodeFromString<StremioMetaResponse>(body).meta
        }.getOrNull()
    }

    private fun fetchCinemetaCatalog(url: String): List<MediaItem> {
        return runCatching {
            val body = executeGet(url) ?: return@runCatching emptyList()
            val resp = json.decodeFromString<StremioCatalogResponse>(body)
            resp.metas.map { meta ->
                val rel = meta.resolvedReleaseInfo
                val yearVal = rel?.take(4)?.takeIf { it.all(Char::isDigit) }
                MediaItem(
                    id = meta.id,
                    type = meta.type,
                    title = meta.name,
                    posterUrl = meta.poster,
                    backgroundUrl = meta.background ?: meta.poster,
                    year = yearVal ?: rel,
                    rating = meta.resolvedImdbRating,
                    description = meta.description,
                    genres = meta.resolvedGenres,
                    sourceAddonUrl = CINEMETA_BASE_URL,
                    imdbId = meta.resolvedImdbId
                )
            }
        }.getOrElse { emptyList() }
    }

    fun translateEnToAr(text: String): String? {
        val clean = text.trim()
        if (clean.isBlank()) return null
        if (containsArabic(clean)) return clean
        translationCache[clean]?.let { return it }

        return runCatching {
            val clipped = if (clean.length > 1400) clean.take(1400) else clean
            val encoded = URLEncoder.encode(clipped, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=ar&dt=t&q=$encoded"
            val body = executeGet(url) ?: return@runCatching null
            val root = json.parseToJsonElement(body).jsonArray
            val segments = root.firstOrNull()?.jsonArray ?: return@runCatching null
            val translated = buildString {
                segments.forEach { seg ->
                    val part = runCatching { seg.jsonArray.firstOrNull()?.jsonPrimitive?.contentOrNull }.getOrNull()
                    if (!part.isNullOrEmpty()) append(part)
                }
            }.trim()
            if (translated.isNotBlank()) {
                translationCache.putBounded(clean, translated, MAX_TRANSLATION_CACHE)
                translated
            } else {
                null
            }
        }.getOrNull()
    }

    private fun executeGet(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            )
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        return httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()
        }
    }

    private fun encodeSegment(segment: String): String {
        return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }

    companion object {
        private val ARABIC_REGEX = Regex("""[\u0600-\u06FF]""")

        fun containsArabic(text: String): Boolean = ARABIC_REGEX.containsMatchIn(text)

        fun localizeGenreToArabic(genre: String): String {
            return when (genre.trim().lowercase(Locale.US)) {
                "action" -> "أكشن"
                "adventure" -> "مغامرة"
                "animation" -> "أنيميشن"
                "anime" -> "أنمي"
                "biography" -> "سيرة ذاتية"
                "comedy" -> "كوميديا"
                "crime" -> "جريمة"
                "documentary" -> "وثائقي"
                "drama" -> "دراما"
                "family" -> "عائلي"
                "fantasy" -> "فانتازيا"
                "film-noir" -> "نوار"
                "history" -> "تاريخي"
                "horror" -> "رعب"
                "music" -> "موسيقى"
                "musical" -> "موسيقي"
                "mystery" -> "غموض"
                "news" -> "أخبار"
                "reality-tv", "reality" -> "تلفزيون واقع"
                "romance" -> "رومانسي"
                "sci-fi", "science fiction" -> "خيال علمي"
                "short" -> "قصير"
                "sport", "sports" -> "رياضة"
                "talk-show" -> "حواري"
                "thriller" -> "إثارة"
                "war" -> "حرب"
                "western" -> "غربي"
                "action & adventure" -> "أكشن ومغامرة"
                "sci-fi & fantasy" -> "خيال علمي وفانتازيا"
                "war & politics" -> "حرب وسياسة"
                else -> genre
            }
        }

        fun localizeRuntimeToArabic(runtime: String): String {
            val trimmed = runtime.trim()
            val mins = Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE)
                .find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (mins != null && mins > 0) {
                val h = mins / 60
                val m = mins % 60
                return when {
                    h > 0 && m > 0 -> "${h} س ${m} د"
                    h > 0 -> "${h} ساعة"
                    else -> "$m دقيقة"
                }
            }
            return trimmed
                .replace("min", "دقيقة", ignoreCase = true)
                .replace("h", "س", ignoreCase = true)
        }

        private const val MAX_TRANSLATION_CACHE = 300
        private const val MAX_LOCALIZATION_CACHE = 120
        private const val MAX_SIMILAR_CACHE = 80
        private const val MAX_PERSON_SNAPSHOT_CACHE = 150
        private const val MAX_PERSON_PROFILE_CACHE = 80
    }
}
