import Foundation
import LibSignalClient

/// The secret of an account's envelope key (PROTOCOL.md §6.5): 32 random
/// bytes, kept with the identity key wherever that is kept (the vault, the
/// account backup, a direct transfer). It is never derived from the identity
/// key: that key is X25519, whose public half the relay serves, so a quantum
/// computer that recovers the identity key would recover anything derived
/// from it.
///
/// `createdAt` (ms since 1970) is when this phone started using the seed; the
/// signed record carries it. The bytes never print (`description`, `dump`).
public struct EnvelopeSeed: Sendable, Equatable, Codable {
    private let bytes: Data
    public let createdAt: UInt64

    /// - Returns: `nil` unless `bytes` is 32 bytes and `createdAt` is in 1…2^53−1.
    public init?(bytes: Data, createdAt: UInt64) {
        guard bytes.count == EnvelopeKemSize.seed, (1...EnvelopeKeyRecord.maxCreatedAt).contains(createdAt) else {
            return nil
        }
        self.bytes = Data(bytes)
        self.createdAt = createdAt
    }

    /// A new random seed dated `now`.
    public static func generate(now: Date = Date()) -> EnvelopeSeed {
        let createdAt = min(max(1, now.millisecondsSince1970), EnvelopeKeyRecord.maxCreatedAt)
        return EnvelopeSeed(bytes: SecureRandom.bytes(EnvelopeKemSize.seed), createdAt: createdAt)!
    }

    /// The 32 secret bytes (for the KEM and the account backup only).
    public var seedBytes: Data { bytes }

    public static func == (lhs: EnvelopeSeed, rhs: EnvelopeSeed) -> Bool {
        lhs.createdAt == rhs.createdAt && ConstantTime.equals(lhs.bytes, rhs.bytes)
    }

    private enum CodingKeys: String, CodingKey {
        case bytes = "seed"
        case createdAt
    }

    public init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let bytes = try container.decode(Data.self, forKey: .bytes)
        let createdAt = try container.decode(UInt64.self, forKey: .createdAt)
        guard let seed = EnvelopeSeed(bytes: bytes, createdAt: createdAt) else {
            throw DecodingError.dataCorruptedError(
                forKey: .bytes, in: container, debugDescription: "invalid envelope seed")
        }
        self = seed
    }
}

extension EnvelopeSeed: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "EnvelopeSeed(redacted)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["createdAt": createdAt]) }
}

/// A signed envelope key (PROTOCOL.md §6.5): the X-Wing public key a client
/// opens envelope v2 with, the time it was made and an XEdDSA signature by
/// the account's identity key over
///
///     "BRP/envelope-key/v1" ‖ account id (16) ‖ uint64_be(createdAt) ‖ publicKey (1216)
///
/// The relay serves records without checking them; clients use one only after
/// ``verify(account:identityKey:kem:now:)`` succeeded for the identity key
/// they hold for that account.
public struct EnvelopeKeyRecord: Sendable, Equatable {
    public static let signatureBytes = 64
    public static let context = "BRP/envelope-key/v1"
    /// Largest integer a JSON number carries exactly (2^53 − 1), as the relay checks.
    public static let maxCreatedAt: UInt64 = 9_007_199_254_740_991
    /// Records dated further ahead than this (ms) are ignored.
    public static let maxClockAhead: UInt64 = 24 * 60 * 60 * 1000

    public let publicKey: Data
    public let createdAt: UInt64
    public let signature: Data

    public init(publicKey: Data, createdAt: UInt64, signature: Data) {
        self.publicKey = Data(publicKey)
        self.createdAt = createdAt
        self.signature = Data(signature)
    }

    /// Whether this is a record of `account` under `identityKey`: exact sizes,
    /// a well-formed public key (when `kem` is known), `createdAt` not more
    /// than a day ahead of `now` (a peer with a wrong clock could otherwise
    /// block its own later records), and a valid signature.
    public func verify(account: AccountId, identityKey: IdentityKey, kem: (any EnvelopeKem)?, now: Date) -> Bool {
        guard publicKey.count == EnvelopeKemSize.publicKey, signature.count == Self.signatureBytes,
            (1...Self.maxCreatedAt).contains(createdAt),
            createdAt <= now.millisecondsSince1970 &+ Self.maxClockAhead
        else { return false }
        if let kem, !kem.isValidPublicKey(publicKey) { return false }
        let message = Self.signedMessage(account: account, createdAt: createdAt, publicKey: publicKey)
        return (try? identityKey.publicKey.verifySignature(message: message, signature: signature)) ?? false
    }

    public static func signedMessage(account: AccountId, createdAt: UInt64, publicKey: Data) -> Data {
        var message = Data(context.utf8)
        message.append(account.bytes)
        withUnsafeBytes(of: createdAt.bigEndian) { message.append(contentsOf: $0) }
        message.append(publicKey)
        return message
    }

    /// Signs the public key of `seed` for `account` with `identity`.
    public static func create(
        seed: EnvelopeSeed, account: AccountId, identity: IdentityKeyPair, kem: any EnvelopeKem
    ) throws -> EnvelopeKeyRecord {
        let publicKey = try kem.publicKey(seed: seed.seedBytes)
        let message = signedMessage(account: account, createdAt: seed.createdAt, publicKey: publicKey)
        return EnvelopeKeyRecord(
            publicKey: publicKey, createdAt: seed.createdAt,
            signature: identity.privateKey.generateSignature(message: message))
    }

    /// The record inside a `SealedContent`, or `nil` if not even shaped like one.
    public init?(proto: BRPEnvelopeKey) {
        self.init(shaped: proto.publicKey, createdAt: proto.createdAt, signature: proto.signature)
    }

    /// The record the relay served, or `nil` if absent or malformed (never a
    /// reason to fail the lookup).
    public init?(entity: EnvelopeKeyEntity?) {
        guard let entity else { return nil }
        self.init(shaped: entity.publicKey, createdAt: entity.createdAt, signature: entity.signature)
    }

    private init?(shaped publicKey: Data, createdAt: UInt64, signature: Data) {
        guard publicKey.count == EnvelopeKemSize.publicKey, signature.count == Self.signatureBytes,
            (1...Self.maxCreatedAt).contains(createdAt)
        else { return nil }
        self.init(publicKey: publicKey, createdAt: createdAt, signature: signature)
    }

    public var proto: BRPEnvelopeKey {
        var proto = BRPEnvelopeKey()
        proto.publicKey = publicKey
        proto.createdAt = createdAt
        proto.signature = signature
        return proto
    }

    public var entity: EnvelopeKeyEntity {
        EnvelopeKeyEntity(publicKey: publicKey, createdAt: createdAt, signature: signature)
    }
}
