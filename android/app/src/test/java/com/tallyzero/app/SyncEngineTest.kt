package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import org.robolectric.RuntimeEnvironment
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.MutationOperation
import com.tallyzero.app.core.db.MutationStatus
import com.tallyzero.app.core.db.SyncStateEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncResult
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SyncEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var engine: SyncEngine
    private lateinit var tokenStore: EncryptedTokenStore
    private var nowEpochMs = 1_766_300_000_000L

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
            produceFile = { File(tempFolder.newFolder(), "sync_test.preferences_pb") }
        )
        tokenStore = EncryptedTokenStore(dataStore, passThroughCipher)
        tokenStore.saveTokens(AuthTokens("access-1", "refresh-1", "sess-1"))

        val baseUrl = server.url("/").toString().trimEnd('/')
        val clients = NetworkFactory.createClients(
            serverUrlProvider = object : ServerUrlProvider {
                override fun currentBaseUrl(): String = baseUrl
            },
            tokenStore = tokenStore,
            onSessionExpired = {},
        )

        engine = SyncEngine(
            db = db,
            syncApi = clients.syncApi,
            budgetApi = clients.budgetApi,
            transactionApi = clients.transactionApi,
            recurringApi = clients.recurringApi,
            okHttpClient = clients.okHttpClient,
            json = clients.json,
            clockEpochMs = { nowEpochMs },
        )
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun initialHydration_loadsBudgetsTransactionsRecurringAndAdvancesSeq() = runTest {
        // 1. GET /api/v1/budgets
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                [
                  {
                    "id": "b-1",
                    "year": 2026,
                    "month": 12,
                    "currency_code": "USD",
                    "version": 2,
                    "updated_at": "2026-12-21T10:00:00Z",
                    "starting_checking_balance_cents": 250000
                  }
                ]
                """.trimIndent()
            )
        )
        // 2. GET /api/v1/budgets/2026/12
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "b-1",
                  "year": 2026,
                  "month": 12,
                  "currency_code": "USD",
                  "version": 2,
                  "created_at": "2026-12-01T00:00:00Z",
                  "updated_at": "2026-12-21T10:00:00Z",
                  "starting_checking_balance_cents": 250000,
                  "groups": [
                    {
                      "id": "g-1",
                      "budget_id": "b-1",
                      "name": "Food",
                      "kind": "expense",
                      "sort_order": 0,
                      "version": 1,
                      "created_at": "2026-12-01T00:00:00Z",
                      "updated_at": "2026-12-01T00:00:00Z",
                      "line_items": [
                        {
                          "id": "li-1",
                          "group_id": "g-1",
                          "budget_id": "b-1",
                          "name": "Groceries",
                          "planned_cents": 65000,
                          "is_sinking_fund": false,
                          "sinking_carryover_cents": 0,
                          "sort_order": 0,
                          "version": 1,
                          "created_at": "2026-12-01T00:00:00Z",
                          "updated_at": "2026-12-01T00:00:00Z"
                        }
                      ]
                    }
                  ]
                }
                """.trimIndent()
            )
        )
        // 3. GET /api/v1/transactions
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "items": [
                    {
                      "id": "tx-1",
                      "budget_id": "b-1",
                      "kind": "expense",
                      "occurred_on": "2026-12-15",
                      "merchant": "Corner Market",
                      "total_cents": 12450,
                      "is_transfer": false,
                      "is_pending": false,
                      "version": 1,
                      "created_at": "2026-12-15T12:00:00Z",
                      "updated_at": "2026-12-15T12:00:00Z",
                      "splits": [
                        {
                          "id": "sp-1",
                          "line_item_id": "li-1",
                          "amount_cents": 12450,
                          "memo": "Weekly groceries"
                        }
                      ]
                    }
                  ],
                  "total": 1,
                  "limit": 200,
                  "offset": 0
                }
                """.trimIndent()
            )
        )
        // 4. GET /api/v1/recurring-bills
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                [
                  {
                    "id": "rb-1",
                    "name": "Electric",
                    "category_group_name": "Utilities",
                    "amount_cents": 14500,
                    "due_day": 5,
                    "is_active": true,
                    "version": 1,
                    "created_at": "2026-12-01T00:00:00Z",
                    "updated_at": "2026-12-01T00:00:00Z"
                  }
                ]
                """.trimIndent()
            )
        )
        // 5. GET /api/v1/sync/changes?since_seq=0&limit=1000
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"changes":[],"next_seq":15,"has_more":false}"""
            )
        )

        val result = engine.syncNow()
        assertTrue(result is SyncResult.Success)
        assertEquals(15L, (result as SyncResult.Success).lastSeq)

        assertEquals(250_000L, db.budgetDao().getLiveBudgetForMonth(2026, 12)?.startingCheckingBalanceCents)
        assertEquals(65_000L, db.budgetDao().getLineItemById("li-1")?.plannedCents)
        assertEquals(12_450L, db.transactionDao().sumLiveSplitsForLineItem("li-1"))
        assertEquals(1, db.recurringBillDao().getLiveBills().size)
        assertEquals(15L, db.syncDao().getSyncState()?.lastSeq)
    }

    @Test
    fun incrementalSync_appliesPaginatedChangesAndSoftDeletes() = runTest {
        db.syncDao().upsertSyncState(SyncStateEntity(lastSeq = 10L))
        db.budgetDao().upsertLineItem(
            LineItemEntity(
                id = "li-del",
                budgetId = "b-1",
                groupId = "g-1",
                name = "Old Item",
                plannedCents = 5000L,
            )
        )

        // Page 1: has_more = true (upsert line item)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "changes": [
                    {
                      "seq": 11,
                      "entity_type": "line_items",
                      "entity_id": "li-new",
                      "operation": "upsert",
                      "changed_at": "2026-12-21T11:00:00Z",
                      "record": {
                        "id": "li-new",
                        "budget_id": "b-1",
                        "group_id": "g-1",
                        "name": "Coffee",
                        "planned_cents": 4500,
                        "is_sinking_fund": false,
                        "sinking_carryover_cents": 0,
                        "sort_order": 2,
                        "version": 1,
                        "created_at": "2026-12-21T11:00:00Z",
                        "updated_at": "2026-12-21T11:00:00Z",
                        "deleted_at": null
                      }
                    }
                  ],
                  "next_seq": 11,
                  "has_more": true
                }
                """.trimIndent()
            )
        )
        // Page 2: has_more = false (soft delete li-del)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "changes": [
                    {
                      "seq": 12,
                      "entity_type": "line_items",
                      "entity_id": "li-del",
                      "operation": "delete",
                      "changed_at": "2026-12-21T11:05:00Z",
                      "record": null
                    }
                  ],
                  "next_seq": 12,
                  "has_more": false
                }
                """.trimIndent()
            )
        )

        val result = engine.syncNow()
        assertTrue(result is SyncResult.Success)
        assertEquals(2, (result as SyncResult.Success).pulledChanges)
        assertEquals(12L, result.lastSeq)

        val liveItems = db.budgetDao().getLineItemsForBudget("b-1")
        assertEquals(1, liveItems.size)
        assertEquals("li-new", liveItems.first().id)
        assertEquals(4500L, liveItems.first().plannedCents)
        assertNotNull(db.budgetDao().getLineItemById("li-del")?.deletedAt)
    }

    @Test
    fun offlineOutbox_queuesWhenOfflineAndReplaysWhenBackOnline() = runTest {
        db.syncDao().upsertSyncState(SyncStateEntity(lastSeq = 20L))

        engine.enqueueMutation(
            entityType = "line_items",
            entityId = "li-1",
            operation = MutationOperation.UPDATE,
            endpoint = "api/v1/line-items/li-1",
            httpMethod = "PATCH",
            payloadJson = """{"version":1,"planned_cents":75000}""",
            baseVersion = 1,
        )

        // Simulate offline by shutting down server temporarily -> actually use a separate dead port?
        // Better: enqueue a socket disconnect via SocketPolicy.DISCONNECT_AT_START.
        server.enqueue(
            MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START)
        )

        val offlineResult = engine.syncNow()
        assertTrue(offlineResult is SyncResult.Offline)
        assertEquals(1, db.syncDao().getPendingCount())

        // Back online: PATCH succeeds, then incremental pull returns seq 21
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"li-1","version":2}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"changes":[],"next_seq":21,"has_more":false}"""
            )
        )

        val onlineResult = engine.syncNow()
        assertTrue(onlineResult is SyncResult.Success)
        assertEquals(1, (onlineResult as SyncResult.Success).pushedCount)
        assertEquals(0, db.syncDao().getPendingCount())
    }

    @Test
    fun conflictHandling_409DetectedAndResolvedWithKeepServerOrRetryLocal() = runTest {
        db.syncDao().upsertSyncState(SyncStateEntity(lastSeq = 30L))
        db.budgetDao().upsertLineItem(
            LineItemEntity(
                id = "li-1",
                budgetId = "b-1",
                groupId = "g-1",
                name = "Groceries",
                plannedCents = 60_000L,
                version = 1,
            )
        )

        val mutation = engine.enqueueMutation(
            entityType = "line_items",
            entityId = "li-1",
            operation = MutationOperation.UPDATE,
            endpoint = "api/v1/line-items/li-1",
            httpMethod = "PATCH",
            payloadJson = """{"version":1,"planned_cents":70000}""",
            baseVersion = 1,
        )

        // 1. Outbox PATCH returns 409 Conflict (wife edited Groceries to $650 -> version 2)
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"detail":"Version conflict: expected 2, got 1"}"""
            )
        )
        // 2. Conflict handler immediately pulls incremental changes to get server version 2
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "changes": [
                    {
                      "seq": 31,
                      "entity_type": "line_items",
                      "entity_id": "li-1",
                      "operation": "upsert",
                      "changed_at": "2026-12-21T12:00:00Z",
                      "record": {
                        "id": "li-1",
                        "budget_id": "b-1",
                        "group_id": "g-1",
                        "name": "Groceries",
                        "planned_cents": 65000,
                        "is_sinking_fund": false,
                        "sinking_carryover_cents": 0,
                        "sort_order": 0,
                        "version": 2,
                        "created_at": "2026-12-01T00:00:00Z",
                        "updated_at": "2026-12-21T12:00:00Z",
                        "deleted_at": null
                      }
                    }
                  ],
                  "next_seq": 31,
                  "has_more": false
                }
                """.trimIndent()
            )
        )
        // 3. Regular incremental pull at end of syncNow()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"changes":[],"next_seq":31,"has_more":false}"""
            )
        )

        val sync1 = engine.syncNow()
        assertTrue(sync1 is SyncResult.Success)
        assertEquals(1, (sync1 as SyncResult.Success).conflictCount)

        val conflictRow = db.syncDao().getMutationById(mutation.id)!!
        assertEquals(MutationStatus.CONFLICT, conflictRow.status)
        assertTrue(conflictRow.serverSnapshotJson!!.contains("65000"))
        assertEquals(65_000L, db.budgetDao().getLineItemById("li-1")?.plannedCents)
        assertEquals(2, db.budgetDao().getLineItemById("li-1")?.version)

        // Now test Retry Local: should patch version -> 2 and replay cleanly!
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"li-1","version":3}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"changes":[],"next_seq":32,"has_more":false}"""
            )
        )

        val retryResult = engine.resolveConflictRetryLocal(mutation.id)
        assertTrue(retryResult is SyncResult.Success)
        assertEquals(0, db.syncDao().getConflictCount())
        assertNull(db.syncDao().getMutationById(mutation.id))

        // Verify the retried PATCH carried version = 2
        val recordedRequests = buildList {
            repeat(5) { add(server.takeRequest()) }
        }
        val retriedPatch = recordedRequests[3]
        assertEquals("PATCH", retriedPatch.method)
        val retriedBody = retriedPatch.body.readUtf8()
        assertTrue("Expected rebased version 2 in $retriedBody", retriedBody.contains("\"version\":2"))
        assertTrue("Expected local planned_cents 70000 in $retriedBody", retriedBody.contains("70000"))

        // Also test Keep Server flow directly
        val m2 = engine.enqueueMutation(
            entityType = "line_items",
            entityId = "li-1",
            operation = MutationOperation.UPDATE,
            endpoint = "api/v1/line-items/li-1",
            httpMethod = "PATCH",
            payloadJson = """{"version":1,"planned_cents":80000}""",
        )
        db.syncDao().updateMutationStatus(m2.id, MutationStatus.CONFLICT, "Conflict", "{}")
        assertEquals(1, db.syncDao().getConflictCount())
        engine.resolveConflictKeepServer(m2.id)
        assertEquals(0, db.syncDao().getConflictCount())
        assertNull(db.syncDao().getMutationById(m2.id))
    }
}
