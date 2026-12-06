package com.syconx.us2us.runtime.crypto

import com.google.protobuf.kotlin.toByteString
import com.syconx.us2us.core.AccountId
import com.syconx.us2us.core.contacts.InMemoryContactStore
import com.syconx.us2us.core.messenger.Messenger
import com.syconx.us2us.core.relay.RelayClient
import com.syconx.us2us.core.session.EnvelopeKem
import com.syconx.us2us.core.session.EnvelopeKeyRecord
import com.syconx.us2us.core.session.EnvelopeOpener
import com.syconx.us2us.core.session.EnvelopeSeed
import com.syconx.us2us.core.session.InvalidEnvelopeException
import com.syconx.us2us.core.session.SealedEnvelope
import com.syconx.us2us.core.proto.sealedContent
import com.syconx.us2us.core.store.InMemoryProtocolStorage
import com.syconx.us2us.core.testing.FakeRelay
import com.syconx.us2us.core.testing.TestClient
import com.syconx.us2us.core.username.Username
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.message.CiphertextMessage
import java.io.File
import java.util.UUID

/**
 * Sealed envelope v2 with the real pqkit (X-Wing), and the cross-implementation vectors
 * `spec/test-vectors/{kotlin,swift}/sealed-v2.json` (SealedV2Vectors). Runs only where the build
 * machine's pqkit is given (PQKIT_HOST_LIBRARY_DIR, see vendor/pqkit/SOURCE.json); skipped otherwise.
 */
class PqKitEnvelopeKemTest {
    private val kem: EnvelopeKem? = PqKitEnvelopeKem.loadOrNull()

    @Before
    fun requirePqKit() = assumeTrue("pqkit for this machine is not given (PQKIT_HOST_LIBRARY_DIR)", kem != null)

    private val pq: EnvelopeKem get() = checkNotNull(kem)

    private fun content(type: Int = CiphertextMessage.PREKEY_TYPE) = sealedContent {
        senderAccountId = AccountId(UUID.randomUUID()).toBytes().toByteString()
        senderDeviceId = 1
        this.type = type
        ciphertext = ByteArray(200) { it.toByte() }.toByteString()
    }

    @Test
    fun envelopeV2RoundTripsAndRefusesEverythingElse() {
        val recipient = AccountId(UUID.randomUUID())
        val seed = EnvelopeSeed.generate(System.currentTimeMillis())
        val publicKey = pq.publicKey(seed.toBytes())
        assertEquals(EnvelopeKem.PUBLIC_KEY_BYTES, publicKey.size)
        val sealed = content()
        val envelope = SealedEnvelope.sealV2(sealed, recipient, publicKey, pq)
        assertEquals(1 + EnvelopeKem.ENC_BYTES + sealed.serializedSize + EnvelopeKem.TAG_BYTES, envelope.size)
        val identity = IdentityKeyPair.generate()
        assertEquals(sealed, SealedEnvelope.open(envelope, identity, EnvelopeOpener(pq, seed, recipient)))
        assertFalse("two seals are unlinkable", envelope.contentEquals(SealedEnvelope.sealV2(sealed, recipient, publicKey, pq)))

        for (i in listOf(1, 600, EnvelopeKem.ENC_BYTES, EnvelopeKem.ENC_BYTES + 1, envelope.size - 1)) {
            val tampered = envelope.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertThrowsInvalid { SealedEnvelope.open(tampered, identity, EnvelopeOpener(pq, seed, recipient)) }
        }
        assertThrowsInvalid { SealedEnvelope.open(envelope, identity, EnvelopeOpener(pq, seed, AccountId(UUID.randomUUID()))) }
        assertThrowsInvalid { SealedEnvelope.open(envelope, identity, EnvelopeOpener(pq, EnvelopeSeed.generate(1), recipient)) }
        assertThrowsInvalid { SealedEnvelope.open(envelope, identity) }
    }

    @Test
    fun publicKeysAreValidatedAndRecordsVerify() {
        val seed = EnvelopeSeed.generate(System.currentTimeMillis())
        val publicKey = pq.publicKey(seed.toBytes())
        assertTrue(pq.isValidPublicKey(publicKey))
        assertFalse(pq.isValidPublicKey(publicKey.copyOf(1215)))
        assertFalse("ML-KEM coefficients above q", pq.isValidPublicKey(ByteArray(EnvelopeKem.PUBLIC_KEY_BYTES) { 0xFF.toByte() }))
        val account = AccountId(UUID.randomUUID())
        val identity = IdentityKeyPair.generate()
        val record = EnvelopeKeyRecord.create(seed, account, identity, pq)
        assertArrayEquals(publicKey, record.publicKey)
        assertTrue(record.verify(account, identity.publicKey, pq, System.currentTimeMillis()))
        assertFalse(record.verify(account, IdentityKeyPair.generate().publicKey, pq, System.currentTimeMillis()))
    }

    @Test
    fun theKotlinVectorsAreWrittenAndTheSwiftOnesOpen() {
        val directory = File(checkNotNull(System.getProperty("us2us.specDir")) { "us2us.specDir is not set; run through Gradle" }, "test-vectors")
        val kotlinFile = File(directory, "kotlin/sealed-v2.json")
        // Randomized like sealed.json: an existing file is kept while it still verifies.
        if (!kotlinFile.isFile || runCatching { SealedV2Vectors.verifyFile(kotlinFile, pq, "kotlin") }.isFailure) {
            kotlinFile.parentFile.mkdirs()
            kotlinFile.writeText(SealedV2Vectors.generate(pq))
        }
        SealedV2Vectors.verifyFile(kotlinFile, pq, "kotlin")
        // The iOS build writes them (SealedV2VectorTests); they are part of the spec.
        val swiftFile = File(directory, "swift/sealed-v2.json")
        check(swiftFile.isFile) { "spec/test-vectors/swift/sealed-v2.json is missing" }
        SealedV2Vectors.verifyFile(swiftFile, pq, "swift")
    }

    @Test
    fun twoMessengersTalkInEnvelopeV2WithTheRealLibrary() = runBlocking {
        FakeRelay().start().use { relay ->
            val config = TestClient.testConfig.copy(envelopeKem = pq)
            coroutineScope {
                suspend fun client(name: String) = TestClient(
                    Messenger.register(Username(name), RelayClient(relay.url), InMemoryProtocolStorage(), InMemoryContactStore(), config),
                    this,
                )
                val alice = client("alice")
                val bob = client("bob")
                alice.awaitUpToDate()
                bob.awaitUpToDate()
                alice.messenger.findByUsername("bob")
                alice.messenger.sendText(bob.accountId, "kuantum")
                assertEquals("kuantum", bob.nextData().content.data.text.body)
                bob.messenger.acceptMessageRequest(alice.accountId)
                alice.next { it.content.hasControl() && it.content.control.hasAccessKey() }
                bob.messenger.sendText(alice.accountId, "sonrası")
                assertEquals("sonrası", alice.nextData().content.data.text.body)
                assertEquals(setOf(2), relay.envelopeVersionsTo(bob.accountId).toSet())
                assertEquals(setOf(2), relay.envelopeVersionsTo(alice.accountId).toSet())
                listOf(alice, bob).forEach { it.job.cancelAndJoin() }
            }
        }
    }

    private fun assertThrowsInvalid(block: () -> Unit) {
        try {
            block()
        } catch (_: InvalidEnvelopeException) {
            return
        }
        throw AssertionError("expected InvalidEnvelopeException")
    }
}
