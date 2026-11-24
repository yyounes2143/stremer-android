package com.streamer.android.data.remote

import com.streamer.android.data.model.AddonPresets
import com.streamer.android.data.model.SubtitleTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * Direct REST client for SubSource API v1 (https://api.subsource.net/api/v1)
 * using the user's personal API key configured in Settings.
 */
class SubSourceApiClient(
    private val okHttpClient: OkHttpClient
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun verifyApiKey(apiKey: String): Result<String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("مفتاح SubSource API فارغ"))
        }
        runCatching {
            val req = Request.Builder()
                .url("$BASE_URL/movies/search?searchType=imdb&imdb=tt0133093")
                .header("X-API-Key", cleanKey)
                .header("Accept", "application/json")
                .get()
                .build()

            okHttpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    in 200..299 -> "تم التحقق من مفتاح SubSource API بنجاح"
                    401, 403 -> error("مفتاح SubSource API غير صالح أو منتهي (HTTP ${resp.code})")
                    429 -> "تم حفظ المفتاح (تنبيه: وصلت لحد الطلبات المؤقت)"
                    else -> error("تعذر التحقق من SubSource (HTTP ${resp.code})")
                }
            }
        }
    }

    suspend fun fetchSubtitles(
        apiKey: String,
        mediaType: String,
        stremioId: String
    ): Result<List<SubtitleTrack>> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) return@withContext Result.success(emptyList())

        runCatching {
            // Stremio ID format: "tt1234567" for movies, "tt1234567:1:2" for series S01E02
            val parts = stremioId.split(":")
            val imdbId = parts.firstOrNull()?.takeIf { it.startsWith("tt", ignoreCase = true) }
                ?: return@runCatching emptyList()
            val season = parts.getOrNull(1)?.toIntOrNull()
            val episode = parts.getOrNull(2)?.toIntOrNull()

            // 1) Look up movie/series ID on SubSource by IMDb ID
            val searchUrl = buildString {
                append("$BASE_URL/movies/search?searchType=imdb&imdb=")
                append(URLEncoder.encode(imdbId, "UTF-8"))
                if (mediaType == "series" && season != null) {
                    append("&season=$season")
                }
            }

            val searchBody = executeGet(searchUrl, cleanKey) ?: return@runCatching emptyList()
            val searchRoot = json.parseToJsonElement(searchBody).jsonObject
            val dataArr = searchRoot["data"] as? JsonArray ?: return@runCatching emptyList()
            if (dataArr.isEmpty()) return@runCatching emptyList()

            // Pick matching season entry for series if multiple seasons returned
            val chosenObj = if (mediaType == "series" && season != null) {
                dataArr.mapNotNull { it as? JsonObject }.firstOrNull { obj ->
                    obj["season"]?.jsonPrimitive?.intOrNull == season ||
                        obj["title"]?.jsonPrimitive?.contentOrNull?.contains("Season $season", ignoreCase = true) == true
                } ?: (dataArr.firstOrNull() as? JsonObject)
            } else {
                dataArr.firstOrNull() as? JsonObject
            } ?: return@runCatching emptyList()

            val movieId = chosenObj["movieId"]?.jsonPrimitive?.contentOrNull
                ?: chosenObj["id"]?.jsonPrimitive?.contentOrNull
                ?: return@runCatching emptyList()

            // 2) Fetch Arabic + English subtitles for that movieId
            val subsUrl = "$BASE_URL/subtitles?movieId=${URLEncoder.encode(movieId, "UTF-8")}&language=arabic,english&limit=40"
            val subsBody = executeGet(subsUrl, cleanKey) ?: return@runCatching emptyList()
            val subsRoot = json.parseToJsonElement(subsBody).jsonObject
            val subsArr = subsRoot["data"] as? JsonArray ?: return@runCatching emptyList()

            val authHeaders = mapOf(
                "X-API-Key" to cleanKey,
                "Accept" to "*/*"
            )

            val episodeTokenPadded = if (season != null && episode != null) {
                String.format("s%02de%02d", season, episode)
            } else null
            val episodeTokenShort = if (season != null && episode != null) {
                "e${episode.toString().padStart(2, '0')}"
            } else null

            val parsed = subsArr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val subId = obj["subtitleId"]?.jsonPrimitive?.contentOrNull
                    ?: obj["id"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null
                val rawLang = obj["language"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val releaseInfo = when (val ri = obj["releaseInfo"]) {
                    is JsonArray -> ri.mapNotNull { it.jsonPrimitive.contentOrNull }.firstOrNull()
                    else -> ri?.jsonPrimitive?.contentOrNull
                }?.trim().orEmpty()
                val author = obj["author"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

                val normCode = AddonPresets.normalizeSubtitleLangCode(rawLang)
                val displayLang = AddonPresets.subtitleLanguageDisplayName(rawLang)
                val isArabic = normCode == "ara"

                val releaseLower = releaseInfo.lowercase()
                val episodeScore = when {
                    episodeTokenPadded != null && releaseLower.contains(episodeTokenPadded) -> 2
                    episodeTokenShort != null && releaseLower.contains(episodeTokenShort) -> 1
                    episodeTokenPadded != null -> 0
                    else -> 1
                }

                val providerLabel = buildString {
                    append("SubSource")
                    if (releaseInfo.isNotBlank()) {
                        append(" • ")
                        append(releaseInfo.take(52))
                    } else if (author.isNotBlank()) {
                        append(" • ")
                        append(author)
                    }
                }

                val downloadUrl = "$BASE_URL/subtitles/$subId/download"
                episodeScore to SubtitleTrack(
                    id = "subsource_$subId",
                    languageCode = normCode,
                    languageName = displayLang,
                    url = downloadUrl,
                    providerName = providerLabel,
                    isArabic = isArabic,
                    extraHeaders = authHeaders
                )
            }

            // For series, prefer subtitles matching the exact episode (SxxEyy) first
            val filteredOrSorted = if (episodeTokenPadded != null) {
                val exactMatches = parsed.filter { it.first > 0 }
                (if (exactMatches.isNotEmpty()) exactMatches else parsed)
                    .sortedByDescending { it.first }
                    .map { it.second }
            } else {
                parsed.map { it.second }
            }

            filteredOrSorted
        }
    }

    private fun executeGet(url: String, apiKey: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("X-API-Key", apiKey)
            .header("Accept", "application/json")
            .get()
            .build()
        return okHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string()
        }
    }

    companion object {
        private const val BASE_URL = "https://api.subsource.net/api/v1"
    }
}
