package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.tallyzero.app.core.config.ServerUrlProvider
import com.tallyzero.app.core.db.SyncStateEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.network.SimpleFinApi
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncResult
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class BankAutoSyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: TallyZeroDatabase
    private lateinit var engine: SyncEngine
    private lateinit var simpleFinApi: SimpleFinApi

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
            produceFile = { File(tempFolder.newFolder(), "bank_sync_test.preferences_pb") }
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
        simpleFinApi = clients.simpleFinApi
        engine = SyncEngine(
            db = db,
            syncApi = clients.syncApi,
            budgetApi = clients.budgetApi,
            transactionApi = clients.transactionApi,
            recurringApi = clients.recurringApi,
            okHttpClient = clients.okHttpClient,
            json = clients.json,
            simpleFinApi = simpleFinApi,
        )
        // Already hydrated: syncNow pushes (nothing pending) and pulls incremental changes.
        db.syncDao().upsertSyncState(SyncStateEntity(lastSeq = 10L))
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    private fun enqueueChanges() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"changes":[],"next_seq":10,"has_more":false}"""))
    }

    private fun recordedPaths(): List<String> = buildList {
        repeat(server.requestCount) { add(server.takeRequest().let { it.method + " " + it.path }) }
    }

    @Test
    fun automaticSync_requestsSessionBankSyncBeforePullingServerChanges() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"synced":true,"skipped_reason":null,"imported_count":2,"auto_sync_enabled":true}"""
            )
        )
        enqueueChanges()

        val result = engine.syncNow()
        assertTrue("result=$result", result is SyncResult.Success)
        val paths = recordedPaths()
        println("PATHS=" + paths)
        assertEquals(2, paths.size)
        assertTrue(paths[0], paths[0].startsWith("POST /api/v1/simplefin/sync?") && paths[0].contains("mode=session"))
        assertTrue(paths[1].startsWith("GET /api/v1/sync/changes"))
    }

    @Test
    fun automaticSync_toleratesSimpleFinNotConnected() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(404).setBody("""{"detail":"SimpleFIN is not connected"}""")
        )
        enqueueChanges()
        val result = engine.syncNow()
        assertTrue("result=$result", result is SyncResult.Success)
        assertEquals(10L, (result as SyncResult.Success).lastSeq)
    }

    @Test
    fun automaticSync_toleratesCooldownSkipAndServerErrors() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"synced":false,"skipped_reason":"cooldown","auto_sync_enabled":true}""")
        )
        enqueueChanges()
        assertTrue(engine.syncNow() is SyncResult.Success)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"synced":false,"skipped_reason":"auto_sync_disabled"}"""))
        assertFalse(engine.requestBankRefreshBestEffortQuiet())

        server.enqueue(MockResponse().setResponseCode(500).setBody("oops"))
        enqueueChanges()
        assertTrue(engine.syncNow() is SyncResult.Success)

        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"detail":"Too many requests"}"""))
        enqueueChanges()
        assertTrue(engine.syncNow() is SyncResult.Success)
    }

    @Test
    fun automaticSync_toleratesOfflineBankCall() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        enqueueChanges()
        val result = engine.syncNow()
        // Either the bank call or the pull may see the disconnect; the bank step itself never throws.
        assertTrue(result is SyncResult.Success || result is SyncResult.Offline || result is SyncResult.Error)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertFalse(engine.requestBankRefreshBestEffortQuiet())
    }

    private suspend fun SyncEngine.requestBankRefreshBestEffortQuiet(): Boolean =
        try {
            requestBankRefreshBestEffort()
        } catch (t: Throwable) {
            throw AssertionError("bank refresh must not throw", t)
        }
}
