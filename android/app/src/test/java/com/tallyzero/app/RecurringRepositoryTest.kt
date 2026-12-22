package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.db.MutationStatus
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.feature.budget.BudgetRepository
import com.tallyzero.app.feature.budget.RepoResult
import com.tallyzero.app.feature.recurring.RecurringRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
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
class RecurringRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var syncEngine: SyncEngine
    private lateinit var repository: RecurringRepository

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
            produceFile = { File(tempFolder.newFolder(), "rec_repo_test.preferences_pb") }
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

        val budgetRepo = BudgetRepository(
            db = db,
            budgetApi = clients.budgetApi,
            transactionApi = clients.transactionApi,
            simpleFinApi = clients.simpleFinApi,
            syncEngine = syncEngine,
            json = clients.json,
        )

        repository = RecurringRepository(
            db = db,
            recurringApi = clients.recurringApi,
            budgetRepository = budgetRepo,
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
    fun onlineCreateUpdateDeleteRecurringBillPersistsInRoom() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """
                {
                  "id": "bill-1",
                  "name": "Internet",
                  "category_group_name": "Utilities",
                  "amount_cents": 7999,
                  "due_day": 15,
                  "is_active": true,
                  "version": 1,
                  "created_at": "2026-12-01T00:00:00Z",
                  "updated_at": "2026-12-01T00:00:00Z"
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "bill-1",
                  "name": "Fiber Internet",
                  "category_group_name": "Utilities",
                  "amount_cents": 8499,
                  "due_day": 18,
                  "is_active": true,
                  "version": 2,
                  "created_at": "2026-12-01T00:00:00Z",
                  "updated_at": "2026-12-02T00:00:00Z"
                }
                """.trimIndent()
            )
        )
        server.enqueue(MockResponse().setResponseCode(204))

        val created = repository.createBill("Internet", "Utilities", 7999L, 15, true)
        assertTrue(created is RepoResult.Success)
        val createdEntity = (created as RepoResult.Success).data
        assertEquals("bill-1", createdEntity.id)
        assertEquals(7999L, createdEntity.amountCents)

        val updated = repository.updateBill(createdEntity, "Fiber Internet", "Utilities", 8499L, 18, true)
        assertTrue(updated is RepoResult.Success)
        val updatedEntity = (updated as RepoResult.Success).data
        assertEquals(2, updatedEntity.version)
        assertEquals(8499L, updatedEntity.amountCents)

        val deleted = repository.deleteBill(updatedEntity)
        assertTrue(deleted is RepoResult.Success)
        assertTrue(repository.observeRecurringBills().first().isEmpty())
    }

    @Test
    fun offlineRecurringCrudQueuesPendingMutations() = runTest {
        server.shutdown()

        val created = repository.createBill("Electric", "Housing", 14500L, 10, true)
        assertTrue(created is RepoResult.Success)
        val entity = (created as RepoResult.Success).data
        assertTrue(created.queuedOffline)
        assertEquals(1, repository.observeRecurringBills().first().size)

        val updated = repository.updateBill(entity, "Electric Utility", "Housing", 15000L, 12, false)
        assertTrue(updated is RepoResult.Success)
        assertTrue((updated as RepoResult.Success).queuedOffline)

        val deleted = repository.deleteBill(updated.data)
        assertTrue(deleted is RepoResult.Success)
        assertTrue((deleted as RepoResult.Success).queuedOffline)
        assertTrue(repository.observeRecurringBills().first().isEmpty())

        val mutations = db.syncDao().getMutationsByStatus(MutationStatus.PENDING)
        assertEquals(3, mutations.size)
        assertEquals(listOf("CREATE", "UPDATE", "DELETE"), mutations.map { it.operation })
        assertTrue(mutations.all { it.entityType == "recurring_bills" })
    }
}
