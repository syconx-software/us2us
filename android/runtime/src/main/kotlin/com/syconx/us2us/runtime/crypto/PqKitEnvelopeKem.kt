package com.syconx.us2us.runtime.crypto

import com.syconx.pqkit.PqKitException
import com.syconx.pqkit.publicKeyFromSeed
import com.syconx.pqkit.validatePublicKey
import com.syconx.us2us.core.session.EnvelopeKem
import com.syconx.us2us.core.session.KemSealed
import java.security.SecureRandom

/**
 * The [EnvelopeKem] of sealed envelope v2 (PROTOCOL.md §6.5) on pqkit: HPKE base mode with X-Wing
 * (X25519 + ML-KEM-768), HKDF-SHA256 and ChaCha20-Poly1305, in the native library vendored under
 * `android/vendor/pqkit` and called through JNA.
 */
class PqKitEnvelopeKem private constructor() : EnvelopeKem {
    override fun publicKey(seed: ByteArray): ByteArray = publicKeyFromSeed(seed)

    override fun isValidPublicKey(publicKey: ByteArray): Boolean {
        if (publicKey.size != EnvelopeKem.PUBLIC_KEY_BYTES) return false
        return try {
            validatePublicKey(publicKey)
            true
        } catch (_: PqKitException) {
            false
        }
    }

    override fun seal(publicKey: ByteArray, info: ByteArray, aad: ByteArray, plaintext: ByteArray): KemSealed =
        com.syconx.pqkit.seal(publicKey, info, aad, plaintext).let { KemSealed(it.enc, it.ciphertext) }

    override fun open(seed: ByteArray, enc: ByteArray, info: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray =
        com.syconx.pqkit.open(seed, enc, info, aad, ciphertext)

    /** One seal that must open, and must not open under another `aad`: a library that fails this is not used. */
    private fun selfTest(): Boolean {
        val seed = ByteArray(EnvelopeKem.SEED_BYTES).also(SecureRandom()::nextBytes)
        val publicKey = publicKey(seed)
        if (!isValidPublicKey(publicKey)) return false
        val info = SELF_TEST_INFO.toByteArray(Charsets.UTF_8)
        val plaintext = byteArrayOf(1, 2, 3)
        val sealed = seal(publicKey, info, byteArrayOf(0), plaintext)
        if (sealed.enc.size != EnvelopeKem.ENC_BYTES || !open(seed, sealed.enc, info, byteArrayOf(0), sealed.ciphertext).contentEquals(plaintext)) return false
        return try {
            open(seed, sealed.enc, info, byteArrayOf(1), sealed.ciphertext)
            false
        } catch (_: PqKitException) {
            true
        }
    }

    companion object {
        private const val SELF_TEST_INFO = "BRP/sealed/v2/self-test"

        private val loaded: EnvelopeKem? by lazy {
            try {
                PqKitEnvelopeKem().takeIf { it.selfTest() }
            } catch (_: LinkageError) {
                // No library for this ABI (or no JNA): the app stays on envelope v1.
                null
            } catch (_: Exception) {
                null
            }
        }

        /**
         * pqkit once its native library loaded and passed a self-test; `null` otherwise. Without it the
         * messenger stays on envelope v1: no envelope key is published, so nobody sends it v2.
         */
        fun loadOrNull(): EnvelopeKem? = loaded
    }
}
