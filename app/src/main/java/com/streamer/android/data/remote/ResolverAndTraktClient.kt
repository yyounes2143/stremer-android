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

                ResolverProvider.TORBOX -> {
                    val req = Request.Builder()
                        .url("https://api.torbox.app/v1/api/user/me")
                        .header("Authorization", "Bearer $key")
                        .get()
                        .build()
                    executeJson(req) { body ->
                        val root = json.parseToJsonElement(body).jsonObject
                        if (root["success"]?.jsonPrimitive?.content != "true") {
                            error("TorBox rejected API key")
                        }
                        val email = root["data"]?.jsonObject?.get("email")?.jsonPrimitive?.content ?: "Verified"
                        "TorBox: $email"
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

    suspend fun resolveInfoHashWithDebrid(
        provider: ResolverProvider,
        apiKey: String,
        infoHash: String,
        fileIdx: Int?
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val key = apiKey.trim()
            if (key.isBlank()) error("Empty key")
            val magnet = "magnet:?xt=urn:btih:${infoHash.trim()}"

            when (provider) {
                ResolverProvider.REAL_DEBRID -> {
                    val addBody = okhttp3.FormBody.Builder()
                        .add("magnet", magnet)
                        .build()
                    val addReq = Request.Builder()
                        .url("https://api.real-debrid.com/rest/1.0/torrents/addMagnet")
                        .header("Authorization", "Bearer $key")
                        .post(addBody)
                        .build()
                    val torrentId = executeJson(addReq) { body ->
                        json.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.content
                            ?: error("No torrent id from Real-Debrid")
                    }

                    val selectBody = okhttp3.FormBody.Builder()
                        .add("files", fileIdx?.plus(1)?.toString() ?: "all")
                        .build()
                    val selectReq = Request.Builder()
                        .url("https://api.real-debrid.com/rest/1.0/torrents/selectFiles/$torrentId")
                        .header("Authorization", "Bearer $key")
                        .post(selectBody)
                        .build()
                    okHttpClient.newCall(selectReq).execute().close()

                    val infoReq = Request.Builder()
                        .url("https://api.real-debrid.com/rest/1.0/torrents/info/$torrentId")
                        .header("Authorization", "Bearer $key")
                        .get()
                        .build()
                    val hosterLink = executeJson(infoReq) { body ->
                        val links = json.parseToJsonElement(body).jsonObject["links"]?.jsonArray
                        links?.firstOrNull()?.jsonPrimitive?.content
                            ?: error("Torrent not cached on Real-Debrid")
                    }

                    val unrestrictBody = okhttp3.FormBody.Builder()
                        .add("link", hosterLink)
                        .build()
                    val unrestrictReq = Request.Builder()
                        .url("https://api.real-debrid.com/rest/1.0/unrestrict/link")
                        .header("Authorization", "Bearer $key")
                        .post(unrestrictBody)
                        .build()
                    executeJson(unrestrictReq) { body ->
                        json.parseToJsonElement(body).jsonObject["download"]?.jsonPrimitive?.content
                            ?: error("No download URL returned")
                    }
                }

                ResolverProvider.TORBOX -> {
                    val createBody = okhttp3.FormBody.Builder()
                        .add("magnet", magnet)
                        .build()
                    val createReq = Request.Builder()
                        .url("https://api.torbox.app/v1/api/torrents/createtorrent")
                        .header("Authorization", "Bearer $key")
                        .post(createBody)
                        .build()
                    val torrentId = executeJson(createReq) { body ->
                        json.parseToJsonElement(body).jsonObject["data"]?.jsonObject
                            ?.get("torrent_id")?.jsonPrimitive?.content
                            ?: error("No torrent_id from TorBox")
                    }

                    val dlReq = Request.Builder()
                        .url("https://api.torbox.app/v1/api/torrents/requestdl?token=${URLEncoder.encode(key, "UTF-8")}&torrent_id=$torrentId&file_id=${fileIdx ?: 0}")
                        .header("Authorization", "Bearer $key")
                        .get()
                        .build()
                    executeJson(dlReq) { body ->
                        json.parseToJsonElement(body).jsonObject["data"]?.jsonPrimitive?.content
                            ?: error("No stream link from TorBox")
                    }
                }

                ResolverProvider.PREMIUMIZE -> {
                    val form = okhttp3.FormBody.Builder()
                        .add("apikey", key)
                        .add("src", magnet)
                        .build()
                    val req = Request.Builder()
                        .url("https://www.premiumize.me/api/transfer/directdl")
                        .post(form)
                        .build()
                    executeJson(req) { body ->
                        val content = json.parseToJsonElement(body).jsonObject["content"]?.jsonArray
                        val chosen = if (fileIdx != null && content != null && fileIdx < content.size) {
                            content[fileIdx].jsonObject
                        } else {
                            content?.maxByOrNull {
                                it.jsonObject["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                            }?.jsonObject
                        }
                        chosen?.get("stream_link")?.jsonPrimitive?.content
                            ?: chosen?.get("link")?.jsonPrimitive?.content
                            ?: error("No direct link from Premiumize")
                    }
                }

                ResolverProvider.ALL_DEBRID -> {
                    val encodedKey = URLEncoder.encode(key, "UTF-8")
                    val form = okhttp3.FormBody.Builder()
                        .add("magnets[]", magnet)
                        .build()
                    val uploadReq = Request.Builder()
                        .url("https://api.alldebrid.com/v4/magnet/upload?agent=StreamerAndroid&apikey=$encodedKey")
                        .post(form)
                        .build()
                    val magnetId = executeJson(uploadReq) { body ->
                        json.parseToJsonElement(body).jsonObject["data"]?.jsonObject
                            ?.get("magnets")?.jsonArray?.firstOrNull()?.jsonObject
                            ?.get("id")?.jsonPrimitive?.content
                            ?: error("AllDebrid upload failed")
                    }
                    val statusReq = Request.Builder()
                        .url("https://api.alldebrid.com/v4/magnet/status?agent=StreamerAndroid&apikey=$encodedKey&id=$magnetId")
                        .get()
                        .build()
                    val lockedLink = executeJson(statusReq) { body ->
                        val links = json.parseToJsonElement(body).jsonObject["data"]?.jsonObject
                            ?.get("magnets")?.jsonObject?.get("links")?.jsonArray
                        val chosen = if (fileIdx != null && links != null && fileIdx < links.size) {
                            links[fileIdx].jsonObject
                        } else {
                            links?.maxByOrNull {
                                it.jsonObject["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                            }?.jsonObject
                        }
                        chosen?.get("link")?.jsonPrimitive?.content
                            ?: error("Torrent not cached on AllDebrid")
                    }
                    val unlockReq = Request.Builder()
                        .url("https://api.alldebrid.com/v4/link/unlock?agent=StreamerAndroid&apikey=$encodedKey&link=${URLEncoder.encode(lockedLink, "UTF-8")}")
                        .get()
                        .build()
                    executeJson(unlockReq) { body ->
                        json.parseToJsonElement(body).jsonObject["data"]?.jsonObject
                            ?.get("link")?.jsonPrimitive?.content
                            ?: error("AllDebrid unlock failed")
                    }
                }

                else -> error("Direct API resolution handled via addon")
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
