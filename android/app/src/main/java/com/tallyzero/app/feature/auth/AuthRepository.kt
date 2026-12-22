package com.tallyzero.app.feature.auth

import com.tallyzero.app.core.config.ServerConfigStore
import com.tallyzero.app.core.config.UrlValidationResult
import com.tallyzero.app.core.network.ApiErrorParser
import com.tallyzero.app.core.network.AuthApi
import com.tallyzero.app.core.network.HealthResponseDto
import com.tallyzero.app.core.network.LoginRequestDto
import com.tallyzero.app.core.network.LogoutRequestDto
import com.tallyzero.app.core.network.MfaVerifyRequestDto
import com.tallyzero.app.core.network.PasswordResetConfirmRequestDto
import com.tallyzero.app.core.network.PasswordResetRequestDto
import com.tallyzero.app.core.network.RegisterRequestDto
import com.tallyzero.app.core.network.TokenResponseDto
import com.tallyzero.app.core.network.UserDto
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore

sealed interface LoginOutcome {
    data class Authenticated(val user: UserDto) : LoginOutcome
    data class TwoFactorRequired(val mfaToken: String, val expiresInSeconds: Int) : LoginOutcome
    data class Error(val message: String) : LoginOutcome
}

sealed interface HealthCheckOutcome {
    data class Healthy(val health: HealthResponseDto) : HealthCheckOutcome
    data class Unhealthy(val message: String) : HealthCheckOutcome
}

sealed interface SimpleOutcome {
    data class Success(val message: String) : SimpleOutcome
    data class Error(val message: String) : SimpleOutcome
}

class AuthRepository(
    private val authApi: AuthApi,
    private val tokenStore: EncryptedTokenStore,
    private val serverConfigStore: ServerConfigStore,
    private val deviceLabel: String = "TallyZero Android",
    private val onClearLocalData: suspend () -> Unit = {},
) {
    suspend fun updateServerUrl(rawUrl: String): UrlValidationResult {
        val previous = serverConfigStore.currentBaseUrl()
        val result = serverConfigStore.saveServerUrl(rawUrl)
        if (result is UrlValidationResult.Valid && result.normalizedUrl != previous) {
            onClearLocalData()
        }
        return result
    }

    suspend fun checkHealth(rawUrl: String? = null): HealthCheckOutcome {
        if (rawUrl != null) {
            when (val validation = updateServerUrl(rawUrl)) {
                is UrlValidationResult.Invalid -> return HealthCheckOutcome.Unhealthy(validation.message)
                is UrlValidationResult.Valid -> Unit
            }
        }
        return try {
            val response = authApi.health()
            val body = response.body()
            if (response.isSuccessful && body != null && body.status == "ok") {
                HealthCheckOutcome.Healthy(body)
            } else {
                val detail = body?.let { "Server status: ${it.status} (DB: ${it.database})" }
                    ?: "Server returned HTTP ${response.code()}"
                HealthCheckOutcome.Unhealthy(detail)
            }
        } catch (t: Throwable) {
            HealthCheckOutcome.Unhealthy(ApiErrorParser.fromThrowable(t, "Unable to reach server"))
        }
    }

    suspend fun restoreSession(): UserDto? {
        val tokens = tokenStore.getTokens() ?: return null
        if (tokens.accessToken.isBlank()) return null
        return try {
            authApi.me()
        } catch (_: Throwable) {
            // TokenRefreshAuthenticator handles 401 refresh; if still failing, leave signed out
            null
        }
    }

    suspend fun login(email: String, password: String): LoginOutcome {
        return try {
            val response = authApi.login(
                LoginRequestDto(
                    email = email.trim(),
                    password = password,
                    deviceLabel = deviceLabel,
                )
            )
            if (response.mfaRequired && !response.mfaToken.isNullOrBlank()) {
                LoginOutcome.TwoFactorRequired(
                    mfaToken = response.mfaToken,
                    expiresInSeconds = response.expiresIn ?: 300,
                )
            } else if (!response.accessToken.isNullOrBlank() && !response.refreshToken.isNullOrBlank() && response.user != null) {
                tokenStore.saveTokens(
                    AuthTokens(
                        accessToken = response.accessToken,
                        refreshToken = response.refreshToken,
                        sessionId = response.sessionId,
                    )
                )
                LoginOutcome.Authenticated(response.user)
            } else {
                LoginOutcome.Error("Unexpected response from server.")
            }
        } catch (t: Throwable) {
            LoginOutcome.Error(ApiErrorParser.fromThrowable(t, "Sign in failed"))
        }
    }

    suspend fun verifyTwoFactor(mfaToken: String, code: String): LoginOutcome {
        return try {
            val response: TokenResponseDto = authApi.verifyTwoFactor(
                MfaVerifyRequestDto(
                    mfaToken = mfaToken,
                    code = code.trim(),
                    deviceLabel = deviceLabel,
                )
            )
            tokenStore.saveTokens(
                AuthTokens(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken,
                    sessionId = response.sessionId,
                )
            )
            LoginOutcome.Authenticated(response.user)
        } catch (t: Throwable) {
            LoginOutcome.Error(ApiErrorParser.fromThrowable(t, "Verification failed"))
        }
    }

    suspend fun register(email: String, password: String, displayName: String?): LoginOutcome {
        return try {
            val response = authApi.register(
                RegisterRequestDto(
                    email = email.trim(),
                    password = password,
                    displayName = displayName?.trim()?.takeIf { it.isNotEmpty() },
                    deviceLabel = deviceLabel,
                )
            )
            tokenStore.saveTokens(
                AuthTokens(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken,
                    sessionId = response.sessionId,
                )
            )
            LoginOutcome.Authenticated(response.user)
        } catch (t: Throwable) {
            LoginOutcome.Error(ApiErrorParser.fromThrowable(t, "Registration failed"))
        }
    }

    suspend fun requestPasswordReset(email: String): SimpleOutcome {
        return try {
            val resp = authApi.requestPasswordReset(PasswordResetRequestDto(email = email.trim()))
            SimpleOutcome.Success(resp.detail)
        } catch (t: Throwable) {
            SimpleOutcome.Error(ApiErrorParser.fromThrowable(t, "Could not request password reset"))
        }
    }

    suspend fun confirmPasswordReset(token: String, newPassword: String): SimpleOutcome {
        return try {
            val resp = authApi.confirmPasswordReset(
                PasswordResetConfirmRequestDto(
                    token = token.trim(),
                    newPassword = newPassword,
                )
            )
            SimpleOutcome.Success(resp.detail)
        } catch (t: Throwable) {
            SimpleOutcome.Error(ApiErrorParser.fromThrowable(t, "Could not reset password"))
        }
    }

    suspend fun logout() {
        val refreshToken = tokenStore.getRefreshToken()
        try {
            authApi.logout(LogoutRequestDto(refreshToken = refreshToken))
        } catch (_: Throwable) {
            // Always clear local session and offline cache even if server is unreachable
        } finally {
            tokenStore.clear()
            onClearLocalData()
        }
    }

    suspend fun clearLocalSession() {
        tokenStore.clear()
        onClearLocalData()
    }
}
