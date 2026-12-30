package com.tallyzero.app

import androidx.room.Room
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import okhttp3.mockwebserver.MockWebServer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import com.tallyzero.app.feature.budget.BudgetCalculations
import com.tallyzero.app.feature.budget.BudgetRepository
import com.tallyzero.app.feature.budget.MatchActual
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Regression tests for the Budget Item detail screen, which used to add refund
 * splits instead of subtracting them (Christmas showed $167.44 instead of $121.28).
 *
 * Christmas scenario (integer cents):
 *   expenses $144.36 + refund $23.08 stored as positive cents
 *   planned $167.44, carryover $0.00
 *   net actual $121.28, remaining / sinking available $46.16
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class BudgetItemRefundActualsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var repository: BudgetRepository

    private val budget = BudgetEntity(id = "b-dec", year = 2026, month = 12)
    private val savings = CategoryGroupEntity(id = "g-sav", budgetId = "b-dec", name = "Savings", kind = "savings")
    private val expenses = CategoryGroupEntity(id = "g-exp", budgetId = "b-dec", name = "Living", kind = "expense")
    private val christmas = LineItemEntity(
        id = "li-xmas",
        budgetId = "b-dec",
        groupId = "g-sav",
        name = "Christmas",
        plannedCents = 16_744L,
        isSinkingFund = true,
        sinkingCarryoverCents = 0L,
    )
    private val groceries = LineItemEntity(
        id = "li-groc",
        budgetId = "b-dec",
        groupId = "g-exp",
        name = "Groceries",
        plannedCents = 16_744L,
    )

    private fun tx(
        id: String,
        kind: String,
        totalCents: Long,
        isTransfer: Boolean = false,
        deletedAt: String? = null,
    ) = TransactionEntity(
        id = id,
        budgetId = "b-dec",
        kind = kind,
        occurredOn = "2026-12-04",
        totalCents = totalCents,
        isTransfer = isTransfer,
        deletedAt = deletedAt,
    )

    private fun split(id: String, txId: String, lineItemId: String, amountCents: Long) =
        TransactionSplitEntity(id = id, transactionId = txId, lineItemId = lineItemId, amountCents = amountCents)

    /** Christmas: $100.00 + $44.36 expenses, $23.08 refund, plus noise that must not count. */
    private val christmasTransactions = listOf(
        TransactionWithSplits(tx("tx-1", "expense", 10_000L), listOf(split("s-1", "tx-1", "li-xmas", 10_000L))),
        // Split transaction: only the Christmas portion counts toward Christmas.
        TransactionWithSplits(
            tx("tx-2", "expense", 5_436L),
            listOf(split("s-2a", "tx-2", "li-xmas", 4_436L), split("s-2b", "tx-2", "li-groc", 1_000L)),
        ),
        TransactionWithSplits(tx("tx-3", "refund", 2_308L), listOf(split("s-3", "tx-3", "li-xmas", 2_308L))),
        TransactionWithSplits(tx("tx-4", "expense", 9_999L, isTransfer = true), listOf(split("s-4", "tx-4", "li-xmas", 9_999L))),
        TransactionWithSplits(
            tx("tx-5", "refund", 5_000L, deletedAt = "2026-12-05T00:00:00Z"),
            listOf(split("s-5", "tx-5", "li-xmas", 5_000L)),
        ),
    )

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, TallyZeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
        val dataStore = PreferenceDataStoreFactory.create(
            produceFile = { File(tempFolder.newFolder(), "budget_item_refund_test.preferences_pb") }
        )
        val tokenStore = EncryptedTokenStore(dataStore, object : TokenCipher {
            override fun encrypt(plaintext: String): String = plaintext
            override fun decrypt(ciphertext: String): String = ciphertext
        })
        val baseUrl = server.url("/").toString().trimEnd('/')
        val clients = NetworkFactory.createClients(
            serverUrlProvider = object : ServerUrlProvider {
                override fun currentBaseUrl(): String = baseUrl
            },
            tokenStore = tokenStore,
            onSessionExpired = {},
        )
        val syncEngine = SyncEngine(
            db = db,
            syncApi = clients.syncApi,
            budgetApi = clients.budgetApi,
            transactionApi = clients.transactionApi,
            recurringApi = clients.recurringApi,
            okHttpClient = clients.okHttpClient,
            json = clients.json,
        )
        repository = BudgetRepository(
            db = db,
            budgetApi = clients.budgetApi,
            transactionApi = clients.transactionApi,
            simpleFinApi = clients.simpleFinApi,
            syncEngine = syncEngine,
            json = clients.json,
        )
    }

    @After
    fun tearDown() {
        db.close()
        runCatching { server.shutdown() }
    }

    private suspend fun seed() {
        db.budgetDao().upsertBudget(budget)
        db.budgetDao().upsertGroup(savings)
        db.budgetDao().upsertGroup(expenses)
        db.budgetDao().upsertLineItem(christmas)
        db.budgetDao().upsertLineItem(groceries)
        for (t in christmasTransactions) {
            db.transactionDao().upsertTransactionWithSplits(t.transaction, t.splits)
        }
    }

    @Test
    fun signedSplitActualCents_refundsSubtractAndTransfersAreIgnored() {
        assertEquals(2_308L, BudgetCalculations.signedSplitActualCents("expense", false, 2_308L))
        assertEquals(2_308L, BudgetCalculations.signedSplitActualCents("income", false, 2_308L))
        assertEquals(-2_308L, BudgetCalculations.signedSplitActualCents("refund", false, 2_308L))
        assertEquals(0L, BudgetCalculations.signedSplitActualCents("expense", true, 2_308L))
        assertEquals(0L, BudgetCalculations.signedSplitActualCents("refund", true, 2_308L))
    }

    @Test
    fun computeLineItem_sinkingFundNetsRefunds() {
        val item = BudgetCalculations.computeLineItem(christmas, "savings", christmasTransactions)
        assertEquals(12_128L, item.actualCents)
        assertEquals(4_616L, item.remainingCents)
        assertEquals(4_616L, item.sinkingAvailableCents)
        // tx-1, tx-2, tx-3 and the transfer tx-4 touch Christmas; deleted tx-5 does not.
        assertEquals(4, item.transactionCount)
        assertEquals("savings", item.groupKind)

        // Planned ($167.44) differs from net actual ($121.28), so "Set planned to actual" is enabled.
        assertFalse(MatchActual.alreadyMatches(item.entity.plannedCents, item.actualCents))
        assertEquals(12_128L, MatchActual.plannedCentsForActual(item.actualCents))
        // The old bug added the refund: $144.36 + $23.08 = $167.44, which looked already matched.
        assertTrue(MatchActual.alreadyMatches(16_744L, 16_744L))
    }

    @Test
    fun computeLineItem_matchesComputeBudgetForEveryLineItem() {
        val computed = BudgetCalculations.computeBudget(
            budget,
            listOf(savings, expenses),
            listOf(christmas, groceries),
            christmasTransactions,
        )
        val fromBudget = computed.groups.flatMap { it.items }.associateBy { it.entity.id }
        for (item in listOf(christmas, groceries)) {
            val detail = BudgetCalculations.computeLineItem(item, fromBudget.getValue(item.id).groupKind, christmasTransactions)
            val main = fromBudget.getValue(item.id)
            assertEquals(item.name, main.actualCents, detail.actualCents)
            assertEquals(item.name, main.remainingCents, detail.remainingCents)
            assertEquals(item.name, main.sinkingAvailableCents, detail.sinkingAvailableCents)
            assertEquals(item.name, main.transactionCount, detail.transactionCount)
        }
        assertEquals(12_128L, fromBudget.getValue("li-xmas").actualCents)
        assertEquals(1_000L, fromBudget.getValue("li-groc").actualCents)
    }

    @Test
    fun observeComputedLineItem_sinkingFundRefundSubtractsAndEnablesMatchActual() = runTest {
        seed()
        val item = repository.observeComputedLineItem("b-dec", "li-xmas").first()
        assertNotNull(item)
        item!!
        assertEquals(12_128L, item.actualCents)
        assertEquals(4_616L, item.remainingCents)
        assertEquals(4_616L, item.sinkingAvailableCents)
        assertEquals(4, item.transactionCount)
        assertFalse(MatchActual.alreadyMatches(item.entity.plannedCents, item.actualCents))
        assertEquals(12_128L, MatchActual.plannedCentsForActual(item.actualCents))

        // After setting planned to actual, the sinking fund is zero and the button disables.
        val matched = item.entity.copy(plannedCents = MatchActual.plannedCentsForActual(item.actualCents))
        db.budgetDao().upsertLineItem(matched)
        val after = repository.observeComputedLineItem("b-dec", "li-xmas").first()!!
        assertEquals(0L, after.sinkingAvailableCents)
        assertTrue(MatchActual.alreadyMatches(after.entity.plannedCents, after.actualCents))
    }

    @Test
    fun observeComputedLineItem_regularLineItemWithRefundAndCarryover() = runTest {
        seed()
        db.transactionDao().upsertTransactionWithSplits(
            tx("tx-6", "refund", 250L),
            listOf(split("s-6", "tx-6", "li-groc", 250L)),
        )
        val item = repository.observeComputedLineItem("b-dec", "li-groc").first()!!
        assertEquals(750L, item.actualCents)
        assertEquals(15_994L, item.remainingCents)
        assertNull(item.sinkingAvailableCents)
        assertFalse(MatchActual.alreadyMatches(item.entity.plannedCents, item.actualCents))

        val main = repository.observeBudgetForMonth(2026, 12).first()!!
            .groups.flatMap { it.items }.first { it.entity.id == "li-groc" }
        assertEquals(main.actualCents, item.actualCents)
    }

    @Test
    fun observeComputedLineItem_sinkingCarryoverIncludedInAvailable() = runTest {
        seed()
        db.budgetDao().upsertLineItem(christmas.copy(sinkingCarryoverCents = 1_500L))
        val item = repository.observeComputedLineItem("b-dec", "li-xmas").first()!!
        assertEquals(12_128L, item.actualCents)
        assertEquals(6_116L, item.sinkingAvailableCents)
    }
}
