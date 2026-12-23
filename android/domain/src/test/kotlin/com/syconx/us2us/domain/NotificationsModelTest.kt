package com.syconx.us2us.domain

import com.syconx.us2us.domain.NotificationsModel.Activity
import com.syconx.us2us.domain.NotificationsModel.Problem
import com.syconx.us2us.domain.harness.FixtureNotificationGateway
import com.syconx.us2us.domain.harness.MemoryNotificationPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The relay's side as the service reports it: what it holds, and what it answers next. */
private class FakeRegistrar : NotificationRegistrar {
    private val enabled = MutableStateFlow(false)
    override val notificationsEnabled: StateFlow<Boolean> = enabled

    val stored = ArrayList<String?>()
    var failure: NotificationFailure? = null

    fun turnOnDirectly() {
        enabled.value = true
    }

    override suspend fun registerNotificationAddress(address: String) {
        failure?.let { throw NotificationFailureException(it) }
        stored += address
        enabled.value = true
    }

    override suspend fun turnNotificationsOff() {
        failure?.let { throw NotificationFailureException(it) }
        stored += null
        enabled.value = false
    }
}

/** Notifications on this phone (PROTOCOL.md §4.8, Clients): the order of turning on and off, and what a failure leaves. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsModelTest {
    private val registrar = FakeRegistrar()
    private val gateway = FixtureNotificationGateway()
    private val preferences = MemoryNotificationPreferences()

    private fun TestScope.model() = NotificationsModel(registrar, preferences, gateway, backgroundScope)

    private fun run(test: suspend TestScope.() -> Unit) = runTest(UnconfinedTestDispatcher()) { test() }

    // MARK: Turning on

    @Test
    fun `off by default, and nothing is asked of the phone`() = run {
        val model = model()
        assertEquals(NotificationsModel.State(), model.state.value)
        assertFalse(model.state.value.showsOn)
        assertEquals(0, gateway.permissionRequests + gateway.registrations + gateway.deletions)
        assertFalse(preferences.holdsNotificationRegistration)
    }

    @Test
    fun `permission, then Firebase, then the relay`() = run {
        val model = model()
        assertTrue(model.turnOn())
        assertEquals(1, gateway.permissionRequests)
        assertEquals(listOf<String?>(gateway.address), registrar.stored)
        assertTrue(model.state.value.isOn)
        assertNull(model.state.value.problem)
        assertEquals(NotificationPermission.Allowed, model.state.value.permission)
        assertTrue(preferences.holdsNotificationRegistration)
        // On already: nothing is asked twice.
        assertTrue(model.turnOn())
        assertEquals(1, gateway.registrations)
    }

    @Test
    fun `the switch shows on at once while they are being turned on`() = run {
        val model = model()
        gateway.registrationGate = CompletableDeferred()
        val turning = launch { model.turnOn() }
        assertEquals(Activity.TurningOn, model.state.value.activity)
        assertTrue(model.state.value.showsOn)
        assertFalse(model.state.value.isOn)
        // A second tap while busy does nothing.
        assertFalse(model.turnOn())
        gateway.registrationGate!!.complete(Unit)
        turning.join()
        assertEquals(Activity.Idle, model.state.value.activity)
        assertTrue(model.state.value.isOn)
    }

    @Test
    fun `a refused permission starts nothing`() = run {
        val model = model()
        gateway.grantsPermission = false
        assertFalse(model.turnOn())
        assertEquals(Problem.PermissionDenied, model.state.value.problem)
        assertEquals(0, gateway.registrations)
        assertTrue(registrar.stored.isEmpty())
        assertFalse(preferences.holdsNotificationRegistration)
        assertFalse(model.state.value.showsOn)
    }

    @Test
    fun `a relay without notifications says so and leaves nothing behind`() = run {
        val model = model()
        registrar.failure = NotificationFailure.RelayUnsupported
        assertFalse(model.turnOn())
        assertEquals(Problem.RelayUnsupported, model.state.value.problem)
        assertFalse(gateway.isRegistered)
        assertFalse(preferences.holdsNotificationRegistration)
        assertFalse(model.state.value.isOn)
    }

    @Test
    fun `no address from Firebase sends nothing to the relay`() = run {
        val model = model()
        gateway.failsRegistration = true
        assertFalse(model.turnOn())
        assertEquals(Problem.CouldNotTurnOn, model.state.value.problem)
        assertTrue(registrar.stored.isEmpty())
        assertFalse(preferences.holdsNotificationRegistration)
    }

    @Test
    fun `an unreachable relay leaves them off, and a retry works`() = run {
        val model = model()
        registrar.failure = NotificationFailure.Failed
        assertFalse(model.turnOn())
        assertEquals(Problem.CouldNotTurnOn, model.state.value.problem)
        assertFalse(gateway.isRegistered)

        registrar.failure = null
        assertTrue(model.turnOn())
        assertNull(model.state.value.problem)
        assertTrue(model.state.value.isOn)
    }

    @Test
    fun `a build without a Firebase project, or a phone without Google Play services, says so before anything is asked`() = run {
        val model = model()
        gateway.availability = NotificationAvailability.NoProject
        assertFalse(model.canTurnOn())
        assertEquals(Problem.Unavailable, model.state.value.problem)
        assertFalse(model.turnOn())

        gateway.availability = NotificationAvailability.NoPlayServices
        assertFalse(model.turnOn())
        assertEquals(Problem.NoPlayServices, model.state.value.problem)
        assertEquals(0, gateway.permissionRequests)

        gateway.availability = NotificationAvailability.Available
        assertTrue(model.canTurnOn())
        assertNull(model.state.value.problem)
    }

    // MARK: Turning off

    @Test
    fun `the relay first, then this phone`() = run {
        val model = model()
        model.turnOn()
        assertTrue(model.turnOff())
        assertEquals(listOf(gateway.address, null), registrar.stored)
        assertFalse(model.state.value.isOn)
        assertFalse(gateway.isRegistered)
        assertFalse(preferences.holdsNotificationRegistration)
        assertTrue(gateway.removals > 0)
    }

    @Test
    fun `without the relay they stay on`() = run {
        val model = model()
        model.turnOn()
        registrar.failure = NotificationFailure.Failed
        assertFalse(model.turnOff())
        assertEquals(Problem.CouldNotTurnOff, model.state.value.problem)
        assertTrue(model.state.value.isOn)
        assertTrue(gateway.isRegistered)
        assertTrue(preferences.holdsNotificationRegistration)
        model.clearProblem()
        assertNull(model.state.value.problem)
    }

    @Test
    fun `turning off what is off asks nobody`() = run {
        val model = model()
        assertTrue(model.turnOff())
        assertTrue(registrar.stored.isEmpty())
        assertEquals(0, gateway.deletions)
    }

    @Test
    fun `a deletion Firebase did not confirm is tried again at the next unlock`() = run {
        val model = model()
        model.turnOn()
        gateway.failsDeletion = true
        assertTrue(model.turnOff())
        assertFalse(model.state.value.isOn)
        assertTrue(preferences.holdsNotificationRegistration, "the mark stays until Firebase confirmed")

        gateway.failsDeletion = false
        model.didUnlock()
        assertFalse(preferences.holdsNotificationRegistration)
        assertFalse(gateway.isRegistered)
    }

    // MARK: While on

    @Test
    fun `every unlock sends the current address while on, and nothing while off`() = run {
        val model = model()
        model.didUnlock()
        assertTrue(registrar.stored.isEmpty())
        assertEquals(0, gateway.registrations)

        model.turnOn()
        gateway.address = "fid_replaced_while_closed"
        model.didUnlock()
        assertEquals(listOf<String?>("fid_design_fixture_0001", "fid_replaced_while_closed"), registrar.stored)
    }

    @Test
    fun `an address Firebase replaces reaches the relay only while on`() = run {
        val model = model()
        gateway.onAddressChange?.invoke("fid_while_off")
        assertTrue(registrar.stored.isEmpty())

        model.turnOn()
        gateway.onAddressChange?.invoke("fid_while_on")
        assertEquals("fid_while_on", registrar.stored.last())
    }

    @Test
    fun `coming to the front clears what the notification announced`() = run {
        val model = model()
        model.appBecameActive()
        assertEquals(1, gateway.removals)
    }

    @Test
    fun `a permission taken back in the phone's settings is shown while on, and a refusal stops being shown once the phone allows`() = run {
        val model = model()
        model.turnOn()
        gateway.permissionState = NotificationPermission.Denied
        model.refresh()
        assertTrue(model.state.value.isBlockedBySystem)
        gateway.permissionState = NotificationPermission.Allowed
        model.refresh()
        assertFalse(model.state.value.isBlockedBySystem)

        val refused = NotificationsModel(FakeRegistrar(), MemoryNotificationPreferences(), gateway.also { it.permissionState = NotificationPermission.Denied }, backgroundScope)
        assertFalse(refused.turnOn())
        assertEquals(Problem.PermissionDenied, refused.state.value.problem)
        gateway.permissionState = NotificationPermission.Allowed
        refused.refresh()
        assertNull(refused.state.value.problem)
    }

    // MARK: The account

    @Test
    fun `without the account its registration goes`() = run {
        val model = model()
        model.turnOn()
        model.accountGone()
        assertFalse(gateway.isRegistered)
        assertFalse(preferences.holdsNotificationRegistration)
    }

    @Test
    fun `an account that never turned them on has nothing to delete`() = run {
        val model = model()
        model.accountGone()
        assertEquals(0, gateway.deletions)
    }

    @Test
    fun `a moved account starts off, the page says why, and the note goes once they are on or the account is gone`() = run {
        val model = model()
        model.accountArrived()
        assertTrue(model.state.value.showsStayedBehind)
        assertTrue(preferences.notificationsStayedBehind)
        // A new model on the same phone (a relaunch) still knows.
        assertTrue(model().state.value.showsStayedBehind)

        model.turnOn()
        assertFalse(model.state.value.showsStayedBehind)
        assertFalse(preferences.notificationsStayedBehind)

        model.accountArrived()
        model.accountGone()
        assertFalse(preferences.notificationsStayedBehind)
    }

    @Test
    fun `on in the service without this model (a relaunch) is on here too`() = run {
        registrar.turnOnDirectly()
        val model = model()
        assertTrue(model.state.value.isOn)
        assertTrue(model.state.value.showsOn)
    }
}
