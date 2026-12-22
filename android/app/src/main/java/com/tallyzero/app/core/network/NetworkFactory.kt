package com.tallyzero.app.core.network

import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.security.EncryptedTokenStore
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit

data class ApiClients(
    val json: Json,
    val okHttpClient: OkHttpClient,
    val authApi: AuthApi,
    val syncApi: SyncApi,
    val budgetApi: BudgetApi,
    val transactionApi: TransactionApi,
    val recurringApi: RecurringApi,
    val reportsApi: ReportsApi,
    val simpleFinApi: SimpleFinApi,
    val merchantRuleApi: MerchantRuleApi,
)

object NetworkFactory {
    // Placeholder base URL; DynamicBaseUrlInterceptor rewrites every call to the live configured server.
    const val PLACEHOLDER_BASE_URL = "https://placeholder.tallyzero.invalid/"

    fun createJson(): Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun createClients(
        serverUrlProvider: ServerUrlProvider,
        tokenStore: EncryptedTokenStore,
        onSessionExpired: () -> Unit,
        json: Json = createJson(),
    ): ApiClients {
        val dynamicBaseUrlInterceptor = DynamicBaseUrlInterceptor(serverUrlProvider)

        val refreshClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .addInterceptor(dynamicBaseUrlInterceptor)
            .build()

        val authenticator = TokenRefreshAuthenticator(
            tokenStore = tokenStore,
            refreshClient = refreshClient,
            json = json,
            onSessionExpired = onSessionExpired,
        )

        val apiClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(dynamicBaseUrlInterceptor)
            .addInterceptor(AuthHeaderInterceptor(tokenStore))
            .authenticator(authenticator)
            .build()

        val retrofit = Retrofit.Builder()
            .baseUrl(PLACEHOLDER_BASE_URL)
            .client(apiClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()

        return ApiClients(
            json = json,
            okHttpClient = apiClient,
            authApi = retrofit.create(AuthApi::class.java),
            syncApi = retrofit.create(SyncApi::class.java),
            budgetApi = retrofit.create(BudgetApi::class.java),
            transactionApi = retrofit.create(TransactionApi::class.java),
            recurringApi = retrofit.create(RecurringApi::class.java),
            reportsApi = retrofit.create(ReportsApi::class.java),
            simpleFinApi = retrofit.create(SimpleFinApi::class.java),
            merchantRuleApi = retrofit.create(MerchantRuleApi::class.java),
        )
    }

    fun createAuthApi(
        serverUrlProvider: ServerUrlProvider,
        tokenStore: EncryptedTokenStore,
        onSessionExpired: () -> Unit,
        json: Json = createJson(),
    ): AuthApi = createClients(
        serverUrlProvider = serverUrlProvider,
        tokenStore = tokenStore,
        onSessionExpired = onSessionExpired,
        json = json,
    ).authApi
}
