package com.syconx.us2us.domain.harness

import com.syconx.us2us.domain.NotificationAvailability
import com.syconx.us2us.domain.NotificationFailure
import com.syconx.us2us.domain.NotificationFailureException
import com.syconx.us2us.domain.NotificationGateway
import com.syconx.us2us.domain.NotificationPermission
import com.syconx.us2us.domain.NotificationPreferences
import kotlinx.coroutines.CompletableDeferred

/**
 * [NotificationGateway] for the design's data, previews and tests: no system dialog, no Firebase.
 * Its knobs are what a harness state (`U2Route settings:notifications-…`) or a test sets; the
 * counters are what a test reads.
 */
class FixtureNotificationGateway : NotificationGateway {
    override var availability: NotificationAvailability = NotificationAvailability.Available

    /** What the phone's settings say now. */
    var permissionState: NotificationPermission = NotificationPermission.NotAsked

    /** What the user answers the system's question. */
    var grantsPermission: Boolean = true

    /** The installation ID Firebase hands out. */
    var address: String = "fid_design_fixture_0001"

    /** Firebase cannot be reached for a registration. */
    var failsRegistration: Boolean = false

    /** Firebase cannot be reached to delete the registration. */
    var failsDeletion: Boolean = false

    /** A registration waits for it while set (the page while notifications are being turned on). */
    var registrationGate: CompletableDeferred<Unit>? = null

    var permissionRequests = 0
        private set
    var registrations = 0
        private set
    var deletions = 0
        private set
    var removals = 0
        private set

    /** This phone holds a registration with Firebase. */
    var isRegistered = false
        private set

    override var onAddressChange: ((String) -> Unit)? = null

    override suspend fun permission(): NotificationPermission = permissionState

    override suspend fun requestPermission(): Boolean {
        permissionRequests += 1
        if (permissionState == NotificationPermission.NotAsked) {
            permissionState = if (grantsPermission) NotificationPermission.Allowed else NotificationPermission.Denied
        }
        return permissionState == NotificationPermission.Allowed
    }

    override suspend fun registrationAddress(): String {
        if (availability != NotificationAvailability.Available) throw NotificationFailureException(NotificationFailure.Unavailable)
        registrationGate?.await()
        if (failsRegistration) throw NotificationFailureException(NotificationFailure.Failed)
        registrations += 1
        isRegistered = true
        return address
    }

    override suspend fun deleteRegistration(): Boolean {
        deletions += 1
        if (failsDeletion) return false
        isRegistered = false
        return true
    }

    override fun removeDelivered() {
        removals += 1
    }
}

/** [NotificationPreferences] in memory (previews, tests). */
class MemoryNotificationPreferences(
    override var holdsNotificationRegistration: Boolean = false,
    override var notificationsStayedBehind: Boolean = false,
) : NotificationPreferences
