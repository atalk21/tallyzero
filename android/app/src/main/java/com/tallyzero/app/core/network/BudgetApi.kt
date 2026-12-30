package com.tallyzero.app.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

@Serializable
data class BudgetSummaryDto(
    val id: String,
    val year: Int,
    val month: Int,
    @SerialName("currency_code") val currencyCode: String = "USD",
    @SerialName("period_start_date") val periodStartDate: String? = null,
    val version: Int = 1,
    @SerialName("updated_at") val updatedAt: String = "",
    @SerialName("planned_income_cents") val plannedIncomeCents: Long = 0L,
    @SerialName("planned_expense_cents") val plannedExpenseCents: Long = 0L,
    @SerialName("planned_savings_cents") val plannedSavingsCents: Long = 0L,
    @SerialName("planned_outflow_cents") val plannedOutflowCents: Long = 0L,
    @SerialName("left_to_budget_cents") val leftToBudgetCents: Long = 0L,
    val status: String = "unassigned",
    @SerialName("starting_checking_balance_cents") val startingCheckingBalanceCents: Long = 0L,
    @SerialName("actual_income_cents") val actualIncomeCents: Long = 0L,
    @SerialName("actual_spent_cents") val actualSpentCents: Long = 0L,
    @SerialName("transfer_in_cents") val transferInCents: Long = 0L,
    @SerialName("transfer_out_cents") val transferOutCents: Long = 0L,
    @SerialName("net_transfers_cents") val netTransfersCents: Long = 0L,
    @SerialName("checking_balance_cents") val checkingBalanceCents: Long = 0L,
    @SerialName("transaction_count") val transactionCount: Int = 0,
)

@Serializable
data class LineItemDto(
    val id: String,
    @SerialName("group_id") val groupId: String,
    @SerialName("budget_id") val budgetId: String,
    val name: String,
    @SerialName("planned_cents") val plannedCents: Long = 0L,
    @SerialName("actual_cents") val actualCents: Long = 0L,
    @SerialName("spent_cents") val spentCents: Long = 0L,
    @SerialName("remaining_cents") val remainingCents: Long = 0L,
    @SerialName("is_sinking_fund") val isSinkingFund: Boolean = false,
    @SerialName("sinking_target_cents") val sinkingTargetCents: Long? = null,
    @SerialName("sinking_carryover_cents") val sinkingCarryoverCents: Long = 0L,
    @SerialName("sinking_available_cents") val sinkingAvailableCents: Long? = null,
    @SerialName("due_day") val dueDay: Int? = null,
    @SerialName("recurring_bill_id") val recurringBillId: String? = null,
    @SerialName("auto_remainder") val autoRemainder: Boolean = false,
    @SerialName("archived_at") val archivedAt: String? = null,
    @SerialName("sort_order") val sortOrder: Int = 0,
    val version: Int = 1,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
)

@Serializable
data class CategoryGroupDto(
    val id: String,
    @SerialName("budget_id") val budgetId: String,
    val name: String,
    val kind: String,
    @SerialName("sort_order") val sortOrder: Int = 0,
    val version: Int = 1,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    @SerialName("planned_cents") val plannedCents: Long = 0L,
    @SerialName("actual_cents") val actualCents: Long = 0L,
    @SerialName("line_items") val lineItems: List<LineItemDto> = emptyList(),
)

@Serializable
data class BudgetDetailDto(
    val id: String,
    val year: Int,
    val month: Int,
    @SerialName("currency_code") val currencyCode: String = "USD",
    @SerialName("period_start_date") val periodStartDate: String? = null,
    val version: Int = 1,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    @SerialName("planned_income_cents") val plannedIncomeCents: Long = 0L,
    @SerialName("planned_expense_cents") val plannedExpenseCents: Long = 0L,
    @SerialName("planned_savings_cents") val plannedSavingsCents: Long = 0L,
    @SerialName("planned_outflow_cents") val plannedOutflowCents: Long = 0L,
    @SerialName("left_to_budget_cents") val leftToBudgetCents: Long = 0L,
    val status: String = "unassigned",
    @SerialName("starting_checking_balance_cents") val startingCheckingBalanceCents: Long = 0L,
    @SerialName("actual_income_cents") val actualIncomeCents: Long = 0L,
    @SerialName("actual_spent_cents") val actualSpentCents: Long = 0L,
    @SerialName("transfer_in_cents") val transferInCents: Long = 0L,
    @SerialName("transfer_out_cents") val transferOutCents: Long = 0L,
    @SerialName("net_transfers_cents") val netTransfersCents: Long = 0L,
    @SerialName("checking_balance_cents") val checkingBalanceCents: Long = 0L,
    @SerialName("transaction_count") val transactionCount: Int = 0,
    val groups: List<CategoryGroupDto> = emptyList(),
)

@Serializable
data class BudgetCreateRequestDto(
    val year: Int,
    val month: Int,
    @SerialName("currency_code") val currencyCode: String = "USD",
    val id: String? = null,
    @SerialName("seed_default_groups") val seedDefaultGroups: Boolean = false,
    @SerialName("apply_recurring_bills") val applyRecurringBills: Boolean = false,
    @SerialName("starting_checking_balance_cents") val startingCheckingBalanceCents: Long = 0L,
    @SerialName("period_start_date") val periodStartDate: String? = null,
)

@Serializable
data class BudgetCopyRequestDto(
    @SerialName("period_start_date") val periodStartDate: String? = null,
)

@Serializable
data class BudgetUpdateRequestDto(
    val version: Int,
    @SerialName("currency_code") val currencyCode: String? = null,
    @SerialName("starting_checking_balance_cents") val startingCheckingBalanceCents: Long? = null,
)



@Serializable
data class GroupCreateRequestDto(
    val name: String,
    val kind: String,
    @SerialName("sort_order") val sortOrder: Int? = null,
    val id: String? = null,
)

@Serializable
data class GroupUpdateRequestDto(
    val version: Int,
    val name: String? = null,
    @SerialName("sort_order") val sortOrder: Int? = null,
)

@Serializable
data class GroupReorderRequestDto(
    @SerialName("group_ids") val groupIds: List<String>,
)

@Serializable
data class LineItemCreateRequestDto(
    val name: String,
    @SerialName("planned_cents") val plannedCents: Long = 0L,
    @SerialName("is_sinking_fund") val isSinkingFund: Boolean = false,
    @SerialName("sinking_target_cents") val sinkingTargetCents: Long? = null,
    @SerialName("sinking_carryover_cents") val sinkingCarryoverCents: Long = 0L,
    @SerialName("due_day") val dueDay: Int? = null,
    @SerialName("recurring_bill_id") val recurringBillId: String? = null,
    @SerialName("auto_remainder") val autoRemainder: Boolean = false,
    @SerialName("sort_order") val sortOrder: Int? = null,
    val id: String? = null,
)

@Serializable
data class LineItemUpdateRequestDto(
    val version: Int,
    val name: String? = null,
    @SerialName("planned_cents") val plannedCents: Long? = null,
    @SerialName("is_sinking_fund") val isSinkingFund: Boolean? = null,
    @SerialName("sinking_target_cents") val sinkingTargetCents: Long? = null,
    @SerialName("sinking_carryover_cents") val sinkingCarryoverCents: Long? = null,
    @SerialName("due_day") val dueDay: Int? = null,
    @SerialName("recurring_bill_id") val recurringBillId: String? = null,
    @SerialName("auto_remainder") val autoRemainder: Boolean? = null,
    @SerialName("sort_order") val sortOrder: Int? = null,
    @SerialName("group_id") val groupId: String? = null,
)

@Serializable
data class LineItemReorderRequestDto(
    @SerialName("line_item_ids") val lineItemIds: List<String>,
)

interface BudgetApi {
    @GET("api/v1/budgets")
    suspend fun listBudgets(
        @Query("updated_since") updatedSince: String? = null,
    ): List<BudgetSummaryDto>

    @POST("api/v1/budgets")
    suspend fun createBudget(@Body body: BudgetCreateRequestDto): BudgetDetailDto

    @GET("api/v1/budgets/{year}/{month}")
    suspend fun getBudgetMonth(
        @Path("year") year: Int,
        @Path("month") month: Int,
    ): BudgetDetailDto

    @PATCH("api/v1/budgets/{budgetId}")
    suspend fun updateBudget(
        @Path("budgetId") budgetId: String,
        @Body body: BudgetUpdateRequestDto,
    ): BudgetDetailDto

    @PATCH("api/v1/budgets/{budgetId}")
    suspend fun updateBudgetPeriodStart(
        @Path("budgetId") budgetId: String,
        @Body body: JsonObject,
    ): BudgetDetailDto

    @DELETE("api/v1/budgets/{budgetId}")
    suspend fun deleteBudget(
        @Path("budgetId") budgetId: String,
        @Query("version") version: Int? = null,
    ): Response<Unit>

    @POST("api/v1/budgets/{budgetId}/zero-planned")
    suspend fun zeroBudgetPlanned(@Path("budgetId") budgetId: String): BudgetDetailDto

    @POST("api/v1/budgets/{year}/{month}/copy-from/{srcYear}/{srcMonth}")
    suspend fun copyBudget(
        @Path("year") year: Int,
        @Path("month") month: Int,
        @Path("srcYear") srcYear: Int,
        @Path("srcMonth") srcMonth: Int,
        @Query("overwrite") overwrite: Boolean = false,
        @Body body: BudgetCopyRequestDto = BudgetCopyRequestDto(),
    ): BudgetDetailDto

    @POST("api/v1/budgets/{budgetId}/groups")
    suspend fun createGroup(
        @Path("budgetId") budgetId: String,
        @Body body: GroupCreateRequestDto,
    ): CategoryGroupDto

    @POST("api/v1/budgets/{budgetId}/groups/reorder")
    suspend fun reorderGroups(
        @Path("budgetId") budgetId: String,
        @Body body: GroupReorderRequestDto,
    ): BudgetDetailDto

    @PATCH("api/v1/groups/{groupId}")
    suspend fun updateGroup(
        @Path("groupId") groupId: String,
        @Body body: GroupUpdateRequestDto,
    ): CategoryGroupDto

    @DELETE("api/v1/groups/{groupId}")
    suspend fun deleteGroup(
        @Path("groupId") groupId: String,
        @Query("version") version: Int? = null,
    ): Response<Unit>

    @POST("api/v1/groups/{groupId}/line-items")
    suspend fun createLineItem(
        @Path("groupId") groupId: String,
        @Body body: LineItemCreateRequestDto,
    ): LineItemDto

    @POST("api/v1/groups/{groupId}/line-items/reorder")
    suspend fun reorderLineItems(
        @Path("groupId") groupId: String,
        @Body body: LineItemReorderRequestDto,
    ): BudgetDetailDto

    @PATCH("api/v1/line-items/{itemId}")
    suspend fun updateLineItem(
        @Path("itemId") itemId: String,
        @Body body: LineItemUpdateRequestDto,
    ): LineItemDto

    @DELETE("api/v1/line-items/{itemId}")
    suspend fun deleteLineItem(
        @Path("itemId") itemId: String,
        @Query("version") version: Int? = null,
    ): Response<Unit>
}
