package com.syconx.us2us.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Notifications (PROTOCOL.md §4.8, §5.4; docs/copy/notifications.md): off unless the user turns
// them on, and then a single “Yeni mesaj var” with no sender, no content and no count.

/** Why notifications could not be turned on or off. */
enum class NotificationFailure {
    /** The relay stores no notification addresses (§4.8: `404`). */
    RelayUnsupported,

    /** This build or this phone cannot register for notifications. */
    Unavailable,

    /** No connection, a server error, or no address from Firebase. */
    Failed,
}

/** Thrown by the service's and the gateway's notification calls. */
class NotificationFailureException(val failure: NotificationFailure, cause: Throwable? = null) :
    Exception("notifications: $failure", cause)

/** The system's answer for this app's notifications. */
enum class NotificationPermission { NotAsked, Allowed, Denied }

/** Whether this build, on this phone, can register for notifications at all. */
enum class NotificationAvailability {
    Available,

    /** The build carries no Firebase project (an open-source build without its own). */
    NoProject,

    /** The phone has no Google Play services, which deliver Firebase's notifications. */
    NoPlayServices,
}

/** The notification part of [MessengerService]: what the relay holds and the contacts know. */
interface NotificationRegistrar {
    /**
     * Notifications are on (PROTOCOL §4.8): the relay holds this phone's notification address and
     * the contacts' apps were told. Off on every new phone; the setting never moves with the account.
     */
    val notificationsEnabled: StateFlow<Boolean> get() = NotificationsOff

    /**
     * Stores this phone's notification address on the relay and, when notifications were off,
     * tells the accepted contacts: on only once the relay has it. Also sends a replaced address
     * while on.
     *
     * @throws NotificationFailureException nothing changed.
     */
    suspend fun registerNotificationAddress(address: String): Unit = throw NotificationFailureException(NotificationFailure.Unavailable)

    /**
     * Deletes the address on the relay and tells the accepted contacts. Needs a connection.
     *
     * @throws NotificationFailureException notifications stay on.
     */
    suspend fun turnNotificationsOff() {}
}

private val NotificationsOff: StateFlow<Boolean> = constantStateFlow(false)

/**
 * The phone's side of notifications (§4.8, Clients): the system permission, this phone's Firebase
 * registration and the notification on screen. Nothing of it starts before the user turns
 * notifications on.
 */
interface NotificationGateway {
    val availability: NotificationAvailability

    suspend fun permission(): NotificationPermission

    /** Asks the system the first time; afterwards answers what was decided. */
    suspend fun requestPermission(): Boolean

    /**
     * Starts Firebase if it has not started, registers this phone with it and returns the
     * notification address the relay stores: the Firebase installation ID.
     *
     * @throws NotificationFailureException no address.
     */
    suspend fun registrationAddress(): String

    /**
     * Stops remote notifications on this phone at once and deletes its Firebase registration.
     * `false` when Firebase could not be reached: the phone already receives none, and the
     * deletion is tried again.
     */
    suspend fun deleteRegistration(): Boolean

    /** Removes “Yeni mesaj var” from the lock screen and the notification shade. */
    fun removeDelivered()

    /** Firebase replaced the installation ID while the app runs. */
    var onAddressChange: ((String) -> Unit)?
}

/** What the app keeps about notifications outside the vault (readable while locked, never sensitive). */
interface NotificationPreferences {
    /** This phone may hold a Firebase registration: set before one is made, cleared once Firebase confirmed its deletion. */
    var holdsNotificationRegistration: Boolean

    /** The account came to this phone by a restore or a transfer and notifications were not turned on here yet. */
    var notificationsStayedBehind: Boolean
}

/**
 * Notifications on this phone (PROTOCOL.md §4.8, Clients): off until the user turns them on, and
 * on only once the relay holds this phone's address.
 *
 * - Turning on: the system's permission, then the registration with Firebase, then the relay, in
 *   that order, after “Bildirimleri açmadan önce” was read. Whatever fails leaves nothing behind.
 * - Turning off: the relay first (it needs a connection; on a failure notifications stay on),
 *   then this phone's registration and whatever is on the lock screen.
 * - While on: the address is sent again after every unlock and whenever Firebase replaces it.
 *   Without the account that turned them on (an erase, a wipe, a restore over it) the
 *   registration goes too.
 *
 * Called from the main thread, like the service; [scope] outlives the screens.
 */
class NotificationsModel(
    private val registrar: NotificationRegistrar,
    private val preferences: NotificationPreferences,
    private val gateway: NotificationGateway,
    private val scope: CoroutineScope,
) {
    enum class Activity { Idle, TurningOn, TurningOff }

    /** Why the last change did not happen (docs/copy/notifications.md §5). */
    enum class Problem {
        /** The phone's settings refuse notifications for us2us. */
        PermissionDenied,

        /** “Bu sunucu bildirim sunmuyor.” */
        RelayUnsupported,

        /** “Bu sürümde bildirimler kullanılamıyor.” */
        Unavailable,

        /** “Bu telefonda Google Play hizmetleri yok…” */
        NoPlayServices,
        CouldNotTurnOn,
        CouldNotTurnOff,
    }

    data class State(
        /** The relay holds this phone's address. */
        val isOn: Boolean = false,
        val activity: Activity = Activity.Idle,
        val problem: Problem? = null,
        /** The system's permission as last read ([refresh], turning on). */
        val permission: NotificationPermission = NotificationPermission.NotAsked,
        private val stayedBehind: Boolean = false,
    ) {
        /** What the switch shows: on at once while they are being turned on. */
        val showsOn: Boolean get() = activity == Activity.TurningOn || isOn

        /** On, but the phone's settings no longer show them. */
        val isBlockedBySystem: Boolean get() = isOn && permission == NotificationPermission.Denied

        /** Off on a phone the account was moved to: the setting stayed behind. */
        val showsStayedBehind: Boolean get() = !showsOn && stayedBehind
    }

    private data class Local(
        val activity: Activity = Activity.Idle,
        val problem: Problem? = null,
        val permission: NotificationPermission = NotificationPermission.NotAsked,
        val stayedBehind: Boolean = false,
    )

    private val local = MutableStateFlow(Local(stayedBehind = preferences.notificationsStayedBehind))

    val state: StateFlow<State> = combineStates(registrar.notificationsEnabled, local) { on, here ->
        State(on, here.activity, here.problem, here.permission, here.stayedBehind)
    }

    /** The registration of an account that is gone is being deleted. */
    private var cleanup: Job? = null

    init {
        gateway.onAddressChange = { address -> scope.launch { sendAddress(address) } }
    }

    private val isOn: Boolean get() = registrar.notificationsEnabled.value

    // MARK: Turning on and off

    /**
     * The switch was asked to go on. `false` where notifications cannot work (a build without a
     * Firebase project, a phone without Google Play services): the page says so at once, before
     * “Bildirimleri açmadan önce” is read for nothing.
     */
    fun canTurnOn(): Boolean {
        val problem = when (gateway.availability) {
            NotificationAvailability.Available -> null
            NotificationAvailability.NoProject -> Problem.Unavailable
            NotificationAvailability.NoPlayServices -> Problem.NoPlayServices
        }
        local.update { it.copy(problem = problem) }
        return problem == null
    }

    /** “Bildirimleri aç”, after the sheet said what becomes visible. */
    suspend fun turnOn(): Boolean {
        if (local.value.activity != Activity.Idle) return false
        if (isOn) return true
        if (!canTurnOn()) return false
        local.update { it.copy(activity = Activity.TurningOn) }
        try {
            cleanup?.join()
            if (!gateway.requestPermission()) {
                local.update { it.copy(permission = NotificationPermission.Denied, problem = Problem.PermissionDenied) }
                return false
            }
            local.update { it.copy(permission = NotificationPermission.Allowed) }
            // Marked first: a registration the app does not live to finish is still found and deleted.
            preferences.holdsNotificationRegistration = true
            try {
                registrar.registerNotificationAddress(gateway.registrationAddress())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                forgetRegistration()
                val unsupported = (e as? NotificationFailureException)?.failure == NotificationFailure.RelayUnsupported
                local.update { it.copy(problem = if (unsupported) Problem.RelayUnsupported else Problem.CouldNotTurnOn) }
                return false
            }
            preferences.notificationsStayedBehind = false
            local.update { it.copy(stayedBehind = false) }
            return true
        } finally {
            local.update { it.copy(activity = Activity.Idle) }
        }
    }

    /** “Kapat” in “Bildirimler kapatılsın mı?”. */
    suspend fun turnOff(): Boolean {
        if (local.value.activity != Activity.Idle) return false
        if (!isOn) return true
        local.update { it.copy(activity = Activity.TurningOff, problem = null) }
        try {
            try {
                registrar.turnNotificationsOff()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                local.update { it.copy(problem = Problem.CouldNotTurnOff) }
                return false
            }
            forgetRegistration()
            return true
        } finally {
            local.update { it.copy(activity = Activity.Idle) }
        }
    }

    /** The note under the switch was read, or the page left. */
    fun clearProblem() = local.update { it.copy(problem = null) }

    // MARK: Lifecycle

    /** 7.1 › Bildirimler is on screen, or the app came back from the phone's settings. */
    suspend fun refresh() {
        val permission = gateway.permission()
        local.update {
            val cleared = it.problem == Problem.PermissionDenied && permission != NotificationPermission.Denied
            it.copy(permission = permission, problem = if (cleared) null else it.problem)
        }
    }

    /** The app is in front: what the notification announced is here. */
    fun appBecameActive() = gateway.removeDelivered()

    /**
     * Unlocked: while on, the relay gets this phone's current address (it may have been replaced
     * while the app was closed). Off with a registration still here (the account that turned them
     * on is gone, or its deletion did not reach Firebase), it is deleted now.
     */
    suspend fun didUnlock() {
        gateway.removeDelivered()
        if (!isOn) {
            forgetHeldRegistration()
            return
        }
        val permission = gateway.permission()
        local.update { it.copy(permission = permission) }
        sendAddress()
    }

    /** The account came to this phone by a restore or a transfer. */
    fun accountArrived() {
        preferences.notificationsStayedBehind = true
        local.update { it.copy(stayedBehind = true) }
    }

    /** The account on this phone is gone (erased, wiped after wrong codes, replaced): so are its notifications. */
    fun accountGone() {
        preferences.notificationsStayedBehind = false
        local.update { it.copy(problem = null, stayedBehind = false) }
        gateway.removeDelivered()
        if (!preferences.holdsNotificationRegistration || cleanup?.isActive == true) return
        cleanup = scope.launch { forgetRegistration() }
    }

    // MARK: Pieces

    private suspend fun sendAddress(known: String? = null) {
        if (!isOn || gateway.availability != NotificationAvailability.Available) return
        val address = known ?: try {
            gateway.registrationAddress()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        preferences.holdsNotificationRegistration = true
        try {
            registrar.registerNotificationAddress(address)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The relay keeps the address it has; the next unlock sends this one again.
        }
    }

    private suspend fun forgetHeldRegistration() {
        cleanup?.join()
        if (preferences.holdsNotificationRegistration) forgetRegistration()
    }

    /** The phone stops receiving at once; the mark stays until Firebase confirmed the deletion, so it is tried again. */
    private suspend fun forgetRegistration() {
        gateway.removeDelivered()
        if (gateway.deleteRegistration()) preferences.holdsNotificationRegistration = false
    }
}
