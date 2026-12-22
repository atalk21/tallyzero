package com.tallyzero.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.tallyzero.app.core.security.AuthTokens
import com.tallyzero.app.core.security.EncryptedTokenStore
import com.tallyzero.app.core.security.TokenCipher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class EncryptedTokenStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeAesLikeCipher : TokenCipher {
        override fun encrypt(plaintext: String): String {
            val xor = plaintext.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            return "ENC:" + Base64.getEncoder().encodeToString(xor)
        }

        override fun decrypt(ciphertext: String): String {
            require(ciphertext.startsWith("ENC:"))
            val decoded = Base64.getDecoder().decode(ciphertext.removePrefix("ENC:"))
            val plain = decoded.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            return String(plain, Charsets.UTF_8)
        }
    }

    @Test
    fun encryptsTokensAtRestInDatastoreAndRoundTripsCleanly() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tempFolder.root, "tokens.preferences_pb") },
        )
        val store = EncryptedTokenStore(dataStore, FakeAesLikeCipher())

        assertFalse(store.hasTokensFlow.first())
        assertNull(store.getTokens())

        val original = AuthTokens(
            accessToken = "jwt-access-secret-123",
            refreshToken = "opaque-refresh-secret-456",
            sessionId = "11111111-2222-3333-4444-555555555555",
        )
        store.saveTokens(original)

        // Inspect raw DataStore preferences to prove plaintext tokens are NEVER stored
        val rawPrefs = dataStore.data.first()
        val storedAccess = rawPrefs[EncryptedTokenStore.KEY_ACCESS_TOKEN]!!
        val storedRefresh = rawPrefs[EncryptedTokenStore.KEY_REFRESH_TOKEN]!!
        assertNotEquals(original.accessToken, storedAccess)
        assertNotEquals(original.refreshToken, storedRefresh)
        assertFalse(storedAccess.contains("jwt-access"))
        assertFalse(storedRefresh.contains("opaque-refresh"))
        assertTrue(storedAccess.startsWith("ENC:"))

        // Re-create store over the same DataStore to test cold-load decryption
        val reloadedStore = EncryptedTokenStore(dataStore, FakeAesLikeCipher())
        assertTrue(reloadedStore.hasTokensFlow.first())
        assertEquals(original, reloadedStore.getTokens())

        // Clear wipes tokens from both cache and DataStore
        reloadedStore.clear()
        assertFalse(reloadedStore.hasTokensFlow.first())
        assertNull(reloadedStore.getTokens())
    }
}
