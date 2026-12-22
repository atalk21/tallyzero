package com.tallyzero.app.core.network

import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException

object ApiErrorParser {
    private val lenientJson = Json { ignoreUnknownKeys = true }

    fun parseErrorBody(body: String?, fallback: String = "Request failed"): String {
        if (body.isNullOrBlank()) return fallback
        return try {
            val problem = lenientJson.decodeFromString<ProblemDetailsDto>(body)
            when {
                !problem.detail.isNullOrBlank() -> problem.detail
                !problem.title.isNullOrBlank() -> problem.title
                else -> fallback
            }
        } catch (_: Exception) {
            fallback
        }
    }

    fun fromThrowable(t: Throwable, fallback: String = "Something went wrong"): String =
        when (t) {
            is HttpException -> {
                val raw = try {
                    t.response()?.errorBody()?.string()
                } catch (_: Exception) {
                    null
                }
                parseErrorBody(raw, "Server returned HTTP ${t.code()}")
            }
            is IOException -> t.message?.takeIf { it.isNotBlank() }
                ?: "Could not reach the server. Check the server address and network."
            else -> t.message?.takeIf { it.isNotBlank() } ?: fallback
        }
}
