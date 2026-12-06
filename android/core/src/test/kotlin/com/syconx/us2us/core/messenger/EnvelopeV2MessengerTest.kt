package com.syconx.us2us.core.messenger

import com.google.protobuf.kotlin.toByteString
import com.syconx.us2us.core.contacts.InMemoryContactStore
import com.syconx.us2us.core.encoding.Base64Url
import com.syconx.us2us.core.keys.Keys
import com.syconx.us2us.core.proto.AccountBackup
import com.syconx.us2us.core.relay.RelayClient
import com.syconx.us2us.core.session.EnvelopeKeyRecord
import com.syconx.us2us.core.session.EnvelopeSeed
import com.syconx.us2us.core.store.InMemoryProtocolStorage
import com.syconx.us2us.core.store.ProtocolStore
import com.syconx.us2us.core.testing.FakeEnvelopeKem
import com.syconx.us2us.core.testing.FakeRelay
import com.syconx.us2us.core.testing.TestClient
import com.syconx.us2us.core.username.Username
import com.syconx.us2us.core.vault.BackupFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration

/** Sealed envelope v2 end to end (PROTOCOL.md §6.5): negotiation, older apps, restores. */
class EnvelopeV2MessengerTest {
    private val relay = FakeRelay().start()
    private val kem = FakeEnvelopeKem()
    private val pq = TestClient.testConfig.copy(envelopeKem = kem)
    private val legacy = TestClient.testConfig

    @AfterEach
    fun stopRelay() = relay.close()

    private suspend fun client(name: String, scope: CoroutineScope, config: MessengerConfig = pq): TestClient =
        TestClient(Messenger.register(Username(name), RelayClient(relay.url), InMemoryProtocolStorage(), InMemoryContactStore(), config), scope)

    /** [alice] writes first, [bob] accepts; both then hold the other's access key. */
    private suspend fun pair(alice: TestClient, bob: TestClient, bobName: String) {
        alice.awaitUpToDate()
        bob.awaitUpToDate()
        alice.messenger.findByUsername(bobName)
        alice.messenger.sendText(bob.accountId, "hi")
        assertEquals("hi", bob.nextData().content.data.text.body)
        bob.messenger.acceptMessageRequest(alice.accountId)
        alice.next { it.content.hasControl() && it.content.control.hasAccessKey() }
    }

    private suspend fun exchange(alice: TestClient, bob: TestClient, text: String) {
        alice.messenger.sendText(bob.accountId, "$text a")
        assertEquals("$text a", bob.nextData().content.data.text.body)
        bob.messenger.sendText(alice.accountId, "$text b")
        assertEquals("$text b", alice.nextData().content.data.text.body)
    }

    @Test
    fun `two current apps talk in envelope v2 both ways`() = runBlocking {
        coroutineScope {
            val alice = client("alice", this)
            val bob = client("bob", this)
            assertNotNull(relay.envelopeKey(bob.accountId), "published at registration")
            pair(alice, bob, "bob")
            exchange(alice, bob, "pq")
            assertEquals(setOf(2), relay.envelopeVersionsTo(bob.accountId).toSet())
            assertEquals(setOf(2), relay.envelopeVersionsTo(alice.accountId).toSet())
            assertEquals(emptyList<String>(), relay.violations)
            listOf(alice, bob).forEach { it.job.cancelAndJoin() }
        }
    }

    @Test
    fun `an app without a KEM is sent v1 and read`() = runBlocking {
        coroutineScope {
            val alice = client("alice", this)
            val bot = client("bot", this, legacy)
            assertNull(relay.envelopeKey(bot.accountId))
            assertNull(bot.messenger.account.envelopeSeed)
            pair(alice, bot, "bot")
            exchange(alice, bot, "v1")
            assertEquals(setOf(1), relay.envelopeVersionsTo(bot.accountId).toSet())
            assertEquals(setOf(1), relay.envelopeVersionsTo(alice.accountId).toSet())
            listOf(alice, bot).forEach { it.job.cancelAndJoin() }
        }
    }

    @Test
    fun `a record the relay forged is never used`() = runBlocking {
        coroutineScope {
            val alice = client("alice", this)
            val bot = client("bot", this, legacy)
            val forged = EnvelopeKeyRecord.create(EnvelopeSeed.generate(1), bot.accountId, Keys.generateIdentityKeyPair(), kem).toEntity()
            relay.serveEnvelopeKey(
                bot.accountId,
                buildJsonObject { put("publicKey", forged.publicKey); put("createdAt", forged.createdAt); put("signature", forged.signature) },
            )
            pair(alice, bot, "bot")
            exchange(alice, bot, "forged")
            assertEquals(setOf(1), relay.envelopeVersionsTo(bot.accountId).toSet())
            listOf(alice, bot).forEach { it.job.cancelAndJoin() }
        }
    }

    @Test
    fun `an older relay without envelope keys still leads to v2 through the messages`() = runBlocking {
        relay.envelopeKeysSupported = false
        coroutineScope {
            val alice = client("alice", this)
            val bob = client("bob", this)
            pair(alice, bob, "bob")
            exchange(alice, bob, "in-band")
            val toBob = relay.envelopeVersionsTo(bob.accountId)
            assertEquals(1, toBob.first(), "nothing was pinned before the first message")
            assertEquals(2, toBob.last())
            assertEquals(setOf(2), relay.envelopeVersionsTo(alice.accountId).toSet(), "bob learned alice's key from her first message")
            listOf(alice, bob).forEach { it.job.cancelAndJoin() }
        }
    }

    @Test
    fun `restoring into an app without a KEM moves contacts back to v1 without losing messages`() = runBlocking {
        coroutineScope {
            val alice = client("alice", this)
            val bob = client("bob", this)
            pair(alice, bob, "bob")
            exchange(alice, bob, "before")
            assertEquals(2, relay.envelopeVersionsTo(bob.accountId).last())
            val backup = bob.messenger.exportBackup(PASSWORD, iterations = 1000)
            bob.job.cancelAndJoin()

            val restored = Messenger.restore(backup, PASSWORD, RelayClient(relay.url), InMemoryProtocolStorage(), InMemoryContactStore(), legacy)
            assertNull(relay.envelopeKey(bob.accountId), "the key replacement cleared the record")
            assertNotNull(restored.account.envelopeSeed, "kept for a later restore into a current app")
            val oldBob = TestClient(restored, this)
            oldBob.awaitUpToDate()
            // The restored app's profile comes as a PreKey message without a record.
            alice.next { it.content.hasControl() && it.content.control.hasProfile() }
            alice.messenger.sendText(bob.accountId, "after")
            assertEquals("after", oldBob.nextData().content.data.text.body)
            assertEquals(1, relay.envelopeVersionsTo(bob.accountId).last())
            listOf(alice, oldBob).forEach { it.job.cancelAndJoin() }
        }
    }

    @Test
    fun `a backup carries the envelope key, and an older backup gets a new one`() = runBlocking {
        val alice = Messenger.register(Username("alice"), RelayClient(relay.url), config = pq)
        val seed = checkNotNull(alice.account.envelopeSeed)
        val backup = alice.exportBackup(PASSWORD, iterations = 1000)
        assertEquals(32, AccountBackup.parseFrom(BackupFile.open(backup, PASSWORD)).envelopeKeySeed.size())

        val restored = Messenger.restore(backup, PASSWORD, RelayClient(relay.url), InMemoryProtocolStorage(), InMemoryContactStore(), pq)
        assertArrayEquals(seed.toBytes(), restored.account.envelopeSeed?.toBytes())
        assertTrue(restored.account.envelopeSeed!!.createdAt >= seed.createdAt)
        val served = checkNotNull(relay.envelopeKey(restored.accountId))
        assertArrayEquals(kem.publicKey(seed.toBytes()), Base64Url.decode(served.getValue("publicKey").jsonPrimitive.content))

        val bot = Messenger.register(Username("bot"), RelayClient(relay.url), config = legacy)
        val older = bot.exportBackup(PASSWORD, iterations = 1000)
        assertTrue(AccountBackup.parseFrom(BackupFile.open(older, PASSWORD)).envelopeKeySeed.isEmpty)
        val upgraded = Messenger.restore(older, PASSWORD, RelayClient(relay.url), InMemoryProtocolStorage(), InMemoryContactStore(), pq)
        assertNotNull(upgraded.account.envelopeSeed)
        assertNotNull(relay.envelopeKey(upgraded.accountId))
    }

    @Test
    fun `a malformed envelope key seed makes the backup invalid`() = runBlocking {
        val alice = Messenger.register(Username("alice"), RelayClient(relay.url), config = pq)
        val plain = AccountBackup.parseFrom(BackupFile.open(alice.exportBackup(PASSWORD, iterations = 1000), PASSWORD))
        val broken = BackupFile.create(PASSWORD, plain.toBuilder().setEnvelopeKeySeed(ByteArray(31).toByteString()).build().toByteArray(), 1000)
        assertThrows<InvalidBackupException> {
            runBlocking { Messenger.restore(broken, PASSWORD, RelayClient(relay.url), InMemoryProtocolStorage(), InMemoryContactStore(), pq) }
        }
        assertTrue(relay.envelopeKey(alice.accountId) != null, "nothing changed on the relay")
    }

    @Test
    fun `an existing account gets its seed stored before it is used`() = runBlocking {
        val storage = InMemoryProtocolStorage()
        val old = Messenger.register(Username("alice"), RelayClient(relay.url), storage, config = legacy)
        val account = old.account
        assertNull(account.envelopeSeed)
        fun store() = ProtocolStore(account.identityKeyPair, account.registrationId, storage)

        val refused = Messenger(account, store(), InMemoryContactStore(), RelayClient(relay.url), pq) { error("disk full") }
        assertNull(refused.account.envelopeSeed, "a seed that could not be stored is not used")
        refused.performMaintenance()
        assertNull(relay.envelopeKey(account.accountId))

        val saved = mutableListOf<LocalAccount>()
        val upgraded = Messenger(account, store(), InMemoryContactStore(), RelayClient(relay.url), pq) { saved += it }
        assertNotNull(saved.single().envelopeSeed)
        assertEquals(saved.single().envelopeSeed, upgraded.account.envelopeSeed)
        upgraded.performMaintenance()
        assertNotNull(relay.envelopeKey(account.accountId))
        assertNotEquals(null, upgraded.account.envelopeSeed)
    }

    /** A phone whose clock runs [hours] ahead, so its records are dated in the future. */
    private fun ahead(hours: Long) = pq.copy(clock = Clock.offset(Clock.systemUTC(), Duration.ofHours(hours)))

    /** [messenger]'s backup as an app from before envelope v2 would have written it: no seed. */
    private suspend fun seedlessBackup(messenger: Messenger): ByteArray {
        val plain = AccountBackup.parseFrom(BackupFile.open(messenger.exportBackup(PASSWORD, iterations = 1000), PASSWORD))
        return BackupFile.create(PASSWORD, plain.toBuilder().clearEnvelopeKeySeed().build().toByteArray(), 1000)
    }

    private fun JsonObject?.createdAt(): Long = checkNotNull(this).getValue("createdAt").jsonPrimitive.long

    private suspend fun restore(backup: ByteArray) =
        Messenger.restore(backup, PASSWORD, RelayClient(relay.url), InMemoryProtocolStorage(), InMemoryContactStore(), pq)

    @Test
    fun `a restore's new key supersedes the old phone's even when that clock ran ahead`() = runBlocking {
        coroutineScope {
            val alice = client("alice", this, ahead(2))
            val bob = client("bob", this)
            pair(bob, alice, "alice")
            exchange(bob, alice, "before")
            val old = relay.envelopeKey(alice.accountId).createdAt()
            assertTrue(old > System.currentTimeMillis() + 3_600_000, "dated by a clock two hours ahead")
            assertEquals(2, relay.envelopeVersionsTo(alice.accountId).last())
            val backup = seedlessBackup(alice.messenger)
            alice.job.cancelAndJoin()

            val restored = restore(backup)
            assertEquals(old + 1, restored.account.envelopeSeed?.createdAt, "dated after the record the relay held")
            assertEquals(old + 1, relay.envelopeKey(alice.accountId).createdAt())
            val newAlice = TestClient(restored, this)
            newAlice.awaitUpToDate()
            bob.next { it.content.hasControl() && it.content.control.hasProfile() }
            bob.messenger.sendText(alice.accountId, "after")
            assertEquals("after", newAlice.nextData().content.data.text.body)
            assertEquals(2, relay.envelopeVersionsTo(alice.accountId).last(), "bob pinned the new key")
            listOf(bob, newAlice).forEach { it.job.cancelAndJoin() }
        }
    }

    @Test
    fun `while the relay's record cannot be read, the key replacement waits for it`() = runBlocking {
        val alice = Messenger.register(Username("alice"), RelayClient(relay.url), config = ahead(2))
        alice.performMaintenance()
        val old = relay.envelopeKey(alice.accountId).createdAt()
        val backup = seedlessBackup(alice)
        relay.failNext("GET", "/v1/accounts/${alice.accountId}/identity")
        val restored = restore(backup)
        assertTrue(PendingSetup.REPLACE_PRE_KEYS in restored.account.pendingSetup, "not replaced, so the record is still there")
        assertEquals(old, relay.envelopeKey(alice.accountId).createdAt())
        restored.performMaintenance()
        assertFalse(PendingSetup.REPLACE_PRE_KEYS in restored.account.pendingSetup)
        assertEquals(old + 1, restored.account.envelopeSeed?.createdAt)
        assertEquals(old + 1, relay.envelopeKey(alice.accountId).createdAt())
    }

    @Test
    fun `without a record to supersede, a restored key is dated at the restore`() = runBlocking {
        val alice = Messenger.register(Username("alice"), RelayClient(relay.url), config = pq)
        // An old phone two days ahead published this; no contact's clock accepted it.
        val far = EnvelopeKeyRecord.create(
            EnvelopeSeed.generate(System.currentTimeMillis() + Duration.ofDays(2).toMillis()), alice.accountId, alice.account.identityKeyPair, kem,
        ).toEntity()
        relay.serveEnvelopeKey(alice.accountId, buildJsonObject { put("publicKey", far.publicKey); put("createdAt", far.createdAt); put("signature", far.signature) })
        var current = alice
        for (older in listOf(false, true)) {
            relay.envelopeKeysSupported = !older
            val before = System.currentTimeMillis()
            current = restore(seedlessBackup(current))
            val createdAt = checkNotNull(current.account.envelopeSeed).createdAt
            assertTrue(createdAt in before..System.currentTimeMillis(), if (older) "an older relay" else "a record dated too far ahead")
        }
    }

    private companion object {
        const val PASSWORD = "yedek parolam 7"
    }
}
