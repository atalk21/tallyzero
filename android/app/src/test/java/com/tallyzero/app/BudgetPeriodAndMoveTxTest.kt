package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncMappers
import com.tallyzero.app.feature.budget.BudgetCalculations
import com.tallyzero.app.feature.budget.BudgetRepository
import com.tallyzero.app.feature.budget.RepoResult
import com.tallyzero.app.feature.budget.formatPeriodStartPill
import com.tallyzero.app.feature.budget.isoDateToUtcPickerMillis
import com.tallyzero.app.feature.budget.utcPickerMillisToIsoDate
import java.util.TimeZone
import com.tallyzero.app.feature.transactions.SplitDraft
import com.tallyzero.app.feature.transactions.TransactionsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
class BudgetPeriodAndMoveTxTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var syncEngine: SyncEngine
    private lateinit var budgetRepository: BudgetRepository
    private lateinit var transactionsRepository: TransactionsRepository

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
            produceFile = { File(tempFolder.newFolder(), "period_move_test.preferences_pb") }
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

        budgetRepository = BudgetRepository(
            db = db,
            budgetApi = clients.budgetApi,
            transactionApi = clients.transactionApi,
            simpleFinApi = clients.simpleFinApi,
            syncEngine = syncEngine,
            json = clients.json,
        )

        transactionsRepository = TransactionsRepository(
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
    fun periodStartDate_persistsInRoom_mapsFromSync_andFormatsPill() = runTest {
        val syncRecord = buildJsonObject {
            put("id", "b-jan-2027")
            put("year", 2027)
            put("month", 1)
            put("currency_code", "USD")
            put("starting_checking_balance_cents", 0L)
            put("period_start_date", "2026-12-30")
            put("version", 2)
            put("created_at", "2026-12-29T00:00:00Z")
            put("updated_at", "2026-12-29T00:00:00Z")
        }
        val mapped = SyncMappers.budgetFromSyncRecord(syncRecord)
        assertEquals("2026-12-30", mapped.periodStartDate)

        db.budgetDao().upsertBudget(mapped)
        val loaded = db.budgetDao().getBudgetById("b-jan-2027")
        assertEquals("2026-12-30", loaded?.periodStartDate)

        assertEquals("Starts Dec 30", formatPeriodStartPill(2027, 1, "2026-12-30"))
        assertNull(formatPeriodStartPill(2027, 1, "2027-01-01"))
        assertNull(formatPeriodStartPill(2027, 1, null))
    }

    @Test
    fun updatePeriodStartDate_setsAndClearsWithExplicitNull() = runTest {
        val jan = BudgetEntity(
            id = "b-jan",
            year = 2027,
            month = 1,
            currencyCode = "USD",
            startingCheckingBalanceCents = 0L,
            periodStartDate = null,
            version = 1,
        )
        db.budgetDao().upsertBudget(jan)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id":"b-jan","year":2027,"month":1,"currency_code":"USD",
                  "period_start_date":"2026-12-30","version":2,
                  "created_at":"2026-12-29T00:00:00Z","updated_at":"2026-12-29T01:00:00Z",
                  "groups":[]
                }
                """.trimIndent()
            )
        )
        val setRes = budgetRepository.updatePeriodStartDate(jan, "2026-12-30")
        assertTrue(setRes is RepoResult.Success)
        val setReq = server.takeRequest()
        assertTrue(setReq.body.readUtf8().contains("\"period_start_date\":\"2026-12-30\""))
        assertEquals("2026-12-30", db.budgetDao().getBudgetById("b-jan")?.periodStartDate)

        // Clearing back to null must explicitly serialize "period_start_date":null
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id":"b-jan","year":2027,"month":1,"currency_code":"USD",
                  "period_start_date":null,"version":3,
                  "created_at":"2026-12-29T00:00:00Z","updated_at":"2026-12-29T02:00:00Z",
                  "groups":[]
                }
                """.trimIndent()
            )
        )
        val clearRes = budgetRepository.updatePeriodStartDate(jan, null)
        assertTrue(clearRes is RepoResult.Success)
        val clearReq = server.takeRequest()
        val clearBody = clearReq.body.readUtf8()
        assertTrue("Expected explicit null in body: $clearBody", clearBody.contains("\"period_start_date\":null"))
        assertNull(db.budgetDao().getBudgetById("b-jan")?.periodStartDate)
    }

    @Test
    fun moveTransactionAcrossMonths_updatesBudgetIdSplitsAndBothCheckingBalances() = runTest {
        val dec = BudgetEntity(id = "b-dec", year = 2026, month = 12, startingCheckingBalanceCents = 100_000L, version = 1)
        val jan = BudgetEntity(id = "b-jan", year = 2027, month = 1, startingCheckingBalanceCents = 0L, periodStartDate = "2026-12-30", version = 1)
        db.budgetDao().upsertBudgets(listOf(dec, jan))

        val gDec = CategoryGroupEntity(id = "g-dec", budgetId = "b-dec", name = "Living", kind = "expense", sortOrder = 0)
        val gJan = CategoryGroupEntity(id = "g-jan", budgetId = "b-jan", name = "Living", kind = "expense", sortOrder = 0)
        db.budgetDao().upsertGroup(gDec)
        db.budgetDao().upsertGroup(gJan)

        val liDec = LineItemEntity(id = "li-dec", budgetId = "b-dec", groupId = "g-dec", name = "Groceries", plannedCents = 50_000L)
        val liJan = LineItemEntity(id = "li-jan", budgetId = "b-jan", groupId = "g-jan", name = "Groceries", plannedCents = 50_000L)
        db.budgetDao().upsertLineItem(liDec)
        db.budgetDao().upsertLineItem(liJan)

        val tx = TransactionEntity(
            id = "tx-1",
            budgetId = "b-dec",
            kind = "expense",
            occurredOn = "2026-12-30",
            merchant = "Grocery Store",
            memo = null,
            totalCents = 4_500L,
            isTransfer = false,
            isPending = false,
            importHash = "sf-hash-123",
            version = 1,
        )
        val split = TransactionSplitEntity(
            id = "sp-1",
            transactionId = "tx-1",
            lineItemId = "li-dec",
            amountCents = 4_500L,
            lineItemNameSnapshot = "Groceries",
            categoryGroupNameSnapshot = "Living",
        )
        db.transactionDao().upsertTransactionWithSplits(tx, listOf(split))

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id":"tx-1","budget_id":"b-jan","kind":"expense","occurred_on":"2026-12-30",
                  "merchant":"Grocery Store","memo":null,"total_cents":4500,
                  "is_transfer":false,"is_pending":false,"import_hash":"sf-hash-123",
                  "version":2,"created_at":"2026-12-30T00:00:00Z","updated_at":"2026-12-30T01:00:00Z",
                  "splits":[{
                    "id":"sp-2","line_item_id":"li-jan","line_item_name":"Groceries",
                    "group_id":"g-jan","group_name":"Living","amount_cents":4500,"memo":null
                  }]
                }
                """.trimIndent()
            )
        )

        val res = transactionsRepository.updateTransaction(
            existing = TransactionWithSplits(tx, listOf(split)),
            kind = "expense",
            occurredOn = "2026-12-30",
            merchant = "Grocery Store",
            memo = null,
            totalCents = 4_500L,
            isTransfer = false,
            isPending = false,
            splits = listOf(SplitDraft(lineItemId = "li-jan", amountCents = 4_500L)),
            targetBudgetId = "b-jan",
        )
        assertTrue(res is RepoResult.Success)

        val req = server.takeRequest()
        val reqBody = req.body.readUtf8()
        assertTrue("Expected budget_id in PATCH body: $reqBody", reqBody.contains("\"budget_id\":\"b-jan\""))

        // Compute both months' Checking Balances from Room
        val decTxs = db.transactionDao().observeTransactionsForBudget("b-dec").first()
        val janTxs = db.transactionDao().observeTransactionsForBudget("b-jan").first()
        assertEquals(0, decTxs.size)
        assertEquals(1, janTxs.size)
        assertEquals("2026-12-30", janTxs[0].transaction.occurredOn)
        assertEquals("sf-hash-123", janTxs[0].transaction.importHash)

        val computedDec = BudgetCalculations.computeBudget(
            budget = dec,
            groups = listOf(gDec),
            lineItems = listOf(liDec),
            transactions = decTxs,
        )
        val computedJan = BudgetCalculations.computeBudget(
            budget = jan,
            groups = listOf(gJan),
            lineItems = listOf(liJan),
            transactions = janTxs,
        )
        assertEquals(100_000L, computedDec.checkingBalanceCents)
        assertEquals(-4_500L, computedJan.checkingBalanceCents)
    }

    @Test
    fun datePickerUtcRoundTrip_noOffByOneInNegativeTimezone() {
        val originalTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Denver"))

            val dec30Millis = isoDateToUtcPickerMillis("2026-12-30", 2027, 1)
            assertEquals("2026-12-30", utcPickerMillisToIsoDate(dec30Millis))

            val jan1Fallback = isoDateToUtcPickerMillis(null, 2027, 1)
            assertEquals("2027-01-01", utcPickerMillisToIsoDate(jan1Fallback))

            val blankFallback = isoDateToUtcPickerMillis("  ", 2027, 1)
            assertEquals("2027-01-01", utcPickerMillisToIsoDate(blankFallback))

            val invalidFallback = isoDateToUtcPickerMillis("not-a-date", 2026, 12)
            assertEquals("2026-12-01", utcPickerMillisToIsoDate(invalidFallback))
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun copyBudget_withNullPeriodStartDate_sendsNonNullJsonBody() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """
                {
                  "id":"b-feb","year":2027,"month":2,"currency_code":"USD",
                  "period_start_date":null,"version":1,
                  "created_at":"2027-01-30T00:00:00Z","updated_at":"2027-01-30T00:00:00Z",
                  "groups":[]
                }
                """.trimIndent()
            )
        )
        val res = budgetRepository.copyBudget(
            targetYear = 2027,
            targetMonth = 2,
            sourceYear = 2027,
            sourceMonth = 1,
            overwrite = false,
            periodStartDate = null,
        )
        assertTrue("Expected Success, got $res", res is RepoResult.Success)
        val req = server.takeRequest()
        assertEquals("/api/v1/budgets/2027/2/copy-from/2027/1?overwrite=false", req.path)
        assertEquals("{}", req.body.readUtf8())
        assertNull(db.budgetDao().getBudgetById("b-feb")?.periodStartDate)
    }
}
