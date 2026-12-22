package com.tallyzero.app.core.network

import com.tallyzero.app.core.security.EncryptedTokenStore
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response

class AuthHeaderInterceptor(
    private val tokenStore: EncryptedTokenStore,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (original.header(HEADER_NO_AUTH) == "true") {
            val cleaned = original.newBuilder()
                .removeHeader(HEADER_NO_AUTH)
                .build()
            return chain.proceed(cleaned)
        }

        val token = tokenStore.getCachedAccessToken()
            ?: runBlocking { tokenStore.getAccessToken() }

        val request = if (!token.isNullOrBlank() && original.header("Authorization") == null) {
            original.newBuilder()
                .header("Authorization", "Bearer $token")
                .build()
        } else {
            original
        }
        return chain.proceed(request)
    }

    companion object {
        const val HEADER_NO_AUTH = "X-TallyZero-No-Auth"
    }
}
