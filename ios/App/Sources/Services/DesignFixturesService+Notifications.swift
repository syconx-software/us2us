import Foundation

/// Notifications in the design's data: the simulated relay stores the
/// address unless told to fail (harness, tests). Memory only.
struct FixtureNotifications: Equatable {
    var isOn = false
    /// The addresses the simulated relay received, in order.
    var addresses: [String] = []
    /// How often the address was deleted on the simulated relay.
    var removals = 0
    /// What the simulated relay answers next, to either request.
    var failure: NotificationFailure?
}

extension DesignFixturesService {
    var notificationsEnabled: Bool { notifications.isOn }

    func registerNotificationAddress(_ address: String) async throws(NotificationFailure) {
        try? await Task.sleep(for: latency)
        if let failure = notifications.failure { throw failure }
        notifications.addresses.append(address)
        notifications.isOn = true
    }

    func turnNotificationsOff() async throws(NotificationFailure) {
        try? await Task.sleep(for: latency)
        if let failure = notifications.failure { throw failure }
        notifications.removals += 1
        notifications.isOn = false
    }
}

/// The phone's side of notifications for the design's data and the tests:
/// the system's answers are set, and what the app asked for is counted.
@MainActor
final class FixtureNotificationGateway: NotificationGateway {
    var isAvailable = true
    /// What the system would answer today.
    var permissionState: NotificationPermission = .notAsked
    /// What the user answers when the system asks.
    var grantsPermission = true
    /// The address Firebase hands out, or why it has none.
    var address: Result<String, NotificationFailure> = .success("fixture-installation-id")
    /// Firebase can be reached when the registration is deleted.
    var deletesRegistration = true
    var onAddressChange: (@MainActor (String) -> Void)?

    private(set) var permissionRequests = 0
    private(set) var addressRequests = 0
    private(set) var deletedRegistrations = 0
    private(set) var removedDelivered = 0

    func permission() async -> NotificationPermission { permissionState }

    func requestPermission() async -> Bool {
        permissionRequests += 1
        if permissionState == .notAsked { permissionState = grantsPermission ? .allowed : .denied }
        return permissionState == .allowed
    }

    func registrationAddress() async throws -> String {
        addressRequests += 1
        return try address.get()
    }

    func deleteRegistration() async -> Bool {
        deletedRegistrations += 1
        return deletesRegistration
    }

    func removeDelivered() { removedDelivered += 1 }
}
