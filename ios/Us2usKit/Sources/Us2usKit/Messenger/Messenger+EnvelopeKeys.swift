import Foundation
import LibSignalClient

// Sealed envelope v2 (PROTOCOL.md §6.5): the account's envelope seed, the
// published record, and what the relay serves about contacts' keys.
extension Messenger {
    /// `account` with an envelope seed: a client that can open envelope v2
    /// makes one and stores it through `saveAccount` first. If it cannot be
    /// stored, `account` comes back unchanged and this process stays on v1:
    /// a key that would be lost with the process must never be handed out.
    static func withEnvelopeSeed(
        _ account: LocalAccount, kem: (any EnvelopeKem)?, saveAccount: AccountSaver, now: Date = Date()
    ) -> LocalAccount {
        guard account.envelopeSeed == nil, kem != nil else { return account }
        var updated = account
        updated.envelopeSeed = EnvelopeSeed.generate(now: now)
        do {
            try saveAccount(updated)
            return updated
        } catch {
            return account
        }
    }

    /// The seed of a restored account. Absent in backups of older builds: a
    /// client that can open envelope v2 makes a new one. A restored seed is
    /// dated now, and before the key replacement of step 4 after the record
    /// the relay still holds (``settleEnvelopeSeed()``), so its record
    /// supersedes every one contacts pinned. ``validate(_:)`` already refused
    /// any other length than 32.
    static func restoredEnvelopeSeed(_ backup: BRPAccountBackup, kem: (any EnvelopeKem)?, now: Date) -> EnvelopeSeed? {
        guard !backup.envelopeKeySeed.isEmpty else { return kem.map { _ in EnvelopeSeed.generate(now: now) } }
        let createdAt = min(max(1, now.millisecondsSince1970), EnvelopeKeyRecord.maxCreatedAt)
        return EnvelopeSeed(bytes: backup.envelopeKeySeed, createdAt: createdAt)
    }

    /// Our envelope key still has to reach the relay in this process.
    var envelopeKeyDue: Bool { envelopeKeys.ownRecord != nil && !envelopeKeyPublished }

    /// Publishes our envelope key once per process, so the relay serves it
    /// with our pre-key bundles; a restore's key replacement cleared it, and a
    /// relay may have lost it. A relay without envelope keys (`404`, `405`)
    /// or refusing the record (`400`) is not asked again in this process;
    /// any other failure is thrown and retried with the pending setup.
    func publishEnvelopeKey() async throws {
        guard envelopeKeyDue, !account.pendingSetup.contains(.replacePreKeys) else { return }
        try await settleEnvelopeSeed()
        guard let record = envelopeKeys.ownRecord else { return }
        do {
            try await relay.publishEnvelopeKey(record.entity)
        } catch RelayError.server(let status, _, _) where [400, 404, 405].contains(status) {
            // Done for this process: asking again would get the same answer.
        }
        envelopeKeyPublished = true
    }

    /// Dates our seed after the record the relay holds for this account
    /// (§6.5), stored before anything uses the new time: a key made by a
    /// restore must supersede the one contacts pinned, also when that one was
    /// dated ahead by the old phone's clock. Nothing to read (an older relay,
    /// our own record, `404`) keeps the date. Any other failure is thrown, so
    /// the step that called this is retried while the relay still holds the
    /// record.
    func settleEnvelopeSeed() async throws {
        guard let seed = account.envelopeSeed, envelopeKeys.ownRecord != nil else { return }
        let previous = try await relay.identity(of: account.accountId)?.envelopeKey
        let settled = envelopeKeys.settle(seed, previous: previous)
        guard settled != seed else { return }
        var updated = account
        updated.envelopeSeed = settled
        try commitAccount(updated)
        envelopeKeys.redate(settled)
    }

    /// Learns from what the relay served with `bundle`, after the session
    /// started from it: only under the identity now stored (see
    /// ``EnvelopeKeys/learnFromRelay(_:identityKey:entity:)``).
    func learnEnvelopeKey(from bundle: PreKeyBundleResponse) {
        guard bundle.identityKey.count == 33, let identity = try? IdentityKey(bytes: bundle.identityKey) else { return }
        envelopeKeys.learnFromRelay(bundle.accountId, identityKey: identity, entity: bundle.envelopeKey)
    }
}
