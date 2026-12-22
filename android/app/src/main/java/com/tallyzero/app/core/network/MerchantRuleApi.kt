package com.tallyzero.app.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path

@Serializable
data class MerchantRuleDto(
    val id: String,
    @SerialName("merchant_pattern") val merchantPattern: String,
    @SerialName("match_type") val matchType: String = "contains",
    @SerialName("category_group_name") val categoryGroupName: String,
    @SerialName("line_item_name") val lineItemName: String,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    @SerialName("applied_count") val appliedCount: Int = 0,
)

@Serializable
data class MerchantRuleCreateRequestDto(
    @SerialName("merchant_pattern") val merchantPattern: String,
    @SerialName("match_type") val matchType: String = "contains",
    @SerialName("category_group_name") val categoryGroupName: String,
    @SerialName("line_item_name") val lineItemName: String,
    @SerialName("apply_to_existing_uncategorized") val applyToExistingUncategorized: Boolean = false,
)

interface MerchantRuleApi {
    @GET("api/v1/merchant-rules")
    suspend fun listMerchantRules(): List<MerchantRuleDto>

    @POST("api/v1/merchant-rules")
    suspend fun upsertMerchantRule(@Body body: MerchantRuleCreateRequestDto): MerchantRuleDto

    @DELETE("api/v1/merchant-rules/{ruleId}")
    suspend fun deleteMerchantRule(@Path("ruleId") ruleId: String): Response<Unit>
}
