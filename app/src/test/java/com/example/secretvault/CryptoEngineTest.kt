package com.example.secretvault

import com.example.secretvault.security.CryptoEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import javax.crypto.AEADBadTagException

class CryptoEngineTest {

    @Test
    fun testKeyDerivationAndHash() {
        val pin = "1234"
        val salt = CryptoEngine.generateSalt()
        assertEquals(16, salt.size)

        val hash1 = CryptoEngine.hashPin(pin, salt)
        val hash2 = CryptoEngine.hashPin(pin, salt)
        assertEquals(hash1, hash2)

        val wrongHash = CryptoEngine.hashPin("4321", salt)
        assertNotEquals(hash1, wrongHash)

        val key = CryptoEngine.deriveKey(pin, salt)
        assertNotNull(key)
        assertEquals("AES", key.algorithm)
    }

    @Test
    fun testBytesEncryptionAndDecryption() {
        val pin = "8765"
        val salt = CryptoEngine.generateSalt()
        val key = CryptoEngine.deriveKey(pin, salt)

        val originalText = "Top secret document: passwords, bank PINs and private photos!"
        val originalBytes = originalText.toByteArray(Charsets.UTF_8)

        val encrypted = CryptoEngine.encryptBytes(originalBytes, key)
        assertTrue(encrypted.size > originalBytes.size)

        val decrypted = CryptoEngine.decryptBytes(encrypted, key)
        val decryptedText = String(decrypted, Charsets.UTF_8)

        assertEquals(originalText, decryptedText)
    }

    @Test
    fun testStreamEncryptionAndDecryption() {
        val pin = "9999"
        val salt = CryptoEngine.generateSalt()
        val key = CryptoEngine.deriveKey(pin, salt)

        val originalData = ByteArray(65536) { (it % 256).toByte() }
        val inputStream = ByteArrayInputStream(originalData)
        val encryptedOut = ByteArrayOutputStream()

        CryptoEngine.encryptStream(inputStream, encryptedOut, key)
        val encryptedBytes = encryptedOut.toByteArray()
        assertTrue(encryptedBytes.size > originalData.size)

        val decryptIn = ByteArrayInputStream(encryptedBytes)
        val decryptedOut = ByteArrayOutputStream()
        CryptoEngine.decryptStream(decryptIn, decryptedOut, key)

        val decryptedBytes = decryptedOut.toByteArray()
        assertEquals(originalData.size, decryptedBytes.size)
        assertTrue(originalData.contentEquals(decryptedBytes))
    }

    @Test
    fun testDecryptionFailsWithWrongKey() {
        val salt = CryptoEngine.generateSalt()
        val correctKey = CryptoEngine.deriveKey("1234", salt)
        val wrongKey = CryptoEngine.deriveKey("9999", salt)

        val data = "Confidential data".toByteArray(Charsets.UTF_8)
        val encrypted = CryptoEngine.encryptBytes(data, correctKey)

        try {
            CryptoEngine.decryptBytes(encrypted, wrongKey)
            fail("Decryption should fail with wrong key")
        } catch (e: Exception) {
            // Expected AEADBadTagException or GeneralSecurityException
            assertTrue(e is AEADBadTagException || e.cause is AEADBadTagException || e.message != null)
        }
    }

    @Test
    fun testKeyWrappingPreservesDecryptionAcrossPinChange() {
        val dek = CryptoEngine.generateRandomKey()
        val oldSalt = CryptoEngine.generateSalt()
        val oldKek = CryptoEngine.deriveKey("1234", oldSalt)

        val secretData = "Encrypted before PIN change".toByteArray(Charsets.UTF_8)
        val ciphertext = CryptoEngine.encryptBytes(secretData, dek)

        val wrappedWithOld = CryptoEngine.wrapKey(dek, oldKek)
        val unwrappedDek = CryptoEngine.unwrapKey(wrappedWithOld, oldKek)

        val newSalt = CryptoEngine.generateSalt()
        val newKek = CryptoEngine.deriveKey("987654", newSalt)
        val wrappedWithNew = CryptoEngine.wrapKey(unwrappedDek, newKek)

        val recoveredDek = CryptoEngine.unwrapKey(wrappedWithNew, newKek)
        val decrypted = CryptoEngine.decryptBytes(ciphertext, recoveredDek)
        assertEquals("Encrypted before PIN change", String(decrypted, Charsets.UTF_8))
    }

    @Test
    fun testChunkedStreamDecryptionAndConstantTimeEquals() {
        assertTrue(CryptoEngine.constantTimeEquals("abc123", "abc123"))
        assertFalse(CryptoEngine.constantTimeEquals("abc123", "abc124"))

        val key = CryptoEngine.generateRandomKey()
        val original = ByteArray(1024) { (it * 7 % 256).toByte() }
        val encOut = ByteArrayOutputStream()
        CryptoEngine.encryptStream(ByteArrayInputStream(original), encOut, key)

        // Simulate a stream that returns only 1 byte per read() call
        val oneByteAtATimeStream = object : FilterInputStream(ByteArrayInputStream(encOut.toByteArray())) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val single = super.read()
                if (single == -1) return -1
                b[off] = single.toByte()
                return 1
            }
        }

        val decOut = ByteArrayOutputStream()
        CryptoEngine.decryptStream(oneByteAtATimeStream, decOut, key)
        assertTrue(original.contentEquals(decOut.toByteArray()))
    }
}
