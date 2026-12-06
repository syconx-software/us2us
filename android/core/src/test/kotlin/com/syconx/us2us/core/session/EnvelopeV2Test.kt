package com.syconx.us2us.core.session

import com.google.protobuf.kotlin.toByteString
import com.syconx.us2us.core.AccountId
import com.syconx.us2us.core.keys.Keys
import com.syconx.us2us.core.proto.SealedContent
import com.syconx.us2us.core.proto.envelopeKey
import com.syconx.us2us.core.proto.sealedContent
import com.syconx.us2us.core.testing.FakeEnvelopeKem
import com.syconx.us2us.core.testing.Party
import com.syconx.us2us.core.username.Username
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import java.util.UUID

/** Sealed envelope v2 (PROTOCOL.md §6.5): format, envelope key records and the v1/v2 choice. */
class EnvelopeV2Test {
    private val kem = FakeEnvelopeKem()
    private val recipient = Keys.generateIdentityKeyPair()
    private val recipientId = AccountId(UUID.randomUUID())
    private val seed = EnvelopeSeed.generate(NOW)
    private val opener = EnvelopeOpener(kem, seed, recipientId)
    private val publicKey = kem.publicKey(seed.toBytes())
    private val sender = AccountId(UUID.randomUUID())

    private fun content(type: Int = CiphertextMessage.PREKEY_TYPE): SealedContent = sealedContent {
        senderAccountId = sender.toBytes().toByteString()
        senderDeviceId = 1
        this.type = type
        ciphertext = ByteArray(40) { it.toByte() }.toByteString()
    }

    // Envelope format

    @Test
    fun `v2 round-trips and is v1 plus 1087 bytes`() {
        val v2 = SealedEnvelope.sealV2(content(), recipientId, publicKey, kem)
        assertEquals(0x02, v2[0].toInt())
        assertEquals(1 + EnvelopeKem.ENC_BYTES + content().serializedSize + EnvelopeKem.TAG_BYTES, v2.size)
        assertEquals(content(), SealedEnvelope.open(v2, recipient, opener))
        val v1 = SealedEnvelope.seal(content(), recipient.publicKey)
        assertEquals(1087, v2.size - v1.size, "libsignal's v1 encapsulation is a 33-byte serialized key")
    }

    @Test
    fun `v1 still opens when an envelope key exists`() {
        val v1 = SealedEnvelope.seal(content(), recipient.publicKey)
        assertEquals(content(), SealedEnvelope.open(v1, recipient, opener))
        assertEquals(content(), SealedEnvelope.open(v1, recipient))
    }

    @Test
    fun `v2 is dropped without an envelope key, for another account or another key`() {
        val v2 = SealedEnvelope.sealV2(content(), recipientId, publicKey, kem)
        assertThrows<InvalidEnvelopeException> { SealedEnvelope.open(v2, recipient) }
        assertThrows<InvalidEnvelopeException> { SealedEnvelope.open(v2, recipient, EnvelopeOpener(kem, seed, AccountId(UUID.randomUUID()))) }
        assertThrows<InvalidEnvelopeException> { SealedEnvelope.open(v2, recipient, EnvelopeOpener(kem, EnvelopeSeed.generate(NOW), recipientId)) }
    }

    @Test
    fun `a changed version, encapsulation or ciphertext byte is dropped`() {
        val v2 = SealedEnvelope.sealV2(content(), recipientId, publicKey, kem)
        for (i in listOf(0, 1, 500, EnvelopeKem.ENC_BYTES, EnvelopeKem.ENC_BYTES + 1, v2.size - 1)) {
            val tampered = v2.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertThrows<InvalidEnvelopeException>("byte $i") { SealedEnvelope.open(tampered, recipient, opener) }
        }
        assertThrows<InvalidEnvelopeException> { SealedEnvelope.open(v2.copyOf(SealedEnvelope.MIN_V2_BYTES - 1), recipient, opener) }
        assertThrows<InvalidEnvelopeException> { SealedEnvelope.open(v2.copyOf(v2.size - 1), recipient, opener) }
        assertThrows<InvalidEnvelopeException> { SealedEnvelope.open(byteArrayOf(0x02), recipient, opener) }
        assertThrows<InvalidEnvelopeException> { SealedEnvelope.open(byteArrayOf(0x03) + v2.copyOfRange(1, v2.size), recipient, opener) }
    }

    // Records

    @Test
    fun `a record verifies only for its account, identity and time`() {
        val identity = Keys.generateIdentityKeyPair()
        val record = EnvelopeKeyRecord.create(seed, sender, identity, kem)
        assertTrue(record.verify(sender, identity.publicKey, kem, NOW))
        assertTrue(record.verify(sender, identity.publicKey, null, NOW))
        assertFalse(record.verify(AccountId(UUID.randomUUID()), identity.publicKey, kem, NOW), "another account")
        assertFalse(record.verify(sender, Keys.generateIdentityKeyPair().publicKey, kem, NOW), "another identity")
        assertFalse(EnvelopeKeyRecord(record.publicKey, record.createdAt + 1, record.signature).verify(sender, identity.publicKey, kem, NOW), "another time")
        val flipped = record.publicKey.also { it[7] = (it[7].toInt() xor 1).toByte() }
        assertFalse(EnvelopeKeyRecord(flipped, record.createdAt, record.signature).verify(sender, identity.publicKey, kem, NOW), "another key")
        assertFalse(record.verify(sender, identity.publicKey, kem, NOW - EnvelopeKeyRecord.MAX_CLOCK_AHEAD_MS - 1), "from the future")
        kem.invalidPublicKeys += record.publicKey.toList()
        assertFalse(record.verify(sender, identity.publicKey, kem, NOW), "malformed X-Wing key")
    }

    @Test
    fun `malformed records are not even parsed`() {
        val record = EnvelopeKeyRecord.create(seed, sender, Keys.generateIdentityKeyPair(), kem)
        assertNotNull(EnvelopeKeyRecord.fromProto(record.toProto()))
        assertNotNull(EnvelopeKeyRecord.fromEntity(record.toEntity()))
        assertNull(EnvelopeKeyRecord.fromProto(record.toProto().toBuilder().setPublicKey(ByteArray(1215).toByteString()).build()))
        assertNull(EnvelopeKeyRecord.fromProto(record.toProto().toBuilder().setSignature(ByteArray(63).toByteString()).build()))
        assertNull(EnvelopeKeyRecord.fromProto(record.toProto().toBuilder().setCreatedAt(0).build()))
        assertNull(EnvelopeKeyRecord.fromProto(envelopeKey { }))
        assertNull(EnvelopeKeyRecord.fromEntity(com.syconx.us2us.core.relay.EnvelopeKeyEntity("+/=", 1, "AA")))
        assertNull(EnvelopeKeyRecord.fromEntity(null))
    }

    @Test
    fun `seeds never print and compare by value`() {
        val bytes = seed.toBytes()
        assertEquals("EnvelopeSeed(redacted)", seed.toString())
        assertEquals(seed, EnvelopeSeed(bytes, seed.createdAt))
        assertFalse(seed == EnvelopeSeed(bytes, seed.createdAt + 1))
        assertThrows<IllegalArgumentException> { EnvelopeSeed(ByteArray(31), NOW) }
    }

    // Choosing v1 or v2, learning and forgetting keys

    private val alice = Party()
    private val bob = Party()
    private val aliceKem = FakeEnvelopeKem()
    private val bobSeed = EnvelopeSeed.generate(NOW)
    private val bobKeys = EnvelopeKeys(bob.accountId, bob.store, aliceKem, bobSeed, bob.store.identityKeyPair, bob.clock)
    private val aliceKeys = EnvelopeKeys(alice.accountId, alice.store, aliceKem, EnvelopeSeed.generate(NOW), alice.store.identityKeyPair, alice.clock)
    private val bobRecord = checkNotNull(bobKeys.ownRecord)

    private fun withSessionToBob() = alice.sessions.startSession(bob.accountId, bob.bundle())

    @Test
    fun `v1 without a pinned key, v2 once one is pinned`() {
        withSessionToBob()
        assertEquals(0x01, aliceKeys.seal(content(), bob.accountId, bob.identityKey, ephemeral = false)[0].toInt())
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, bobRecord.toEntity())
        val v2 = aliceKeys.seal(content(), bob.accountId, bob.identityKey, ephemeral = false)
        assertEquals(0x02, v2[0].toInt())
        assertEquals(content(), SealedEnvelope.open(v2, bob.store.identityKeyPair, bobKeys.opener))
    }

    @Test
    fun `a client without a KEM never pins, seals or opens v2`() {
        withSessionToBob()
        val legacy = EnvelopeKeys(alice.accountId, alice.store, null, EnvelopeSeed.generate(NOW), alice.store.identityKeyPair, alice.clock)
        assertNull(legacy.ownRecord)
        assertNull(legacy.opener)
        legacy.learnFromRelay(bob.accountId, bob.identityKey, bobRecord.toEntity())
        assertNull(alice.store.envelopeKey(bob.accountId))
        assertEquals(0x01, legacy.seal(content(), bob.accountId, bob.identityKey, ephemeral = false)[0].toInt())
        assertNull(legacy.recordFor(bob.accountId, CiphertextMessage.PREKEY_TYPE, ephemeral = false))
    }

    private fun carrying(record: EnvelopeKeyRecord, type: Int = CiphertextMessage.WHISPER_TYPE) =
        content(type).toBuilder().setSenderEnvelopeKey(record.toProto()).build()

    @Test
    fun `a forged record from the relay changes nothing, inside the sender's own message it unpins`() {
        withSessionToBob()
        val forged = EnvelopeKeyRecord.create(EnvelopeSeed.generate(NOW + 5), bob.accountId, Keys.generateIdentityKeyPair(), aliceKem)
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, forged.toEntity())
        assertNull(alice.store.envelopeKey(bob.accountId))
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, bobRecord.toEntity())
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, forged.toEntity())
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, null)
        assertArrayEquals(bobRecord.publicKey, alice.store.envelopeKey(bob.accountId)?.publicKey, "absent or forged: no downgrade")
        aliceKeys.learnFromMessage(bob.accountId, bob.identityKey, carrying(forged), text(), false)
        assertNull(alice.store.envelopeKey(bob.accountId), "the sender's app announced a key nobody can use: v1")
    }

    @Test
    fun `an older record never replaces a newer one, but with another key it unpins`() {
        withSessionToBob()
        val newer = EnvelopeKeyRecord.create(EnvelopeSeed.generate(NOW + 1000), bob.accountId, bob.store.identityKeyPair, aliceKem)
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, newer.toEntity())
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, bobRecord.toEntity())
        assertNull(alice.store.envelopeKey(bob.accountId), "the relay's record shows the pinned key is not the account's any more")
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, newer.toEntity())
        aliceKeys.learnFromMessage(bob.accountId, bob.identityKey, carrying(bobRecord), text(), false)
        assertNull(alice.store.envelopeKey(bob.accountId), "a late message of the old key, or a new phone with a slower clock")
        aliceKeys.learnFromMessage(bob.accountId, bob.identityKey, carrying(bobRecord), text(), false)
        assertArrayEquals(bobRecord.publicKey, alice.store.envelopeKey(bob.accountId)?.publicKey, "nothing pinned: the next record pins")
    }

    @Test
    fun `the same key keeps the newest time, so an older copy of it changes nothing`() {
        withSessionToBob()
        val later = EnvelopeKeyRecord.create(EnvelopeSeed(bobSeed.toBytes(), NOW + 500), bob.accountId, bob.store.identityKeyPair, aliceKem)
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, later.toEntity())
        aliceKeys.learnFromMessage(bob.accountId, bob.identityKey, carrying(bobRecord), text(), false)
        val pinned = checkNotNull(alice.store.envelopeKey(bob.accountId))
        assertArrayEquals(bobRecord.publicKey, pinned.publicKey)
        assertEquals(NOW + 500, pinned.createdAt)
    }

    @Test
    fun `a new key is dated after the relay's record of another key, within the clock bound`() {
        val own = ByteArray(EnvelopeKem.PUBLIC_KEY_BYTES) { 1 }
        val other = EnvelopeKeyRecord(ByteArray(EnvelopeKem.PUBLIC_KEY_BYTES) { 2 }, NOW + 3_600_000, ByteArray(64))
        val same = EnvelopeKeyRecord(own, NOW + 3_600_000, ByteArray(64))
        val day = EnvelopeKeyRecord.MAX_CLOCK_AHEAD_MS
        assertEquals(NOW, EnvelopeKeys.settledCreatedAt(NOW, own, null, NOW), "nothing at the relay: now")
        assertEquals(NOW + 3_600_001, EnvelopeKeys.settledCreatedAt(NOW, own, other, NOW), "another key: just after it")
        assertEquals(NOW + 3_600_000, EnvelopeKeys.settledCreatedAt(NOW, own, same, NOW), "our own key: not before it")
        assertEquals(NOW + 5_000_000, EnvelopeKeys.settledCreatedAt(NOW + 5_000_000, own, other, NOW), "never earlier than it was")
        val edge = EnvelopeKeyRecord(other.publicKey, NOW + day, ByteArray(64))
        assertEquals(NOW + day, EnvelopeKeys.settledCreatedAt(NOW, own, edge, NOW), "never beyond what verifiers accept")
    }

    @Test
    fun `settling reads only records our own identity signed and dated within a day`() {
        val bobKeysNow = EnvelopeKeys(bob.accountId, bob.store, aliceKem, bobSeed, bob.store.identityKeyPair, bob.clock)
        val oldPhone = EnvelopeKeyRecord.create(EnvelopeSeed.generate(NOW + 7_200_000), bob.accountId, bob.store.identityKeyPair, aliceKem)
        val settled = bobKeysNow.settle(bobSeed, oldPhone.toEntity())
        assertArrayEquals(bobSeed.toBytes(), settled.toBytes())
        assertEquals(NOW + 7_200_001, settled.createdAt)
        val forged = EnvelopeKeyRecord.create(EnvelopeSeed.generate(NOW + 7_200_000), bob.accountId, Keys.generateIdentityKeyPair(), aliceKem)
        assertEquals(bobSeed, bobKeysNow.settle(bobSeed, forged.toEntity()), "the relay cannot push our date")
        val tooFar = EnvelopeKeyRecord.create(EnvelopeSeed.generate(NOW + 25 * 3_600_000L), bob.accountId, bob.store.identityKeyPair, aliceKem)
        assertEquals(bobSeed, bobKeysNow.settle(bobSeed, tooFar.toEntity()), "never pinned by anyone: our date stays")
        assertEquals(bobSeed, bobKeysNow.settle(bobSeed, null))

        assertNotNull(bobKeysNow.recordFor(alice.accountId, CiphertextMessage.WHISPER_TYPE, ephemeral = false))
        bobKeysNow.announced(alice.accountId)
        assertNull(bobKeysNow.recordFor(alice.accountId, CiphertextMessage.WHISPER_TYPE, ephemeral = false))
        bobKeysNow.redate(settled)
        assertEquals(NOW + 7_200_001, bobKeysNow.ownRecord?.createdAt)
        assertEquals(NOW + 7_200_001, bobKeysNow.recordFor(alice.accountId, CiphertextMessage.WHISPER_TYPE, ephemeral = false)?.createdAt, "announced again")
    }

    @Test
    fun `a PreKey message without a record unpins, unless it may be ephemeral`() {
        withSessionToBob()
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, bobRecord.toEntity())
        val typing = com.syconx.us2us.core.proto.content { typing = com.syconx.us2us.core.proto.typingMessage { started = true } }
        aliceKeys.learnFromMessage(bob.accountId, bob.identityKey, content(), typing, preKeyMessage = true)
        aliceKeys.learnFromMessage(bob.accountId, bob.identityKey, content(CiphertextMessage.WHISPER_TYPE), text(), preKeyMessage = false)
        assertNotNull(alice.store.envelopeKey(bob.accountId), "typing and session messages say nothing")
        aliceKeys.learnFromMessage(bob.accountId, bob.identityKey, content(), text(), preKeyMessage = true)
        assertNull(alice.store.envelopeKey(bob.accountId), "the sender's app cannot open v2")
        assertEquals(0x01, aliceKeys.seal(content(), bob.accountId, bob.identityKey, ephemeral = false)[0].toInt())
    }

    @Test
    fun `a pin is used only under the identity key it was made for`() {
        withSessionToBob()
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, bobRecord.toEntity())
        val newIdentity = Keys.generateIdentityKeyPair()
        alice.store.saveIdentity(bob.accountId.protocolAddress(), newIdentity.publicKey)
        assertNull(alice.store.envelopeKey(bob.accountId))
        assertEquals(0x01, aliceKeys.seal(content(), bob.accountId, newIdentity.publicKey, ephemeral = false)[0].toInt())
        alice.store.forget(bob.accountId)
        alice.store.saveIdentity(bob.accountId.protocolAddress(), bob.identityKey)
        assertNull(alice.store.envelopeKey(bob.accountId), "forgetting a contact forgets its key")
    }

    @Test
    fun `the record rides in PreKey envelopes and the first one per contact, never in ephemeral ones`() {
        val record = aliceKeys.ownRecord?.toProto()
        assertEquals(record, aliceKeys.recordFor(bob.accountId, CiphertextMessage.WHISPER_TYPE, ephemeral = false))
        assertNull(aliceKeys.recordFor(bob.accountId, CiphertextMessage.PREKEY_TYPE, ephemeral = true))
        aliceKeys.announced(bob.accountId)
        assertNull(aliceKeys.recordFor(bob.accountId, CiphertextMessage.WHISPER_TYPE, ephemeral = false))
        assertEquals(record, aliceKeys.recordFor(bob.accountId, CiphertextMessage.PREKEY_TYPE, ephemeral = false))
    }

    @Test
    fun `an ephemeral PreKey presence envelope fits the relay's limit as v2, a larger one falls back to v1`() {
        withSessionToBob()
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, bobRecord.toEntity())
        val presence = com.syconx.us2us.core.presence.PresencePolicy.online()
        val message = alice.sessions.encrypt(bob.accountId, presence)
        assertEquals(CiphertextMessage.PREKEY_TYPE, message.type)
        val sealed = content().toBuilder().setCiphertext(message.serialize().toByteString()).build()
        val v2 = aliceKeys.seal(sealed, bob.accountId, bob.identityKey, ephemeral = true)
        assertEquals(0x02, v2[0].toInt())
        assertTrue(v2.size <= EnvelopeKeys.MAX_EPHEMERAL_ENVELOPE_BYTES, "${v2.size} bytes")
        val large = content().toBuilder().setCiphertext(ByteArray(3000).toByteString()).build()
        assertEquals(0x01, aliceKeys.seal(large, bob.accountId, bob.identityKey, ephemeral = true)[0].toInt())
        assertEquals(0x02, aliceKeys.seal(large, bob.accountId, bob.identityKey, ephemeral = false)[0].toInt())
    }

    // The receive path

    private class Directory(val identities: Map<AccountId, IdentityKey>) : SenderDirectory {
        override suspend fun identityKey(accountId: AccountId): IdentityKey? = identities[accountId]
        override suspend fun accountFor(username: Username, refresh: Boolean): AccountId? = null
    }

    @Test
    fun `the receiver opens v2, pins the sender's record and drops tampered envelopes`() = runBlocking {
        val receiver = MessageReceiver(
            bob.accountId, bob.store, bob.sessions, SenderVerifier(bob.store, Directory(mapOf(alice.accountId to alice.identityKey))), Mutex(), bobKeys,
        )
        withSessionToBob()
        aliceKeys.learnFromRelay(bob.accountId, bob.identityKey, bobRecord.toEntity())
        val message = alice.encryptTo(bob, "merhaba")
        val sealed = content().toBuilder()
            .setType(message.type)
            .setCiphertext(message.serialize().toByteString())
            .setSenderAccountId(alice.accountId.toBytes().toByteString())
            .setSenderEnvelopeKey(checkNotNull(aliceKeys.ownRecord).toProto())
            .build()
        val envelope = aliceKeys.seal(sealed, bob.accountId, bob.identityKey, ephemeral = false)
        val tampered = envelope.copyOf().also { it[1] = (it[1].toInt() xor 1).toByte() }
        assertEquals(DropReason.INVALID_ENVELOPE, (receiver.receive(tampered) as ReceiveResult.Dropped).reason)
        val result = receiver.receive(envelope) as ReceiveResult.Decrypted
        assertEquals("merhaba", result.content.data.text.body)
        assertArrayEquals(aliceKeys.ownRecord?.publicKey, bob.store.envelopeKey(alice.accountId)?.publicKey)
    }

    private fun text() = com.syconx.us2us.core.testing.textContent("x")

    private companion object {
        val NOW = com.syconx.us2us.core.testing.MutableClock().millis()
    }
}
