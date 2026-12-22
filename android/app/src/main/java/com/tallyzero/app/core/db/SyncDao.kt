package com.tallyzero.app.core.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncDao {
    @Query("SELECT * FROM sync_state WHERE id = :id LIMIT 1")
    fun observeSyncState(id: Int = SyncStateEntity.SINGLETON_ID): Flow<SyncStateEntity?>

    @Query("SELECT * FROM sync_state WHERE id = :id LIMIT 1")
    suspend fun getSyncState(id: Int = SyncStateEntity.SINGLETON_ID): SyncStateEntity?

    @Upsert
    suspend fun upsertSyncState(state: SyncStateEntity)

    // Outbox mutations
    @Upsert
    suspend fun upsertMutation(mutation: PendingMutationEntity)

    @Query("SELECT * FROM pending_mutations WHERE status = :status ORDER BY created_at_epoch_ms ASC")
    suspend fun getMutationsByStatus(status: String): List<PendingMutationEntity>

    @Query("SELECT * FROM pending_mutations ORDER BY created_at_epoch_ms ASC")
    fun observeAllMutations(): Flow<List<PendingMutationEntity>>

    @Query("SELECT * FROM pending_mutations WHERE status = 'CONFLICT' ORDER BY created_at_epoch_ms ASC")
    fun observeConflicts(): Flow<List<PendingMutationEntity>>

    @Query("SELECT * FROM pending_mutations WHERE id = :id LIMIT 1")
    suspend fun getMutationById(id: String): PendingMutationEntity?

    @Query("SELECT COUNT(*) FROM pending_mutations WHERE status = 'PENDING'")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM pending_mutations WHERE status = 'CONFLICT'")
    fun observeConflictCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM pending_mutations WHERE status = 'PENDING'")
    suspend fun getPendingCount(): Int

    @Query("SELECT COUNT(*) FROM pending_mutations WHERE status = 'CONFLICT'")
    suspend fun getConflictCount(): Int

    @Query("DELETE FROM pending_mutations WHERE id = :id")
    suspend fun deleteMutation(id: String)

    @Query(
        """
        UPDATE pending_mutations
        SET status = :status,
            error_message = :errorMessage,
            server_snapshot_json = :serverSnapshotJson,
            retry_count = retry_count + 1
        WHERE id = :id
        """
    )
    suspend fun updateMutationStatus(
        id: String,
        status: String,
        errorMessage: String?,
        serverSnapshotJson: String?,
    )
}
