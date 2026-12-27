package com.tallyzero.app.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tallyzero.app.core.db.PendingMutationEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.ApiErrorParser
import com.tallyzero.app.core.network.AuthApi
import com.tallyzero.app.core.network.SimpleFinApi
import com.tallyzero.app.core.network.SimpleFinStatusDto
import com.tallyzero.app.core.network.TotpDevicesResponseDto
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsUiState(
    val simpleFinStatus: SimpleFinStatusDto? = null,
    val isLoadingSimpleFin: Boolean = false,
    val isSyncingBank: Boolean = false,
    val bankMessage: String? = null,
    val bankError: String? = null,
    val totpDevices: TotpDevicesResponseDto? = null,
    val isLoadingSecurity: Boolean = false,
    val syncStatus: SyncStatus = SyncStatus(),
    val conflicts: List<PendingMutationEntity> = emptyList(),
    val failedMutations: List<PendingMutationEntity> = emptyList(),
)

private data class SettingsLocalState(
    val simpleFinStatus: SimpleFinStatusDto? = null,
    val isLoadingSimpleFin: Boolean = false,
    val isSyncingBank: Boolean = false,
    val bankMessage: String? = null,
    val bankError: String? = null,
    val totpDevices: TotpDevicesResponseDto? = null,
    val isLoadingSecurity: Boolean = false,
)

class SettingsViewModel(
    private val db: TallyZeroDatabase,
    private val simpleFinApi: SimpleFinApi,
    private val authApi: AuthApi,
    private val syncEngine: SyncEngine,
) : ViewModel() {

    private val localState = MutableStateFlow(SettingsLocalState())

    val uiState: StateFlow<SettingsUiState> = combine(
        localState,
        syncEngine.statusFlow,
        db.syncDao().observeConflicts(),
        syncEngine.failedMutationsFlow,
    ) { local, syncStatus, conflicts, failedMutations ->
        SettingsUiState(
            simpleFinStatus = local.simpleFinStatus,
            isLoadingSimpleFin = local.isLoadingSimpleFin,
            isSyncingBank = local.isSyncingBank,
            bankMessage = local.bankMessage,
            bankError = local.bankError,
            totpDevices = local.totpDevices,
            isLoadingSecurity = local.isLoadingSecurity,
            syncStatus = syncStatus,
            conflicts = conflicts,
            failedMutations = failedMutations,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(),
    )

    init {
        refreshServerDetails()
        viewModelScope.launch {
            var seen = syncEngine.syncCompletions.value
            syncEngine.syncCompletions.collect { completed ->
                if (completed != seen) {
                    seen = completed
                    loadSimpleFinStatus()
                }
            }
        }
    }

    fun refreshServerDetails() {
        loadSimpleFinStatus()
        loadTotpDevices()
    }

    fun loadSimpleFinStatus() {
        viewModelScope.launch {
            localState.update { it.copy(isLoadingSimpleFin = true, bankError = null) }
            try {
                val status = simpleFinApi.getStatus()
                localState.update {
                    it.copy(
                        simpleFinStatus = status,
                        isLoadingSimpleFin = false,
                        bankError = null,
                    )
                }
            } catch (e: Exception) {
                localState.update {
                    it.copy(
                        isLoadingSimpleFin = false,
                        bankError = ApiErrorParser.fromThrowable(e, "Could not load bank sync status"),
                    )
                }
            }
        }
    }

    fun loadTotpDevices() {
        viewModelScope.launch {
            localState.update { it.copy(isLoadingSecurity = true) }
            try {
                val devices = authApi.getTotpDevices()
                localState.update { it.copy(totpDevices = devices, isLoadingSecurity = false) }
            } catch (_: Exception) {
                localState.update { it.copy(isLoadingSecurity = false) }
            }
        }
    }

    fun syncBankNow() {
        if (localState.value.isSyncingBank) return
        viewModelScope.launch {
            localState.update { it.copy(isSyncingBank = true, bankError = null, bankMessage = null) }
            try {
                val res = simpleFinApi.triggerSync(ifStale = false)
                syncEngine.syncNow()
                val updatedStatus = runCatching { simpleFinApi.getStatus() }.getOrNull()
                val summaryMsg = buildString {
                    if (res.synced) {
                        append("Bank synced: ${res.importedCount} imported")
                        if (res.updatedPendingCount > 0) append(", ${res.updatedPendingCount} pending updated")
                        if (res.removedPendingCount > 0) append(", ${res.removedPendingCount} cleared")
                    } else {
                        append(res.skippedReason ?: "Bank sync skipped")
                    }
                    if (res.errors.isNotEmpty()) {
                        append(" (${res.errors.first()})")
                    }
                }
                localState.update {
                    it.copy(
                        simpleFinStatus = updatedStatus ?: it.simpleFinStatus,
                        isSyncingBank = false,
                        bankMessage = summaryMsg,
                        bankError = null,
                    )
                }
            } catch (e: Exception) {
                localState.update {
                    it.copy(
                        isSyncingBank = false,
                        bankError = ApiErrorParser.fromThrowable(e, "Bank sync failed"),
                    )
                }
            }
        }
    }

    fun syncAppNow() {
        viewModelScope.launch {
            syncEngine.syncNow()
            refreshServerDetails()
        }
    }

    fun retryFailedMutation(mutationId: String) {
        viewModelScope.launch {
            syncEngine.retryFailedMutation(mutationId)
        }
    }

    fun discardFailedMutation(mutationId: String) {
        viewModelScope.launch {
            syncEngine.discardFailedMutation(mutationId)
        }
    }

    fun resolveConflictKeepServer(mutationId: String) {
        viewModelScope.launch {
            syncEngine.resolveConflictKeepServer(mutationId)
        }
    }

    fun resolveConflictRetryMine(mutationId: String) {
        viewModelScope.launch {
            syncEngine.resolveConflictRetryLocal(mutationId)
        }
    }

    class Factory(
        private val db: TallyZeroDatabase,
        private val simpleFinApi: SimpleFinApi,
        private val authApi: AuthApi,
        private val syncEngine: SyncEngine,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(db, simpleFinApi, authApi, syncEngine) as T
        }
    }
}
