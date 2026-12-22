package com.tallyzero.app.core.config

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.concurrent.atomic.AtomicReference

interface ServerUrlProvider {
    fun currentBaseUrl(): String
}

class ServerConfigStore(
    private val dataStore: DataStore<Preferences>,
    defaultUrl: String = ServerUrlValidator.DEFAULT_SERVER_URL,
) : ServerUrlProvider {
    private val keyServerUrl = stringPreferencesKey("server_base_url")
    private val cachedUrl = AtomicReference(defaultUrl)

    val serverUrlFlow: Flow<String> = dataStore.data.map { prefs ->
        val stored = prefs[keyServerUrl] ?: defaultUrl
        cachedUrl.set(stored)
        stored
    }

    override fun currentBaseUrl(): String = cachedUrl.get()

    suspend fun loadInitial(): String {
        val url = serverUrlFlow.first()
        cachedUrl.set(url)
        return url
    }

    suspend fun saveServerUrl(rawUrl: String): UrlValidationResult {
        return when (val result = ServerUrlValidator.validateAndNormalize(rawUrl)) {
            is UrlValidationResult.Invalid -> result
            is UrlValidationResult.Valid -> {
                cachedUrl.set(result.normalizedUrl)
                dataStore.edit { prefs ->
                    prefs[keyServerUrl] = result.normalizedUrl
                }
                result
            }
        }
    }
}
