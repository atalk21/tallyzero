package com.tallyzero.app.core.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface BudgetDao {
    @Query("SELECT * FROM budgets WHERE deleted_at IS NULL ORDER BY year DESC, month DESC")
    fun observeLiveBudgets(): Flow<List<BudgetEntity>>

    @Query("SELECT * FROM budgets WHERE deleted_at IS NULL ORDER BY year DESC, month DESC")
    suspend fun getLiveBudgets(): List<BudgetEntity>

    @Query("SELECT * FROM budgets WHERE id = :id LIMIT 1")
    suspend fun getBudgetById(id: String): BudgetEntity?

    @Query("SELECT * FROM budgets WHERE year = :year AND month = :month AND deleted_at IS NULL LIMIT 1")
    suspend fun getLiveBudgetForMonth(year: Int, month: Int): BudgetEntity?

    @Query("SELECT * FROM budgets WHERE year = :year AND month = :month AND deleted_at IS NULL LIMIT 1")
    fun observeLiveBudgetForMonth(year: Int, month: Int): Flow<BudgetEntity?>

    @Upsert
    suspend fun upsertBudget(budget: BudgetEntity)

    @Upsert
    suspend fun upsertBudgets(budgets: List<BudgetEntity>)

    @Query("UPDATE budgets SET deleted_at = :deletedAt WHERE id = :id")
    suspend fun markBudgetDeleted(id: String, deletedAt: String)

    // Category groups
    @Query("SELECT * FROM category_groups WHERE budget_id = :budgetId AND deleted_at IS NULL ORDER BY sort_order ASC, name ASC")
    fun observeGroupsForBudget(budgetId: String): Flow<List<CategoryGroupEntity>>

    @Query("SELECT * FROM category_groups WHERE budget_id = :budgetId AND deleted_at IS NULL ORDER BY sort_order ASC, name ASC")
    suspend fun getGroupsForBudget(budgetId: String): List<CategoryGroupEntity>

    @Query("SELECT * FROM category_groups WHERE id = :id LIMIT 1")
    suspend fun getGroupById(id: String): CategoryGroupEntity?

    @Upsert
    suspend fun upsertGroup(group: CategoryGroupEntity)

    @Upsert
    suspend fun upsertGroups(groups: List<CategoryGroupEntity>)

    @Query("UPDATE category_groups SET deleted_at = :deletedAt WHERE id = :id")
    suspend fun markGroupDeleted(id: String, deletedAt: String)

    // Line items
    @Query("SELECT * FROM line_items WHERE deleted_at IS NULL ORDER BY sort_order ASC, name ASC")
    fun observeAllLiveLineItems(): Flow<List<LineItemEntity>>

    @Query("SELECT * FROM line_items WHERE budget_id = :budgetId AND deleted_at IS NULL ORDER BY sort_order ASC, name ASC")
    fun observeLineItemsForBudget(budgetId: String): Flow<List<LineItemEntity>>

    @Query("SELECT * FROM line_items WHERE budget_id = :budgetId AND deleted_at IS NULL ORDER BY sort_order ASC, name ASC")
    suspend fun getLineItemsForBudget(budgetId: String): List<LineItemEntity>

    @Query("SELECT * FROM line_items WHERE group_id = :groupId AND deleted_at IS NULL ORDER BY sort_order ASC, name ASC")
    suspend fun getLineItemsForGroup(groupId: String): List<LineItemEntity>

    @Query("SELECT * FROM line_items WHERE id = :id LIMIT 1")
    suspend fun getLineItemById(id: String): LineItemEntity?

    @Upsert
    suspend fun upsertLineItem(item: LineItemEntity)

    @Upsert
    suspend fun upsertLineItems(items: List<LineItemEntity>)

    @Query("UPDATE line_items SET deleted_at = :deletedAt WHERE id = :id")
    suspend fun markLineItemDeleted(id: String, deletedAt: String)
}
