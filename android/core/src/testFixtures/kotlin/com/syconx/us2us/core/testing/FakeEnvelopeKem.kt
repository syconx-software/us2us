package com.syconx.us2us.core.testing

import com.syconx.us2us.core.session.EnvelopeKem
import com.syconx.us2us.core.session.KemSealed
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * An [EnvelopeKem] with X-Wing's sizes (seed 32, public key 1216, encapsulation 1120, tag 16) for
 * JVM tests, where the native pqkit library is not available. It is NOT a KEM: anyone holding the
 * public key can open what it seals. It only behaves like one towards honest callers: a wrong seed,
 * another `info` or `aad`, or any changed byte makes [open] fail.
 *
 * [invalidPublicKeys] are refused by [isValidPublicKey], as a malformed X-Wing key would be.
 */
class FakeEnvelopeKem : EnvelopeKem {
    private val random = SecureRandom()

    /** Public keys [isValidPublicKey] refuses. */
    val invalidPublicKeys = mutableSetOf<List<Byte>>()

    /** Number of [open] calls, to tell v2 from v1 receives. */
    @Volatile
    var opens = 0
        private set

    override fun publicKey(seed: ByteArray): ByteArray {
        require(seed.size == EnvelopeKem.SEED_BYTES) { "seed" }
        return expand("pk".toByteArray() + seed, EnvelopeKem.PUBLIC_KEY_BYTES)
    }

    override fun isValidPublicKey(publicKey: ByteArray): Boolean =
        publicKey.size == EnvelopeKem.PUBLIC_KEY_BYTES && publicKey.toList() !in invalidPublicKeys

    override fun seal(publicKey: ByteArray, info: ByteArray, aad: ByteArray, plaintext: ByteArray): KemSealed {
        require(isValidPublicKey(publicKey)) { "invalid public key" }
        val nonce = ByteArray(32).also(random::nextBytes)
        val enc = nonce + expand(publicKey + nonce, EnvelopeKem.ENC_BYTES - nonce.size)
        return KemSealed(enc, cipher(Cipher.ENCRYPT_MODE, publicKey, enc, info, aad).doFinal(plaintext))
    }

    override fun open(seed: ByteArray, enc: ByteArray, info: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        opens++
        require(enc.size == EnvelopeKem.ENC_BYTES) { "enc" }
        val publicKey = publicKey(seed)
        val nonce = enc.copyOfRange(0, 32)
        require(enc.copyOfRange(32, enc.size).contentEquals(expand(publicKey + nonce, EnvelopeKem.ENC_BYTES - 32))) { "not for this key" }
        return cipher(Cipher.DECRYPT_MODE, publicKey, enc, info, aad).doFinal(ciphertext)
    }

    private fun cipher(mode: Int, publicKey: ByteArray, enc: ByteArray, info: ByteArray, aad: ByteArray): Cipher {
        val key = sha256(publicKey, enc, info)
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteArray(12)))
            updateAAD(aad)
        }
    }

    private fun expand(input: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        var counter = 0
        while (offset < length) {
            val block = sha256(input, byteArrayOf(counter.toByte(), (counter ushr 8).toByte()))
            val n = minOf(block.size, length - offset)
            block.copyInto(out, offset, 0, n)
            offset += n
            counter++
        }
        return out
    }

    private fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        parts.forEach(::update)
        digest()
    }
}
