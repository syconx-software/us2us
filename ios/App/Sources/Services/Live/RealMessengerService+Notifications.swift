import Foundation
import Us2usKit
import Us2usRuntime
import UserNotifications

/// Notifications over the runtime (PROTOCOL.md §4.8): the setting lives in
/// the vault's encrypted state, on only while the relay holds the address.
extension RealMessengerService {
    var notificationsEnabled: Bool { runtime.settings.notifications }

    func registerNotificationAddress(_ address: String) async throws(NotificationFailure) {
        do {
            try await runtime.registerNotificationAddress(address)
        } catch {
            throw Self.notificationFailure(error)
        }
    }

    func turnNotificationsOff() async throws(NotificationFailure) {
        do {
            try await runtime.turnNotificationsOff()
        } catch {
            throw Self.notificationFailure(error)
        }
    }

    /// A relay without a Firebase key answers `404` (§4.8): “Bu sunucu
    /// bildirim sunmuyor”. Everything else can be tried again.
    nonisolated static func notificationFailure(_ error: any Error) -> NotificationFailure {
        if let relay = error as? RelayError, relay.isNotFound { return .relayUnsupported }
        return .failed
    }
}

/// The notification the phone shows itself (§5.4): a visible message arrived
/// while the app still receives in the background grace period, where the
/// relay — the connection is open — sends none. The same fixed text and the
/// same identifier as the relay's, so the two never stack.
struct LocalNewMessageNotifier: AwayMessageNotifying {
    /// The relay's `apns-collapse-id`.
    static let identifier = "new_message"
    /// The relay's `loc-key` (Resources/Localizable.xcstrings).
    static let bodyKey = "push.new_message"
    /// The relay's `sound`: the app's own soft bubble (Resources/Sounds,
    /// written by ios/design/sounds/generate.py).
    static let soundName = "new_message.caf"

    func messageArrivedWhileAway() {
        let content = UNMutableNotificationContent()
        content.body = NSString.localizedUserNotificationString(forKey: Self.bodyKey, arguments: nil)
        content.sound = UNNotificationSound(named: UNNotificationSoundName(Self.soundName))
        let request = UNNotificationRequest(identifier: Self.identifier, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }
}
