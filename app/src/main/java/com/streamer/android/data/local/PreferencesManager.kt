package com.streamer.android.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.streamer.android.data.model.ResolverProvider
import com.streamer.android.data.model.ResolverState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.streamerDataStore: DataStore<Preferences> by preferencesDataStore(name = "streamer_prefs")

data class UserPreferences(
    val userId: String = "",
    val appLanguage: String = "ar",
    val preferredSubtitleLang: String = "ara",
    val subtitleTextScale: Float = 1.0f,
    val preferExternalPlayer: Boolean = false,
    val autoPlayNextEpisode: Boolean = true,
    val traktUsername: String = "",
    val traktClientId: String = "",
    val traktAccessToken: String = "",
    val resolverStates: List<ResolverState> = emptyList()
)

class PreferencesManager(private val context: Context) {

    private object Keys {
        val USER_ID = stringPreferencesKey("user_id")
        val APP_LANGUAGE = stringPreferencesKey("app_language")
        val SUBTITLE_LANG = stringPreferencesKey("subtitle_lang")
        val SUBTITLE_SCALE = floatPreferencesKey("subtitle_scale")
        val PREFER_EXTERNAL_PLAYER = booleanPreferencesKey("prefer_external_player")
        val AUTO_PLAY_NEXT = booleanPreferencesKey("auto_play_next")
        val TRAKT_USERNAME = stringPreferencesKey("trakt_username")
        val TRAKT_CLIENT_ID = stringPreferencesKey("trakt_client_id")
        val TRAKT_ACCESS_TOKEN = stringPreferencesKey("trakt_access_token")

        fun resolverKey(provider: ResolverProvider) = stringPreferencesKey("resolver_key_${provider.id}")
        fun resolverVerified(provider: ResolverProvider) = booleanPreferencesKey("resolver_verified_${provider.id}")
        fun resolverSummary(provider: ResolverProvider) = stringPreferencesKey("resolver_summary_${provider.id}")
    }

    val preferencesFlow: Flow<UserPreferences> = context.streamerDataStore.data.map { prefs ->
        val resolvers = ResolverProvider.entries.map { provider ->
            ResolverState(
                provider = provider,
                apiKey = prefs[Keys.resolverKey(provider)].orEmpty(),
                isVerified = prefs[Keys.resolverVerified(provider)] ?: false,
                accountSummary = prefs[Keys.resolverSummary(provider)]
            )
        }
        UserPreferences(
            userId = prefs[Keys.USER_ID].orEmpty(),
            appLanguage = prefs[Keys.APP_LANGUAGE] ?: "ar",
            preferredSubtitleLang = prefs[Keys.SUBTITLE_LANG] ?: "ara",
            subtitleTextScale = prefs[Keys.SUBTITLE_SCALE] ?: 1.0f,
            preferExternalPlayer = prefs[Keys.PREFER_EXTERNAL_PLAYER] ?: false,
            autoPlayNextEpisode = prefs[Keys.AUTO_PLAY_NEXT] ?: true,
            traktUsername = prefs[Keys.TRAKT_USERNAME].orEmpty(),
            traktClientId = prefs[Keys.TRAKT_CLIENT_ID].orEmpty(),
            traktAccessToken = prefs[Keys.TRAKT_ACCESS_TOKEN].orEmpty(),
            resolverStates = resolvers
        )
    }

    suspend fun ensureUserId(): String {
        val current = context.streamerDataStore.data.first()[Keys.USER_ID]
        if (!current.isNullOrBlank()) return current
        val generated = UUID.randomUUID().toString()
        context.streamerDataStore.edit { it[Keys.USER_ID] = generated }
        return generated
    }

    suspend fun setAppLanguage(langCode: String) {
        context.streamerDataStore.edit { it[Keys.APP_LANGUAGE] = langCode }
    }

    suspend fun saveResolverKey(
        provider: ResolverProvider,
        apiKey: String,
        isVerified: Boolean = false,
        accountSummary: String? = null
    ) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.resolverKey(provider)] = apiKey.trim()
            prefs[Keys.resolverVerified(provider)] = isVerified
            if (accountSummary != null) {
                prefs[Keys.resolverSummary(provider)] = accountSummary
            } else {
                prefs.remove(Keys.resolverSummary(provider))
            }
        }
    }

    suspend fun setSubtitleLanguage(langCode: String) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_LANG] = langCode }
    }

    suspend fun setSubtitleScale(scale: Float) {
        context.streamerDataStore.edit { it[Keys.SUBTITLE_SCALE] = scale }
    }

    suspend fun setPreferExternalPlayer(prefer: Boolean) {
        context.streamerDataStore.edit { it[Keys.PREFER_EXTERNAL_PLAYER] = prefer }
    }

    suspend fun setAutoPlayNext(autoPlay: Boolean) {
        context.streamerDataStore.edit { it[Keys.AUTO_PLAY_NEXT] = autoPlay }
    }

    suspend fun saveTraktConfig(username: String, clientId: String, accessToken: String) {
        context.streamerDataStore.edit { prefs ->
            prefs[Keys.TRAKT_USERNAME] = username.trim()
            prefs[Keys.TRAKT_CLIENT_ID] = clientId.trim()
            prefs[Keys.TRAKT_ACCESS_TOKEN] = accessToken.trim()
        }
    }
}
