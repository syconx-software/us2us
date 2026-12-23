import Foundation
import Us2usKit
import Us2usStorage

/// Shows the fixed "New message" notification from the phone itself
/// (PROTOCOL.md §5.4): for a message that arrives while the app still
/// receives in the background grace period, where the relay, with the
/// connection open, sends none. Called at most once per background period,
/// and only while notifications are on (§4.8).
public protocol AwayMessageNotifying: Sendable {
    func messageArrivedWhileAway()
}

/// Everything ``AppRuntime`` depends on that is not tied to the main actor.
public struct RuntimeEnvironment: Sendable {
    public var directories: AppDirectories
    public var secureItems: any SecureItemStore
    public var biometrics: any BiometricKeyProtecting
    public var backends: any BackendFactory
    public var clock: any RuntimeClock
    public var vault: VaultController.Configuration
    public var engine: MessagingEngine.Configuration
    public var reconnectBackoff: Backoff
    /// §5.4: the connection stays this long after the app leaves the foreground.
    public var gracePeriod: TimeInterval
    /// Watch the network path to reconnect at once when it returns.
    public var watchesNetworkPath: Bool
    /// Raised when the relay no longer serves this app (PROTOCOL.md §2.2).
    /// The relay clients of `backends` raise it (production:
    /// ``RelayBackendFactory`` with the same one); the runtime raises it too
    /// when the WebSocket is refused, and stops connecting once it is.
    public var updates: UpdateRequirement
    /// The local notification of the background grace period (§5.4); `nil`
    /// shows none.
    public var awayNotifier: (any AwayMessageNotifying)?

    public init(
        directories: AppDirectories, secureItems: any SecureItemStore, biometrics: any BiometricKeyProtecting,
        backends: any BackendFactory, clock: any RuntimeClock = SystemClock(),
        vault: VaultController.Configuration = VaultController.Configuration(),
        engine: MessagingEngine.Configuration = MessagingEngine.Configuration(), reconnectBackoff: Backoff = Backoff(),
        gracePeriod: TimeInterval = 30, watchesNetworkPath: Bool = true, updates: UpdateRequirement = UpdateRequirement(),
        awayNotifier: (any AwayMessageNotifying)? = nil
    ) {
        self.directories = directories
        self.secureItems = secureItems
        self.biometrics = biometrics
        self.backends = backends
        self.clock = clock
        self.vault = vault
        self.engine = engine
        self.reconnectBackoff = reconnectBackoff
        self.gracePeriod = gracePeriod
        self.watchesNetworkPath = watchesNetworkPath
        self.updates = updates
        self.awayNotifier = awayNotifier
    }

    /// The app's environment: files under Application Support (complete
    /// protection, no backups), the Keychain (`WhenUnlockedThisDeviceOnly`,
    /// never synchronized), the Secure Enclave, and the production relay.
    public static func production(relayURL: URL = RelayClient.productionURL) throws -> RuntimeEnvironment {
        let updates = UpdateRequirement()
        return RuntimeEnvironment(
            directories: try AppDirectories.standard(), secureItems: KeychainItemStore(),
            biometrics: SecureEnclaveBiometricProtector(),
            backends: RelayBackendFactory(relayURL: try NetworkPolicy.validatedRelayURL(relayURL), updates: updates),
            updates: updates)
    }
}

/// Where the vault and the UI stand.
public enum LockState: Sendable, Equatable {
    /// No vault on this phone: onboarding (create an account or restore a backup).
    case needsSetup
    /// The lock screen: the code or Face ID is required. Shown at every launch
    /// and after every return from the background (no grace period).
    case locked
    /// An unlock, registration or restore is running.
    case working
    case unlocked
}

/// An in-app banner for a message in another conversation (no push exists).
public struct MessageBanner: Sendable, Equatable, Identifiable {
    public let id: UUID
    public let peer: AccountId
    /// The contact's name.
    public let title: String
    /// Always the generic "New message"; content is not shown in banners.
    public let text: String
}

public enum RuntimeError: Error, Equatable, Sendable {
    /// The action needs an unlocked vault.
    case locked
    /// A vault already exists (onboarding is over).
    case alreadySetUp
    /// The username is invalid.
    case invalidUsername(UsernameError)
    /// The backup file could not be read.
    case unreadableBackup
    /// The relay revoked this installation's token (restored on another phone).
    case revoked
    /// The relay refuses the backup's token: the backup was restored on
    /// another phone since, or its account was deleted. Restoring it can
    /// never succeed.
    case backupRevoked
    /// What came from the old phone could not be taken in (PROTOCOL.md §5.6). The old phone
    /// still holds the account: both start over.
    case transferHistoryFailed
}

/// Device preferences a direct transfer carries along (PROTOCOL.md §5.6), by their raw names: they
/// live outside the vault, so the app reads and applies them. An unknown name changes nothing.
public struct TransferredPreferences: Sendable, Equatable {
    public var theme: String
    public var language: String
    public var keepScreenOn: Bool

    public init(theme: String, language: String, keepScreenOn: Bool) {
        self.theme = theme
        self.language = language
        self.keepScreenOn = keepScreenOn
    }
}
