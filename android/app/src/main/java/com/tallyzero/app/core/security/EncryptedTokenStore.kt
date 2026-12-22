package com.tallyzero.app.core.security

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AuthTokens(
    val accessToken: String,
    val refreshToken: String,
    val sessionId: String? = null,
)

class EncryptedTokenStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
) {
    private val mutex = Mutex()

    @Volatile
    private var cachedTokens: AuthTokens? = null

    val hasTokensFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        !prefs[KEY_ACCESS_TOKEN].isNullOrBlank() && !prefs[KEY_REFRESH_TOKEN].isNullOrBlank()
    }

    suspend fun saveTokens(tokens: AuthTokens) = mutex.withLock {
        val encAccess = cipher.encrypt(tokens.accessToken)
        val encRefresh = cipher.encrypt(tokens.refreshToken)
        val encSession = tokens.sessionId?.let { cipher.encrypt(it) }
        dataStore.edit { prefs ->
            prefs[KEY_ACCESS_TOKEN] = encAccess
            prefs[KEY_REFRESH_TOKEN] = encRefresh
            if (encSession != null) {
                prefs[KEY_SESSION_ID] = encSession
            } else {
                prefs.remove(KEY_SESSION_ID)
            }
        }
        cachedTokens = tokens
    }

    suspend fun getTokens(): AuthTokens? = mutex.withLock {
        cachedTokens?.let { return it }
        val prefs = dataStore.data.first()
        val encAccess = prefs[KEY_ACCESS_TOKEN] ?: return null
        val encRefresh = prefs[KEY_REFRESH_TOKEN] ?: return null
        val encSession = prefs[KEY_SESSION_ID]
        return try {
            val tokens = AuthTokens(
                accessToken = cipher.decrypt(encAccess),
                refreshToken = cipher.decrypt(encRefresh),
                sessionId = encSession?.let { cipher.decrypt(it) },
            )
            cachedTokens = tokens
            tokens
        } catch (_: Exception) {
            // Key invalidated or corrupted blob — clear and require re-auth
            clearLocked()
            null
        }
    }

    fun getCachedAccessToken(): String? = cachedTokens?.accessToken

    suspend fun getAccessToken(): String? = getTokens()?.accessToken

    suspend fun getRefreshToken(): String? = getTokens()?.refreshToken

    suspend fun clear() = mutex.withLock {
        clearLocked()
    }

    private suspend fun clearLocked() {
        cachedTokens = null
        dataStore.edit { prefs ->
            prefs.remove(KEY_ACCESS_TOKEN)
            prefs.remove(KEY_REFRESH_TOKEN)
            prefs.remove(KEY_SESSION_ID)
        }
    }

    companion object {
        val KEY_ACCESS_TOKEN = stringPreferencesKey("enc_access_token")
        val KEY_REFRESH_TOKEN = stringPreferencesKey("enc_refresh_token")
        val KEY_SESSION_ID = stringPreferencesKey("enc_session_id")
    }
}
