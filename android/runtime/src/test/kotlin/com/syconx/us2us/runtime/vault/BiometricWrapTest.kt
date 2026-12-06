package com.syconx.us2us.runtime.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The stored forms of the biometric wrap: always told apart by length, never by a guess. */
class BiometricWrapTest {
    private val nonce = ByteArray(BiometricWrap.NONCE_LENGTH) { (it + 1).toByte() }

    @Test
    fun theFormIsDecidedByLengthAndVersion() {
        val dekWrap = BiometricWrap.seal(nonce, ByteArray(32 + BiometricWrap.TAG_LENGTH))
        assertEquals(61, dekWrap.size)
        assertEquals(BiometricWrap.VERSION, dekWrap[0])
        assertEquals(BiometricWrap.Format.AES_GCM, BiometricWrap.format(dekWrap))
        // An RSA ciphertext may start with any byte, the version byte included.
        assertEquals(BiometricWrap.Format.LEGACY_RSA, BiometricWrap.format(ByteArray(256) { BiometricWrap.VERSION }))
        assertEquals(BiometricWrap.Format.LEGACY_RSA, BiometricWrap.format(ByteArray(256)))
        assertEquals(BiometricWrap.Format.UNKNOWN, BiometricWrap.format(dekWrap.copyOf().also { it[0] = 1 }))
        assertEquals(BiometricWrap.Format.UNKNOWN, BiometricWrap.format(ByteArray(0)))
        assertEquals(BiometricWrap.Format.UNKNOWN, BiometricWrap.format(ByteArray(255) { 2 }))
        assertEquals(BiometricWrap.Format.UNKNOWN, BiometricWrap.format(ByteArray(257) { 2 }))
        // The shortest and longest AES-GCM wraps (1 and 64 secret bytes); one byte less or more is no wrap.
        assertEquals(BiometricWrap.Format.AES_GCM, BiometricWrap.format(ByteArray(30) { 2 }))
        assertEquals(BiometricWrap.Format.AES_GCM, BiometricWrap.format(ByteArray(93) { 2 }))
        assertEquals(BiometricWrap.Format.UNKNOWN, BiometricWrap.format(ByteArray(29) { 2 }))
        assertEquals(BiometricWrap.Format.UNKNOWN, BiometricWrap.format(ByteArray(94) { 2 }))
    }

    @Test
    fun sealAndOpenAreInverse() {
        val ciphertext = ByteArray(48) { it.toByte() }
        val sealed = BiometricWrap.open(BiometricWrap.seal(nonce, ciphertext)) ?: error("not opened")
        assertArrayEquals(nonce, sealed.nonce)
        assertArrayEquals(ciphertext, sealed.ciphertext)
        assertNull(BiometricWrap.open(ByteArray(256)))
        assertNull(BiometricWrap.open(byteArrayOf(2, 0, 0)))
    }

    @Test
    fun sealRefusesWhatCouldNotBeReadBack() {
        for ((badNonce, ciphertext) in listOf(ByteArray(11) to ByteArray(48), nonce to ByteArray(16), nonce to ByteArray(16 + 65))) {
            try {
                BiometricWrap.seal(badNonce, ciphertext)
                fail("sealed ${badNonce.size} + ${ciphertext.size} bytes")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun theCheckValueTellsTheRightKey() {
        val dek = ByteArray(32) { (it * 3).toByte() }
        val check = BiometricWrap.check(dek)
        assertEquals(32, check.size)
        assertFalse(check.contentEquals(dek))
        assertTrue(BiometricWrap.matchesCheck(dek, check))
        assertFalse(BiometricWrap.matchesCheck(dek.copyOf().also { it[31] = 0 }, check))
        assertFalse(BiometricWrap.matchesCheck(ByteArray(0), check))
        assertFalse(BiometricWrap.matchesCheck(dek, check.copyOf(31)))
    }
}
