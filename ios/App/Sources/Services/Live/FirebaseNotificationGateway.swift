import FirebaseCore
import FirebaseInstallations
import FirebaseMessaging
import UIKit
import UserNotifications

/// The phone's side of notifications through Firebase Cloud Messaging
/// (PROTOCOL.md §4.8; iPhone notifications also pass through Apple's push
/// service).
///
/// Firebase never starts by itself: its app-delegate proxy and Messaging's
/// automatic start are off in Info.plist, and `FirebaseApp` is configured
/// only here — when the user turns notifications on, while they are on, and
/// to delete a registration that is still held. A build without a Firebase
/// project (`FirebaseProject`) offers no notifications.
///
/// The phone registers by Firebase installation ID
/// (`FirebaseMessagingInstallationIdEnabled` in Info.plist): that ID is the
/// notification address the relay stores, and no legacy registration token
/// is ever made.
@MainActor
final class FirebaseNotificationGateway: NSObject, NotificationGateway {
    static let shared = FirebaseNotificationGateway()

    var onAddressChange: (@MainActor (String) -> Void)?

    private let project: FirebaseProject?
    /// Apple's device token of this launch.
    private var deviceToken: Data?
    private var deviceTokenWaiters: [CheckedContinuation<Data, any Error>] = []
    /// Counts the registrations with Apple, so a late timeout ends only its own.
    private var deviceTokenAttempt = 0
    private static let deviceTokenTimeout: Duration = .seconds(20)

    init(project: FirebaseProject? = FirebaseProject(info: Bundle.main.infoDictionary ?? [:])) {
        self.project = project
    }

    var isAvailable: Bool { project != nil }

    func permission() async -> NotificationPermission {
        switch await Self.authorizationStatus() {
        case .notDetermined: .notAsked
        case .denied: .denied
        default: .allowed
        }
    }

    /// Alerts and their sound only: never a badge number (§4.8).
    func requestPermission() async -> Bool {
        (try? await Self.requestAuthorization()) ?? false
    }

    func registrationAddress() async throws -> String {
        guard let project else { throw NotificationFailure.unavailable }
        start(project)
        let apnsToken = try await appleDeviceToken()
        return try await FirebaseCalls.register(apnsToken: apnsToken)
    }

    /// Unregisters from FCM, then deletes the installation itself: the ID
    /// the relay held stops existing at Firebase too.
    func deleteRegistration() async -> Bool {
        // The phone stops receiving at once, with or without a connection.
        UIApplication.shared.unregisterForRemoteNotifications()
        deviceToken = nil
        guard let project else { return true }
        start(project)
        let unregistered = await FirebaseCalls.unregister()
        let installationDeleted = await FirebaseCalls.deleteInstallation()
        return unregistered && installationDeleted
    }

    func removeDelivered() {
        let center = UNUserNotificationCenter.current()
        center.removeAllDeliveredNotifications()
        center.removeAllPendingNotificationRequests()
    }

    // MARK: Apple's device token (from AppDelegate)

    func didRegister(deviceToken: Data) {
        self.deviceToken = deviceToken
        finishDeviceToken(.success(deviceToken))
    }

    func didFailToRegister() {
        finishDeviceToken(.failure(NotificationFailure.failed))
    }

    // MARK: Pieces

    private func start(_ project: FirebaseProject) {
        guard FirebaseApp.app() == nil else { return }
        let options = FirebaseOptions(googleAppID: project.appID, gcmSenderID: project.senderID)
        options.apiKey = project.apiKey
        options.projectID = project.projectID
        FirebaseApp.configure(options: options)
        Messaging.messaging().delegate = self
    }

    private func appleDeviceToken() async throws -> Data {
        if let deviceToken { return deviceToken }
        return try await withCheckedThrowingContinuation { continuation in
            deviceTokenWaiters.append(continuation)
            guard deviceTokenWaiters.count == 1 else { return }
            deviceTokenAttempt += 1
            let attempt = deviceTokenAttempt
            UIApplication.shared.registerForRemoteNotifications()
            Task { [weak self] in
                try? await Task.sleep(for: Self.deviceTokenTimeout)
                guard let self, self.deviceTokenAttempt == attempt else { return }
                self.finishDeviceToken(.failure(NotificationFailure.failed))
            }
        }
    }

    private func finishDeviceToken(_ result: Result<Data, any Error>) {
        let waiters = deviceTokenWaiters
        deviceTokenWaiters = []
        for waiter in waiters { waiter.resume(with: result) }
    }

    private nonisolated static func authorizationStatus() async -> UNAuthorizationStatus {
        await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    private nonisolated static func requestAuthorization() async throws -> Bool {
        try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])
    }
}

extension FirebaseNotificationGateway: MessagingDelegate {
    /// The phone is registered under this installation ID: the first time,
    /// and again whenever Firebase replaced the ID.
    nonisolated func messaging(_ messaging: Messaging, didReceiveRegistration installationId: String?) {
        guard let installationId, !installationId.isEmpty else { return }
        Task { @MainActor in self.onAddressChange?(installationId) }
    }
}

/// Firebase's completion-handler calls as `async` ones. The handlers are
/// `@Sendable`: Firebase may call them on any queue.
@MainActor
private enum FirebaseCalls {
    /// Registers this installation with FCM for Apple's device token and
    /// returns the installation ID it is registered under.
    static func register(apnsToken: Data) async throws -> String {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            let messaging = Messaging.messaging()
            messaging.apnsToken = apnsToken
            messaging.register { @Sendable error in
                continuation.resume(with: error.map { .failure($0) } ?? .success(()))
            }
        }
        return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<String, any Error>) in
            Installations.installations().installationID { @Sendable identifier, error in
                if let identifier, !identifier.isEmpty {
                    continuation.resume(returning: identifier)
                } else {
                    continuation.resume(throwing: error ?? NotificationFailure.failed)
                }
            }
        }
    }

    static func unregister() async -> Bool {
        await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
            Messaging.messaging().unregister { @Sendable error in
                continuation.resume(returning: error == nil)
            }
        }
    }

    static func deleteInstallation() async -> Bool {
        await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
            Installations.installations().delete { @Sendable error in
                continuation.resume(returning: error == nil)
            }
        }
    }
}
