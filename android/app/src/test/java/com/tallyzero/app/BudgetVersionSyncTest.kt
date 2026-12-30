package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.SyncStateEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.feature.budget.BudgetRepository
import com.tallyzero.app.feature.budget.RepoResult
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import java.util.Collections

/**
 * The server bumps the auto-remainder line item's version when other line items change but only
 * returns the edited item, so Android must pull afterwards; a 409/412 must also pull so the next
 * edit does not resend a stale version.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class BudgetVersionSyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var repository: BudgetRepository

    private val paths: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val patchBodies: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Server version of the auto-remainder item after the edit. */
    private var serverAutoVersion = 5
    private var serverAutoPlanned = 70_000L
    private var patchStatus = 200

    private fun json(code: Int, body: String) = MockResponse()
        .setResponseCode(code)
        .addHeader("Content-Type", "application/json")
        .setBody(body)

    private fun lineItemDto(id: String, groupId: String, name: String, planned: Long, version: Int, auto: Boolean) = """
        {"id":"$id","group_id":"$groupId","budget_id":"b-1","name":"$name","planned_cents":$planned,
         "is_sinking_fund":false,"sinking_carryover_cents":0,"auto_remainder":$auto,"sort_order":0,
         "version":$version,"created_at":"2026-12-01T00:00:00Z","updated_at":"2026-12-21T12:00:00Z"}
    """.trimIndent()

    private fun syncChanges() = """
        {"changes":[{"seq":11,"entity_type":"line_items","entity_id":"li-auto","operation":"update",
          "changed_at":"2026-12-21T12:00:00Z",
          "record":{"id":"li-auto","budget_id":"b-1","group_id":"g-sav","name":"Margin","planned_cents":$serverAutoPlanned,
                    "auto_remainder":true,"version":$serverAutoVersion}}],
         "next_seq":11,"has_more":false}
    """.trimIndent()

    @Before
    fun setUp() = runTest {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                paths.add(request.method + " " + path.substringBefore('?'))
                return when {
                    request.method == "PATCH" && path.startsWith("/api/v1/line-items/li-groc") -> {
                        patchBodies.add(request.body.readUtf8())
                        if (patchStatus != 200) {
                            json(patchStatus, """{"detail":"Version mismatch"}""")
                        } else {
                            json(200, lineItemDto("li-groc", "g-exp", "Groceries", 30_000L, 3, false))
                        }
                    }
                    request.method == "DELETE" && path.startsWith("/api/v1/line-items/li-groc") ->
                        MockResponse().setResponseCode(204)
                    path.startsWith("/api/v1/sync/changes") -> json(200, syncChanges())
                    path.startsWith("/api/v1/simplefin/sync") -> json(404, """{"detail":"not connected"}""")
                    else -> json(404, """{"detail":"unexpected $path"}""")
                }
            }
        }
        server.start()

        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, TallyZeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dataStore = PreferenceDataStoreFactory.create(
            produceFile = { File(tempFolder.newFolder(), "budget_version_sync_test.preferences_pb") }
        )
        val tokenStore = EncryptedTokenStore(dataStore, object : TokenCipher {
            override fun encrypt(plaintext: String): String = plaintext
            override fun decrypt(ciphertext: String): String = ciphertext
        })
        tokenStore.saveTokens(AuthTokens("access-1", "refresh-1", "sess-1"))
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

        db.budgetDao().upsertBudget(BudgetEntity(id = "b-1", year = 2026, month = 12))
        db.budgetDao().upsertGroup(CategoryGroupEntity(id = "g-inc", budgetId = "b-1", name = "Income", kind = "income"))
        db.budgetDao().upsertGroup(CategoryGroupEntity(id = "g-exp", budgetId = "b-1", name = "Living", kind = "expense"))
        db.budgetDao().upsertGroup(CategoryGroupEntity(id = "g-sav", budgetId = "b-1", name = "Savings", kind = "savings"))
        db.budgetDao().upsertLineItem(
            LineItemEntity(id = "li-pay", budgetId = "b-1", groupId = "g-inc", name = "Pay", plannedCents = 100_000L)
        )
        db.budgetDao().upsertLineItem(
            LineItemEntity(id = "li-groc", budgetId = "b-1", groupId = "g-exp", name = "Groceries", plannedCents = 20_000L, version = 2)
        )
        db.budgetDao().upsertLineItem(
            LineItemEntity(
                id = "li-auto", budgetId = "b-1", groupId = "g-sav", name = "Margin",
                plannedCents = 80_000L, autoRemainder = true, version = 4,
            )
        )
        // Incremental pull path (not full hydration).
        db.syncDao().upsertSyncState(SyncStateEntity(lastSeq = 10L))
    }

    @After
    fun tearDown() {
        db.close()
        runCatching { server.shutdown() }
    }

    private fun pulledChanges() = paths.count { it == "GET /api/v1/sync/changes" }

    @Test
    fun updateLineItem_autoRemainderChanged_pullsServerBumpedVersion() = runTest {
        val stale = db.budgetDao().getLineItemById("li-groc")!!
        val result = repository.updateLineItem(item = stale, plannedCents = 30_000L)
        assertTrue(result is RepoResult.Success)

        // Local recompute moved the margin 80,000 -> 70,000, so a pull was triggered.
        assertEquals(1, pulledChanges())
        val auto = db.budgetDao().getLineItemById("li-auto")!!
        assertEquals(70_000L, auto.plannedCents)
        assertEquals(5, auto.version)
        assertEquals(3, db.budgetDao().getLineItemById("li-groc")!!.version)
    }

    @Test
    fun updateLineItem_withoutAutoRemainder_doesNotPull() = runTest {
        db.budgetDao().upsertLineItem(db.budgetDao().getLineItemById("li-auto")!!.copy(autoRemainder = false))
        val result = repository.updateLineItem(item = db.budgetDao().getLineItemById("li-groc")!!, plannedCents = 30_000L)
        assertTrue(result is RepoResult.Success)
        assertEquals(0, pulledChanges())
    }

    @Test
    fun deleteLineItem_success_pullsAutoRemainderVersion() = runTest {
        serverAutoPlanned = 100_000L
        serverAutoVersion = 6
        val result = repository.deleteLineItem(db.budgetDao().getLineItemById("li-groc")!!)
        assertTrue(result is RepoResult.Success)
        assertEquals(1, pulledChanges())
        assertEquals(6, db.budgetDao().getLineItemById("li-auto")!!.version)
    }

    @Test
    fun updateLineItem_conflict409_rollsBackAndPullsLatestVersion() = runTest {
        patchStatus = 409
        serverAutoVersion = 9
        serverAutoPlanned = 80_000L
        val item = db.budgetDao().getLineItemById("li-groc")!!
        val result = repository.updateLineItem(item = item, plannedCents = 30_000L)
        assertTrue(result is RepoResult.Error)

        assertEquals(1, pulledChanges())
        // Rolled back locally, then refreshed from the server.
        assertEquals(20_000L, db.budgetDao().getLineItemById("li-groc")!!.plannedCents)
        assertEquals(9, db.budgetDao().getLineItemById("li-auto")!!.version)
    }

    @Test
    fun updateLineItem_nonConflictHttpError_doesNotPull() = runTest {
        patchStatus = 422
        val result = repository.updateLineItem(item = db.budgetDao().getLineItemById("li-groc")!!, plannedCents = 30_000L)
        assertTrue(result is RepoResult.Error)
        assertEquals(0, pulledChanges())
    }

    @Test
    fun updateLineItem_staleUiVersion_sendsLatestRoomVersion() = runTest {
        // UI still holds version 2, but Room already received version 7 from a sync.
        val staleUiItem = db.budgetDao().getLineItemById("li-groc")!!
        db.budgetDao().upsertLineItem(staleUiItem.copy(version = 7))
        repository.updateLineItem(item = staleUiItem, plannedCents = 30_000L)
        assertEquals(1, patchBodies.size)
        assertTrue(patchBodies[0], patchBodies[0].contains("\"version\":7"))
    }
}
