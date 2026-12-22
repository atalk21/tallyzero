package com.tallyzero.app.core.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface TransactionDao {
    @Transaction
    @Query("SELECT * FROM transactions WHERE budget_id = :budgetId AND deleted_at IS NULL ORDER BY occurred_on DESC, created_at DESC")
    fun observeTransactionsForBudget(budgetId: String): Flow<List<TransactionWithSplits>>

    @Transaction
    @Query("SELECT * FROM transactions WHERE deleted_at IS NULL ORDER BY occurred_on DESC, created_at DESC")
    fun observeAllLiveTransactions(): Flow<List<TransactionWithSplits>>

    @Transaction
    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    suspend fun getTransactionWithSplits(id: String): TransactionWithSplits?

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    suspend fun getTransactionById(id: String): TransactionEntity?

    @Upsert
    suspend fun upsertTransaction(transaction: TransactionEntity)

    @Upsert
    suspend fun upsertTransactions(transactions: List<TransactionEntity>)

    @Query("UPDATE transactions SET deleted_at = :deletedAt WHERE id = :id")
    suspend fun markTransactionDeleted(id: String, deletedAt: String)

    @Query("DELETE FROM transaction_splits WHERE transaction_id = :transactionId")
    suspend fun deleteSplitsForTransaction(transactionId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSplits(splits: List<TransactionSplitEntity>)

    @Transaction
    suspend fun upsertTransactionWithSplits(
        transaction: TransactionEntity,
        splits: List<TransactionSplitEntity>,
    ) {
        upsertTransaction(transaction)
        deleteSplitsForTransaction(transaction.id)
        if (splits.isNotEmpty()) {
            insertSplits(splits)
        }
    }

    @Query(
        """
        SELECT COALESCE(SUM(s.amount_cents), 0)
        FROM transaction_splits s
        INNER JOIN transactions t ON t.id = s.transaction_id
        WHERE s.line_item_id = :lineItemId
          AND t.deleted_at IS NULL
        """
    )
    suspend fun sumLiveSplitsForLineItem(lineItemId: String): Long

    @Query(
        """
        SELECT COALESCE(SUM(s.amount_cents), 0)
        FROM transaction_splits s
        INNER JOIN transactions t ON t.id = s.transaction_id
        WHERE t.budget_id = :budgetId
          AND t.kind = :kind
          AND t.is_transfer = 0
          AND t.deleted_at IS NULL
        """
    )
    suspend fun sumLiveNonTransferSplitsByKind(budgetId: String, kind: String): Long

    @Transaction
    @Query(
        """
        SELECT * FROM transactions
        WHERE deleted_at IS NULL
          AND (:budgetId IS NULL OR budget_id = :budgetId)
          AND (
            :query IS NULL OR :query = ''
            OR merchant LIKE '%' || :query || '%'
            OR memo LIKE '%' || :query || '%'
          )
        ORDER BY occurred_on DESC, created_at DESC
        """
    )
    suspend fun searchTransactions(budgetId: String?, query: String?): List<TransactionWithSplits>
}
