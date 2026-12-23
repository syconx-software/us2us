package com.syconx.us2us.fixtures

import com.syconx.us2us.domain.DesignClock
import com.syconx.us2us.domain.NotificationFailure
import com.syconx.us2us.domain.NotificationFailureException
import com.syconx.us2us.domain.NotificationPermission
import com.syconx.us2us.domain.NotificationsModel
import com.syconx.us2us.domain.NotificationsModel.Problem
import com.syconx.us2us.domain.design.DesignFixtures
import com.syconx.us2us.domain.harness.MemoryNotificationPreferences
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 7.1 › Bildirimler on the fixtures (PROTOCOL.md §4.8): off in the design's data, the simulated
 * relay's answers, and the screens' model over the fixture's own phone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FixturesNotificationsTest {
    private fun TestScope.service() = FixturesMessengerService(
        hasAccount = true,
        clock = DesignClock.frozen(DesignFixtures.referenceDate),
        latency = Duration.ZERO,
        scope = backgroundScope,
    )

    private fun TestScope.model(service: FixturesMessengerService) =
        NotificationsModel(service, MemoryNotificationPreferences(), service.notificationGateway, backgroundScope)

    private fun run(test: suspend TestScope.() -> Unit) = runTest(UnconfinedTestDispatcher()) { test() }

    @Test
    fun theyAreOffInTheDesignsData() = run {
        val service = service()
        assertFalse(service.notificationsEnabled.value)
        assertNull(service.notificationFailure)
        assertEquals(0, service.notificationGateway.registrations)
    }

    @Test
    fun theRelayStoresAndDeletesTheAddress() = run {
        val service = service()
        service.registerNotificationAddress("fid")
        assertTrue(service.notificationsEnabled.value)
        // A replaced address while on changes nothing the screens can see.
        service.registerNotificationAddress("another")
        assertTrue(service.notificationsEnabled.value)
        service.turnNotificationsOff()
        assertFalse(service.notificationsEnabled.value)
        // Deleting twice is as good as once (the relay answers 204 either way).
        service.turnNotificationsOff()
        assertFalse(service.notificationsEnabled.value)
    }

    @Test
    fun aRelayThatFailsChangesNothing() = run {
        val service = service()
        service.notificationFailure = NotificationFailure.RelayUnsupported
        val refused = assertThrows(NotificationFailureException::class.java) { kotlinx.coroutines.runBlocking { service.registerNotificationAddress("fid") } }
        assertEquals(NotificationFailure.RelayUnsupported, refused.failure)
        assertFalse(service.notificationsEnabled.value)

        service.setNotificationsEnabled(true)
        service.notificationFailure = NotificationFailure.Failed
        assertThrows(NotificationFailureException::class.java) { kotlinx.coroutines.runBlocking { service.turnNotificationsOff() } }
        assertTrue(service.notificationsEnabled.value, "still on: the relay still holds the address")
    }

    @Test
    fun erasingTheAccountLeavesThemOff() = run {
        val service = service()
        service.setNotificationsEnabled(true)
        service.eraseEverything()
        assertFalse(service.notificationsEnabled.value)
    }

    @Test
    fun theScreensModelTurnsThemOnAndOffOverTheFixturesPhone() = run {
        val service = service()
        val phone = service.notificationGateway
        val model = model(service)
        assertFalse(model.state.value.showsOn)

        model.turnOn()
        assertTrue(service.notificationsEnabled.value)
        assertTrue(model.state.value.isOn)
        assertEquals(NotificationPermission.Allowed, model.state.value.permission)
        assertEquals(1, phone.permissionRequests)
        assertEquals(1, phone.registrations)

        model.turnOff()
        assertFalse(service.notificationsEnabled.value)
        assertFalse(model.state.value.showsOn)
        assertEquals(1, phone.deletions)
        assertNull(model.state.value.problem)
    }

    @Test
    fun aRelayWithoutNotificationsLeavesThePhoneUnregistered() = run {
        val service = service()
        val phone = service.notificationGateway
        val model = model(service)
        service.notificationFailure = NotificationFailure.RelayUnsupported

        model.turnOn()
        assertFalse(service.notificationsEnabled.value)
        assertFalse(model.state.value.showsOn)
        assertEquals(Problem.RelayUnsupported, model.state.value.problem)
        // What was registered with Firebase for nothing is taken back.
        assertEquals(1, phone.registrations)
        assertEquals(1, phone.deletions)
    }
}
