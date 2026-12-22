package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.MutationStatus
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.feature.budget.BudgetRepository
import com.tallyzero.app.feature.budget.RepoResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class BudgetRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var syncEngine: SyncEngine
    private lateinit var repository: BudgetRepository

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
            produceFile = { File(tempFolder.newFolder(), "budget_repo_test.preferences_pb") }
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

    @Test
    fun updateLineItemPlanned_offlineUpdatesRoomOptimisticallyAndQueuesOutbox() = runTest {
        val budget = BudgetEntity(id = "b-1", year = 2026, month = 12, startingCheckingBalanceCents = 50_000L)
        val group = CategoryGroupEntity(id = "g-1", budgetId = "b-1", name = "Living", kind = "expense", sortOrder = 0)
        val item = LineItemEntity(id = "li-1", budgetId = "b-1", groupId = "g-1", name = "Groceries", plannedCents = 40_000L, version = 2)
        db.budgetDao().upsertBudget(budget)
        db.budgetDao().upsertGroup(group)
        db.budgetDao().upsertLineItem(item)

        // Shut down MockWebServer to simulate offline IOException
        server.shutdown()

        val result = repository.updateLineItem(item = item, plannedCents = 55_000L)
        assertTrue(result is RepoResult.Success)
        val success = result as RepoResult.Success
        assertTrue(success.queuedOffline)
        assertEquals(55_000L, success.data.plannedCents)

        // Verify Room was updated optimistically right away
        val stored = db.budgetDao().getLineItemById("li-1")
        assertNotNull(stored)
        assertEquals(55_000L, stored!!.plannedCents)

        // Verify PendingMutationEntity was enqueued in SyncDao
        val pending = db.syncDao().getMutationsByStatus(MutationStatus.PENDING)
        assertEquals(1, pending.size)
        assertEquals("line_item", pending[0].entityType)
        assertEquals("li-1", pending[0].entityId)
        assertEquals("PATCH", pending[0].httpMethod)
        assertEquals("api/v1/line-items/li-1", pending[0].endpoint)
        assertEquals(2, pending[0].baseVersion)
    }

    @Test
    fun updateLineItemPlanned_onlinePersistsServerResponseWithoutOutbox() = runTest {
        val budget = BudgetEntity(id = "b-2", year = 2026, month = 12)
        val group = CategoryGroupEntity(id = "g-2", budgetId = "b-2", name = "Living", kind = "expense", sortOrder = 0)
        val item = LineItemEntity(id = "li-2", budgetId = "b-2", groupId = "g-2", name = "Gas", plannedCents = 10_000L, version = 1)
        db.budgetDao().upsertBudget(budget)
        db.budgetDao().upsertGroup(group)
        db.budgetDao().upsertLineItem(item)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "id": "li-2",
                      "group_id": "g-2",
                      "budget_id": "b-2",
                      "name": "Gas",
                      "planned_cents": 15000,
                      "actual_cents": 0,
                      "spent_cents": 0,
                      "remaining_cents": 15000,
                      "is_sinking_fund": false,
                      "sinking_carryover_cents": 0,
                      "sort_order": 0,
                      "version": 2,
                      "created_at": "2026-12-01T00:00:00Z",
                      "updated_at": "2026-12-21T12:00:00Z"
                    }
                    """.trimIndent()
                )
        )

        val result = repository.updateLineItem(item = item, plannedCents = 15_000L)
        assertTrue(result is RepoResult.Success)
        val success = result as RepoResult.Success
        assertFalse(success.queuedOffline)
        assertEquals(2, success.data.version)
        assertEquals(15_000L, success.data.plannedCents)

        val computed = repository.observeBudgetForMonth(2026, 12).first()
        assertNotNull(computed)
        assertEquals(15_000L, computed!!.plannedExpenseCents)
        assertEquals(0, db.syncDao().getPendingCount())
    }
}
