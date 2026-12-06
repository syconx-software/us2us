package com.syconx.us2us.core.session

/**
 * The post-quantum KEM of sealed envelope v2 (PROTOCOL.md §6.5): HPKE base mode with X-Wing
 * (X25519 + ML-KEM-768), HKDF-SHA256 and ChaCha20-Poly1305.
 *
 * `core` runs on plain JVMs too (the CLI bot on a server), so it only defines this interface; the
 * Android app supplies the implementation (pqkit, a native library) through
 * [com.syconx.us2us.core.messenger.MessengerConfig.envelopeKem]. A messenger without one never
 * publishes an envelope key, keeps sending and receiving envelope v1, and is never sent v2.
 */
interface EnvelopeKem {
    /** The 1216-byte X-Wing public key of a 32-byte [seed]. */
    fun publicKey(seed: ByteArray): ByteArray

    /** Whether [publicKey] is a well-formed X-Wing public key (1216 bytes, valid encoding). */
    fun isValidPublicKey(publicKey: ByteArray): Boolean

    /** One fresh encapsulation per call: two seals of the same plaintext are unlinkable. */
    fun seal(publicKey: ByteArray, info: ByteArray, aad: ByteArray, plaintext: ByteArray): KemSealed

    /**
     * Opens what [seal] made for the public key of [seed].
     *
     * @throws Exception if it does not open (another key, another `info` or `aad`, changed bytes).
     */
    fun open(seed: ByteArray, enc: ByteArray, info: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray

    companion object {
        const val SEED_BYTES = 32
        const val PUBLIC_KEY_BYTES = 1216
        const val ENC_BYTES = 1120
        const val TAG_BYTES = 16
    }
}

/** The encapsulated key ([EnvelopeKem.ENC_BYTES]) and the ciphertext (plaintext + 16-byte tag) of one seal. */
class KemSealed(val enc: ByteArray, val ciphertext: ByteArray)
