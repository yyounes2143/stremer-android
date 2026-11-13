package com.streamer.android.data.remote

import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.ResolverProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

class ResolverAndTraktClient(
    private val okHttpClient: OkHttpClient
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun verifyResolverKey(
        provider: ResolverProvider,
        apiKey: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val key = apiKey.trim()
            if (key.isBlank()) error("API key cannot be empty")

            when (provider) {
                ResolverProvider.REAL_DEBRID -> {
                    val req = Request.Builder()
                        .url("https://api.real-debrid.com/rest/1.0/user")
                        .header("Authorization", "Bearer $key")
                        .get()
                        .build()
                    executeJson(req) { body ->
                        val obj = json.parseToJsonElement(body).jsonObject
                        val user = obj["username"]?.jsonPrimitive?.content ?: "Connected"
                        val type = obj["type"]?.jsonPrimitive?.content ?: "account"
                        "User: $user ($type)"
                    }
                }

                ResolverProvider.ALL_DEBRID -> {
                    val encoded = URLEncoder.encode(key, "UTF-8")
                    val req = Request.Builder()
                        .url("https://api.alldebrid.com/v4/user?agent=StreamerAndroid&apikey=$encoded")
                        .get()
                        .build()
                    executeJson(req) { body ->
                        val root = json.parseToJsonElement(body).jsonObject
                        if (root["status"]?.jsonPrimitive?.content != "success") {
                            error("AllDebrid rejected API key")
                        }
                        val user = root["data"]?.jsonObject?.get("user")?.jsonObject
                        val name = user?.get("username")?.jsonPrimitive?.content ?: "Verified"
                        val premium = user?.get("isPremium")?.jsonPrimitive?.content == "true"
                        "$name • ${if (premium) "Premium" else "Free"}"
                    }
                }

                ResolverProvider.PREMIUMIZE -> {
                    val encoded = URLEncoder.encode(key, "UTF-8")
                    val req = Request.Builder()
                        .url("https://www.premiumize.me/api/account/info?apikey=$encoded")
                        .get()
                        .build()
                    executeJson(req) { body ->
                        val root = json.parseToJsonElement(body).jsonObject
                        if (root["status"]?.jsonPrimitive?.content != "success") {
                            error("Premiumize rejected API key")
                        }
                        val customerId = root["customer_id"]?.jsonPrimitive?.content ?: "Verified"
                        "Customer #$customerId • Active"
                    }
                }

                ResolverProvider.DEBRID_LINK -> {
                    val req = Request.Builder()
                        .url("https://debrid-link.com/api/v2/account/infos")
                        .header("Authorization", "Bearer $key")
                        .get()
                        .build()
                    executeJson(req) { body ->
                        val root = json.parseToJsonElement(body).jsonObject
                        val success = root["success"]?.jsonPrimitive?.content == "true"
                        if (!success) error("DebridLink rejected API key")
                        val user = root["value"]?.jsonObject?.get("username")?.jsonPrimitive?.content ?: "Verified"
                        "User: $user • Connected"
                    }
                }

                ResolverProvider.OFFCLOUD -> {
                    val encoded = URLEncoder.encode(key, "UTF-8")
                    val req = Request.Builder()
                        .url("https://offcloud.com/api/account/stats?key=$encoded")
                        .get()
                        .build()
                    executeJson(req) { body ->
                        val root = json.parseToJsonElement(body).jsonObject
                        if (root.containsKey("error")) error("Offcloud rejected API key")
                        "Offcloud API key verified"
                    }
                }

                ResolverProvider.ORIONOID -> {
                    val encoded = URLEncoder.encode(key, "UTF-8")
                    val req = Request.Builder()
                        .url("https://api.orionoid.com?keyapp=STREAMERANDROID&keyuser=$encoded&mode=user&action=retrieve")
                        .get()
                        .build()
                    executeJson(req) { body ->
                        val root = json.parseToJsonElement(body).jsonObject
                        val result = root["result"]?.jsonObject?.get("status")?.jsonPrimitive?.content
                        if (result != "success") error("Orionoid rejected API key")
                        "Orionoid user verified"
                    }
                }

                ResolverProvider.EASYNEWS -> {
                    if (!key.contains(":")) {
                        error("Use format username:password for Easynews")
                    }
                    "Easynews credentials saved"
                }
            }
        }
    }

    suspend fun fetchTraktWatchlist(
        username: String,
        clientId: String,
        accessToken: String
    ): Result<List<MediaItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUser = username.trim()
            if (cleanUser.isBlank()) error("Enter your Trakt username")
            if (clientId.isBlank()) error("Enter a Trakt Client ID to query api.trakt.tv")

            val reqBuilder = Request.Builder()
                .url("https://api.trakt.tv/users/${URLEncoder.encode(cleanUser, "UTF-8")}/watchlist")
                .header("Content-Type", "application/json")
                .header("trakt-api-version", "2")
                .header("trakt-api-key", clientId.trim())
            if (accessToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${accessToken.trim()}")
            }

            executeJson(reqBuilder.get().build()) { body ->
                val arr = json.parseToJsonElement(body).jsonArray
                arr.mapNotNull { entry ->
                    val obj = entry.jsonObject
                    val type = obj["type"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val mediaObj = obj[type]?.jsonObject ?: return@mapNotNull null
                    val title = mediaObj["title"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val year = mediaObj["year"]?.jsonPrimitive?.content
                    val imdbId = mediaObj["ids"]?.jsonObject?.get("imdb")?.jsonPrimitive?.content
                        ?: return@mapNotNull null
                    val stremioType = if (type == "show") "series" else "movie"
                    MediaItem(
                        id = imdbId,
                        type = stremioType,
                        title = title,
                        posterUrl = "https://images.metahub.space/poster/medium/$imdbId/img",
                        backgroundUrl = "https://images.metahub.space/background/medium/$imdbId/img",
                        year = year,
                        rating = null,
                        description = "Synced from Trakt watchlist"
                    )
                }
            }
        }
    }

    private fun <T> executeJson(request: Request, parser: (String) -> T): T {
        okHttpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                error("Service returned HTTP ${response.code}")
            }
            return parser(body)
        }
    }
}
