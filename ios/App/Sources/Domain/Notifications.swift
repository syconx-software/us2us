import Foundation

// Notifications (PROTOCOL.md §4.8, §5.4; docs/copy/notifications.md): off
// unless the user turns them on, and then a single “Yeni mesaj var” with no
// sender, no content and no count.

/// Why notifications could not be turned on or off.
enum NotificationFailure: Error, Equatable, Sendable {
    /// The phone's settings refuse notifications for us2us.
    case permissionDenied
    /// The relay stores no notification addresses (§4.8: `404`).
    case relayUnsupported
    /// This build cannot register for notifications (it carries no Firebase project).
    case unavailable
    /// No connection, a server error, or no address from Firebase.
    case failed
}

/// The system's answer for this app's notifications.
enum NotificationPermission: Equatable, Sendable {
    case notAsked
    case allowed
    case denied
}

/// The phone's side of notifications (§4.8, Clients): the system permission,
/// this phone's Firebase registration and the notifications on screen.
/// Nothing of it starts before the user turns notifications on.
@MainActor
protocol NotificationGateway: AnyObject {
    /// This build can register for notifications.
    var isAvailable: Bool { get }
    func permission() async -> NotificationPermission
    /// Asks the system the first time; afterwards answers what was decided.
    func requestPermission() async -> Bool
    /// Starts Firebase if it has not started, registers this phone with it
    /// and returns the notification address the relay stores: the Firebase
    /// installation ID.
    func registrationAddress() async throws -> String
    /// Stops remote notifications on this phone at once and deletes its
    /// Firebase registration. `false` when Firebase could not be reached:
    /// the phone already receives none, and the deletion is tried again.
    func deleteRegistration() async -> Bool
    /// Removes “Yeni mesaj var” from the lock screen and Notification Center.
    func removeDelivered()
    /// Firebase replaced the installation ID while the app runs.
    var onAddressChange: (@MainActor (String) -> Void)? { get set }
}

/// The Firebase project a build registers with: injected at build time
/// (`Config/Firebase.xcconfig` → Info.plist), never committed. A build
/// without one offers no notifications, and says so.
struct FirebaseProject: Equatable, Sendable {
    let appID: String
    let senderID: String
    let apiKey: String
    let projectID: String

    static let appIDKey = "U2FirebaseAppID"
    static let senderIDKey = "U2FirebaseSenderID"
    static let apiKeyKey = "U2FirebaseAPIKey"
    static let projectIDKey = "U2FirebaseProjectID"

    /// `nil` unless all four values are there (a build setting left unset
    /// arrives as an empty string, or unexpanded as `$(NAME)`).
    init?(info: [String: Any]) {
        func value(_ key: String) -> String? {
            guard let text = (info[key] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) else { return nil }
            return text.isEmpty || text.hasPrefix("$(") ? nil : text
        }
        guard let appID = value(Self.appIDKey), let senderID = value(Self.senderIDKey),
            let apiKey = value(Self.apiKeyKey), let projectID = value(Self.projectIDKey)
        else { return nil }
        self.appID = appID
        self.senderID = senderID
        self.apiKey = apiKey
        self.projectID = projectID
    }
}
