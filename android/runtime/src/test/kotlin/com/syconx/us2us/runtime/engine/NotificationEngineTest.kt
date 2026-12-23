package com.syconx.us2us.runtime.engine

import com.syconx.us2us.core.AccountId
import com.syconx.us2us.core.proto.ReceiptMessage
import com.syconx.us2us.core.proto.reaction
import com.syconx.us2us.core.relay.RelayErrorCode
import com.syconx.us2us.core.relay.RelayException
import com.syconx.us2us.runtime.storage.RandomIds
import com.syconx.us2us.runtime.support.eventually
import com.syconx.us2us.runtime.support.settle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Optional notifications in the engine (PROTOCOL.md §4.8): off by default, on only once the relay holds the address. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationEngineTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var fixture: EngineFixture

    @Before
    fun setUp() {
        fixture = EngineFixture(temporary.newFolder())
    }

    @After
    fun tearDown() = runBlocking {
        fixture.engine.stop()
        fixture.close()
    }

    private val engine get() = fixture.engine
    private val backend get() = fixture.backend

    private fun profilesTo(peer: AccountId) = backend.sent(peer).filter { it.isProfile }.map { it.control!!.profile }

    private suspend fun expectFailure(block: suspend () -> Unit): Exception {
        try {
            block()
        } catch (e: Exception) {
            return e
        }
        fail("expected a failure")
        error("unreachable")
    }

    @Test
    fun offByDefaultNoAddressAndTheProfileSaysSo() = runBlocking {
        val peer = fixture.acceptedContact()
        fixture.start()
        assertFalse(engine.currentSettings().notifications)
        assertNull(engine.notificationAddress())

        engine.updateUserSettings { it.copy(displayName = "Selin") }
        eventually { profilesTo(peer).isNotEmpty() }
        assertFalse(profilesTo(peer).last().notify)
        assertTrue(backend.notificationAddressCalls.isEmpty())
    }

    @Test
    fun turningThemOnStoresTheAddressFirstThenTellsTheContactsAndOffUndoesBoth() = runBlocking {
        val peer = fixture.acceptedContact()
        fixture.start()
        settle()
        val before = profilesTo(peer).size

        engine.registerNotificationAddress(ADDRESS)
        assertEquals(ADDRESS, backend.notificationAddress)
        assertTrue(engine.currentSettings().notifications)
        assertEquals(ADDRESS, engine.notificationAddress())
        eventually { profilesTo(peer).size == before + 1 }
        assertTrue(profilesTo(peer).last().notify)

        // The same address again sends nothing; a new one (Firebase replaced the ID) goes to the relay only.
        engine.registerNotificationAddress(ADDRESS)
        engine.registerNotificationAddress(OTHER_ADDRESS)
        settle()
        assertEquals(listOf<String?>(ADDRESS, OTHER_ADDRESS), backend.notificationAddressCalls)
        assertEquals(OTHER_ADDRESS, engine.notificationAddress())
        assertEquals(before + 1, profilesTo(peer).size)

        engine.turnNotificationsOff()
        assertNull(backend.notificationAddress)
        assertFalse(engine.currentSettings().notifications)
        assertNull(engine.notificationAddress())
        eventually { profilesTo(peer).size == before + 2 }
        assertFalse(profilesTo(peer).last().notify)

        // Off already: nothing more is sent.
        engine.turnNotificationsOff()
        settle()
        assertEquals(listOf(ADDRESS, OTHER_ADDRESS, null), backend.notificationAddressCalls)
        assertEquals(before + 2, profilesTo(peer).size)
    }

    @Test
    fun nothingStaysHalfOnARelayThatCannotStoreOrForgetTheAddressChangesNothing() = runBlocking {
        val peer = fixture.acceptedContact()
        fixture.start()
        settle()
        val before = profilesTo(peer).size

        // The relay sends no notifications (it has no Firebase key).
        backend.notificationAddressFailure = RelayException(404, RelayErrorCode.NOT_FOUND, "notifications are not offered")
        val unsupported = expectFailure { engine.registerNotificationAddress(ADDRESS) }
        assertEquals(RelayErrorCode.NOT_FOUND, (unsupported as RelayException).code)
        assertFalse(engine.currentSettings().notifications)
        assertNull(engine.notificationAddress())

        // No connection.
        backend.notificationAddressFailure = FakeBackend.networkError()
        assertTrue(expectFailure { engine.registerNotificationAddress(ADDRESS) } is IOException)
        assertFalse(engine.currentSettings().notifications)
        settle()
        assertEquals("the contacts were told nothing", before, profilesTo(peer).size)

        // On, then the relay cannot be reached to forget the address: they stay on.
        engine.registerNotificationAddress(ADDRESS)
        eventually { profilesTo(peer).size == before + 1 }
        backend.notificationAddressFailure = FakeBackend.networkError()
        assertTrue(expectFailure { engine.turnNotificationsOff() } is IOException)
        assertTrue(engine.currentSettings().notifications)
        assertEquals(ADDRESS, engine.notificationAddress())
        assertEquals(ADDRESS, backend.notificationAddress)
        settle()
        assertEquals(before + 1, profilesTo(peer).size)
    }

    @Test
    fun aSettingsChangeAloneNeverTurnsThemOnOrOff() = runBlocking {
        fixture.acceptedContact()
        fixture.start()
        engine.updateUserSettings { it.copy(notifications = true, displayName = "Selin") }
        assertFalse(engine.currentSettings().notifications)
        assertEquals("Selin", engine.currentSettings().displayName)
        assertTrue(backend.notificationAddressCalls.isEmpty())

        engine.registerNotificationAddress(ADDRESS)
        engine.updateUserSettings { it.copy(notifications = false, readReceipts = false) }
        assertTrue(engine.currentSettings().notifications)
        assertFalse(engine.currentSettings().readReceipts)
        assertEquals(ADDRESS, backend.notificationAddress)
    }

    @Test
    fun aBackendThatKeepsTheProfileIsToldInsteadOfTheContacts() = runBlocking {
        backend.announcesChanges = true
        val peer = fixture.acceptedContact()
        fixture.start()
        eventually { backend.announcedNotifications == false }

        engine.registerNotificationAddress(ADDRESS)
        eventually { backend.announcedNotifications == true }
        engine.turnNotificationsOff()
        eventually { backend.announcedNotifications == false }
        settle()
        assertTrue(profilesTo(peer).isEmpty())
    }

    @Test
    fun theSettingLivesInTheVaultOfThisPhoneItSurvivesARelaunchEncrypted() = runBlocking {
        fixture.start()
        engine.registerNotificationAddress(ADDRESS)
        engine.stop()

        val file = File(fixture.directories.runtime, RuntimeStateFile.FILE_NAME)
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(ADDRESS))
        val reopened = RuntimeStateFile(fixture.directories.runtime, fixture.key).load()
        assertTrue(reopened.settings.notifications)
        assertEquals(ADDRESS, reopened.notificationAddress)

        // A state written before notifications existed: off, with no address.
        val earlier = RuntimeStateData.fromJson(reopened.toJson().apply { remove("notificationAddress"); getJSONObject("settings").remove("notifications") })
        assertFalse(earlier.settings.notifications)
        assertNull(earlier.notificationAddress)
    }

    @Test
    fun onlyAVisibleMessageFromAnAcceptedContactIsAnnouncedAndOnlyWhileTheyAreOn() = runBlocking {
        val peer = fixture.acceptedContact()
        val stranger = AccountId(UUID.randomUUID())
        val changes = CopyOnWriteArrayList<EngineChange>()
        val collector = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) {
            engine.changes.collect { changes += it }
        }
        fun announced() = changes.filterIsInstance<EngineChange.Notifiable>().map { it.peer }
        fixture.start()

        // Off: a message arrives as ever, and nothing is announced.
        fixture.receive(textContent("sessiz"), peer)
        eventually { changes.any { it is EngineChange.NewMessage && it.peer == peer } }
        settle()
        assertEquals(emptyList<AccountId>(), announced())

        engine.registerNotificationAddress(ADDRESS)
        val target = RandomIds.make()
        fixture.receive(textContent("uyan", target), peer)
        eventually { announced() == listOf(peer) }

        // Never for a reaction, a receipt, a typing indicator or a stranger's request.
        fixture.receive(dataContent { reaction = reaction { targetMessageId = target; emoji = "👍" } }, peer)
        fixture.receive(receiptContent(ReceiptMessage.Type.READ, listOf(target)), peer)
        fixture.receive(typingContent(started = true), peer)
        fixture.receive(textContent("merhaba"), stranger, username = "yabanci_1")
        eventually { changes.any { it is EngineChange.NewMessage && it.peer == stranger } }
        settle()
        assertEquals(listOf(peer), announced())

        fixture.receive(attachmentContent(RandomIds.make()), peer)
        eventually { announced() == listOf(peer, peer) }

        engine.turnNotificationsOff()
        fixture.receive(textContent("yine sessiz"), peer)
        settle()
        assertEquals(listOf(peer, peer), announced())
        collector.cancel()
    }

    private companion object {
        const val ADDRESS = "fid_cT9aQ2xLr0u-ZkP4e1"
        const val OTHER_ADDRESS = "fid_Nw7bV5yHs3m-JdR8t2"
    }
}
