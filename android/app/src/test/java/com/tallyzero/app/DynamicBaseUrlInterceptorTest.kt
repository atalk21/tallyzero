package com.tallyzero.app

import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.network.DynamicBaseUrlInterceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class DynamicBaseUrlInterceptorTest {
    private lateinit var serverA: MockWebServer
    private lateinit var serverB: MockWebServer

    @Before
    fun setUp() {
        serverA = MockWebServer().apply { start() }
        serverB = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        serverA.shutdown()
        serverB.shutdown()
    }

    @Test
    fun switchesTargetServerDynamicallyAndPreservesSubpath() {
        val activeUrl = AtomicReference(serverA.url("").toString().trimEnd('/'))
        val provider = object : ServerUrlProvider {
            override fun currentBaseUrl(): String = activeUrl.get()
        }

        val client = OkHttpClient.Builder()
            .addInterceptor(DynamicBaseUrlInterceptor(provider))
            .build()

        serverA.enqueue(MockResponse().setBody("from-A"))
        serverB.enqueue(MockResponse().setBody("from-B"))

        val req = Request.Builder()
            .url("https://placeholder.tallyzero.invalid/api/v1/health?check=1")
            .build()

        val respA = client.newCall(req).execute().use { it.body!!.string() }
        assertEquals("from-A", respA)
        assertEquals("/api/v1/health?check=1", serverA.takeRequest().path)

        // Point to serverB under a reverse-proxy subpath
        activeUrl.set(serverB.url("/tally").toString().trimEnd('/'))

        val respB = client.newCall(req).execute().use { it.body!!.string() }
        assertEquals("from-B", respB)
        assertEquals("/tally/api/v1/health?check=1", serverB.takeRequest().path)
    }
}
