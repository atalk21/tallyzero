package com.tallyzero.app.core.network

import com.tallyzero.app.core.config.ServerUrlProvider
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Rewrites every outgoing request's scheme, host, port, and optional base path prefix
 * from the live [ServerUrlProvider], so updating the Server Address in UI immediately
 * applies to all Retrofit calls without rebuilding OkHttpClient.
 */
class DynamicBaseUrlInterceptor(
    private val serverUrlProvider: ServerUrlProvider,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val configured = serverUrlProvider.currentBaseUrl().trimEnd('/')
        val baseUrl = configured.toHttpUrlOrNull()
            ?: throw IOException("Invalid server URL configured: $configured")

        val basePathSegments = baseUrl.pathSegments.filter { it.isNotEmpty() }
        val requestPathSegments = original.url.pathSegments.filter { it.isNotEmpty() }

        val newUrlBuilder = original.url.newBuilder()
            .scheme(baseUrl.scheme)
            .host(baseUrl.host)
            .port(baseUrl.port)

        // Clear existing path segments and prepend base path prefix (if self-hosted under a subpath)
        for (i in original.url.pathSegments.size - 1 downTo 0) {
            newUrlBuilder.removePathSegment(i)
        }
        basePathSegments.forEach { newUrlBuilder.addPathSegment(it) }
        requestPathSegments.forEach { newUrlBuilder.addPathSegment(it) }

        val updatedRequest = original.newBuilder()
            .url(newUrlBuilder.build())
            .build()

        return chain.proceed(updatedRequest)
    }
}
