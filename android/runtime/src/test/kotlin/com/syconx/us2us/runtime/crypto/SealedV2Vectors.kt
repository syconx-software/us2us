package com.syconx.us2us.runtime.crypto

import com.google.protobuf.kotlin.toByteString
import com.syconx.us2us.core.AccountId
import com.syconx.us2us.core.encoding.Hex
import com.syconx.us2us.core.proto.SealedContent
import com.syconx.us2us.core.proto.sealedContent
import com.syconx.us2us.core.session.EnvelopeKem
import com.syconx.us2us.core.session.EnvelopeKeyRecord
import com.syconx.us2us.core.session.EnvelopeOpener
import com.syconx.us2us.core.session.EnvelopeSeed
import com.syconx.us2us.core.session.InvalidEnvelopeException
import com.syconx.us2us.core.session.SealedEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import java.io.File

/**
 * `sealed-v2.json` (spec/test-vectors/README.md): an envelope key record and a sealed envelope v2 per
 * vector. Envelopes and XEdDSA signatures are randomized, so the file is verify-only: seeds,
 * identities and contents are fixed, and a generator keeps an existing file that still verifies.
 */
object SealedV2Vectors {
    private const val CATEGORY = "sealed-v2"
    private const val CREATED_AT = 1_796_000_000_000L
    private val PrettyJson = Json { prettyPrint = true }

    private fun pattern(size: Int, step: Int, offset: Int) = ByteArray(size) { (it * step + offset).toByte() }

    private fun identity(n: Int): IdentityKeyPair {
        val privateKey = ECPrivateKey(pattern(32, 7, n * 31 + 1))
        return IdentityKeyPair(IdentityKey(privateKey.getPublicKey()), privateKey)
    }

    fun generate(kem: EnvelopeKem): String {
        val vectors = ArrayList<JsonObject>()
        for (n in 0 until 3) {
            val account = AccountId.fromBytes(pattern(16, 3, n + 1))
            val seed = EnvelopeSeed(pattern(32, 5, n + 9), CREATED_AT + n)
            val identity = identity(n)
            val record = EnvelopeKeyRecord.create(seed, account, identity, kem)
            val sender = EnvelopeKeyRecord.create(EnvelopeSeed(pattern(32, 11, n), CREATED_AT), AccountId.fromBytes(pattern(16, 13, n)), identity(n + 10), kem)
            val content = sealedContent {
                senderAccountId = pattern(16, 13, n).toByteString()
                senderDeviceId = 1
                type = if (n == 1) CiphertextMessage.WHISPER_TYPE else CiphertextMessage.PREKEY_TYPE
                ciphertext = pattern(64 + n * 100, 17, n).toByteString()
                if (n == 1) senderUsername = "alice_01" else senderEnvelopeKey = sender.toProto()
            }
            var envelope = SealedEnvelope.sealV2(content, account, record.publicKey, kem)
            var signature = record.signature
            // Vector 2 has a flipped ciphertext byte; vector 1 a flipped signature byte.
            if (n == 2) envelope = envelope.copyOf().also { it[it.size - 3] = (it[it.size - 3].toInt() xor 0x40).toByte() }
            if (n == 1) signature = signature.copyOf().also { it[5] = (it[5].toInt() xor 0x01).toByte() }
            vectors += buildJsonObject {
                put("recipientAccountId", Hex.encode(account.toBytes()))
                put("seed", Hex.encode(seed.toBytes()))
                put("publicKey", Hex.encode(record.publicKey))
                put("identityKey", Hex.encode(identity.publicKey.serialize()))
                put("recordCreatedAt", record.createdAt)
                put("recordSignature", Hex.encode(signature))
                put("recordValid", n != 1)
                put("envelope", Hex.encode(envelope))
                put("sealedContent", Hex.encode(content.toByteArray()))
                put("valid", n != 2)
            }
        }
        vectors.forEach { verify(it, kem) }
        return PrettyJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("version", 1)
                put("generator", "kotlin")
                put("category", CATEGORY)
                put("vectors", JsonArray(vectors))
            },
        ) + "\n"
    }

    fun verifyFile(file: File, kem: EnvelopeKem, generator: String) {
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        check(root.getValue("version").jsonPrimitive.int == 1 && root.getValue("category").jsonPrimitive.content == CATEGORY)
        check(root.getValue("generator").jsonPrimitive.content == generator)
        val vectors = root.getValue("vectors").jsonArray.map { it.jsonObject }
        check(vectors.isNotEmpty() && vectors.any { !it.flag("valid") } && vectors.any { !it.flag("recordValid") }) {
            "${file.name}: needs valid and invalid envelopes and records"
        }
        vectors.forEachIndexed { index, vector ->
            try {
                verify(vector, kem)
            } catch (e: IllegalStateException) {
                throw AssertionError("$generator/${file.name} vector #$index: ${e.message}", e)
            }
        }
    }

    private fun verify(v: JsonObject, kem: EnvelopeKem) {
        val account = AccountId.fromBytes(v.hex("recipientAccountId"))
        val seedBytes = v.hex("seed")
        val publicKey = v.hex("publicKey")
        check(kem.publicKey(seedBytes).contentEquals(publicKey)) { "public key of the seed" }
        val createdAt = v.getValue("recordCreatedAt").jsonPrimitive.long
        val record = EnvelopeKeyRecord(publicKey, createdAt, v.hex("recordSignature"))
        check(record.verify(account, IdentityKey(v.hex("identityKey")), kem, createdAt) == v.flag("recordValid")) { "record signature" }
        val opener = EnvelopeOpener(kem, EnvelopeSeed(seedBytes, createdAt), account)
        val anyIdentity = IdentityKeyPair.generate()
        if (v.flag("valid")) {
            check(SealedEnvelope.open(v.hex("envelope"), anyIdentity, opener) == SealedContent.parseFrom(v.hex("sealedContent"))) { "opened content" }
        } else {
            val opened = runCatching { SealedEnvelope.open(v.hex("envelope"), anyIdentity, opener) }
            check(opened.exceptionOrNull() is InvalidEnvelopeException) { "a tampered envelope opened" }
        }
    }

    private fun JsonObject.hex(key: String): ByteArray = Hex.decode(getValue(key).jsonPrimitive.content)
    private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean
}
