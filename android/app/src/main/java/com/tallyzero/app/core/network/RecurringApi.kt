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
data class RecurringBillDto(
    val id: String,
    val name: String,
    @SerialName("category_group_name") val categoryGroupName: String? = null,
    @SerialName("amount_cents") val amountCents: Long,
    @SerialName("due_day") val dueDay: Int,
    val cadence: String = "monthly",
    @SerialName("due_month") val dueMonth: Int? = null,
    @SerialName("last_paid_amount_cents") val lastPaidAmountCents: Long? = null,
    @SerialName("monthly_set_aside_cents") val monthlySetAsideCents: Long? = null,
    @SerialName("next_due_date") val nextDueDate: String? = null,
    @SerialName("line_item_name") val lineItemName: String? = null,
    @SerialName("is_active") val isActive: Boolean = true,
    val version: Int = 1,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
)

@Serializable
data class RecurringBillCreateRequestDto(
    val name: String,
    @SerialName("category_group_name") val categoryGroupName: String? = null,
    @SerialName("amount_cents") val amountCents: Long,
    @SerialName("due_day") val dueDay: Int,
    val cadence: String = "monthly",
    @SerialName("due_month") val dueMonth: Int? = null,
    @SerialName("last_paid_amount_cents") val lastPaidAmountCents: Long? = null,
    @SerialName("line_item_name") val lineItemName: String? = null,
    @SerialName("is_active") val isActive: Boolean = true,
    val id: String? = null,
)

@Serializable
data class RecurringBillUpdateRequestDto(
    val version: Int,
    val name: String? = null,
    @SerialName("category_group_name") val categoryGroupName: String? = null,
    @SerialName("amount_cents") val amountCents: Long? = null,
    @SerialName("due_day") val dueDay: Int? = null,
    val cadence: String? = null,
    @SerialName("due_month") val dueMonth: Int? = null,
    @SerialName("last_paid_amount_cents") val lastPaidAmountCents: Long? = null,
    /** Empty string clears the designation (nulls are omitted from JSON). */
    @SerialName("line_item_name") val lineItemName: String? = null,
    @SerialName("is_active") val isActive: Boolean? = null,
)

@Serializable
data class ApplyRecurringResultDto(
    @SerialName("added_count") val addedCount: Int,
    @SerialName("skipped_count") val skippedCount: Int,
    val budget: BudgetDetailDto,
)

interface RecurringApi {
    @GET("api/v1/recurring-bills")
    suspend fun listRecurringBills(
        @Query("updated_since") updatedSince: String? = null,
    ): List<RecurringBillDto>

    @POST("api/v1/recurring-bills")
    suspend fun createRecurringBill(@Body body: RecurringBillCreateRequestDto): RecurringBillDto

    @PATCH("api/v1/recurring-bills/{billId}")
    suspend fun updateRecurringBill(
        @Path("billId") billId: String,
        @Body body: RecurringBillUpdateRequestDto,
    ): RecurringBillDto

    @DELETE("api/v1/recurring-bills/{billId}")
    suspend fun deleteRecurringBill(
        @Path("billId") billId: String,
        @Query("version") version: Int? = null,
    ): Response<Unit>

    @POST("api/v1/budgets/{budgetId}/apply-recurring")
    suspend fun applyRecurringToBudget(@Path("budgetId") budgetId: String): ApplyRecurringResultDto
}
