package com.syconx.us2us.core.session

import com.google.protobuf.InvalidProtocolBufferException
import com.syconx.us2us.core.AccountId
import com.syconx.us2us.core.proto.SealedContent
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidMessageException
import org.signal.libsignal.protocol.message.CiphertextMessage

/** An envelope that cannot be opened or whose content is malformed. Drop and acknowledge it (§6.2). */
class InvalidEnvelopeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The secret half of an account's envelope key: what opens envelope v2 addressed to [accountId].
 */
class EnvelopeOpener(private val kem: EnvelopeKem, private val seed: EnvelopeSeed, val accountId: AccountId) {
    internal fun open(enc: ByteArray, ciphertext: ByteArray): ByteArray =
        kem.open(seed.toBytes(), enc, SealedEnvelope.hpkeInfoV2, SealedEnvelope.aadV2(accountId), ciphertext)
}

/**
 * The sealed-sender envelope (PROTOCOL.md §6.1, §6.5):
 *
 * ```
 * v1 = 0x01 ‖ HPKE-Seal(pkR = recipient identity key, info = "BRP/sealed/v1", aad = 0x01, pt = SealedContent)
 * v2 = 0x02 ‖ enc (1120) ‖ ct,  (enc, ct) = HPKE-Seal_X-Wing(pkR = recipient envelope key,
 *          info = "BRP/sealed/v2", aad = 0x02 ‖ recipient account id, pt = SealedContent)
 * ```
 *
 * v1 is libsignal's RFC 9180 implementation, which the Swift client calls as well; v2 uses X-Wing
 * (X25519 + ML-KEM-768) through [EnvelopeKem]. Every seal uses a fresh encapsulation, so two
 * envelopes are never linkable by their bytes. The first byte alone selects the version.
 */
object SealedEnvelope {
    const val VERSION: Byte = 0x01
    const val HPKE_INFO = "BRP/sealed/v1"
    const val VERSION_2: Byte = 0x02
    const val HPKE_INFO_V2 = "BRP/sealed/v2"

    /** The smallest well-formed v2 envelope: version, encapsulated key, AEAD tag. */
    const val MIN_V2_BYTES = 1 + EnvelopeKem.ENC_BYTES + EnvelopeKem.TAG_BYTES

    private val hpkeInfo = HPKE_INFO.toByteArray(Charsets.UTF_8)
    private val hpkeAad = byteArrayOf(0x01)
    internal val hpkeInfoV2 = HPKE_INFO_V2.toByteArray(Charsets.UTF_8)

    internal fun aadV2(recipient: AccountId): ByteArray = byteArrayOf(VERSION_2) + recipient.toBytes()

    fun seal(content: SealedContent, recipientIdentityKey: IdentityKey): ByteArray =
        byteArrayOf(VERSION) + recipientIdentityKey.publicKey.seal(content.toByteArray(), hpkeInfo, hpkeAad)

    /** Seals envelope v2 to the envelope key [recipientEnvelopeKey] of [recipient] (a verified record's public key). */
    fun sealV2(content: SealedContent, recipient: AccountId, recipientEnvelopeKey: ByteArray, kem: EnvelopeKem): ByteArray {
        val sealed = kem.seal(recipientEnvelopeKey, hpkeInfoV2, aadV2(recipient), content.toByteArray())
        check(sealed.enc.size == EnvelopeKem.ENC_BYTES) { "unexpected encapsulated key size" }
        return byteArrayOf(VERSION_2) + sealed.enc + sealed.ciphertext
    }

    /**
     * Opens and structurally validates an envelope addressed to [identityKeyPair] (v1) or to the
     * envelope key of [v2] (v2). Without [v2] — a client without an envelope key — v2 is rejected.
     *
     * @throws InvalidEnvelopeException on an unknown version, an HPKE failure, malformed protobuf,
     *   or a [SealedContent] that violates protocol v1 (id length, device id, message type).
     */
    fun open(envelope: ByteArray, identityKeyPair: IdentityKeyPair, v2: EnvelopeOpener? = null): SealedContent {
        val plaintext = when (envelope.firstOrNull()) {
            VERSION -> openV1(envelope, identityKeyPair)
            VERSION_2 -> openV2(envelope, v2 ?: throw InvalidEnvelopeException("no envelope key for v2"))
            else -> throw InvalidEnvelopeException("unknown envelope version")
        }
        val content = try {
            SealedContent.parseFrom(plaintext)
        } catch (e: InvalidProtocolBufferException) {
            throw InvalidEnvelopeException("malformed SealedContent", e)
        }
        if (content.senderAccountId.size() != AccountId.BYTES) throw InvalidEnvelopeException("bad sender account id")
        if (content.senderDeviceId != AccountId.DEVICE_ID) throw InvalidEnvelopeException("bad sender device id")
        if (content.type != CiphertextMessage.WHISPER_TYPE && content.type != CiphertextMessage.PREKEY_TYPE) {
            throw InvalidEnvelopeException("unsupported ciphertext type ${content.type}")
        }
        if (content.ciphertext.isEmpty) throw InvalidEnvelopeException("empty ciphertext")
        return content
    }

    private fun openV1(envelope: ByteArray, identityKeyPair: IdentityKeyPair): ByteArray = try {
        identityKeyPair.privateKey.open(envelope.copyOfRange(1, envelope.size), hpkeInfo, hpkeAad)
    } catch (e: InvalidMessageException) {
        throw InvalidEnvelopeException("HPKE open failed", e)
    } catch (e: IllegalArgumentException) {
        throw InvalidEnvelopeException("malformed HPKE ciphertext", e)
    }

    private fun openV2(envelope: ByteArray, opener: EnvelopeOpener): ByteArray {
        if (envelope.size < MIN_V2_BYTES) throw InvalidEnvelopeException("truncated v2 envelope")
        val enc = envelope.copyOfRange(1, 1 + EnvelopeKem.ENC_BYTES)
        val ciphertext = envelope.copyOfRange(1 + EnvelopeKem.ENC_BYTES, envelope.size)
        return try {
            opener.open(enc, ciphertext)
        } catch (e: Exception) {
            throw InvalidEnvelopeException("HPKE v2 open failed", e)
        }
    }
}
