package com.syconx.us2us.runtime.vault

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The stored forms of the DEK's biometric wrap (PROTOCOL.md §5.2 "Biometric quick unlock"), told
 * apart by their length alone, so reading one never depends on a guess:
 *
 * - [Format.LEGACY_RSA]: earlier versions' RSA-OAEP ciphertext (SHA-256, MGF1-SHA-1) under an
 *   RSA-2048 Keystore key: exactly [LEGACY_RSA_LENGTH] bytes, no header. Only read, never written.
 * - [Format.AES_GCM]: the version byte [VERSION], the 12-byte GCM nonce, then the ciphertext and
 *   16-byte tag of AES-256-GCM under the Keystore key with [AAD]: 61 bytes for a 32-byte DEK and
 *   never more than [MAX_AES_GCM_LENGTH], so never [LEGACY_RSA_LENGTH].
 *
 * Anything else is [Format.UNKNOWN] and cannot be unwrapped.
 */
object BiometricWrap {
    enum class Format { LEGACY_RSA, AES_GCM, UNKNOWN }

    const val VERSION: Byte = 2
    const val NONCE_LENGTH = 12
    const val TAG_LENGTH = 16
    const val LEGACY_RSA_LENGTH = 256

    /** The longest secret [Format.AES_GCM] wraps (the DEK is 32 bytes). */
    const val MAX_SECRET_LENGTH = 64

    private const val HEADER_LENGTH = 1 + NONCE_LENGTH
    private const val MIN_AES_GCM_LENGTH = HEADER_LENGTH + TAG_LENGTH + 1
    private const val MAX_AES_GCM_LENGTH = HEADER_LENGTH + TAG_LENGTH + MAX_SECRET_LENGTH

    /** Bound to every [Format.AES_GCM] ciphertext: a blob made for anything else does not open. */
    val AAD: ByteArray get() = "us2us biometric wrap v2".toByteArray(Charsets.US_ASCII)

    private val CHECK_LABEL = "us2us biometric wrap check".toByteArray(Charsets.US_ASCII)

    fun format(blob: ByteArray): Format = when {
        blob.size == LEGACY_RSA_LENGTH -> Format.LEGACY_RSA
        blob.size in MIN_AES_GCM_LENGTH..MAX_AES_GCM_LENGTH && blob[0] == VERSION -> Format.AES_GCM
        else -> Format.UNKNOWN
    }

    /** A [Format.AES_GCM] blob taken apart. */
    class Sealed(val nonce: ByteArray, val ciphertext: ByteArray)

    /** @throws IllegalArgumentException for a nonce of the wrong length or a too long ciphertext. */
    fun seal(nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        require(nonce.size == NONCE_LENGTH) { "GCM nonce must be $NONCE_LENGTH bytes" }
        require(ciphertext.size in TAG_LENGTH + 1..TAG_LENGTH + MAX_SECRET_LENGTH) { "ciphertext out of range" }
        return byteArrayOf(VERSION) + nonce + ciphertext
    }

    /** The nonce and ciphertext of a [Format.AES_GCM] blob, or `null` for any other blob. */
    fun open(blob: ByteArray): Sealed? {
        if (format(blob) != Format.AES_GCM) return null
        return Sealed(blob.copyOfRange(1, HEADER_LENGTH), blob.copyOfRange(HEADER_LENGTH, blob.size))
    }

    /**
     * The check value a new wrap must give back before it counts as working:
     * HMAC-SHA256 keyed with the DEK over a fixed label. It tells nothing about a 256-bit random
     * DEK and is dropped once the wrap has opened the vault.
     */
    fun check(secret: ByteArray): ByteArray {
        require(secret.isNotEmpty()) { "empty secret" }
        val mac = Mac.getInstance(CHECK_ALGORITHM)
        mac.init(SecretKeySpec(secret, CHECK_ALGORITHM))
        return mac.doFinal(CHECK_LABEL)
    }

    /** Whether [secret] gives [check] (constant time). */
    fun matchesCheck(secret: ByteArray, check: ByteArray): Boolean =
        secret.isNotEmpty() && MessageDigest.isEqual(check(secret), check)

    private const val CHECK_ALGORITHM = "HmacSHA256"
}
