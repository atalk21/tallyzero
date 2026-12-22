package com.tallyzero.app.core.network

import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route

/**
 * Handles 401 responses with synchronized single-flight refresh against POST /api/v1/auth/refresh.
 * Retries the failed request at most once. If refresh fails, clears stored tokens and invokes
 * [onSessionExpired] so the UI transitions cleanly to the sign-in screen.
 */
class TokenRefreshAuthenticator(
    private val tokenStore: EncryptedTokenStore,
    private val refreshClient: OkHttpClient,
    private val json: Json,
    private val onSessionExpired: () -> Unit,
) : Authenticator {

    private val lock = Any()

    override fun authenticate(route: Route?, response: Response): Request? {
        val failedRequest = response.request

        // Never attempt refresh for auth endpoints or already-retried requests
        val path = failedRequest.url.encodedPath
        if (
            failedRequest.header(HEADER_RETRY_ATTEMPTED) != null ||
            path.endsWith("/auth/refresh") ||
            path.endsWith("/auth/login") ||
            path.endsWith("/auth/register") ||
            path.endsWith("/auth/2fa/verify") ||
            responseCount(response) >= 2
        ) {
            return null
        }

        val failedToken = failedRequest.header("Authorization")
            ?.removePrefix("Bearer ")
            ?.trim()

        synchronized(lock) {
            val currentTokens = runBlocking { tokenStore.getTokens() }
            if (currentTokens == null) {
                onSessionExpired()
                return null
            }

            // If another concurrent request already rotated the access token, reuse it immediately
            if (failedToken != null && currentTokens.accessToken != failedToken) {
                return failedRequest.newBuilder()
                    .header("Authorization", "Bearer ${currentTokens.accessToken}")
                    .header(HEADER_RETRY_ATTEMPTED, "1")
                    .build()
            }

            // Perform single-flight refresh
            val refreshed = performRefresh(currentTokens.refreshToken)
            if (refreshed == null) {
                runBlocking { tokenStore.clear() }
                onSessionExpired()
                return null
            }

            runBlocking {
                tokenStore.saveTokens(
                    AuthTokens(
                        accessToken = refreshed.accessToken,
                        refreshToken = refreshed.refreshToken,
                        sessionId = refreshed.sessionId,
                    )
                )
            }

            return failedRequest.newBuilder()
                .header("Authorization", "Bearer ${refreshed.accessToken}")
                .header(HEADER_RETRY_ATTEMPTED, "1")
                .build()
        }
    }

    private fun performRefresh(refreshToken: String): TokenResponseDto? {
        val payload = json.encodeToString(RefreshRequestDto(refreshToken = refreshToken))
        val request = Request.Builder()
            .url("https://placeholder.tallyzero.invalid/api/v1/auth/refresh")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            refreshClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                json.decodeFromString<TokenResponseDto>(body)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun responseCount(response: Response): Int {
        var count = 1
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }

    companion object {
        private const val HEADER_RETRY_ATTEMPTED = "X-TallyZero-Auth-Retry"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
