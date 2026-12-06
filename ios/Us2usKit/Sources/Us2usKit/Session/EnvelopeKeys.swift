import Foundation
import LibSignalClient

/// Which envelope version goes to whom, and what this account tells others
/// about its own envelope key (PROTOCOL.md §6.5).
///
/// * Sending: envelope v2 to a contact whose verified envelope key is pinned
///   under the identity key stored for it, v1 otherwise. An ephemeral v2
///   envelope over the relay's ephemeral limit goes out as v1 instead.
/// * Announcing: ``ownRecord`` rides in every non-ephemeral PreKey envelope
///   and in the first non-ephemeral envelope to each contact in this process.
/// * Learning: a valid record pins when nothing is pinned, when it is newer,
///   or when it has the pinned key. Any other record in a verified message
///   unpins (invalid, or older with another key: the sender's app does not
///   hold the pinned key, or this message is older than the pin, and v1 is
///   safe either way), and so does a PreKey message without one, other than
///   typing, presence or a live-location tick. The relay's record pins the
///   same way; one with another key that is not newer unpins (the relay holds
///   only the account's latest record), while a relay that serves nothing or
///   something invalid changes nothing. No rule ever pins a key that is not
///   the newest one seen.
/// * Dating: before our record reaches the relay or anyone
///   (``settle(_:previous:)``), its time is moved past the record the relay
///   holds for this account, so a key made by a restore supersedes the one it
///   replaces even when the old phone's clock ran ahead.
///
/// Without a KEM nothing is announced, pinned or sealed as v2, and v2 is not opened.
public final class EnvelopeKeys: Sendable {
    /// The relay's limit for one ephemeral envelope (PROTOCOL.md §4.6).
    public static let maxEphemeralEnvelopeBytes = 4 * 1024

    /// Opens envelope v2 addressed to this account; `nil` without a KEM or a seed.
    public let opener: EnvelopeOpener?
    /// This account's signed envelope key; `nil` without a KEM, a seed or an
    /// identity. Re-dated by ``redate(_:)``.
    public var ownRecord: EnvelopeKeyRecord? { record.withLock { $0 } }

    private let accountId: AccountId
    private let store: any ProtocolStore
    private let kem: (any EnvelopeKem)?
    private let identity: IdentityKeyPair?
    private let now: @Sendable () -> Date
    private let record: Locked<EnvelopeKeyRecord?>
    /// Contacts that got ``ownRecord`` in a non-ephemeral envelope in this process.
    private let told = Locked<Set<AccountId>>([])

    public init(
        accountId: AccountId, store: any ProtocolStore, kem: (any EnvelopeKem)?, seed: EnvelopeSeed?,
        identity: IdentityKeyPair?, now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.accountId = accountId
        self.store = store
        self.kem = kem
        self.identity = identity
        self.now = now
        if let kem, let seed {
            opener = EnvelopeOpener(kem: kem, seed: seed, accountId: accountId)
            // A library that cannot derive the public key publishes nothing.
            record = Locked(
                identity.flatMap {
                    try? EnvelopeKeyRecord.create(seed: seed, account: accountId, identity: $0, kem: kem)
                })
        } else {
            opener = nil
            record = Locked(nil)
        }
    }

    /// `seed` dated after `previous`, the record the relay holds for this
    /// account (§6.5): with another key, 1 ms after it; with the same key, not
    /// before it; never further ahead of now than verifiers accept. A previous
    /// record that does not verify under our own identity key (forged, or
    /// dated too far ahead for anyone to have pinned it) changes nothing.
    public func settle(_ seed: EnvelopeSeed, previous: EnvelopeKeyEntity?) -> EnvelopeSeed {
        guard let kem, let identity, let ownPublicKey = try? kem.publicKey(seed: seed.seedBytes) else { return seed }
        let now = now()
        let verified = EnvelopeKeyRecord(entity: previous).flatMap {
            $0.verify(account: accountId, identityKey: identity.identityKey, kem: kem, now: now) ? $0 : nil
        }
        let createdAt = Self.settledCreatedAt(seed.createdAt, ownPublicKey: ownPublicKey, previous: verified, now: now)
        guard createdAt != seed.createdAt else { return seed }
        return EnvelopeSeed(bytes: seed.seedBytes, createdAt: createdAt) ?? seed
    }

    /// Uses `seed` (the same secret, another time) for ``ownRecord`` from now
    /// on, and announces it again.
    public func redate(_ seed: EnvelopeSeed) {
        guard let kem, let identity,
            let redated = try? EnvelopeKeyRecord.create(seed: seed, account: accountId, identity: identity, kem: kem)
        else { return }
        record.withLock { $0 = redated }
        told.withLock { $0.removeAll() }
    }

    /// The time for a record of our key `ownPublicKey`, now dated `current`,
    /// once the relay holds `previous` (already verified): after `previous`
    /// with another key, not before it with the same key, and at most
    /// ``EnvelopeKeyRecord/maxClockAhead`` ahead of `now`.
    public static func settledCreatedAt(
        _ current: UInt64, ownPublicKey: Data, previous: EnvelopeKeyRecord?, now: Date
    ) -> UInt64 {
        guard let previous else { return current }
        let after = previous.publicKey == ownPublicKey ? previous.createdAt : previous.createdAt + 1
        let bound = min(now.millisecondsSince1970 &+ EnvelopeKeyRecord.maxClockAhead, EnvelopeKeyRecord.maxCreatedAt)
        return max(current, min(after, bound))
    }

    /// The record to put into a `SealedContent` of message `type` to `to`, or
    /// `nil`. Ephemeral envelopes never carry it; see ``announced(_:)`` for
    /// when a contact counts as told.
    public func recordFor(_ to: AccountId, type: UInt32, ephemeral: Bool) -> BRPEnvelopeKey? {
        guard let ownRecord, !ephemeral else { return nil }
        let preKey = type == UInt32(CiphertextMessage.MessageType.preKey.rawValue)
        return preKey || !told.withLock({ $0.contains(to) }) ? ownRecord.proto : nil
    }

    /// `to` received a non-ephemeral envelope with ``ownRecord``: later
    /// envelopes of this process leave it out.
    public func announced(_ to: AccountId) {
        guard ownRecord != nil else { return }
        told.withLock { _ = $0.insert(to) }
    }

    /// Seals `content` for `to`, whose stored identity key is `identityKey`:
    /// v2 when a valid envelope key of `to` is pinned, v1 otherwise.
    public func seal(
        _ content: BRPSealedContent, to: AccountId, identityKey: IdentityKey, ephemeral: Bool
    ) throws
        -> Data
    {
        if let kem, let pinned = try store.envelopeKey(for: to) {
            let v2 = try SealedEnvelope.sealV2(content, to: to, envelopeKey: pinned.publicKey, kem: kem)
            if !ephemeral || v2.count <= Self.maxEphemeralEnvelopeBytes { return v2 }
        }
        return try SealedEnvelope.seal(content, to: identityKey)
    }

    /// Learns from the record the relay served for `account` next to
    /// `identityKey` (a pre-key bundle), if `identityKey` is the identity
    /// stored for `account`: see ``learn(_:identityKey:record:unpinIfInvalid:)``.
    /// A relay that serves nothing or an invalid record changes nothing.
    /// Never throws.
    public func learnFromRelay(_ account: AccountId, identityKey: IdentityKey, entity: EnvelopeKeyEntity?) {
        guard kem != nil, account != accountId, let record = EnvelopeKeyRecord(entity: entity),
            let stored = try? store.identity(for: account.protocolAddress, context: NullContext()),
            stored.serialize() == identityKey.serialize()
        else { return }
        learn(account, identityKey: identityKey, record: record, unpinIfInvalid: false)
    }

    /// After a message from `sender` decrypted under `identityKey` and the
    /// sender was verified (§6.3): pins the record it carried, or unpins when
    /// a PreKey message came without one. Never throws: the message is
    /// already decrypted and must reach the app.
    public func learnFromMessage(
        from sender: AccountId, identityKey: IdentityKey?, sealed: BRPSealedContent, content: BRPContent,
        preKeyMessage: Bool
    ) {
        guard kem != nil, let identityKey, sender != accountId else { return }
        if sealed.hasSenderEnvelopeKey {
            if let record = EnvelopeKeyRecord(proto: sealed.senderEnvelopeKey) {
                learn(sender, identityKey: identityKey, record: record, unpinIfInvalid: true)
            } else {
                try? store.unpinEnvelopeKey(for: sender)
            }
        } else if preKeyMessage, !Self.mayBeEphemeral(content) {
            try? store.unpinEnvelopeKey(for: sender)
        }
    }

    /// Pins `record` if it is valid and nothing usable is pinned, it is newer,
    /// or it has the pinned key (keeping the newest time seen); otherwise
    /// unpins, unless the record is invalid and `unpinIfInvalid` is false. A
    /// store that cannot answer changes nothing.
    private func learn(
        _ account: AccountId, identityKey: IdentityKey, record: EnvelopeKeyRecord, unpinIfInvalid: Bool
    ) {
        let valid = record.verify(account: account, identityKey: identityKey, kem: kem, now: now())
        let pinned: StoredEnvelopeKey?
        do {
            pinned = try store.envelopeKey(for: account)
        } catch {
            return
        }
        if valid, pinned.map({ record.createdAt > $0.createdAt || $0.publicKey == record.publicKey }) ?? true {
            _ = try? store.pinEnvelopeKey(
                record.publicKey, createdAt: max(record.createdAt, pinned?.createdAt ?? 0), identity: identityKey,
                for: account)
        } else if valid || unpinIfInvalid {
            try? store.unpinEnvelopeKey(for: account)
        }
    }

    /// Contents a sender may send as ephemeral envelopes, which never carry the record.
    public static func mayBeEphemeral(_ content: BRPContent) -> Bool {
        switch content.body {
        case .typing?, .presence?: return true
        case .data(let data)?:
            if case .liveLocation? = data.payload { return true }
            return false
        default: return false
        }
    }
}
