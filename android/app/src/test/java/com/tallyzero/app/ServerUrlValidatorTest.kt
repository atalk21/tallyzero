package com.tallyzero.app

import com.tallyzero.app.core.config.ServerUrlValidator
import com.tallyzero.app.core.config.UrlValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlValidatorTest {

    @Test
    fun normalizesTrailingSlashesAndTrimsWhitespace() {
        val result = ServerUrlValidator.validateAndNormalize("  https://budget.example.com///  ")
        assertEquals(
            UrlValidationResult.Valid("https://budget.example.com"),
            result,
        )
    }

    @Test
    fun prependsHttpsSchemeWhenOmitted() {
        val result = ServerUrlValidator.validateAndNormalize("budget.example.com")
        assertEquals(
            UrlValidationResult.Valid("https://budget.example.com"),
            result,
        )
    }

    @Test
    fun allowsHttpWithCustomPortAndSubpath() {
        val result = ServerUrlValidator.validateAndNormalize("http://10.0.2.2:8000/budget/")
        assertEquals(
            UrlValidationResult.Valid("http://10.0.2.2:8000/budget"),
            result,
        )
    }

    @Test
    fun rejectsEmptyUrl() {
        val result = ServerUrlValidator.validateAndNormalize("   ")
        assertTrue(result is UrlValidationResult.Invalid)
    }

    @Test
    fun rejectsNonHttpSchemes() {
        val result = ServerUrlValidator.validateAndNormalize("ftp://tallyzero.example.com")
        assertTrue(result is UrlValidationResult.Invalid)
    }

    @Test
    fun rejectsUrlsContainingSpacesOrQueryStrings() {
        assertTrue(ServerUrlValidator.validateAndNormalize("https://my budget.example.com") is UrlValidationResult.Invalid)
        assertTrue(ServerUrlValidator.validateAndNormalize("https://budget.example.com?foo=bar") is UrlValidationResult.Invalid)
    }
}
