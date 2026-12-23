import SwiftUI

/// Notifications on this phone (PROTOCOL.md §4.8, Clients): off until the
/// user turns them on, and on only once the relay holds this phone's
/// address.
///
/// * Turning on: the system's permission, then the registration with
///   Firebase, then the relay — in that order, after “Bildirimleri açmadan
///   önce” was read. Whatever fails leaves nothing behind.
/// * Turning off: the relay first (it needs a connection; on a failure
///   notifications stay on), then this phone's registration and whatever
///   is on the lock screen.
/// * While on: the address is sent again after every unlock and whenever
///   Firebase replaces it. Without the account that turned them on (an
///   erase, a wipe, a restore over it) the registration goes too.
@Observable
@MainActor
final class NotificationsModel {
    enum Activity: Equatable {
        case idle
        case turningOn
        case turningOff
    }

    /// Why the last change did not happen (docs/copy/notifications.md §5).
    enum Problem: Equatable {
        /// The phone's settings refuse notifications for us2us.
        case permissionDenied
        /// “Bu sunucu bildirim sunmuyor.”
        case relayUnsupported
        /// “Bu sürümde bildirimler kullanılamıyor.”
        case unavailable
        case couldNotTurnOn
        case couldNotTurnOff
    }

    private(set) var activity: Activity = .idle
    private(set) var problem: Problem?
    /// The system's permission as last read (`refresh`, turning on).
    private(set) var permission: NotificationPermission = .notAsked

    private let messenger: any MessengerService
    private let preferences: AppPreferences
    private let gateway: any NotificationGateway
    /// The registration of an account that is gone is being deleted.
    @ObservationIgnored private var cleanup: Task<Void, Never>?

    init(messenger: any MessengerService, preferences: AppPreferences, gateway: any NotificationGateway) {
        self.messenger = messenger
        self.preferences = preferences
        self.gateway = gateway
        gateway.onAddressChange = { [weak self] address in
            Task { await self?.sendAddress(address) }
        }
    }

    /// The relay holds this phone's address.
    var isOn: Bool { messenger.notificationsEnabled }

    /// What the switch shows: on at once while they are being turned on.
    var showsOn: Bool { activity == .turningOn || isOn }

    /// On, but the phone's settings no longer show them.
    var isBlockedBySystem: Bool { isOn && permission == .denied }

    /// Off on a phone the account was moved to: the setting stayed behind.
    var stayedBehind: Bool { !showsOn && preferences.notificationsStayedBehind }

    // MARK: Turning on and off

    /// The switch was asked to go on. `false` in a build without a Firebase
    /// project: the page says so at once, before “Bildirimleri açmadan
    /// önce” is read for nothing.
    func canTurnOn() -> Bool {
        problem = gateway.isAvailable ? nil : .unavailable
        return gateway.isAvailable
    }

    /// “Bildirimleri aç”, after the sheet said what becomes visible.
    @discardableResult
    func turnOn() async -> Bool {
        guard activity == .idle else { return false }
        guard !isOn else { return true }
        guard canTurnOn() else { return false }
        activity = .turningOn
        defer { activity = .idle }
        await cleanup?.value
        guard await gateway.requestPermission() else {
            permission = .denied
            problem = .permissionDenied
            return false
        }
        permission = .allowed
        // Marked first: a registration that the app does not live to finish
        // is still found and deleted.
        preferences.holdsNotificationRegistration = true
        do {
            let address = try await gateway.registrationAddress()
            try await messenger.registerNotificationAddress(address)
        } catch {
            await forgetRegistration()
            problem = (error as? NotificationFailure) == .relayUnsupported ? .relayUnsupported : .couldNotTurnOn
            return false
        }
        preferences.notificationsStayedBehind = false
        return true
    }

    /// “Kapat” in “Bildirimler kapatılsın mı?”.
    @discardableResult
    func turnOff() async -> Bool {
        guard activity == .idle else { return false }
        guard isOn else { return true }
        problem = nil
        activity = .turningOff
        defer { activity = .idle }
        do {
            try await messenger.turnNotificationsOff()
        } catch {
            problem = .couldNotTurnOff
            return false
        }
        await forgetRegistration()
        return true
    }

    /// The note under the switch was read, or the page left.
    func clearProblem() {
        problem = nil
    }

    // MARK: Lifecycle

    /// 7.1 › Bildirimler is on screen, or the app came back from the phone's settings.
    func refresh() async {
        permission = await gateway.permission()
        if permission != .denied, problem == .permissionDenied { problem = nil }
    }

    /// The app is in front: what the notification announced is here.
    func appBecameActive() {
        gateway.removeDelivered()
    }

    /// Unlocked: while on, the relay gets this phone's current address (it
    /// may have been replaced while the app was closed). Off with a
    /// registration still here — the account that turned them on is gone,
    /// or its deletion did not reach Firebase — it is deleted now.
    func didUnlock() async {
        gateway.removeDelivered()
        guard isOn else {
            await forgetHeldRegistration()
            return
        }
        permission = await gateway.permission()
        await sendAddress()
    }

    /// The account came to this phone by a restore or a transfer.
    func accountArrived() {
        preferences.notificationsStayedBehind = true
    }

    /// The account on this phone is gone (erased, wiped after wrong codes,
    /// replaced): so are its notifications.
    func accountGone() {
        problem = nil
        preferences.notificationsStayedBehind = false
        gateway.removeDelivered()
        guard preferences.holdsNotificationRegistration, cleanup == nil else { return }
        cleanup = Task { [weak self] in
            await self?.forgetRegistration()
            self?.cleanup = nil
        }
    }

    #if DEBUG
        /// The page in an exact state for screenshots (`-U2Route
        /// settings:notifications-…`, `SettingsHarness`): nothing is asked of
        /// the system, Firebase or a relay.
        func applyHarness(_ state: String) {
            let fixture = gateway as? FixtureNotificationGateway
            preferences.notificationsStayedBehind = state == "notifications-moved"
            switch state {
            case "notifications-turningOn": activity = .turningOn
            case "notifications-denied":
                fixture?.permissionState = .denied
                problem = .permissionDenied
            case "notifications-blocked": fixture?.permissionState = .denied
            case "notifications-failed": problem = .couldNotTurnOn
            case "notifications-unsupported": problem = .relayUnsupported
            case "notifications-unavailable": problem = .unavailable
            default: break
            }
        }
    #endif

    // MARK: Pieces

    private func sendAddress(_ known: String? = nil) async {
        guard isOn, gateway.isAvailable else { return }
        var address = known
        if address == nil { address = try? await gateway.registrationAddress() }
        guard let address else { return }
        preferences.holdsNotificationRegistration = true
        try? await messenger.registerNotificationAddress(address)
    }

    private func forgetHeldRegistration() async {
        await cleanup?.value
        guard preferences.holdsNotificationRegistration else { return }
        await forgetRegistration()
    }

    /// The phone stops receiving at once; the mark stays until Firebase
    /// confirmed the deletion, so it is tried again.
    private func forgetRegistration() async {
        gateway.removeDelivered()
        if await gateway.deleteRegistration() {
            preferences.holdsNotificationRegistration = false
        }
    }
}
