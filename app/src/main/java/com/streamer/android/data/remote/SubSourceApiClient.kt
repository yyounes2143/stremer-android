package com.streamer.android.data.remote

import com.streamer.android.data.model.AddonPresets
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.EpisodeMatchResult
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
import java.util.Locale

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
            // Stremio ID format: "tt1234567" for movies, "tt1234567:1:2" for series/anime S01E02
            val parts = stremioId.split(":")
            val imdbId = parts.firstOrNull()?.takeIf { it.startsWith("tt", ignoreCase = true) }
                ?: return@runCatching emptyList()
            val (season, episode) = EpisodeFilenameParser.parseSeasonEpisodeFromId(stremioId)
            val isEpisodic = mediaType.equals("series", ignoreCase = true) ||
                mediaType.equals("anime", ignoreCase = true) ||
                (season != null && episode != null)

            // 1) Look up movie/series ID on SubSource by IMDb ID
            val searchUrl = buildString {
                append("$BASE_URL/movies/search?searchType=imdb&imdb=")
                append(URLEncoder.encode(imdbId, "UTF-8"))
                if (isEpisodic && season != null) {
                    append("&season=$season")
                }
            }

            val searchBody = executeGet(searchUrl, cleanKey) ?: return@runCatching emptyList()
            val searchRoot = json.parseToJsonElement(searchBody).jsonObject
            val dataArr = searchRoot["data"] as? JsonArray ?: return@runCatching emptyList()
            if (dataArr.isEmpty()) return@runCatching emptyList()

            // Pick matching season entry for series/anime if multiple seasons returned
            val chosenObj = if (isEpisodic && season != null) {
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

            // 2) Fetch up to 100 Arabic + English subtitles for that movieId so later episodes are never cut off
            val subsUrl = "$BASE_URL/subtitles?movieId=${URLEncoder.encode(movieId, "UTF-8")}&language=arabic,english&limit=100"
            val subsBody = executeGet(subsUrl, cleanKey) ?: return@runCatching emptyList()
            val subsRoot = json.parseToJsonElement(subsBody).jsonObject
            val subsArr = subsRoot["data"] as? JsonArray ?: return@runCatching emptyList()

            val authHeaders = mapOf(
                "X-API-Key" to cleanKey,
                "Accept" to "*/*"
            )

            // CRITICAL: Always format with Locale.US so Arabic device locales NEVER produce "s٠١e٠٢"!
            val episodeTokenPadded = if (season != null && episode != null) {
                String.format(Locale.US, "s%02de%02d", season, episode)
            } else null

            val parsed = subsArr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val subId = obj["subtitleId"]?.jsonPrimitive?.contentOrNull
                    ?: obj["id"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null
                val rawLang = obj["language"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val allReleaseStrings = when (val ri = obj["releaseInfo"]) {
                    is JsonArray -> ri.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }.filter { it.isNotBlank() }
                    else -> listOfNotNull(ri?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() })
                }
                val commentary = obj["commentary"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val releaseInfo = allReleaseStrings.firstOrNull().orEmpty()
                val author = obj["author"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

                val normCode = AddonPresets.normalizeSubtitleLangCode(rawLang)
                val displayLang = AddonPresets.subtitleLanguageDisplayName(rawLang)
                val isArabic = normCode == "ara"

                val matchScore = if (episode != null) {
                    val candidatesToCheck = (allReleaseStrings + commentary).filter { it.isNotBlank() }
                    var bestResult = EpisodeMatchResult.UNKNOWN
                    for (txt in candidatesToCheck) {
                        val lower = txt.lowercase(Locale.US)
                        if (episodeTokenPadded != null && lower.contains(episodeTokenPadded)) {
                            bestResult = EpisodeMatchResult.EXACT_MATCH
                            break
                        }
                        val evaluated = EpisodeFilenameParser.evaluateEpisodeMatch(
                            text = txt,
                            targetSeason = season,
                            targetEpisode = episode
                        )
                        when (evaluated) {
                            EpisodeMatchResult.EXACT_MATCH -> {
                                bestResult = EpisodeMatchResult.EXACT_MATCH
                                break
                            }
                            EpisodeMatchResult.SEASON_PACK_CANDIDATE -> {
                                if (bestResult != EpisodeMatchResult.EXACT_MATCH) {
                                    bestResult = EpisodeMatchResult.SEASON_PACK_CANDIDATE
                                }
                            }
                            EpisodeMatchResult.MISMATCH -> {
                                if (bestResult == EpisodeMatchResult.UNKNOWN) {
                                    bestResult = EpisodeMatchResult.MISMATCH
                                }
                            }
                            EpisodeMatchResult.UNKNOWN -> Unit
                        }
                    }
                    when (bestResult) {
                        EpisodeMatchResult.EXACT_MATCH -> 3
                        EpisodeMatchResult.SEASON_PACK_CANDIDATE -> 2
                        EpisodeMatchResult.UNKNOWN -> 1
                        EpisodeMatchResult.MISMATCH -> -1
                    }
                } else {
                    1
                }

                // Strictly reject single-episode subtitles that clearly belong to a DIFFERENT episode
                // (e.g., S01E01 when requesting S01E03) so Episode 1's subtitle NEVER leaks to other episodes!
                if (episode != null && matchScore < 0) {
                    return@mapNotNull null
                }

                val providerLabel = buildString {
                    append("SubSource")
                    if (matchScore == 2 && episode != null) {
                        append(" (Pack)")
                    }
                    if (releaseInfo.isNotBlank()) {
                        append(" • ")
                        append(releaseInfo.take(52))
                    } else if (author.isNotBlank()) {
                        append(" • ")
                        append(author)
                    }
                }

                val downloadUrl = "$BASE_URL/subtitles/$subId/download"
                matchScore to SubtitleTrack(
                    id = "subsource_$subId",
                    languageCode = normCode,
                    languageName = displayLang,
                    url = downloadUrl,
                    providerName = providerLabel,
                    isArabic = isArabic,
                    extraHeaders = authHeaders
                )
            }

            // Rank exact episode matches first, then verified season-pack ZIPs (extracted per-episode by SubtitleParserEngine),
            // then generic/unknown entries — NEVER wrong-episode entries!
            if (episode != null) {
                parsed
                    .sortedByDescending { it.first }
                    .map { it.second }
            } else {
                parsed.map { it.second }
            }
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
