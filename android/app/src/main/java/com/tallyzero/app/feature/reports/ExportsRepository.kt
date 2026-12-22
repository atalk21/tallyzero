package com.tallyzero.app.feature.reports

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.tallyzero.app.core.network.ApiErrorParser
import com.tallyzero.app.core.network.ReportsApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ResponseBody
import retrofit2.Response
import java.io.File
import java.io.IOException
import java.util.Locale

data class ExportedFile(
    val file: File,
    val fileName: String,
    val mimeType: String,
    val content: String,
)

sealed interface ExportResult {
    data class Success(val exported: ExportedFile) : ExportResult
    data class Error(val message: String) : ExportResult
}

/**
 * Downloads CSV and AI Markdown exports from Phase 1 /api/v1/exports endpoints,
 * writes them into cacheDir/exports/ for Android FileProvider sharing, and
 * returns the raw text for 1-tap clipboard copy.
 */
class ExportsRepository(
    private val reportsApi: ReportsApi,
    private val cacheDir: File,
) {
    suspend fun downloadTransactionsCsv(
        scope: String,
        year: Int?,
        month: Int?,
    ): ExportResult {
        val tag = buildScopeTag(scope, year, month)
        return fetchAndSave(
            fallbackFilename = "tallyzero-transactions-$tag.csv",
            mimeType = "text/csv",
        ) {
            reportsApi.exportTransactionsCsv(scope = scope, year = year, month = month)
        }
    }

    suspend fun downloadBudgetCsv(
        year: Int,
        month: Int,
    ): ExportResult {
        val tag = String.format(Locale.US, "%04d-%02d", year, month)
        return fetchAndSave(
            fallbackFilename = "tallyzero-budget-$tag.csv",
            mimeType = "text/csv",
        ) {
            reportsApi.exportBudgetCsv(scope = "month", year = year, month = month)
        }
    }

    suspend fun downloadAiContextMarkdown(
        scope: String = "month",
        year: Int?,
        month: Int?,
    ): ExportResult {
        val tag = buildScopeTag(scope, year, month)
        return fetchAndSave(
            fallbackFilename = "tallyzero-ai-context-$tag.md",
            mimeType = "text/markdown",
        ) {
            reportsApi.exportAiContext(
                scope = scope,
                year = year,
                month = month,
                format = "markdown",
            )
        }
    }

    fun uriForExportedFile(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    private suspend fun fetchAndSave(
        fallbackFilename: String,
        mimeType: String,
        call: suspend () -> Response<ResponseBody>,
    ): ExportResult = withContext(Dispatchers.IO) {
        try {
            val response = call()
            if (!response.isSuccessful) {
                val errBody = response.errorBody()?.string()
                val msg = ApiErrorParser.parseErrorBody(errBody, "Server returned HTTP ${response.code()}")
                return@withContext ExportResult.Error(msg)
            }
            val body = response.body()?.string()
                ?: return@withContext ExportResult.Error("Server returned an empty export.")

            val fileName = sanitizeFilename(
                parseContentDispositionFilename(response.headers()["Content-Disposition"])
                    ?: fallbackFilename
            )
            val exportsDir = File(cacheDir, "exports").apply { mkdirs() }
            val outFile = File(exportsDir, fileName)
            outFile.writeText(body, Charsets.UTF_8)

            ExportResult.Success(
                ExportedFile(
                    file = outFile,
                    fileName = fileName,
                    mimeType = mimeType,
                    content = body,
                )
            )
        } catch (e: IOException) {
            ExportResult.Error("Offline or unreachable server. Connect to export data.")
        } catch (e: Exception) {
            ExportResult.Error(e.message ?: "Export failed.")
        }
    }

    private fun buildScopeTag(scope: String, year: Int?, month: Int?): String =
        if (scope == "month" && year != null && month != null) {
            String.format(Locale.US, "%04d-%02d", year, month)
        } else {
            scope
        }

    internal fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE).find(header)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun sanitizeFilename(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        return base.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "tallyzero-export.txt" }
    }
}
