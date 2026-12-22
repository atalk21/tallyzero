package com.tallyzero.app.core.network

import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.POST

interface AuthApi {
    @Headers("${AuthHeaderInterceptor.HEADER_NO_AUTH}: true")
    @GET("api/v1/health")
    suspend fun health(): Response<HealthResponseDto>

    @Headers("${AuthHeaderInterceptor.HEADER_NO_AUTH}: true")
    @POST("api/v1/auth/register")
    suspend fun register(@Body body: RegisterRequestDto): TokenResponseDto

    @Headers("${AuthHeaderInterceptor.HEADER_NO_AUTH}: true")
    @POST("api/v1/auth/login")
    suspend fun login(@Body body: LoginRequestDto): LoginResponseDto

    @Headers("${AuthHeaderInterceptor.HEADER_NO_AUTH}: true")
    @POST("api/v1/auth/2fa/verify")
    suspend fun verifyTwoFactor(@Body body: MfaVerifyRequestDto): TokenResponseDto

    @Headers("${AuthHeaderInterceptor.HEADER_NO_AUTH}: true")
    @POST("api/v1/auth/refresh")
    suspend fun refresh(@Body body: RefreshRequestDto): TokenResponseDto

    @POST("api/v1/auth/logout")
    suspend fun logout(@Body body: LogoutRequestDto): Response<Unit>

    @GET("api/v1/auth/me")
    suspend fun me(): UserDto

    @GET("api/v1/auth/2fa/devices")
    suspend fun getTotpDevices(): TotpDevicesResponseDto

    @Headers("${AuthHeaderInterceptor.HEADER_NO_AUTH}: true")
    @POST("api/v1/auth/password-reset/request")
    suspend fun requestPasswordReset(@Body body: PasswordResetRequestDto): MessageResponseDto

    @Headers("${AuthHeaderInterceptor.HEADER_NO_AUTH}: true")
    @POST("api/v1/auth/password-reset/confirm")
    suspend fun confirmPasswordReset(@Body body: PasswordResetConfirmRequestDto): MessageResponseDto
}
