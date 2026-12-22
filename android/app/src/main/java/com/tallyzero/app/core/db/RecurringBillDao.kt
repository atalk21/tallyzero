package com.tallyzero.app.core.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface RecurringBillDao {
    @Query("SELECT * FROM recurring_bills WHERE deleted_at IS NULL ORDER BY due_day ASC, name ASC")
    fun observeLiveBills(): Flow<List<RecurringBillEntity>>

    @Query("SELECT * FROM recurring_bills WHERE deleted_at IS NULL ORDER BY due_day ASC, name ASC")
    suspend fun getLiveBills(): List<RecurringBillEntity>

    @Query("SELECT * FROM recurring_bills WHERE id = :id LIMIT 1")
    suspend fun getBillById(id: String): RecurringBillEntity?

    @Upsert
    suspend fun upsertBill(bill: RecurringBillEntity)

    @Upsert
    suspend fun upsertBills(bills: List<RecurringBillEntity>)

    @Query("UPDATE recurring_bills SET deleted_at = :deletedAt WHERE id = :id")
    suspend fun markBillDeleted(id: String, deletedAt: String)
}
