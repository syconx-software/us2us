// us2us — AGPL-3.0-only

import Foundation
import LibSignalClient
import Testing
import Us2usKit

@testable import Us2usStorage

/// Notifications (PROTOCOL.md §4.8): what a contact said in
/// `ProfileUpdate.notify` is kept with its profile (schema v14, the same
/// step as Android's v14) and travels in a backup.
@Suite("Notifications in storage (§4.8)")
struct NotificationStorageTests {
    @Test("v14 adds the column to a v13 database: nobody asked yet, and everything else stays")
    func migrationFromV13() throws {
        let environment = try TestEnvironment()
        try environment.layout.prepare()
        let dbKey = LocalKeyDerivation.databaseKey(dek: environment.dek)
        let contact = AccountId(uuid: UUID())
        do {
            let v13 = try EncryptedDatabase(
                url: environment.layout.databaseURL, key: dbKey, migrations: Array(Schema.migrations.prefix(13)))
            #expect(try v13.locked { try $0.scalar("PRAGMA user_version") } == .integer(13))
            _ = try PersistentProtocolStore.create(database: v13, identity: .generate(), registrationId: 5)
            try v13.locked {
                try $0.run(
                    """
                    INSERT INTO contacts (account, request_state, display_name, presence_sharing, created_at)
                    VALUES (?, ?, ?, ?, ?)
                    """, [contact.bytes, "accepted", "Deniz", true, Int64(1_700_000_000_000)])
            }
            v13.close()
        }
        let storage = try environment.open()
        #expect(try storage.database.locked { try $0.scalar("PRAGMA user_version") } == .integer(14))
        let stored = try #require(try storage.read { try $0.contacts.get(contact) })
        #expect(!stored.profile.notify)
        #expect(stored.profile.displayName == "Deniz")
        #expect(stored.profile.presenceSharing)
    }

    @Test("a profile update turns it on and off; an older update and a strip to a block do not keep it")
    func profileUpdates() throws {
        let env = try TestEnvironment()
        let storage = try env.open()
        let contact = AccountId(uuid: UUID())
        var asking = BRPProfileUpdate()
        asking.username = "deniz_k"
        asking.notify = true
        asking.updatedAt = 200
        try storage.write { tx throws in
            try tx.contacts.create(contact, state: .accepted)
            #expect(try tx.contacts.get(contact)?.profile.notify == false)
            #expect(try tx.contacts.applyProfileUpdate(asking, from: contact).notify)
        }
        #expect(try storage.read { try $0.contacts.get(contact) }?.profile.notify == true)

        // An update that is older than the stored profile changes nothing.
        var stale = BRPProfileUpdate()
        stale.username = "deniz_k"
        stale.updatedAt = 100
        try storage.write { _ = try $0.contacts.applyProfileUpdate(stale, from: contact) }
        #expect(try storage.read { try $0.contacts.get(contact) }?.profile.notify == true)

        // Every update is complete: one without the field turns it off (also an older app's).
        var quiet = BRPProfileUpdate()
        quiet.username = "deniz_k"
        quiet.updatedAt = 300
        try storage.write { _ = try $0.contacts.applyProfileUpdate(quiet, from: contact) }
        #expect(try storage.read { try $0.contacts.get(contact) }?.profile.notify == false)

        asking.updatedAt = 400
        try storage.write { tx throws in
            _ = try tx.contacts.applyProfileUpdate(asking, from: contact)
            try tx.contacts.block(contact)
            try tx.contacts.stripToBlock(contact)
        }
        #expect(try storage.read { try $0.contacts.get(contact) }?.profile.notify == false)
    }

    @Test("a backup carries what each contact asked for, and a restore brings it back")
    func backupRoundTrip() throws {
        let env = try TestEnvironment()
        let storage = try env.open()
        let asking = AccountId(uuid: UUID())
        let quiet = AccountId(uuid: UUID())
        try storage.write { tx throws in
            for contact in [asking, quiet] {
                try tx.contacts.create(contact, state: .accepted)
                try tx.contacts.setTheirAccessKey(Data(repeating: 3, count: 16), for: contact)
            }
            try tx.contacts.setProfile(ContactProfile(displayName: "Deniz", notify: true), for: asking)
            try tx.contacts.setProfile(ContactProfile(displayName: "Ada"), for: quiet)
        }
        let entries = try storage.read { try AccountBackupService.backupContacts($0) }
        #expect(entries.first { $0.accountID == asking.bytes }?.notify == true)
        #expect(entries.first { $0.accountID == quiet.bytes }?.notify == false)

        var backup = BRPAccountBackup()
        backup.accessKey = Data(repeating: 9, count: 16)
        backup.contacts = entries
        // A backup written before the field existed restores as "did not ask".
        var legacy = BRPBackupContact()
        let old = AccountId(uuid: UUID())
        legacy.accountID = old.bytes
        backup.contacts.append(try BRPBackupContact(serializedBytes: legacy.serializedData()))

        let restored = try TestEnvironment().open()
        try restored.write { try AccountBackupService.restoreContacts(backup, $0) }
        #expect(try restored.read { try $0.contacts.get(asking) }?.profile.notify == true)
        #expect(try restored.read { try $0.contacts.get(quiet) }?.profile.notify == false)
        #expect(try restored.read { try $0.contacts.get(old) }?.profile.notify == false)
    }
}
