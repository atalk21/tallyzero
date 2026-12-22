package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.MutationStatus
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.feature.budget.RepoResult
import com.tallyzero.app.feature.transactions.SplitDraft
import com.tallyzero.app.feature.transactions.TransactionScope
import com.tallyzero.app.feature.transactions.TransactionsFeedState
import com.tallyzero.app.feature.transactions.TransactionsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TransactionsRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var syncEngine: SyncEngine
    private lateinit var repository: TransactionsRepository

    private val passThroughCipher = object : TokenCipher {
        override fun encrypt(plaintext: String): String = plaintext
        override fun decrypt(ciphertext: String): String = ciphertext
    }

    @Before
    fun setUp() = runTest {
        server = MockWebServer()
        server.start()

        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, TallyZeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        val dataStore = PreferenceDataStoreFactory.create(
            produceFile = { File(tempFolder.newFolder(), "tx_repo_test.preferences_pb") }
        )
        val tokenStore = EncryptedTokenStore(dataStore, passThroughCipher)
        tokenStore.saveTokens(AuthTokens("access-1", "refresh-1", "sess-1"))

        val baseUrl = server.url("/").toString().trimEnd('/')
        val clients = NetworkFactory.createClients(
            serverUrlProvider = object : ServerUrlProvider {
                override fun currentBaseUrl(): String = baseUrl
            },
            tokenStore = tokenStore,
            onSessionExpired = {},
        )

        syncEngine = SyncEngine(
            db = db,
            syncApi = clients.syncApi,
            budgetApi = clients.budgetApi,
            transactionApi = clients.transactionApi,
            recurringApi = clients.recurringApi,
            okHttpClient = clients.okHttpClient,
            json = clients.json,
        )

        repository = TransactionsRepository(
            db = db,
            transactionApi = clients.transactionApi,
            syncEngine = syncEngine,
            json = clients.json,
        )
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun selectedMonthFiltersStrictlyAndEmitsNoBudgetForMissingMonth() = runTest {
        db.budgetDao().upsertBudgets(
            listOf(
                BudgetEntity("b-nov", 2026, 11, "USD", 0L, 1, "2026-11-01T00:00:00Z", "2026-11-01T00:00:00Z", null),
                BudgetEntity("b-dec", 2026, 12, "USD", 0L, 1, "2026-12-01T00:00:00Z", "2026-12-01T00:00:00Z", null),
            )
        )
        db.budgetDao().upsertGroups(
            listOf(
                CategoryGroupEntity("g-nov", "b-nov", "Food", "expense", 0, 1, "", "", null),
                CategoryGroupEntity("g-dec", "b-dec", "Food", "expense", 0, 1, "", "", null),
            )
        )
        db.budgetDao().upsertLineItems(
            listOf(
                LineItemEntity("li-nov", "b-nov", "g-nov", "Groceries", 50000L, false, null, 0L, null, null, 0, 1, "", "", null),
                LineItemEntity("li-dec", "b-dec", "g-dec", "Groceries", 50000L, false, null, 0L, null, null, 0, 1, "", "", null),
            )
        )
        db.transactionDao().upsertTransactionWithSplits(
            TransactionEntity(id = "tx-nov", budgetId = "b-nov", kind = "expense", occurredOn = "2026-11-15", merchant = "Nov Market", memo = null, totalCents = 4500L, isTransfer = false, isPending = false, importHash = null, version = 1, createdAt = "2026-11-15T10:00:00Z", updatedAt = "2026-11-15T10:00:00Z", deletedAt = null),
            listOf(TransactionSplitEntity("s-nov", "tx-nov", "li-nov", 4500L, null)),
        )
        db.transactionDao().upsertTransactionWithSplits(
            TransactionEntity(id = "tx-dec", budgetId = "b-dec", kind = "expense", occurredOn = "2026-12-05", merchant = "Dec Market", memo = null, totalCents = 6200L, isTransfer = false, isPending = false, importHash = null, version = 1, createdAt = "2026-12-05T10:00:00Z", updatedAt = "2026-12-05T10:00:00Z", deletedAt = null),
            listOf(TransactionSplitEntity("s-dec", "tx-dec", "li-dec", 6200L, null)),
        )

        // Selected Month (Dec 2026) returns only Dec transaction
        val decState = repository.observeFeed(TransactionScope.SELECTED_MONTH, YearMonthKey(2026, 12)).first()
        assertTrue(decState is TransactionsFeedState.Loaded)
        val decLoaded = decState as TransactionsFeedState.Loaded
        assertEquals(1, decLoaded.rows.size)
        assertEquals("tx-dec", decLoaded.rows.first().transaction.id)
        assertEquals("Groceries", decLoaded.rows.first().categorySummary)

        // Missing Month (Jan 2027) emits NoBudgetForMonth rather than falling back to all transactions
        val janState = repository.observeFeed(TransactionScope.SELECTED_MONTH, YearMonthKey(2027, 1)).first()
        assertTrue(janState is TransactionsFeedState.NoBudgetForMonth)
        assertEquals(YearMonthKey(2027, 1), (janState as TransactionsFeedState.NoBudgetForMonth).month)

        // All Months returns both transactions newest-first
        val allState = repository.observeFeed(TransactionScope.ALL_MONTHS, YearMonthKey(2027, 1)).first()
        assertTrue(allState is TransactionsFeedState.Loaded)
        val allLoaded = allState as TransactionsFeedState.Loaded
        assertEquals(listOf("tx-dec", "tx-nov"), allLoaded.rows.map { it.transaction.id })
    }

    @Test
    fun offlineCreateAndDeleteQueuePendingMutations() = runTest {
        db.budgetDao().upsertBudget(
            BudgetEntity("b-dec", 2026, 12, "USD", 0L, 1, "2026-12-01T00:00:00Z", "2026-12-01T00:00:00Z", null)
        )
        db.budgetDao().upsertGroup(
            CategoryGroupEntity("g-1", "b-dec", "Food", "expense", 0, 1, "", "", null)
        )
        db.budgetDao().upsertLineItems(
            listOf(
                LineItemEntity("li-1", "b-dec", "g-1", "Groceries", 40000L, false, null, 0L, null, null, 0, 1, "", "", null),
                LineItemEntity("li-2", "b-dec", "g-1", "Household", 20000L, false, null, 0L, null, null, 1, 1, "", "", null),
            )
        )

        // Shut down server to simulate offline IOException
        server.shutdown()

        val createRes = repository.createTransaction(
            budgetId = "b-dec",
            kind = "expense",
            occurredOn = "2026-12-10",
            merchant = "Costco",
            memo = "Weekly run",
            totalCents = 12500L,
            isTransfer = false,
            isPending = true,
            splits = listOf(
                SplitDraft("li-1", 9000L),
                SplitDraft("li-2", 3500L),
            ),
        )
        assertTrue(createRes is RepoResult.Success)
        val created = createRes as RepoResult.Success
        assertTrue(created.queuedOffline)

        val stored = db.transactionDao().getTransactionWithSplits(created.data.id)
        assertNotNull(stored)
        assertEquals(2, stored!!.splits.size)
        assertEquals(12500L, stored.transaction.totalCents)

        val deleteRes = repository.deleteTransaction(stored)
        assertTrue(deleteRes is RepoResult.Success)
        assertTrue((deleteRes as RepoResult.Success).queuedOffline)

        val mutations = db.syncDao().getMutationsByStatus(MutationStatus.PENDING)
        assertEquals(2, mutations.size)
        assertEquals("CREATE", mutations[0].operation)
        assertEquals("transactions", mutations[0].entityType)
        assertEquals("DELETE", mutations[1].operation)
        assertEquals("transactions", mutations[1].entityType)
    }
}
