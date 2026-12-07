import Foundation
import Us2usKit

public enum NetworkPolicyError: Error, Equatable, Sendable {
    /// The relay URL is not `https`, or plain `http` to a non-loopback host.
    case insecureRelayURL
}

/// Whether the relay has stopped serving this app (PROTOCOL.md §2.2):
/// raised by the first `426` that any relay client of the process gets,
/// whichever part of the app made the request (registration, a restore or
/// its backup check, the outbox, the WebSocket), and never lowered. Only an
/// update of the app helps, and an update starts a new process. While the
/// relay serves every generation no `426` arrives and this stays down.
public final class UpdateRequirement: @unchecked Sendable {
    private let lock = NSLock()
    private var raised = false
    private var observer: (@Sendable () -> Void)?

    public init() {}

    /// `true` once the relay refused this app's client generation.
    public var isRequired: Bool {
        lock.lock()
        defer { lock.unlock() }
        return raised
    }

    /// Called (on any thread) once, when the requirement is first raised.
    public func observe(_ observer: (@Sendable () -> Void)?) {
        lock.lock()
        defer { lock.unlock() }
        self.observer = observer
    }

    /// The relay refused this app's client generation. Any thread.
    public func raise() {
        lock.lock()
        let first = !raised
        raised = true
        let observer = self.observer
        lock.unlock()
        if first { observer?() }
    }
}

/// The app talks to exactly one host: the relay. No analytics, crash
/// reporting, link previews, CDNs or third-party SDKs; everything the app
/// sends goes through the one ``RelayClient`` built here.
public enum NetworkPolicy {
    /// `https` only. Plain `http` is accepted for loopback addresses, which
    /// tests and the local interop relay use; nothing else.
    public static func validatedRelayURL(_ url: URL) throws(NetworkPolicyError) -> URL {
        guard let scheme = url.scheme?.lowercased(), let host = url.host?.lowercased(), !host.isEmpty,
            url.user == nil, url.password == nil, url.query == nil, url.fragment == nil
        else { throw .insecureRelayURL }
        switch scheme {
        case "https": return url
        case "http" where loopbackHosts.contains(host): return url
        default: throw .insecureRelayURL
        }
    }

    static let loopbackHosts: Set<String> = ["127.0.0.1", "::1", "[::1]", "localhost"]

    /// The value sent as `User-Agent` and the language sent as
    /// `Accept-Language` on every request. URLSession would otherwise send
    /// the app build, the CFNetwork and Darwin versions and the user's
    /// preferred languages, which together narrow down who is connecting.
    /// Besides them, `RelayClient` adds only the client generation
    /// (`X-Us2us-Generation`, PROTOCOL.md §2.2), the same for every
    /// up-to-date app on both platforms: never the app's version.
    static let userAgent = "us2us"
    static let acceptLanguage = "en"

    /// The base configuration for both of ``RelayClient``'s sessions:
    /// Us2usKit's ephemeral defaults (no cookies, cache or credential
    /// storage) plus constant, non-identifying headers, TLS 1.2+ and no
    /// multipath (which would announce the cellular interface as well).
    public static func sessionConfiguration(minimumTLS: tls_protocol_version_t = .TLSv12) -> URLSessionConfiguration {
        let configuration = RelayClient.defaultConfiguration()
        configuration.httpAdditionalHeaders = [
            "User-Agent": userAgent,
            "Accept-Language": acceptLanguage,
        ]
        configuration.tlsMinimumSupportedProtocolVersion = minimumTLS
        configuration.multipathServiceType = .none
        configuration.httpShouldUsePipelining = false
        configuration.waitsForConnectivity = false
        configuration.timeoutIntervalForResource = 15 * 60
        return configuration
    }

    /// The relay client of the app. `RelayClient` already keeps sender-hiding
    /// requests (sealed and ephemeral sends, message proof-of-work, media
    /// download and delete) on a second `URLSession` with its own connection
    /// pool and TLS session cache (PROTOCOL.md §4.6 "Unlinkability"); both
    /// sessions get the configuration above. A `426` that any of its requests
    /// or its WebSocket upgrade gets (§2.2) raises `updates`.
    public static func makeRelayClient(baseURL: URL, updates: UpdateRequirement? = nil) throws -> RelayClient {
        let client = RelayClient(baseURL: try validatedRelayURL(baseURL), configuration: sessionConfiguration())
        if let updates { client.observeUpdateRequired { updates.raise() } }
        return client
    }
}
