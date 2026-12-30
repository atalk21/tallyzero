package com.tallyzero.app.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

@Serializable
data class SplitInputDto(
    @SerialName("line_item_id") val lineItemId: String,
    @SerialName("amount_cents") val amountCents: Long,
    val memo: String? = null,
)

@Serializable
data class SplitOutDto(
    val id: String,
    @SerialName("line_item_id") val lineItemId: String,
    @SerialName("line_item_name") val lineItemName: String? = null,
    @SerialName("group_id") val groupId: String? = null,
    @SerialName("group_name") val groupName: String? = null,
    @SerialName("amount_cents") val amountCents: Long,
    val memo: String? = null,
)

@Serializable
data class TransactionDto(
    val id: String,
    @SerialName("budget_id") val budgetId: String,
    val kind: String,
    @SerialName("occurred_on") val occurredOn: String,
    val merchant: String? = null,
    val memo: String? = null,
    @SerialName("total_cents") val totalCents: Long,
    @SerialName("is_transfer") val isTransfer: Boolean = false,
    @SerialName("is_pending") val isPending: Boolean = false,
    @SerialName("import_hash") val importHash: String? = null,
    val version: Int = 1,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    val splits: List<SplitOutDto> = emptyList(),
)

@Serializable
data class TransactionListDto(
    val items: List<TransactionDto> = emptyList(),
    val total: Int = 0,
    val limit: Int = 50,
    val offset: Int = 0,
)

@Serializable
data class TransactionCreateRequestDto(
    @SerialName("budget_id") val budgetId: String,
    val kind: String,
    @SerialName("occurred_on") val occurredOn: String,
    val merchant: String? = null,
    val memo: String? = null,
    @SerialName("total_cents") val totalCents: Long,
    @SerialName("is_transfer") val isTransfer: Boolean = false,
    @SerialName("is_pending") val isPending: Boolean = false,
    val splits: List<SplitInputDto>,
    val id: String? = null,
)

@Serializable
data class TransactionUpdateRequestDto(
    val version: Int,
    @SerialName("budget_id") val budgetId: String? = null,
    val kind: String? = null,
    @SerialName("occurred_on") val occurredOn: String? = null,
    val merchant: String? = null,
    val memo: String? = null,
    @SerialName("total_cents") val totalCents: Long? = null,
    @SerialName("is_transfer") val isTransfer: Boolean? = null,
    @SerialName("is_pending") val isPending: Boolean? = null,
    val splits: List<SplitInputDto>? = null,
)

interface TransactionApi {
    @GET("api/v1/transactions")
    suspend fun listTransactions(
        @Query("budget_id") budgetId: String? = null,
        @Query("year") year: Int? = null,
        @Query("month") month: Int? = null,
        @Query("line_item_id") lineItemId: String? = null,
        @Query("kind") kind: String? = null,
        @Query("is_transfer") isTransfer: Boolean? = null,
        @Query("is_pending") isPending: Boolean? = null,
        @Query("q") query: String? = null,
        @Query("from_date") fromDate: String? = null,
        @Query("to_date") toDate: String? = null,
        @Query("limit") limit: Int = 200,
        @Query("offset") offset: Int = 0,
    ): TransactionListDto

    @GET("api/v1/transactions/{txId}")
    suspend fun getTransaction(@Path("txId") txId: String): TransactionDto

    @POST("api/v1/transactions")
    suspend fun createTransaction(@Body body: TransactionCreateRequestDto): TransactionDto

    @PATCH("api/v1/transactions/{txId}")
    suspend fun updateTransaction(
        @Path("txId") txId: String,
        @Body body: TransactionUpdateRequestDto,
    ): TransactionDto

    @DELETE("api/v1/transactions/{txId}")
    suspend fun deleteTransaction(
        @Path("txId") txId: String,
        @Query("version") version: Int? = null,
    ): Response<Unit>
}
