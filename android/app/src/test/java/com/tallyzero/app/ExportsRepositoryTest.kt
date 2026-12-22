package com.tallyzero.app

import com.tallyzero.app.core.network.ReportsApi
import com.tallyzero.app.feature.reports.ExportResult
import com.tallyzero.app.feature.reports.ExportsRepository
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.nio.file.Files

class ExportsRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private lateinit var repository: ExportsRepository

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        tempDir = Files.createTempDirectory("tallyzero_exports_test").toFile()

        val json = Json { ignoreUnknownKeys = true }
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().build())
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(ReportsApi::class.java)

        repository = ExportsRepository(reportsApi = api, cacheDir = tempDir)
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun downloadTransactionsCsv_savesToExportsCacheDir_andUsesServerFilename() = runTest {
        val csvBody = "date,merchant,amount\n2026-12-01,Grocery Store,-125.50\n"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/csv; charset=utf-8")
                .addHeader("Content-Disposition", "attachment; filename=\"tallyzero-transactions-2026-12.csv\"")
                .setBody(csvBody)
        )

        val result = repository.downloadTransactionsCsv(scope = "month", year = 2026, month = 12)
        val request = server.takeRequest()

        assertEquals("/api/v1/exports/transactions.csv?scope=month&year=2026&month=12", request.path)
        assertTrue(result is ExportResult.Success)
        val exported = (result as ExportResult.Success).exported
        assertEquals("tallyzero-transactions-2026-12.csv", exported.fileName)
        assertEquals("text/csv", exported.mimeType)
        assertTrue(exported.file.exists())
        assertEquals(csvBody, exported.file.readText())
    }

    @Test
    fun downloadAiContextMarkdown_returnsMarkdownContentAndSavesFile() = runTest {
        val mdBody = "# TallyZero Budget Context\n- Left to Budget: $0.00\n"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/markdown; charset=utf-8")
                .setBody(mdBody)
        )

        val result = repository.downloadAiContextMarkdown(scope = "month", year = 2026, month = 12)
        val request = server.takeRequest()

        assertEquals("/api/v1/exports/ai-context?scope=month&year=2026&month=12&format=markdown", request.path)
        assertTrue(result is ExportResult.Success)
        val exported = (result as ExportResult.Success).exported
        assertEquals("tallyzero-ai-context-2026-12.md", exported.fileName)
        assertEquals(mdBody, exported.content)
        assertTrue(exported.file.exists())
    }

    @Test
    fun downloadBudgetCsv_handlesServerErrorCleanly() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .addHeader("Content-Type", "application/problem+json")
                .setBody("""{"title":"Not Found","status":404,"detail":"No budget found for 2026-12"}""")
        )

        val result = repository.downloadBudgetCsv(year = 2026, month = 12)
        val request = server.takeRequest()

        assertEquals("/api/v1/exports/budget.csv?scope=month&year=2026&month=12", request.path)
        assertTrue(result is ExportResult.Error)
        assertEquals("No budget found for 2026-12", (result as ExportResult.Error).message)
    }
}
