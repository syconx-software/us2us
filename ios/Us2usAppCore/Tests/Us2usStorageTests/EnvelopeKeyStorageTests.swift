// us2us — AGPL-3.0-only

import Foundation
import LibSignalClient
import Testing
import Us2usKit

@testable import Us2usStorage

/// Envelope keys on the encrypted database (PROTOCOL.md §6.5): schema v13,
/// pins, the account's seed.
@Suite("Envelope keys in storage (§6.5)")
struct EnvelopeKeyStorageTests {
    private let publicKey = Data((0..<1216).map { UInt8(truncatingIfNeeded: $0 &* 7) })

    private func pinnedRows(_ storage: LocalStorage) throws -> Int64 {
        guard
            case .integer(let count)? = try storage.database.locked({
                try $0.scalar("SELECT COUNT(*) FROM envelope_keys")
            })
        else { return -1 }
        return count
    }

    @Test("v13 adds the table to a v12 database and keeps what was there")
    func migrationFromV12() throws {
        let environment = try TestEnvironment()
        try environment.layout.prepare()
        let dbKey = LocalKeyDerivation.databaseKey(dek: environment.dek)
        let contact = AccountId(uuid: UUID())
        let contactKey = IdentityKeyPair.generate().identityKey
        do {
            let v12 = try EncryptedDatabase(
                url: environment.layout.databaseURL, key: dbKey, migrations: Array(Schema.migrations.prefix(12)))
            #expect(try v12.locked { try $0.scalar("PRAGMA user_version") } == .integer(12))
            let store = try PersistentProtocolStore.create(database: v12, identity: .generate(), registrationId: 5)
            _ = try store.saveIdentity(contactKey, for: contact.protocolAddress, context: NullContext())
            try v12.locked {
                try $0.run(
                    "INSERT INTO contacts (account, request_state, created_at) VALUES (?, ?, ?)",
                    [contact.bytes, "accepted", Int64(1_700_000_000_000)])
            }
            v12.close()
        }
        let storage = try environment.open()
        let version = try storage.database.locked { try $0.scalar("PRAGMA user_version") }
        #expect(version == .integer(Int64(Schema.latestVersion)))
        let columns = try storage.database.locked { connection in
            try connection.query("PRAGMA table_info(envelope_keys)").compactMap { $0.text("name") }
        }
        #expect(columns == ["account", "identity_key", "public_key", "created_at"])
        #expect(try storage.read { try $0.contacts.get(contact) } != nil)
        let store = try #require(storage.protocolStore)
        #expect(try store.identity(for: contact.protocolAddress, context: NullContext()) == contactKey)
        #expect(try store.envelopeKey(for: contact) == nil)
        #expect(try pinnedRows(storage) == 0)
    }

    @Test("v13 run again over a table that is already there completes and keeps its pins")
    func migrationRunAgain() throws {
        let environment = try TestEnvironment()
        try environment.layout.prepare()
        let url = environment.layout.databaseURL
        let dbKey = LocalKeyDerivation.databaseKey(dek: environment.dek)
        let contact = AccountId(uuid: UUID())
        do {
            // What v13 left behind when its table went in but the version did not.
            let database = try EncryptedDatabase(url: url, key: dbKey, migrations: Array(Schema.migrations.prefix(13)))
            try database.locked {
                try $0.run(
                    "INSERT INTO envelope_keys (account, identity_key, public_key, created_at) VALUES (?, ?, ?, ?)",
                    [contact.bytes, Data(repeating: 5, count: 33), publicKey, Int64(7)])
                try $0.execute("PRAGMA user_version = 12")
            }
            database.close()
        }
        let database = try EncryptedDatabase(url: url, key: dbKey, migrations: Schema.migrations)
        defer { database.close() }
        #expect(try database.locked { try $0.scalar("PRAGMA user_version") } == .integer(Int64(Schema.latestVersion)))
        #expect(try database.locked { try $0.scalar("SELECT created_at FROM envelope_keys") } == .integer(7))
    }

    @Test("a v13 that fails half-way leaves the v12 database as it was, and the next start completes it")
    func failedMigrationIsRetried() throws {
        let environment = try TestEnvironment()
        try environment.layout.prepare()
        let url = environment.layout.databaseURL
        let dbKey = LocalKeyDerivation.databaseKey(dek: environment.dek)
        let v12 = Array(Schema.migrations.prefix(12))
        let contact = AccountId(uuid: UUID())
        do {
            let database = try EncryptedDatabase(url: url, key: dbKey, migrations: v12)
            try database.locked {
                try $0.run(
                    "INSERT INTO contacts (account, request_state, created_at) VALUES (?, ?, ?)",
                    [contact.bytes, "accepted", Int64(1_700_000_000_000)])
            }
            database.close()
        }
        // The step's own table goes in, then a statement fails: the whole step is rolled back.
        let broken = Migration(version: 13, statements: Schema.v13.statements + ["CREATE TABLE envelope_keys (x)"])
        do {
            _ = try EncryptedDatabase(url: url, key: dbKey, migrations: v12 + [broken])
            Issue.record("the broken step was applied")
        } catch {
            guard case .migrationFailed(let version, _) = error else { throw error }
            #expect(version == 13)
        }
        do {
            let database = try EncryptedDatabase(url: url, key: dbKey, migrations: v12)
            #expect(try database.locked { try $0.scalar("PRAGMA user_version") } == .integer(12))
            let table = try database.locked {
                try $0.queryOne("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'envelope_keys'")
            }
            #expect(table == nil)
            database.close()
        }
        let storage = try environment.open()
        defer { storage.close() }
        #expect(try storage.database.locked { try $0.scalar("PRAGMA user_version") } == .integer(Int64(Schema.latestVersion)))
        #expect(try storage.read { try $0.contacts.get(contact) } != nil)
        #expect(try pinnedRows(storage) == 0)
    }

    @Test("a pin survives a restart and is served only under the identity it was made for")
    func pinPersistence() throws {
        let environment = try TestEnvironment()
        var storage = try environment.open()
        let account = try TestAccount(storage: storage)
        let contact = AccountId(uuid: UUID())
        let identity = IdentityKeyPair.generate().identityKey
        _ = try account.store.saveIdentity(identity, for: contact.protocolAddress, context: NullContext())
        #expect(try account.store.envelopeKey(for: contact) == nil)
        #expect(try account.store.pinEnvelopeKey(publicKey, createdAt: 10, identity: identity, for: contact))
        storage.close()

        storage = try environment.open()
        let store = try #require(storage.protocolStore)
        let expected = StoredEnvelopeKey(identityKey: identity.serialize(), publicKey: publicKey, createdAt: 10)
        #expect(try store.envelopeKey(for: contact) == expected)
        // Older or equal records never replace it; a newer one does.
        #expect(try !store.pinEnvelopeKey(Data(count: 1216), createdAt: 9, identity: identity, for: contact))
        #expect(try !store.pinEnvelopeKey(Data(count: 1216), createdAt: 10, identity: identity, for: contact))
        #expect(try store.envelopeKey(for: contact) == expected)
        let newer = Data(repeating: 1, count: 1216)
        #expect(try store.pinEnvelopeKey(newer, createdAt: 11, identity: identity, for: contact))
        #expect(try store.envelopeKey(for: contact)?.publicKey == newer)

        // Another identity key for the contact: the pin is not used.
        let replaced = IdentityKeyPair.generate().identityKey
        _ = try store.saveIdentity(replaced, for: contact.protocolAddress, context: NullContext())
        #expect(try store.envelopeKey(for: contact) == nil)
        #expect(try pinnedRows(storage) == 1)
        try store.unpinEnvelopeKey(for: contact)
        #expect(try pinnedRows(storage) == 0)
    }

    @Test("forgetting a contact or deleting its protocol state removes its pin")
    func forgetRemovesPin() throws {
        let environment = try TestEnvironment()
        let storage = try environment.open()
        let account = try TestAccount(storage: storage)
        let forgotten = AccountId(uuid: UUID())
        let deleted = AccountId(uuid: UUID())
        let kept = AccountId(uuid: UUID())
        for contact in [forgotten, deleted, kept] {
            let identity = IdentityKeyPair.generate().identityKey
            _ = try account.store.saveIdentity(identity, for: contact.protocolAddress, context: NullContext())
            try account.store.pinEnvelopeKey(publicKey, createdAt: 1, identity: identity, for: contact)
        }
        try storage.write { tx in
            try tx.contacts.create(forgotten, state: .accepted)
            try tx.contacts.forget(forgotten)
        }
        try account.store.deleteContact(deleted)
        #expect(try account.store.envelopeKey(for: forgotten) == nil)
        #expect(try account.store.envelopeKey(for: deleted) == nil)
        #expect(try account.store.envelopeKey(for: kept) != nil)
        #expect(try pinnedRows(storage) == 1)
    }

    @Test("a pin during a staged receive commits alone and leaves the staged ratchet state staged")
    func pinDuringStagedReceive() async throws {
        let environment = try TestEnvironment()
        let storage = try environment.open()
        let account = try TestAccount(storage: storage)
        let store = try #require(storage.protocolStore)
        let bob = Party(account: account.accountId, store: store)
        let alice = Party.inMemory()
        try alice.cipher.processBundle(try bob.bundle())
        let envelope = try alice.seal(.text("önce"), to: bob)
        let aliceIdentity = alice.identity.identityKey

        try await store.withStagedInboundWrites {
            #expect(try bob.receive(envelope).content.textBody == "önce")
            #expect(store.hasStagedWrites)
            #expect(try store.pinEnvelopeKey(publicKey, createdAt: 5, identity: aliceIdentity, for: alice.account))
            try store.unpinEnvelopeKey(for: AccountId(uuid: UUID()))
            // The staged identity is the one the pin was made under.
            #expect(try store.envelopeKey(for: alice.account)?.publicKey == publicKey)
            #expect(store.hasStagedWrites, "the detached writes took no staged state along")
            #expect(try store.discardStagedInboundWrites(), "nothing outside the scope saw the staged state")
        }
        #expect(!store.hasStagedWrites)
        // The message was not stored: no session, no identity, so the pin is not served yet.
        #expect(try store.loadSession(for: alice.account.protocolAddress, context: NullContext()) == nil)
        #expect(try store.envelopeKey(for: alice.account) == nil)
        #expect(try pinnedRows(storage) == 1)

        // The relay redelivers: it decrypts again, and once committed the pin is served.
        #expect(try bob.receive(envelope).content.textBody == "önce")
        #expect(try store.envelopeKey(for: alice.account)?.publicKey == publicKey)
    }

    @Test("the account's envelope seed is stored, and an account stored without one still loads")
    func accountSeed() throws {
        let environment = try TestEnvironment()
        let storage = try environment.open()
        let test = try TestAccount(storage: storage)
        var account = try #require(try storage.read { try $0.account.load() })
        #expect(account.envelopeSeed == nil)
        let seed = EnvelopeSeed.generate()
        account.envelopeSeed = seed
        try storage.accountSaver(account)
        storage.close()

        let reopened = try environment.open()
        let loaded = try #require(try reopened.read { try $0.account.load() })
        #expect(loaded.accountId == test.accountId)
        #expect(loaded.envelopeSeed == seed)
        // An account written by an older build has no such field.
        let encoded = try JSONEncoder().encode(loaded)
        var json = try #require(try JSONSerialization.jsonObject(with: encoded) as? [String: Any])
        json["envelopeSeed"] = nil
        let older = try JSONSerialization.data(withJSONObject: json)
        try reopened.database.write { try $0.run("UPDATE local_account SET account = ? WHERE id = 1", [older]) }
        let decoded = try #require(try reopened.read { try $0.account.load() })
        #expect(decoded.envelopeSeed == nil)
        #expect(decoded.authToken == loaded.authToken)
    }

    @Test("a backup with a 31-byte envelope seed is refused before anything is created")
    func malformedBackupSeed() async throws {
        let oldEnvironment = try TestEnvironment()
        let oldStorage = try oldEnvironment.open()
        let old = try TestAccount(storage: oldStorage)
        let account = try #require(try oldStorage.read { try $0.account.load() })
        let messenger = Messenger(account: account, store: old.store, relay: RestoreRelayStub.relay())
        var backup = try await messenger.makeBackup(displayName: "Ben", contacts: [])
        #expect(backup.envelopeKeySeed.isEmpty)
        backup.envelopeKeySeed = Data(count: 31)

        let newEnvironment = try TestEnvironment()
        let newStorage = try newEnvironment.open()
        await #expect(throws: MessengerError.invalidBackup) {
            _ = try await AccountBackupService.restore(backup, storage: newStorage, relay: RestoreRelayStub.relay())
        }
        #expect(newStorage.protocolStore == nil)
        #expect(try newStorage.read { try $0.account.load() } == nil)
    }
}
