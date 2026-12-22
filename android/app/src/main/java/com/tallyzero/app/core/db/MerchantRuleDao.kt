package com.tallyzero.app.core.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface MerchantRuleDao {
    @Query("SELECT * FROM merchant_rules ORDER BY merchant_pattern COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<MerchantRuleEntity>>

    @Query("SELECT * FROM merchant_rules ORDER BY merchant_pattern COLLATE NOCASE ASC")
    suspend fun getAll(): List<MerchantRuleEntity>

    @Upsert
    suspend fun upsert(rule: MerchantRuleEntity)

    @Upsert
    suspend fun upsertAll(rules: List<MerchantRuleEntity>)

    @Query("DELETE FROM merchant_rules WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM merchant_rules")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(rules: List<MerchantRuleEntity>) {
        deleteAll()
        if (rules.isNotEmpty()) {
            upsertAll(rules)
        }
    }
}
