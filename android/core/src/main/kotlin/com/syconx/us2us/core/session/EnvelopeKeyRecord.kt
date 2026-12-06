package com.syconx.us2us.core.session

import com.google.protobuf.kotlin.toByteString
import com.syconx.us2us.core.AccountId
import com.syconx.us2us.core.crypto.ConstantTime
import com.syconx.us2us.core.crypto.Random
import com.syconx.us2us.core.encoding.Base64Url
import com.syconx.us2us.core.proto.EnvelopeKey
import com.syconx.us2us.core.proto.envelopeKey
import com.syconx.us2us.core.relay.EnvelopeKeyEntity
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import java.nio.ByteBuffer

/**
 * The secret of an account's envelope key (PROTOCOL.md §6.5): 32 random bytes, kept with the
 * identity key wherever that is kept (the vault, the account backup, a direct transfer). It is
 * never derived from the identity key: that key is X25519, whose public half the relay serves, so
 * a quantum computer that recovers the identity key would recover anything derived from it.
 *
 * [createdAt] is when this phone started using the seed; the signed record carries it.
 */
class EnvelopeSeed(bytes: ByteArray, val createdAt: Long) {
    private val bytes = bytes.copyOf()

    init {
        require(bytes.size == EnvelopeKem.SEED_BYTES) { "envelope seed must be ${EnvelopeKem.SEED_BYTES} bytes" }
        require(createdAt in 1..EnvelopeKeyRecord.MAX_CREATED_AT) { "invalid envelope seed time" }
    }

    fun toBytes(): ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean =
        other is EnvelopeSeed && createdAt == other.createdAt && ConstantTime.equals(bytes, other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode() * 31 + createdAt.hashCode()

    override fun toString(): String = "EnvelopeSeed(redacted)"

    companion object {
        fun generate(now: Long): EnvelopeSeed = EnvelopeSeed(Random.bytes(EnvelopeKem.SEED_BYTES), now.coerceAtLeast(1))
    }
}

/**
 * A signed envelope key (PROTOCOL.md §6.5): the X-Wing public key a client opens envelope v2
 * with, the time it was made and an XEdDSA signature by the account's identity key over
 *
 * ```
 * "BRP/envelope-key/v1" ‖ account id (16) ‖ uint64_be(createdAt) ‖ publicKey (1216)
 * ```
 *
 * The relay serves records without checking them; clients use one only after [verify] succeeded
 * for the identity key they hold for that account.
 */
class EnvelopeKeyRecord(publicKey: ByteArray, val createdAt: Long, signature: ByteArray) {
    private val publicKeyBytes = publicKey.copyOf()
    private val signatureBytes = signature.copyOf()

    val publicKey: ByteArray get() = publicKeyBytes.copyOf()
    val signature: ByteArray get() = signatureBytes.copyOf()

    /**
     * Whether this is a record of [accountId] under [identityKey]: exact sizes, a well-formed
     * public key (when [kem] is known), [createdAt] not more than a day ahead of [now] (a peer with
     * a wrong clock could otherwise block its own later records), and a valid signature.
     */
    fun verify(accountId: AccountId, identityKey: IdentityKey, kem: EnvelopeKem?, now: Long): Boolean {
        if (publicKeyBytes.size != EnvelopeKem.PUBLIC_KEY_BYTES || signatureBytes.size != SIGNATURE_BYTES) return false
        if (createdAt !in 1..MAX_CREATED_AT || createdAt > now + MAX_CLOCK_AHEAD_MS) return false
        if (kem != null && !runCatching { kem.isValidPublicKey(publicKeyBytes) }.getOrDefault(false)) return false
        return try {
            identityKey.publicKey.verifySignature(signedMessage(accountId, createdAt, publicKeyBytes), signatureBytes)
        } catch (_: Exception) {
            false
        }
    }

    fun toProto(): EnvelopeKey = envelopeKey {
        publicKey = publicKeyBytes.toByteString()
        createdAt = this@EnvelopeKeyRecord.createdAt
        signature = signatureBytes.toByteString()
    }

    fun toEntity(): EnvelopeKeyEntity =
        EnvelopeKeyEntity(Base64Url.encode(publicKeyBytes), createdAt, Base64Url.encode(signatureBytes))

    companion object {
        const val SIGNATURE_BYTES = 64
        const val CONTEXT = "BRP/envelope-key/v1"

        /** Largest integer a JSON number carries exactly (2^53 − 1), as the relay checks. */
        const val MAX_CREATED_AT = 9_007_199_254_740_991L

        /** Records dated further ahead than this are ignored. */
        const val MAX_CLOCK_AHEAD_MS = 24L * 60 * 60 * 1000

        private val context = CONTEXT.toByteArray(Charsets.UTF_8)

        fun signedMessage(accountId: AccountId, createdAt: Long, publicKey: ByteArray): ByteArray =
            ByteBuffer.allocate(context.size + AccountId.BYTES + Long.SIZE_BYTES + publicKey.size)
                .put(context)
                .put(accountId.toBytes())
                .putLong(createdAt)
                .put(publicKey)
                .array()

        /** Signs the public key of [seed] for [accountId] with [identity]. */
        fun create(seed: EnvelopeSeed, accountId: AccountId, identity: IdentityKeyPair, kem: EnvelopeKem): EnvelopeKeyRecord {
            val publicKey = kem.publicKey(seed.toBytes())
            val signature = identity.privateKey.calculateSignature(signedMessage(accountId, seed.createdAt, publicKey))
            return EnvelopeKeyRecord(publicKey, seed.createdAt, signature)
        }

        /** The record inside a `SealedContent`, or `null` if absent or not even shaped like one. */
        fun fromProto(proto: EnvelopeKey): EnvelopeKeyRecord? = shaped(proto.publicKey.toByteArray(), proto.createdAt, proto.signature.toByteArray())

        /** The record the relay served, or `null` if absent or malformed (never a reason to fail the lookup). */
        fun fromEntity(entity: EnvelopeKeyEntity?): EnvelopeKeyRecord? {
            entity ?: return null
            return try {
                shaped(Base64Url.decode(entity.publicKey), entity.createdAt, Base64Url.decode(entity.signature))
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun shaped(publicKey: ByteArray, createdAt: Long, signature: ByteArray): EnvelopeKeyRecord? =
            if (publicKey.size == EnvelopeKem.PUBLIC_KEY_BYTES && signature.size == SIGNATURE_BYTES && createdAt in 1..MAX_CREATED_AT) {
                EnvelopeKeyRecord(publicKey, createdAt, signature)
            } else {
                null
            }
    }
}
