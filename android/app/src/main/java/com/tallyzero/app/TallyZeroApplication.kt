package com.tallyzero.app

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.tallyzero.app.core.config.ActiveMonthStore
import com.tallyzero.app.core.config.ServerConfigStore
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.ApiClients
import com.tallyzero.app.core.network.AuthApi
import com.tallyzero.app.core.network.BudgetApi
import com.tallyzero.app.core.network.MerchantRuleApi
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.network.RecurringApi
import com.tallyzero.app.core.network.ReportsApi
import com.tallyzero.app.core.network.SimpleFinApi
import com.tallyzero.app.core.network.SyncApi
import com.tallyzero.app.core.network.TransactionApi
import com.tallyzero.app.core.security.AndroidKeystoreCipher
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncWorker
import com.tallyzero.app.core.theme.ThemePreferenceStore
import com.tallyzero.app.feature.auth.AuthRepository
import com.tallyzero.app.feature.budget.BudgetRepository
import com.tallyzero.app.feature.recurring.RecurringRepository
import com.tallyzero.app.feature.reports.ExportsRepository
import com.tallyzero.app.feature.transactions.TransactionsRepository
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

private val Context.tallyZeroDataStore: DataStore<Preferences> by preferencesDataStore(name = "tallyzero_prefs")

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val dataStore = appContext.tallyZeroDataStore

    val serverConfigStore = ServerConfigStore(dataStore)
    val activeMonthStore = ActiveMonthStore(dataStore)
    val themePreferenceStore = ThemePreferenceStore(dataStore)
    val tokenStore = EncryptedTokenStore(dataStore, AndroidKeystoreCipher())
    val database: TallyZeroDatabase = TallyZeroDatabase.create(appContext)

    private val _sessionExpiredEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val sessionExpiredEvents: SharedFlow<Unit> = _sessionExpiredEvents.asSharedFlow()

    val apiClients: ApiClients = NetworkFactory.createClients(
        serverUrlProvider = serverConfigStore,
        tokenStore = tokenStore,
        onSessionExpired = { _sessionExpiredEvents.tryEmit(Unit) },
    )

    val authApi: AuthApi = apiClients.authApi
    val syncApi: SyncApi = apiClients.syncApi
    val budgetApi: BudgetApi = apiClients.budgetApi
    val transactionApi: TransactionApi = apiClients.transactionApi
    val recurringApi: RecurringApi = apiClients.recurringApi
    val reportsApi: ReportsApi = apiClients.reportsApi
    val simpleFinApi: SimpleFinApi = apiClients.simpleFinApi
    val merchantRuleApi: MerchantRuleApi = apiClients.merchantRuleApi

    val syncEngine = SyncEngine(
        db = database,
        syncApi = syncApi,
        budgetApi = budgetApi,
        transactionApi = transactionApi,
        recurringApi = recurringApi,
        okHttpClient = apiClients.okHttpClient,
        json = apiClients.json,
        simpleFinApi = simpleFinApi,
    )

    val budgetRepository = BudgetRepository(
        db = database,
        budgetApi = budgetApi,
        transactionApi = transactionApi,
        simpleFinApi = simpleFinApi,
        syncEngine = syncEngine,
        json = apiClients.json,
    )

    val transactionsRepository = TransactionsRepository(
        db = database,
        transactionApi = transactionApi,
        merchantRuleApi = merchantRuleApi,
        syncEngine = syncEngine,
        json = apiClients.json,
    )

    val exportsRepository = ExportsRepository(
        reportsApi = reportsApi,
        cacheDir = appContext.cacheDir,
    )

    val recurringRepository = RecurringRepository(
        db = database,
        recurringApi = recurringApi,
        budgetRepository = budgetRepository,
        syncEngine = syncEngine,
        json = apiClients.json,
    )

    val authRepository = AuthRepository(
        authApi = authApi,
        tokenStore = tokenStore,
        serverConfigStore = serverConfigStore,
        deviceLabel = "Android (${Build.MANUFACTURER} ${Build.MODEL})".take(120),
        onClearLocalData = {
            SyncWorker.cancelAll(appContext)
            database.clearAllTablesSuspending()
        },
    )

    fun scheduleBackgroundSync() {
        SyncWorker.schedulePeriodic(appContext)
    }
}

class TallyZeroApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
