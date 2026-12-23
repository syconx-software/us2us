package com.syconx.us2us.core.messenger

import com.syconx.us2us.core.contacts.InMemoryContactStore
import com.syconx.us2us.core.proto.AccountBackup
import com.syconx.us2us.core.proto.ReceiptMessage
import com.syconx.us2us.core.relay.RelayClient
import com.syconx.us2us.core.relay.RelayErrorCode
import com.syconx.us2us.core.relay.RelayException
import com.syconx.us2us.core.store.InMemoryProtocolStorage
import com.syconx.us2us.core.testing.FakeRelay
import com.syconx.us2us.core.testing.TestClient
import com.syconx.us2us.core.username.Username
import com.syconx.us2us.core.vault.BackupFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

/**
 * Optional notifications (PROTOCOL.md §4.8): the address on the relay, `ProfileUpdate.notify`
 * between accepted contacts, and which sealed sends carry `notify=1`.
 */
class NotificationMessengerTest {
    private val relay = FakeRelay().apply { minimumClientGeneration = RelayClient.CLIENT_GENERATION }.start()
    private val relayUrl: String get() = relay.url

    @AfterEach
    fun stopRelay() = relay.close()

    private suspend fun acceptedPair(scope: CoroutineScope): Pair<TestClient, TestClient> {
        val alice = TestClient.register(relayUrl, "alice", scope)
        val bob = TestClient.register(relayUrl, "bob", scope)
        alice.awaitUpToDate()
        bob.awaitUpToDate()
        alice.messenger.findByUsername("bob")
        alice.messenger.sendText(bob.accountId, "hi")
        bob.nextData()
        bob.messenger.acceptMessageRequest(alice.accountId)
        // Access keys, then the profiles, are exchanged by themselves.
        withTimeout(30.seconds) {
            while (alice.messenger.contact(bob.accountId)?.profileReceived != true || bob.messenger.contact(alice.accountId)?.profileReceived != true) delay(20)
        }
        return alice to bob
    }

    private suspend fun TestClient.learnsThat(peer: TestClient, notify: Boolean) = withTimeout(30.seconds) {
        while (messenger.contact(peer.accountId)?.notify != notify) delay(20)
    }

    @Test
    fun `nothing is marked until a contact asks for it`() = runBlocking {
        coroutineScope {
            val (alice, bob) = acceptedPair(this)
            assertFalse(alice.messenger.account.notify, "off by default")
            assertEquals(false, alice.messenger.contact(bob.accountId)?.notify)
            assertNull(relay.notificationAddressOf(bob.accountId))

            alice.messenger.sendText(bob.accountId, "selam")
            bob.messenger.sendText(alice.accountId, "selam")
            // The message request itself (proof-of-work) and everything since.
            assertEquals(emptyList<Any>(), relay.notifyingSends)
            listOf(alice, bob).forEach { it.job.cancelAndJoin() }
        }
    }

    @Test
    fun `a contact that turned notifications on gets its visible messages marked, and nothing else`() = runBlocking {
        coroutineScope {
            val (alice, bob) = acceptedPair(this)
            bob.messenger.setNotificationAddress(ADDRESS)
            assertEquals(ADDRESS, relay.notificationAddressOf(bob.accountId))
            assertEquals(emptyList<Any>(), bob.messenger.setNotifications(true))
            assertTrue(bob.messenger.account.notify)
            alice.learnsThat(bob, notify = true)

            val text = alice.messenger.sendText(bob.accountId, "uyan")
            assertEquals(listOf(bob.accountId), relay.notifyingSends)

            // A reaction, a receipt and a typing indicator never ring.
            alice.messenger.sendReaction(bob.accountId, text.messageId, "👍")
            alice.messenger.sendReceipt(bob.accountId, ReceiptMessage.Type.READ, listOf(text.messageId))
            alice.messenger.sendTyping(bob.accountId, started = true)
            assertEquals(listOf(bob.accountId), relay.notifyingSends)

            // Only Bob asked: what he sends Alice is not marked.
            bob.messenger.sendText(alice.accountId, "uyandım")
            assertEquals(listOf(bob.accountId), relay.notifyingSends)

            // Off again: the contact is told and stops marking.
            assertEquals(emptyList<Any>(), bob.messenger.setNotifications(false))
            alice.learnsThat(bob, notify = false)
            alice.messenger.sendText(bob.accountId, "sessiz")
            assertEquals(listOf(bob.accountId), relay.notifyingSends)
            listOf(alice, bob).forEach { it.job.cancelAndJoin() }
        }
    }

    @Test
    fun `the relay stores, replaces and forgets the address`() = runBlocking {
        val alice = Messenger.register(Username("alice"), RelayClient(relayUrl), config = TestClient.testConfig)
        alice.setNotificationAddress(ADDRESS)
        alice.setNotificationAddress(OTHER_ADDRESS)
        assertEquals(OTHER_ADDRESS, relay.notificationAddressOf(alice.accountId))

        alice.removeNotificationAddress()
        assertNull(relay.notificationAddressOf(alice.accountId))
        // Succeeds whether or not the relay held one.
        alice.removeNotificationAddress()
    }

    @Test
    fun `a relay that sends no notifications, or a malformed address, is an error and stores nothing`() = runBlocking {
        val alice = Messenger.register(Username("alice"), RelayClient(relayUrl), config = TestClient.testConfig)
        val malformed = assertThrows<RelayException> { runBlocking { alice.setNotificationAddress("too short") } }
        assertEquals(RelayErrorCode.BAD_REQUEST, malformed.code)

        relay.notificationsSupported = false
        val unsupported = assertThrows<RelayException> { runBlocking { alice.setNotificationAddress(ADDRESS) } }
        assertEquals(RelayErrorCode.NOT_FOUND, unsupported.code)
        assertNull(relay.notificationAddressOf(alice.accountId))
    }

    @Test
    fun `a backup keeps what a contact asked for, never this phone's own setting`() = runBlocking {
        coroutineScope {
            val alice = TestClient(
                Messenger.register(Username("alice"), RelayClient(relayUrl), InMemoryProtocolStorage(), InMemoryContactStore(), TestClient.testConfig),
                this,
            )
            val bob = TestClient.register(relayUrl, "bob", this)
            alice.awaitUpToDate()
            bob.awaitUpToDate()
            alice.messenger.findByUsername("bob")
            alice.messenger.sendText(bob.accountId, "hi")
            bob.nextData()
            bob.messenger.acceptMessageRequest(alice.accountId)
            bob.messenger.setNotifications(true)
            alice.learnsThat(bob, notify = true)
            alice.messenger.setNotificationAddress(ADDRESS)
            alice.messenger.setNotifications(true)

            val file = alice.messenger.exportBackup("yedek parolam 7", iterations = 1000)
            assertTrue(AccountBackup.parseFrom(BackupFile.open(file, "yedek parolam 7")).contactsList.single().notify)
            alice.job.cancelAndJoin()

            val restored = Messenger.restore(file, "yedek parolam 7", RelayClient(relayUrl), config = TestClient.testConfig)
            assertEquals(true, restored.contact(bob.accountId)?.notify, "the contact still asks")
            assertFalse(restored.account.notify, "notifications are off on the new phone")
            // The restore replaced the token: the old phone's address is gone with it.
            assertNull(relay.notificationAddressOf(restored.accountId))
            bob.job.cancelAndJoin()
        }
    }

    private companion object {
        const val ADDRESS = "fid_cT9aQ2xLr0u-ZkP4e1"
        const val OTHER_ADDRESS = "fid_Nw7bV5yHs3m-JdR8t2"
    }
}
