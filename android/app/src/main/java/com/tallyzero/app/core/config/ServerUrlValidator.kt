package com.tallyzero.app.core.config

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

sealed interface UrlValidationResult {
    data class Valid(val normalizedUrl: String) : UrlValidationResult
    data class Invalid(val message: String) : UrlValidationResult
}

object ServerUrlValidator {
    const val DEFAULT_SERVER_URL = "https://budget.example.com"

    fun validateAndNormalize(raw: String): UrlValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return UrlValidationResult.Invalid("Server address is required.")
        }
        if (trimmed.any { it.isWhitespace() }) {
            return UrlValidationResult.Invalid("Server address cannot contain spaces.")
        }
        val lower = trimmed.lowercase()
        val withScheme = when {
            lower.startsWith("https://") || lower.startsWith("http://") -> trimmed
            "://" in trimmed -> return UrlValidationResult.Invalid("Server address must start with https:// or http://.")
            else -> "https://$trimmed"
        }

        val parsed = withScheme.toHttpUrlOrNull()
            ?: return UrlValidationResult.Invalid("Enter a valid server URL (e.g., https://budget.example.com).")

        if (parsed.scheme != "https" && parsed.scheme != "http") {
            return UrlValidationResult.Invalid("Server address must use https:// or http://.")
        }
        if (parsed.host.isBlank()) {
            return UrlValidationResult.Invalid("Server address must include a host name.")
        }
        if (parsed.query != null || parsed.fragment != null) {
            return UrlValidationResult.Invalid("Server address should not include a query string or fragment.")
        }

        // Rebuild cleanly without trailing slashes on the path
        val normalized = parsed.toString().trimEnd('/')
        return UrlValidationResult.Valid(normalized)
    }
}
