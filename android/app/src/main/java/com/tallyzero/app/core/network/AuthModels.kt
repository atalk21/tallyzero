package com.tallyzero.app.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class HealthResponseDto(
    val status: String,
    val app: String = "TallyZero",
    val version: String = "",
    val database: String = "",
    @SerialName("schema_revision") val schemaRevision: String? = null,
)

@Serializable
data class RegisterRequestDto(
    val email: String,
    val password: String,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("device_label") val deviceLabel: String? = null,
)

@Serializable
data class LoginRequestDto(
    val email: String,
    val password: String,
    @SerialName("device_label") val deviceLabel: String? = null,
)

@Serializable
data class MfaVerifyRequestDto(
    @SerialName("mfa_token") val mfaToken: String,
    val code: String,
    @SerialName("device_label") val deviceLabel: String? = null,
)

@Serializable
data class RefreshRequestDto(
    @SerialName("refresh_token") val refreshToken: String,
)

@Serializable
data class LogoutRequestDto(
    @SerialName("refresh_token") val refreshToken: String? = null,
)

@Serializable
data class PasswordResetRequestDto(
    val email: String,
)

@Serializable
data class PasswordResetConfirmRequestDto(
    val token: String,
    @SerialName("new_password") val newPassword: String,
)

@Serializable
data class UserDto(
    val id: String,
    val email: String,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("totp_enabled") val totpEnabled: Boolean = false,
    @SerialName("created_at") val createdAt: String = "",
)

@Serializable
data class TokenResponseDto(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("token_type") val tokenType: String = "bearer",
    @SerialName("expires_in") val expiresIn: Int = 900,
    @SerialName("session_id") val sessionId: String? = null,
    val user: UserDto,
)

/**
 * Union DTO for POST /api/v1/auth/login, which returns either
 * TokenResponse or MfaRequiredResponse (200 OK).
 */
@Serializable
data class LoginResponseDto(
    @SerialName("mfa_required") val mfaRequired: Boolean = false,
    @SerialName("mfa_token") val mfaToken: String? = null,
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("token_type") val tokenType: String? = null,
    @SerialName("expires_in") val expiresIn: Int? = null,
    @SerialName("session_id") val sessionId: String? = null,
    val user: UserDto? = null,
)

@Serializable
data class MessageResponseDto(
    val detail: String,
)

@Serializable
data class ProblemDetailsDto(
    val type: String? = null,
    val title: String? = null,
    val status: Int? = null,
    val detail: String? = null,
)

@Serializable
data class TotpDeviceDto(
    val id: String,
    val label: String,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("last_used_at") val lastUsedAt: String? = null,
)

@Serializable
data class TotpDevicesResponseDto(
    @SerialName("totp_enabled") val totpEnabled: Boolean = false,
    @SerialName("recovery_codes_remaining") val recoveryCodesRemaining: Int = 0,
    val devices: List<TotpDeviceDto> = emptyList(),
)
