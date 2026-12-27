package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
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
import kotlinx.coroutines.flow.first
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class FailedMutationSyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var engine: SyncEngine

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
            produceFile = { File(tempFolder.newFolder(), "failed_sync_test.preferences_pb") }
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
        engine = SyncEngine(
            db = db,
            syncApi = clients.syncApi,
            budgetApi = clients.budgetApi,
            transactionApi = clients.transactionApi,
            recurringApi = clients.recurringApi,
            okHttpClient = clients.okHttpClient,
            json = clients.json,
        )
        db.syncDao().upsertSyncState(SyncStateEntity(lastSeq = 20L))
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    private suspend fun enqueueLineItemEdit(itemId: String = "li-1", planned: Long = 70_000L) =
        engine.enqueueMutation(
            entityType = "line_items",
            entityId = itemId,
            operation = MutationOperation.UPDATE,
            endpoint = "api/v1/line-items/" + itemId,
            httpMethod = "PATCH",
            payloadJson = "{\"version\":1,\"planned_cents\":" + planned + "}",
            baseVersion = 1,
        )

    private fun emptyChanges(seq: Long = 20L) =
        MockResponse().setResponseCode(200).setBody("{\"changes\":[],\"next_seq\":" + seq + ",\"has_more\":false}")

    private fun enqueueServerSnapshot(plannedCents: Long) {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":"b-1","year":2026,"month":12,"currency_code":"USD","version":2,"updated_at":"2026-12-21T10:00:00Z","starting_checking_balance_cents":250000}]"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "b-1", "year": 2026, "month": 12, "currency_code": "USD", "version": 2,
                  "created_at": "2026-12-01T00:00:00Z", "updated_at": "2026-12-21T10:00:00Z",
                  "starting_checking_balance_cents": 250000,
                  "groups": [
                    {
                      "id": "g-1", "budget_id": "b-1", "name": "Food", "kind": "expense", "sort_order": 0,
                      "version": 1, "created_at": "2026-12-01T00:00:00Z", "updated_at": "2026-12-01T00:00:00Z",
                      "line_items": [
                        {
                          "id": "li-1", "group_id": "g-1", "budget_id": "b-1", "name": "Groceries",
                          "planned_cents": PLANNED, "is_sinking_fund": false, "sinking_carryover_cents": 0,
                          "sort_order": 0, "version": 1, "created_at": "2026-12-01T00:00:00Z",
                          "updated_at": "2026-12-01T00:00:00Z"
                        },
                        {
                          "id": "li-2", "group_id": "g-1", "budget_id": "b-1", "name": "Dining",
                          "planned_cents": 20000, "is_sinking_fund": false, "sinking_carryover_cents": 0,
                          "sort_order": 1, "version": 1, "created_at": "2026-12-01T00:00:00Z",
                          "updated_at": "2026-12-01T00:00:00Z"
                        }
                      ]
                    }
                  ]
                }
                """.trimIndent().replace("PLANNED", plannedCents.toString())
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"items":[],"total":0,"limit":200,"offset":0}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
    }

    @Test
    fun unauthorized401_keepsMutationPendingForRetry() = runTest {
        val mutation = enqueueLineItemEdit()
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Not authenticated"}"""))
        // Token refresh also fails, so the 401 reaches the sync engine.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Refresh token expired"}"""))

        val result = engine.syncNow()
        assertTrue("Expected Offline/retryable result, got " + result, result is SyncResult.Offline)

        val row = db.syncDao().getMutationById(mutation.id)
        assertNotNull(row)
        assertEquals(MutationStatus.PENDING, row!!.status)
        assertEquals("Not authenticated", row.errorMessage)
        assertEquals(1, db.syncDao().getPendingCount())
        assertEquals(0, db.syncDao().getFailedCount())
    }

    @Test
    fun rateLimited429_keepsMutationPendingForRetry() = runTest {
        val mutation = enqueueLineItemEdit()
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"detail":"Rate limit exceeded"}"""))

        val result = engine.syncNow()
        assertTrue(result is SyncResult.Offline)

        val row = db.syncDao().getMutationById(mutation.id)!!
        assertEquals(MutationStatus.PENDING, row.status)
        assertEquals("Rate limit exceeded", row.errorMessage)
        assertEquals(0, db.syncDao().getFailedCount())

        // Next sync retries it and succeeds.
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"li-1","version":2}"""))
        server.enqueue(emptyChanges(21L))
        val retry = engine.syncNow()
        assertTrue(retry is SyncResult.Success)
        assertNull(db.syncDao().getMutationById(mutation.id))
    }

    @Test
    fun validation422_marksMutationFailedWithServerDetailAndIsObservable() = runTest {
        val mutation = enqueueLineItemEdit()
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"detail":"planned_cents must be non-negative"}"""))
        server.enqueue(emptyChanges())

        val result = engine.syncNow()
        assertTrue(result is SyncResult.Success)

        val row = db.syncDao().getMutationById(mutation.id)!!
        assertEquals(MutationStatus.FAILED, row.status)
        assertEquals("planned_cents must be non-negative", row.errorMessage)
        assertTrue(row.serverSnapshotJson!!.contains("non-negative"))

        val observed = engine.failedMutationsFlow.first()
        assertEquals(listOf(mutation.id), observed.map { it.id })
        assertEquals(1, engine.statusFlow.first().failedCount)
        assertTrue(db.syncDao().getSyncState()!!.lastError!!.contains("rejected"))
    }

    @Test
    fun badRequest400_marksMutationFailed() = runTest {
        val mutation = enqueueLineItemEdit()
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"detail":"Malformed change"}"""))
        server.enqueue(emptyChanges())

        engine.syncNow()
        assertEquals(MutationStatus.FAILED, db.syncDao().getMutationById(mutation.id)!!.status)
    }

    @Test
    fun retryFailedMutation_resetsToPendingAndSucceedsOnNextSync() = runTest {
        val mutation = enqueueLineItemEdit()
        db.syncDao().updateMutationStatus(mutation.id, MutationStatus.FAILED, "Server rejected change", "{}")
        assertEquals(1, db.syncDao().getFailedCount())

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"li-1","version":2}"""))
        server.enqueue(emptyChanges(21L))

        val result = engine.retryFailedMutation(mutation.id)
        assertTrue(result is SyncResult.Success)
        assertNull(db.syncDao().getMutationById(mutation.id))
        assertEquals(0, db.syncDao().getFailedCount())
        assertEquals(0, engine.failedMutationsFlow.first().size)

        val patch = server.takeRequest()
        assertEquals("PATCH", patch.method)
        assertTrue(patch.body.readUtf8().contains("70000"))
    }

    @Test
    fun discardFailedMutation_removesRowAndRestoresServerState() = runTest {
        // Local optimistic edit that the server rejected.
        db.budgetDao().upsertLineItem(
            LineItemEntity(
                id = "li-1",
                budgetId = "b-1",
                groupId = "g-1",
                name = "Groceries",
                plannedCents = 99_900L,
                version = 1,
            )
        )
        val mutation = enqueueLineItemEdit(planned = 99_900L)
        db.syncDao().updateMutationStatus(mutation.id, MutationStatus.FAILED, "Rejected", "{}")

        enqueueServerSnapshot(plannedCents = 65_000L)
        server.enqueue(emptyChanges(22L))

        val result = engine.discardFailedMutation(mutation.id)
        assertTrue("Expected success, got " + result, result is SyncResult.Success)
        assertNull(db.syncDao().getMutationById(mutation.id))
        assertEquals(0, db.syncDao().getFailedCount())
        assertEquals(65_000L, db.budgetDao().getLineItemById("li-1")?.plannedCents)
        assertEquals(20_000L, db.budgetDao().getLineItemById("li-2")?.plannedCents)
    }

    @Test
    fun discardFailedMutation_whileOfflineKeepsFailedRowAndLocalData() = runTest {
        db.budgetDao().upsertLineItem(
            LineItemEntity(id = "li-1", budgetId = "b-1", groupId = "g-1", name = "Groceries", plannedCents = 99_900L, version = 1)
        )
        val mutation = enqueueLineItemEdit(planned = 99_900L)
        db.syncDao().updateMutationStatus(mutation.id, MutationStatus.FAILED, "Rejected", "{}")
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START))

        val result = engine.discardFailedMutation(mutation.id)
        assertTrue(result is SyncResult.Offline)
        assertEquals(MutationStatus.FAILED, db.syncDao().getMutationById(mutation.id)!!.status)
        assertEquals(99_900L, db.budgetDao().getLineItemById("li-1")?.plannedCents)
    }
}
