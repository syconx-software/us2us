package com.syconx.us2us.runtime.vault

import android.security.keystore.KeyPermanentlyInvalidatedException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/**
 * The production protector's own code with software keys in place of the Keystore: the AES-GCM
 * wrap and its prompt, a real RSA-OAEP wrap as earlier versions made it, tampering, invalidation.
 * What only the Keystore can show (the match is enforced, StrongBox, invalidation by a real
 * enrollment change) is covered by `BiometricDeviceTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeystoreBiometricProtectorTest {
    private val keys = SoftwareBiometricKeys()
    private val presenter = ScriptedPresenter()
    private val protector = KeystoreBiometricProtector(RuntimeEnvironment.getApplication(), presenter, keys)
    private val dek = ByteArray(32) { (it * 5 + 1).toByte() }

    private suspend fun expectError(expected: BiometricError, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $expected")
        } catch (e: BiometricException) {
            assertEquals(expected, e.error)
        }
    }

    @Test
    fun wrappingAsksForAMatchAndSealsAesGcm() = runBlocking {
        val wrapped = protector.wrap(dek, "Unlock us2us", "Use code")
        assertEquals(listOf("AES/GCM/NoPadding" to "Unlock us2us"), presenter.calls)
        assertEquals(BiometricWrap.Format.AES_GCM, BiometricWrap.format(wrapped))
        assertEquals(61, wrapped.size)
        assertFalse("the DEK is in the wrap in the clear", wrapped.toList().windowed(dek.size).any { it == dek.toList() })
        assertTrue(protector.isKeyValid(wrapped))
        assertArrayEquals(dek, protector.unwrap(wrapped, "Unlock us2us", "Use code"))
        assertEquals(2, presenter.calls.size)
    }

    @Test
    fun aNewWrapReplacesTheKeyAndTheNonce() = runBlocking {
        val first = protector.wrap(dek, "r", "c")
        val second = protector.wrap(dek, "r", "c")
        assertFalse(first.contentEquals(second))
        assertArrayEquals(dek, protector.unwrap(second, "r", "c"))
        // Under the replaced key the first wrap opens nothing.
        expectError(BiometricError.KEY_FAILURE) { protector.unwrap(first, "r", "c") }
    }

    @Test
    fun anRsaWrapOfAnEarlierVersionStillOpensUntilItsKeyIsDeleted() = runBlocking {
        val legacy = keys.legacyWrap(dek)
        assertEquals(BiometricWrap.Format.LEGACY_RSA, BiometricWrap.format(legacy))
        assertTrue(protector.isKeyValid(legacy))
        assertArrayEquals(dek, protector.unwrap(legacy, "r", "c"))
        assertEquals("RSA/ECB/OAEPWithSHA-256AndMGF1Padding", presenter.calls.last().first)
        // A new wrap does not touch the RSA key; deleting the RSA key does not touch the new one.
        val wrapped = protector.wrap(dek, "r", "c")
        assertArrayEquals(dek, protector.unwrap(legacy, "r", "c"))
        protector.deleteLegacyKey()
        assertFalse(protector.isKeyValid(legacy))
        expectError(BiometricError.INVALIDATED) { protector.unwrap(legacy, "r", "c") }
        assertArrayEquals(dek, protector.unwrap(wrapped, "r", "c"))
    }

    @Test
    fun aTamperedOrForeignWrapDoesNotOpen() = runBlocking {
        val wrapped = protector.wrap(dek, "r", "c")
        val flips = listOf(wrapped.size - 1, BiometricWrap.NONCE_LENGTH + 2, 3)
        for (index in flips) {
            val tampered = wrapped.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            expectError(BiometricError.KEY_FAILURE) { protector.unwrap(tampered, "r", "c") }
        }
        // A ciphertext under the same key without the wrap's associated data.
        val foreign = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, requireNotNull(keys.key()))
            BiometricWrap.seal(iv, doFinal(dek))
        }
        expectError(BiometricError.KEY_FAILURE) { protector.unwrap(foreign, "r", "c") }
        // No known form: refused before any prompt.
        val prompts = presenter.calls.size
        expectError(BiometricError.KEY_FAILURE) { protector.unwrap(wrapped.copyOf().also { it[0] = 1 }, "r", "c") }
        expectError(BiometricError.KEY_FAILURE) { protector.unwrap(wrapped.copyOf(20), "r", "c") }
        assertEquals(prompts, presenter.calls.size)
    }

    @Test
    fun anEnrollmentChangeInvalidatesBothKeys() = runBlocking {
        val legacy = keys.legacyWrap(dek)
        val wrapped = protector.wrap(dek, "r", "c")
        keys.changeEnrollment()
        assertFalse(protector.isKeyValid(wrapped))
        assertFalse(protector.isKeyValid(legacy))
        val prompts = presenter.calls.size
        expectError(BiometricError.INVALIDATED) { protector.unwrap(wrapped, "r", "c") }
        expectError(BiometricError.INVALIDATED) { protector.unwrap(legacy, "r", "c") }
        assertEquals(prompts, presenter.calls.size)
        // A new key, made under the new enrollment, works again.
        assertArrayEquals(dek, protector.unwrap(protector.wrap(dek, "r", "c"), "r", "c"))
    }

    @Test
    fun withoutAMatchNoKeyIsKept() = runBlocking {
        val legacy = keys.legacyWrap(dek)
        for (outcome in listOf(BiometricError.CANCELLED, BiometricError.FAILED, BiometricError.LOCKOUT)) {
            presenter.outcomes += outcome
            expectError(outcome) { protector.wrap(dek, "r", "c") }
            assertNull(keys.key())
        }
        // Nor when the app takes the prompt down itself.
        presenter.cancelNext = true
        try {
            protector.wrap(dek, "r", "c")
            fail("wrapped without a prompt")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertNull(keys.key())
        assertArrayEquals(dek, protector.unwrap(legacy, "r", "c"))
    }

    @Test
    fun secretsOutsideTheFormatAreRefusedWithoutAPrompt() = runBlocking {
        expectError(BiometricError.KEY_FAILURE) { protector.wrap(ByteArray(0), "r", "c") }
        expectError(BiometricError.KEY_FAILURE) { protector.wrap(ByteArray(BiometricWrap.MAX_SECRET_LENGTH + 1), "r", "c") }
        assertTrue(presenter.calls.isEmpty())
        assertNull(keys.key())
    }

    @Test
    fun deletingRemovesBothKeys() = runBlocking {
        val legacy = keys.legacyWrap(dek)
        val wrapped = protector.wrap(dek, "r", "c")
        protector.deleteKey()
        assertNull(keys.key())
        assertNull(keys.legacyKey())
        assertFalse(protector.isKeyValid(wrapped))
        assertFalse(protector.isKeyValid(legacy))
        assertNull(protector.securityLevel())
    }
}

/** The prompt, scripted: authorizes at once unless told otherwise, and records what it was shown for. */
private class ScriptedPresenter : BiometricPresenter {
    /** The cipher's algorithm and the prompt's title, per prompt. */
    val calls = mutableListOf<Pair<String, String>>()
    val outcomes = ArrayDeque<BiometricError>()
    var cancelNext = false

    override suspend fun authenticate(cipher: Cipher, title: String, negativeButton: String): Cipher {
        calls += cipher.algorithm to title
        if (cancelNext) {
            cancelNext = false
            throw kotlinx.coroutines.CancellationException("prompt taken down")
        }
        outcomes.removeFirstOrNull()?.let { throw BiometricException(it) }
        return cipher
    }
}

/**
 * [BiometricKeys] in software for the JVM: the same algorithms as the Keystore, an enrollment
 * change as a switch that makes the keys report [KeyPermanentlyInvalidatedException].
 */
private class SoftwareBiometricKeys : BiometricKeys {
    private var key: SecretKey? = null
    private var legacy: KeyPair? = null
    private var keyInvalidated = false
    private var legacyInvalidated = false

    override fun createKey(): SecretKey {
        keyInvalidated = false
        return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
    }

    override fun key(): SecretKey? = key?.also { if (keyInvalidated) throw KeyPermanentlyInvalidatedException() }

    override fun legacyKey(): PrivateKey? = legacy?.private?.also { if (legacyInvalidated) throw KeyPermanentlyInvalidatedException() }

    override fun deleteKey() {
        key = null
    }

    override fun deleteLegacyKey() {
        legacy = null
    }

    fun changeEnrollment() {
        keyInvalidated = true
        legacyInvalidated = true
    }

    /** What an earlier version did: a fresh RSA-2048 key pair, and [secret] encrypted to its public key (OAEP, SHA-256, MGF1-SHA-1). */
    fun legacyWrap(secret: ByteArray): ByteArray {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        legacy = pair
        legacyInvalidated = false
        val oaep = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
        return Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
            init(Cipher.ENCRYPT_MODE, pair.public, oaep)
            doFinal(secret)
        }
    }
}
