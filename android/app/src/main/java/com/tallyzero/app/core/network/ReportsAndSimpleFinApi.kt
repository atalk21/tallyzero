package com.tallyzero.app.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query

@Serializable
data class ReportLineDto(
    @SerialName("line_item_id") val lineItemId: String,
    val name: String,
    @SerialName("planned_cents") val plannedCents: Long,
    @SerialName("actual_cents") val actualCents: Long,
    @SerialName("remaining_cents") val remainingCents: Long,
    @SerialName("share_bps") val shareBps: Int,
)

@Serializable
data class ReportGroupDto(
    @SerialName("group_id") val groupId: String,
    val name: String,
    val kind: String,
    @SerialName("planned_cents") val plannedCents: Long,
    @SerialName("actual_cents") val actualCents: Long,
    @SerialName("share_bps") val shareBps: Int,
    @SerialName("line_items") val lineItems: List<ReportLineDto> = emptyList(),
)

@Serializable
data class SpendingReportDto(
    val year: Int,
    val month: Int,
    @SerialName("currency_code") val currencyCode: String = "USD",
    @SerialName("total_income_planned_cents") val totalIncomePlannedCents: Long,
    @SerialName("total_income_actual_cents") val totalIncomeActualCents: Long,
    @SerialName("total_spent_planned_cents") val totalSpentPlannedCents: Long,
    @SerialName("total_spent_actual_cents") val totalSpentActualCents: Long,
    @SerialName("net_actual_cents") val netActualCents: Long,
    val groups: List<ReportGroupDto> = emptyList(),
)

@Serializable
data class TrendMonthDto(
    val year: Int,
    val month: Int,
    @SerialName("has_budget") val hasBudget: Boolean,
    @SerialName("planned_income_cents") val plannedIncomeCents: Long,
    @SerialName("actual_income_cents") val actualIncomeCents: Long,
    @SerialName("planned_outflow_cents") val plannedOutflowCents: Long,
    @SerialName("actual_spent_cents") val actualSpentCents: Long,
    @SerialName("net_actual_cents") val netActualCents: Long,
)

@Serializable
data class TrendReportDto(
    val months: List<TrendMonthDto> = emptyList(),
)

interface ReportsApi {
    @GET("api/v1/reports/spending")
    suspend fun getSpendingReport(
        @Query("year") year: Int,
        @Query("month") month: Int,
    ): SpendingReportDto

    @GET("api/v1/reports/monthly-trend")
    suspend fun getMonthlyTrend(
        @Query("months") months: Int = 6,
        @Query("end_year") endYear: Int? = null,
        @Query("end_month") endMonth: Int? = null,
    ): TrendReportDto

    @GET("api/v1/exports/transactions.csv")
    suspend fun exportTransactionsCsv(
        @Query("scope") scope: String = "month",
        @Query("year") year: Int? = null,
        @Query("month") month: Int? = null,
    ): Response<ResponseBody>

    @GET("api/v1/exports/budget.csv")
    suspend fun exportBudgetCsv(
        @Query("scope") scope: String = "month",
        @Query("year") year: Int? = null,
        @Query("month") month: Int? = null,
    ): Response<ResponseBody>

    @GET("api/v1/exports/ai-context")
    suspend fun exportAiContext(
        @Query("scope") scope: String = "month",
        @Query("year") year: Int? = null,
        @Query("month") month: Int? = null,
        @Query("format") format: String = "markdown",
    ): Response<ResponseBody>
}

@Serializable
data class SimpleFinStatusDto(
    val connected: Boolean,
    @SerialName("selected_account_id") val selectedAccountId: String? = null,
    @SerialName("selected_account_name") val selectedAccountName: String? = null,
    @SerialName("last_synced_at") val lastSyncedAt: String? = null,
    @SerialName("last_balance_cents") val lastBalanceCents: Long? = null,
    @SerialName("last_available_balance_cents") val lastAvailableBalanceCents: Long? = null,
    @SerialName("pending_difference_cents") val pendingDifferenceCents: Long? = null,
    @SerialName("last_balance_date") val lastBalanceDate: String? = null,
    @SerialName("auto_sync_enabled") val autoSyncEnabled: Boolean = false,
    @SerialName("sync_interval_hours") val syncIntervalHours: Int = 6,
    @SerialName("default_expense_line_name") val defaultExpenseLineName: String? = null,
    @SerialName("default_income_line_name") val defaultIncomeLineName: String? = null,
    @SerialName("last_sync_error") val lastSyncError: String? = null,
    @SerialName("last_imported_count") val lastImportedCount: Int = 0,
)

@Serializable
data class SimpleFinSyncResponseDto(
    val synced: Boolean,
    @SerialName("skipped_reason") val skippedReason: String? = null,
    @SerialName("imported_count") val importedCount: Int = 0,
    @SerialName("skipped_duplicate_count") val skippedDuplicateCount: Int = 0,
    @SerialName("skipped_no_budget_count") val skippedNoBudgetCount: Int = 0,
    @SerialName("updated_pending_count") val updatedPendingCount: Int = 0,
    @SerialName("removed_pending_count") val removedPendingCount: Int = 0,
    @SerialName("balance_cents") val balanceCents: Long? = null,
    @SerialName("available_balance_cents") val availableBalanceCents: Long? = null,
    @SerialName("pending_difference_cents") val pendingDifferenceCents: Long? = null,
    @SerialName("last_synced_at") val lastSyncedAt: String? = null,
    val errors: List<String> = emptyList(),
)

interface SimpleFinApi {
    @GET("api/v1/simplefin/status")
    suspend fun getStatus(): SimpleFinStatusDto

    @POST("api/v1/simplefin/sync")
    suspend fun triggerSync(
        @Query("if_stale") ifStale: Boolean = false,
        @Query("mode") mode: String? = null,
    ): SimpleFinSyncResponseDto

}
