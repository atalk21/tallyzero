package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.tallyzero.app.core.config.ServerConfigStore
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.feature.auth.AuthRepository
import com.tallyzero.app.feature.auth.HealthCheckOutcome
import com.tallyzero.app.feature.auth.LoginOutcome
import com.tallyzero.app.feature.auth.SimpleOutcome
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class AuthRepositoryAndRefreshTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    private class TestCipher : TokenCipher {
        override fun encrypt(plaintext: String): String =
            Base64.getEncoder().encodeToString(plaintext.reversed().toByteArray(Charsets.UTF_8))

        override fun decrypt(ciphertext: String): String =
            String(Base64.getDecoder().decode(ciphertext), Charsets.UTF_8).reversed()
    }

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun createEnv(scope: TestScope, onSessionExpired: () -> Unit = {}): Triple<AuthRepository, EncryptedTokenStore, ServerConfigStore> {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope.backgroundScope,
            produceFile = { File(tempFolder.newFolder(), "app.preferences_pb") },
        )
        val serverUrl = server.url("").toString().trimEnd('/')
        val serverConfigStore = ServerConfigStore(dataStore, defaultUrl = serverUrl)
        val tokenStore = EncryptedTokenStore(dataStore, TestCipher())
        val api = NetworkFactory.createAuthApi(
            serverUrlProvider = serverConfigStore,
            tokenStore = tokenStore,
            onSessionExpired = onSessionExpired,
        )
        val repo = AuthRepository(api, tokenStore, serverConfigStore, deviceLabel = "UnitTest")
        return Triple(repo, tokenStore, serverConfigStore)
    }

    @Test
    fun healthCheckSucceedsOn200OkAndReportsDegradedOn503() = runTest {
        val (repo, _, _) = createEnv(this)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"ok","app":"TallyZero","version":"1.2.0","database":"ok","schema_revision":"0008"}""")
        )
        val healthy = repo.checkHealth()
        assertTrue(healthy is HealthCheckOutcome.Healthy)
        assertEquals("1.2.0", (healthy as HealthCheckOutcome.Healthy).health.version)
        assertEquals("/api/v1/health", server.takeRequest().path)

        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setBody("""{"status":"degraded","app":"TallyZero","version":"1.2.0","database":"unavailable"}""")
        )
        val degraded = repo.checkHealth()
        assertTrue(degraded is HealthCheckOutcome.Unhealthy)
    }

    @Test
    fun loginStoresEncryptedTokensAndReturnsAuthenticatedUser() = runTest {
        val (repo, tokenStore, _) = createEnv(this)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{
                      "access_token":"acc-1",
                      "refresh_token":"ref-1",
                      "token_type":"bearer",
                      "expires_in":900,
                      "session_id":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                      "user":{"id":"u-1","email":"alex@example.com","display_name":"Alex","totp_enabled":false,"created_at":"2026-01-01T00:00:00Z"}
                    }"""
                )
        )

        val outcome = repo.login("alex@example.com", "strong-password")
        assertTrue(outcome is LoginOutcome.Authenticated)
        assertEquals("alex@example.com", (outcome as LoginOutcome.Authenticated).user.email)

        val saved = tokenStore.getTokens()!!
        assertEquals("acc-1", saved.accessToken)
        assertEquals("ref-1", saved.refreshToken)
        assertEquals("/api/v1/auth/login", server.takeRequest().path)
    }

    @Test
    fun loginWith2faChallengeVerifiesCodeAgainst2faVerifyEndpoint() = runTest {
        val (repo, tokenStore, _) = createEnv(this)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"mfa_required":true,"mfa_token":"mfa-tok-99","expires_in":300}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{
                      "access_token":"acc-2fa",
                      "refresh_token":"ref-2fa",
                      "token_type":"bearer",
                      "expires_in":900,
                      "session_id":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
                      "user":{"id":"u-1","email":"alex@example.com","display_name":"Alex","totp_enabled":true,"created_at":"2026-01-01T00:00:00Z"}
                    }"""
                )
        )

        val step1 = repo.login("alex@example.com", "strong-password")
        assertTrue(step1 is LoginOutcome.TwoFactorRequired)
        assertEquals("mfa-tok-99", (step1 as LoginOutcome.TwoFactorRequired).mfaToken)
        assertNull(tokenStore.getTokens())

        val step2 = repo.verifyTwoFactor("mfa-tok-99", "123456")
        assertTrue(step2 is LoginOutcome.Authenticated)
        assertEquals("acc-2fa", tokenStore.getAccessToken())

        assertEquals("/api/v1/auth/login", server.takeRequest().path)
        val verifyReq = server.takeRequest()
        assertEquals("/api/v1/auth/2fa/verify", verifyReq.path)
        assertTrue(verifyReq.body.readUtf8().contains("123456"))
    }

    @Test
    fun unauthorized401TriggersRefreshPersistsRotatedTokensAndRetriesOnce() = runTest {
        val expiredCalls = AtomicInteger(0)
        val (repo, tokenStore, _) = createEnv(this) { expiredCalls.incrementAndGet() }

        tokenStore.saveTokens(AuthTokens(accessToken = "expired-acc", refreshToken = "old-ref"))

        // 1. /auth/me returns 401
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Token expired"}"""))
        // 2. /auth/refresh returns rotated tokens
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{
                      "access_token":"fresh-acc",
                      "refresh_token":"fresh-ref",
                      "token_type":"bearer",
                      "expires_in":900,
                      "session_id":"cccccccc-cccc-cccc-cccc-cccccccccccc",
                      "user":{"id":"u-1","email":"alex@example.com","display_name":"Alex","totp_enabled":true,"created_at":"2026-01-01T00:00:00Z"}
                    }"""
                )
        )
        // 3. Retried /auth/me succeeds with new Bearer token
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id":"u-1","email":"alex@example.com","display_name":"Alex","totp_enabled":true,"created_at":"2026-01-01T00:00:00Z"}""")
        )

        val user = repo.restoreSession()
        assertEquals("alex@example.com", user?.email)
        assertEquals(0, expiredCalls.get())
        assertEquals("fresh-acc", tokenStore.getAccessToken())
        assertEquals("fresh-ref", tokenStore.getRefreshToken())

        val req1 = server.takeRequest()
        assertEquals("/api/v1/auth/me", req1.path)
        assertEquals("Bearer expired-acc", req1.getHeader("Authorization"))

        val req2 = server.takeRequest()
        assertEquals("/api/v1/auth/refresh", req2.path)
        assertTrue(req2.body.readUtf8().contains("old-ref"))

        val req3 = server.takeRequest()
        assertEquals("/api/v1/auth/me", req3.path)
        assertEquals("Bearer fresh-acc", req3.getHeader("Authorization"))
    }

    @Test
    fun failedRefreshOn401ClearsStoredTokensAndInvokesSessionExpiredCallback() = runTest {
        val expiredCalls = AtomicInteger(0)
        val (repo, tokenStore, _) = createEnv(this) { expiredCalls.incrementAndGet() }

        tokenStore.saveTokens(AuthTokens(accessToken = "expired-acc", refreshToken = "revoked-ref"))

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Token expired"}"""))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Invalid refresh token"}"""))

        val user = repo.restoreSession()
        assertNull(user)
        assertNull(tokenStore.getTokens())
        assertEquals(1, expiredCalls.get())
    }

    @Test
    fun logoutSendsRefreshTokenToServerAndClearsLocalTokens() = runTest {
        val (repo, tokenStore, _) = createEnv(this)
        tokenStore.saveTokens(AuthTokens(accessToken = "acc-live", refreshToken = "ref-live"))

        server.enqueue(MockResponse().setResponseCode(204))

        repo.logout()
        assertNull(tokenStore.getTokens())

        val req = server.takeRequest()
        assertEquals("/api/v1/auth/logout", req.path)
        assertEquals("Bearer acc-live", req.getHeader("Authorization"))
        assertTrue(req.body.readUtf8().contains("ref-live"))
    }

    @Test
    fun passwordResetRequestPostsToPasswordResetRequestEndpoint() = runTest {
        val (repo, _, _) = createEnv(this)
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setBody("""{"detail":"If an account exists for that email, a reset link has been issued."}""")
        )

        val result = repo.requestPasswordReset("alex@example.com")
        assertTrue(result is SimpleOutcome.Success)
        assertEquals("/api/v1/auth/password-reset/request", server.takeRequest().path)
    }
}
