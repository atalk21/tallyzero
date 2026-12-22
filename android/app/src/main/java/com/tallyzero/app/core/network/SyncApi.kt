package com.tallyzero.app.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import retrofit2.http.GET
import retrofit2.http.Query

@Serializable
data class SyncChangeDto(
    val seq: Long,
    @SerialName("entity_type") val entityType: String,
    @SerialName("entity_id") val entityId: String,
    val operation: String,
    @SerialName("changed_at") val changedAt: String,
    val record: JsonObject? = null,
)

@Serializable
data class SyncChangesResponseDto(
    val changes: List<SyncChangeDto> = emptyList(),
    @SerialName("next_seq") val nextSeq: Long,
    @SerialName("has_more") val hasMore: Boolean = false,
)

interface SyncApi {
    @GET("api/v1/sync/changes")
    suspend fun getChanges(
        @Query("since_seq") sinceSeq: Long = 0L,
        @Query("limit") limit: Int = 200,
    ): SyncChangesResponseDto
}
