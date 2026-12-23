package com.syconx.us2us.runtime.facade

import com.syconx.us2us.core.proto.reaction
import com.syconx.us2us.runtime.engine.FakeBackend
import com.syconx.us2us.runtime.engine.dataContent
import com.syconx.us2us.runtime.engine.textContent
import com.syconx.us2us.runtime.engine.typingContent
import com.syconx.us2us.runtime.storage.RandomIds
import com.syconx.us2us.runtime.support.AppPhase
import com.syconx.us2us.runtime.support.eventually
import com.syconx.us2us.runtime.support.settle
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Optional notifications through the facade (PROTOCOL.md §4.8) and the local notification of the
 * background grace period (§5.4).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val shown = AtomicInteger()
    private lateinit var fixture: RuntimeFixture

    private fun newFixture(): RuntimeFixture =
        RuntimeFixture(temporary.newFolder(), awayNotifier = { shown.incrementAndGet() }).also { fixture = it }

    @After
    fun tearDown() = runBlocking {
        if (::fixture.isInitialized) {
            try {
                fixture.runtime.lockNow()
            } catch (_: Exception) {
            }
            fixture.main.close()
        }
    }

    @Test
    fun onAndOffShowInTheSettingsAndNeedAnUnlockedVault() = runBlocking {
        val fixture = newFixture()
        try {
            fixture.runtime.registerNotificationAddress(ADDRESS)
            fail("locked: nothing may be registered")
        } catch (e: RuntimeException) {
            assertEquals(RuntimeError.Locked, e.error)
        }

        fixture.onboard()
        fixture.connect()
        assertFalse("off by default", fixture.runtime.settings.value.notifications)
        assertNull(fixture.runtime.notificationAddress())

        fixture.runtime.registerNotificationAddress(ADDRESS)
        assertTrue(fixture.runtime.settings.value.notifications)
        assertEquals(ADDRESS, fixture.runtime.notificationAddress())
        assertEquals(ADDRESS, fixture.backend.notificationAddress)

        // Another setting changing does not touch it.
        fixture.runtime.setReadReceipts(false)
        assertTrue(fixture.runtime.settings.value.notifications)

        fixture.runtime.turnNotificationsOff()
        assertFalse(fixture.runtime.settings.value.notifications)
        assertNull(fixture.backend.notificationAddress)
    }

    @Test
    fun aRelayThatCannotBeReachedLeavesTheSettingAsItWas() = runBlocking {
        val fixture = newFixture()
        fixture.onboard()
        fixture.connect()
        fixture.backend.notificationAddressFailure = FakeBackend.networkError()
        try {
            fixture.runtime.registerNotificationAddress(ADDRESS)
            fail("the relay did not store the address")
        } catch (_: IOException) {
        }
        assertFalse(fixture.runtime.settings.value.notifications)

        fixture.runtime.registerNotificationAddress(ADDRESS)
        fixture.backend.notificationAddressFailure = FakeBackend.networkError()
        try {
            fixture.runtime.turnNotificationsOff()
            fail("the relay still holds the address")
        } catch (_: IOException) {
        }
        assertTrue("never shown as off while the relay could still notify", fixture.runtime.settings.value.notifications)
    }

    @Test
    fun stillReceivingInTheBackgroundOneLocalNotificationPerBackgroundPeriodForVisibleMessagesOnly() = runBlocking {
        val fixture = newFixture()
        fixture.onboard()
        fixture.connect()
        val deniz = fixture.acceptedContact()
        fixture.runtime.registerNotificationAddress(ADDRESS)

        // In the foreground the app shows the message itself.
        fixture.push(textContent("önde"), deniz)
        eventually { fixture.runtime.chats.value.firstOrNull { it.id == deniz }?.unreadCount == 1 }
        settle()
        assertEquals(0, shown.get())

        fixture.phase(AppPhase.BACKGROUND)
        val target = RandomIds.make()
        // What nobody would be notified about arrives first: nothing is shown.
        fixture.push(typingContent(started = true), deniz)
        fixture.push(dataContent { reaction = reaction { targetMessageId = target; emoji = "👍" } }, deniz)
        settle()
        assertEquals(0, shown.get())

        fixture.push(textContent("arkada", target), deniz)
        eventually(message = "shown once") { shown.get() == 1 }
        fixture.push(textContent("bir daha"), deniz)
        fixture.push(textContent("ve bir daha"), deniz)
        settle()
        assertEquals("once until the app is opened", 1, shown.get())

        // Opened and left again: a new background period.
        fixture.phase(AppPhase.ACTIVE)
        fixture.runtime.unlock(RuntimeFixture.CODE)
        fixture.phase(AppPhase.BACKGROUND)
        fixture.push(textContent("yeni dönem"), deniz)
        eventually(message = "shown again") { shown.get() == 2 }
    }

    @Test
    fun noLocalNotificationWhileNotificationsAreOff() = runBlocking {
        val fixture = newFixture()
        fixture.onboard()
        fixture.connect()
        val deniz = fixture.acceptedContact()
        fixture.phase(AppPhase.BACKGROUND)
        fixture.push(textContent("sessiz"), deniz)
        settle()
        assertEquals(0, shown.get())

        // Turned on and off again: still nothing.
        fixture.phase(AppPhase.ACTIVE)
        fixture.runtime.unlock(RuntimeFixture.CODE)
        fixture.runtime.registerNotificationAddress(ADDRESS)
        fixture.runtime.turnNotificationsOff()
        fixture.phase(AppPhase.BACKGROUND)
        fixture.push(textContent("yine sessiz"), deniz)
        settle()
        assertEquals(0, shown.get())
    }

    private companion object {
        const val ADDRESS = "fid_cT9aQ2xLr0u-ZkP4e1"
    }
}
