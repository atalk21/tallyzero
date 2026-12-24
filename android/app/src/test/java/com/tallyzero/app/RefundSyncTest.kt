package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.MutationStatus
import com.tallyzero.app.core.db.SyncStateEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncResult
import com.tallyzero.app.feature.budget.RepoResult
import com.tallyzero.app.feature.transactions.SplitDraft
import com.tallyzero.app.feature.transactions.TransactionsRepository
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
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
class RefundSyncTest {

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
            produceFile = { File(tempFolder.newFolder(), "refund_test.preferences_pb") }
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

        db.budgetDao().upsertBudget(BudgetEntity("b-1", 2026, 12))
        db.budgetDao().upsertGroups(
            listOf(
                CategoryGroupEntity("g-inc", "b-1", "Income", "income"),
                CategoryGroupEntity("g-shop", "b-1", "Shopping", "expense"),
                CategoryGroupEntity("g-sav", "b-1", "Savings", "savings"),
            )
        )
        db.budgetDao().upsertLineItems(
            listOf(
                LineItemEntity("li-pay", "b-1", "g-inc", "Paycheck", 500_000L),
                LineItemEntity("li-clothes", "b-1", "g-shop", "Clothes", 20_000L),
                LineItemEntity("li-car", "b-1", "g-sav", "Car Fund", 10_000L),
            )
        )
    }

    @After
    fun tearDown() {
        db.close()
        runCatching { server.shutdown() }
    }

    @Test
    fun roomStoresRefundKindWithoutSchemaChange() = runTest {
        db.transactionDao().upsertTransactionWithSplits(
            TransactionEntity("tx-r", "b-1", "refund", "2026-12-12", "Return Store", totalCents = 4_599L),
            listOf(TransactionSplitEntity("s-r", "tx-r", "li-clothes", 4_599L)),
        )
        val stored = db.transactionDao().getTransactionWithSplits("tx-r")
        assertNotNull(stored)
        assertEquals("refund", stored!!.transaction.kind)
        assertEquals(3, db.openHelper.readableDatabase.version)
    }

    @Test
    fun offlineRefundCreate_storesLocallyAndQueuesKindRefund() = runTest {
        server.shutdown()
        val res = repository.createTransaction(
            budgetId = "b-1",
            kind = "refund",
            occurredOn = "2026-12-12",
            merchant = "Return Store",
            memo = null,
            totalCents = 4_599L,
            isTransfer = false,
            isPending = false,
            splits = listOf(SplitDraft("li-clothes", 4_599L)),
        )
        assertTrue(res is RepoResult.Success)
        val created = (res as RepoResult.Success)
        assertTrue(created.queuedOffline)
        assertEquals("refund", db.transactionDao().getTransactionById(created.data.id)?.kind)

        val savingsRefund = repository.createTransaction(
            budgetId = "b-1",
            kind = "refund",
            occurredOn = "2026-12-13",
            merchant = "Insurer",
            memo = null,
            totalCents = 1_000L,
            isTransfer = false,
            isPending = false,
            splits = listOf(SplitDraft("li-car", 1_000L)),
        )
        assertTrue(savingsRefund is RepoResult.Success)

        val mutations = db.syncDao().getMutationsByStatus(MutationStatus.PENDING)
        assertEquals(2, mutations.size)
        assertTrue(mutations.all { it.operation == "CREATE" })
        assertTrue(mutations.all { it.payloadJson?.contains("\"kind\":\"refund\"") == true })
    }

    @Test
    fun refundValidation_rejectsIncomeItemAndTransfer_withoutWriting() = runTest {
        val incomeTarget = repository.createTransaction(
            budgetId = "b-1",
            kind = "refund",
            occurredOn = "2026-12-12",
            merchant = "Bad",
            memo = null,
            totalCents = 500L,
            isTransfer = false,
            isPending = false,
            splits = listOf(SplitDraft("li-pay", 500L)),
        )
        assertTrue(incomeTarget is RepoResult.Error)

        val transfer = repository.createTransaction(
            budgetId = "b-1",
            kind = "refund",
            occurredOn = "2026-12-12",
            merchant = "Bad",
            memo = null,
            totalCents = 500L,
            isTransfer = true,
            isPending = false,
            splits = listOf(SplitDraft("li-clothes", 500L)),
        )
        assertTrue(transfer is RepoResult.Error)

        assertTrue(db.transactionDao().searchTransactions("b-1", null).isEmpty())
        assertTrue(db.syncDao().getMutationsByStatus(MutationStatus.PENDING).isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun incrementalSync_appliesRefundTransactionFromServer() = runTest {
        db.syncDao().upsertSyncState(SyncStateEntity(lastSeq = 10L))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "changes": [
                    {
                      "seq": 11,
                      "entity_type": "transactions",
                      "entity_id": "tx-sync-refund",
                      "operation": "upsert",
                      "changed_at": "2026-12-21T11:00:00Z",
                      "record": {
                        "id": "tx-sync-refund",
                        "budget_id": "b-1",
                        "kind": "refund",
                        "occurred_on": "2026-12-14",
                        "merchant": "Online Store",
                        "memo": null,
                        "total_cents": 2599,
                        "is_transfer": false,
                        "is_pending": false,
                        "version": 1,
                        "created_at": "2026-12-14T10:00:00Z",
                        "updated_at": "2026-12-14T10:00:00Z",
                        "deleted_at": null,
                        "splits": [
                          {
                            "id": "s-sync-refund",
                            "transaction_id": "tx-sync-refund",
                            "line_item_id": "li-clothes",
                            "amount_cents": 2599,
                            "memo": null
                          }
                        ]
                      }
                    }
                  ],
                  "next_seq": 11,
                  "has_more": false
                }
                """.trimIndent()
            )
        )
        val result = syncEngine.syncNow()
        assertTrue(result is SyncResult.Success)
        val stored = db.transactionDao().getTransactionWithSplits("tx-sync-refund")
        assertNotNull(stored)
        assertEquals("refund", stored!!.transaction.kind)
        assertEquals(2_599L, stored.transaction.totalCents)
        assertEquals("li-clothes", stored.splits.single().lineItemId)
    }
}
