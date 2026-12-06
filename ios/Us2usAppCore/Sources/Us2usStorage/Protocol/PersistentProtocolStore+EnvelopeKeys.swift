// us2us — AGPL-3.0-only

import Foundation
import LibSignalClient
import Us2usKit

// Contacts' envelope keys (PROTOCOL.md §6.5, table `envelope_keys`, schema
// v13). Pins and unpins are detached writes: what a message says about its
// sender's key holds on its own and may commit before the message is stored,
// while the staged ratchet state of that message must not come along. A key
// pinned under an identity that is later discarded is simply never used: it is
// served only while its identity is the contact's stored one.
extension PersistentProtocolStore {
    public func envelopeKey(for account: AccountId) throws -> StoredEnvelopeKey? {
        try database.locked { connection in
            guard let pinned = try Self.envelopeKeyRow(for: account, connection),
                let identity = try identityKey(for: account, connection), identity == pinned.identityKey
            else { return nil }
            return pinned
        }
    }

    @discardableResult
    public func pinEnvelopeKey(
        _ publicKey: Data, createdAt: UInt64, identity: IdentityKey, for account: AccountId
    )
        throws -> Bool
    {
        let identityKey = identity.serialize()
        return try database.writeDetached { connection in
            if let pinned = try Self.envelopeKeyRow(for: account, connection), pinned.identityKey == identityKey,
                pinned.createdAt >= createdAt
            {
                return false
            }
            try connection.run(
                """
                INSERT OR REPLACE INTO envelope_keys (account, identity_key, public_key, created_at)
                VALUES (?, ?, ?, ?)
                """, [account.bytes, identityKey, publicKey, createdAt])
            return true
        }
    }

    public func unpinEnvelopeKey(for account: AccountId) throws {
        try database.writeDetached { connection in
            try connection.run("DELETE FROM envelope_keys WHERE account = ?", [account.bytes])
        }
    }

    private static func envelopeKeyRow(
        for account: AccountId, _ connection: SQLiteConnection
    ) throws
        -> StoredEnvelopeKey?
    {
        guard
            let row = try connection.queryOne(
                "SELECT identity_key, public_key, created_at FROM envelope_keys WHERE account = ?", [account.bytes])
        else { return nil }
        guard let identity = row.blob("identity_key"), let publicKey = row.blob("public_key"),
            let createdAt = row.int64("created_at"), createdAt > 0
        else { throw ProtocolStoreError.corruptRecord }
        return StoredEnvelopeKey(identityKey: identity, publicKey: publicKey, createdAt: UInt64(createdAt))
    }
}
