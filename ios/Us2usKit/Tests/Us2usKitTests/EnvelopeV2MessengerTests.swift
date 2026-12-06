import Foundation
import LibSignalClient
import Testing

@testable import Us2usKit

/// Sealed envelope v2 end to end (PROTOCOL.md §6.5): negotiation, older apps, restores.
@Suite("Sealed envelope v2 between messengers")
struct EnvelopeV2MessengerTests {
    let relay = FakeRelay()
    let kem = FakeEnvelopeKem()

    private var pq: Messenger.Configuration {
        var configuration = Messenger.Configuration()
        configuration.envelopeKem = kem
        return configuration
    }

    private var legacy: Messenger.Configuration { Messenger.Configuration() }

    /// `now`: the phone's clock, e.g. ahead of the others' (its seed and record are dated by it).
    private func register(
        _ name: String, _ configuration: Messenger.Configuration, store: InMemoryProtocolStore? = nil,
        now: Date = Date()
    ) async throws -> Messenger {
        let store = store ?? Self.newStore()
        return try await Messenger.register(
            username: try NormalizedUsername(name), store: store, relay: relay.makeClient(),
            configuration: configuration, now: now)
    }

    private static func newStore() -> InMemoryProtocolStore {
        InMemoryProtocolStore(identity: .generate(), registrationId: LocalIdentity.generateRegistrationId())
    }

    private func restore(
        _ backup: BRPAccountBackup, _ configuration: Messenger.Configuration
    ) async throws
        -> Messenger
    {
        try await Messenger.restore(
            from: backup, relay: relay.makeClient(),
            makeStore: { InMemoryProtocolStore(identity: $0, registrationId: $1) }, configuration: configuration)
    }

    /// One text each way, each read by the other side.
    private func exchange(_ alice: Messenger, _ bob: Messenger, _ text: String) async throws {
        try await alice.send(.text("\(text) a"), to: await bob.account.accountId, authorization: .proofOfWork)
        #expect(try await bob.receiveAll().map(\.content.textBody) == ["\(text) a"])
        try await bob.send(.text("\(text) b"), to: await alice.account.accountId, authorization: .proofOfWork)
        #expect(try await alice.receiveAll().map(\.content.textBody) == ["\(text) b"])
    }

    @Test("two current apps talk in envelope v2 both ways")
    func currentApps() async throws {
        let alice = try await register("alice_01", pq)
        let bob = try await register("bob_02", pq)
        let aliceId = await alice.account.accountId
        let bobId = await bob.account.accountId
        #expect(relay.envelopeKey(bobId) != nil, "published at registration")
        try await exchange(alice, bob, "pq")
        try await exchange(alice, bob, "again")
        #expect(Set(relay.envelopeVersions(to: bobId)) == [2])
        #expect(Set(relay.envelopeVersions(to: aliceId)) == [2])
        #expect(try bob.store.envelopeKey(for: aliceId) != nil)
    }

    @Test("an app without a KEM is sent v1 and read")
    func legacyApp() async throws {
        let alice = try await register("alice_01", pq)
        let bot = try await register("bot_03", legacy)
        let aliceId = await alice.account.accountId
        let botId = await bot.account.accountId
        #expect(relay.envelopeKey(botId) == nil)
        #expect(await bot.account.envelopeSeed == nil)
        try await exchange(alice, bot, "v1")
        try await exchange(alice, bot, "still")
        #expect(Set(relay.envelopeVersions(to: botId)) == [1])
        #expect(Set(relay.envelopeVersions(to: aliceId)) == [1])
    }

    @Test("a record the relay forged is never used")
    func forgedByRelay() async throws {
        let alice = try await register("alice_01", pq)
        let bot = try await register("bot_03", legacy)
        let botId = await bot.account.accountId
        let forged = try EnvelopeKeyRecord.create(
            seed: .generate(), account: botId, identity: .generate(), kem: kem)
        relay.serveEnvelopeKey(forged.entity, for: botId)
        try await exchange(alice, bot, "forged")
        #expect(Set(relay.envelopeVersions(to: botId)) == [1])
        #expect(try alice.store.envelopeKey(for: botId) == nil)
    }

    @Test("an older relay without envelope keys still leads to v2 through the messages")
    func olderRelay() async throws {
        relay.disableEnvelopeKeys()
        let alice = try await register("alice_01", pq)
        let bob = try await register("bob_02", pq)
        let aliceId = await alice.account.accountId
        let bobId = await bob.account.accountId
        #expect(await alice.envelopeKeyPublished, "a 404 counts as done for this process")
        try await exchange(alice, bob, "in-band")
        try await exchange(alice, bob, "then")
        let toBob = relay.envelopeVersions(to: bobId)
        #expect(toBob.first == 1, "nothing was pinned before the first message")
        #expect(toBob.last == 2)
        #expect(Set(relay.envelopeVersions(to: aliceId)) == [2], "bob learned alice's key from her first message")
    }

    @Test("restoring into an app without a KEM moves contacts back to v1 without losing messages")
    func restoreIntoLegacyApp() async throws {
        let alice = try await register("alice_01", pq)
        let bob = try await register("bob_02", pq)
        let aliceId = await alice.account.accountId
        let bobId = await bob.account.accountId
        try await exchange(alice, bob, "before")
        #expect(relay.envelopeVersions(to: bobId).last == 2)
        var contact = BRPBackupContact()
        contact.accountID = aliceId.bytes
        contact.username = "alice_01"
        let backup = try await bob.makeBackup(displayName: "Bob", contacts: [contact])

        let restored = try await restore(backup, legacy)
        #expect(relay.envelopeKey(bobId) == nil, "the key replacement cleared the record")
        #expect(await restored.account.envelopeSeed != nil, "kept for a later restore into a current app")
        // The restored app's profile comes as a PreKey message without a record.
        let unreached = try await restored.announceProfile(
            .profileUpdate(displayName: "Bob", username: try NormalizedUsername("bob_02"), presenceSharing: false),
            to: [(aliceId, nil)])
        #expect(unreached.isEmpty)
        #expect(try await alice.receiveAll().count == 1)
        #expect(try alice.store.envelopeKey(for: bobId) == nil)
        try await alice.send(.text("after"), to: bobId, authorization: .proofOfWork)
        #expect(try await restored.receiveAll().map(\.content.textBody) == ["after"])
        #expect(relay.envelopeVersions(to: bobId).last == 1)
    }

    @Test("a backup carries the envelope key, and an older backup gets a new one")
    func backupCarriesSeed() async throws {
        let alice = try await register("alice_01", pq)
        let aliceId = await alice.account.accountId
        let seed = try #require(await alice.account.envelopeSeed)
        let backup = try await alice.makeBackup(displayName: "Alice", contacts: [])
        #expect(backup.envelopeKeySeed == seed.seedBytes)
        let file = try AccountBackupFile.export(
            backup, password: "yedek parolam 7", salt: .pattern(16), iterations: 1000, nonce: .pattern(12))
        let imported = try AccountBackupFile.import(file, password: "yedek parolam 7")
        #expect(imported.envelopeKeySeed == seed.seedBytes)

        let restored = try await restore(imported, pq)
        let restoredSeed = try #require(await restored.account.envelopeSeed)
        #expect(restoredSeed.seedBytes == seed.seedBytes)
        #expect(restoredSeed.createdAt >= seed.createdAt)
        let publicKey = try kem.publicKey(seed: seed.seedBytes)
        #expect(relay.envelopeKey(aliceId)?.publicKey == publicKey)

        let bot = try await register("bot_03", legacy)
        let botId = await bot.account.accountId
        let older = try await bot.makeBackup(displayName: "Bot", contacts: [])
        #expect(older.envelopeKeySeed.isEmpty)
        let upgraded = try await restore(older, pq)
        #expect(await upgraded.account.envelopeSeed != nil)
        #expect(relay.envelopeKey(botId) != nil)
    }

    @Test("a malformed envelope key seed makes the backup invalid before anything changes")
    func malformedSeed() async throws {
        let alice = try await register("alice_01", pq)
        let aliceId = await alice.account.accountId
        let served = relay.envelopeKey(aliceId)
        var backup = try await alice.makeBackup(displayName: "Alice", contacts: [])
        for length in [1, 31, 33] {
            backup.envelopeKeySeed = Data(count: length)
            #expect(throws: MessengerError.invalidBackup) { try Messenger.validate(backup) }
            await #expect(throws: MessengerError.invalidBackup) { _ = try await restore(backup, pq) }
            let file = try AccountBackupFile.export(
                backup, password: "yedek parolam 7", salt: .pattern(16), iterations: 1000, nonce: .pattern(12))
            #expect(throws: AccountBackupError.self) { try AccountBackupFile.import(file, password: "yedek parolam 7") }
        }
        #expect(relay.envelopeKey(aliceId) == served, "nothing changed on the relay")
        #expect(relay.tokenRotations.isEmpty)
    }

    @Test("an existing account gets its seed stored before it is used")
    func existingAccount() async throws {
        let store = Self.newStore()
        let old = try await register("alice_01", legacy, store: store)
        let account = await old.account
        #expect(account.envelopeSeed == nil)

        struct DiskFull: Error {}
        let refused = Messenger(
            account: account, store: store, relay: relay.makeClient(), configuration: pq,
            saveAccount: { _ in throw DiskFull() })
        #expect(await refused.account.envelopeSeed == nil, "a seed that could not be stored is not used")
        #expect(refused.envelopeKeys.ownRecord == nil)
        try await refused.performMaintenance()
        #expect(relay.envelopeKey(account.accountId) == nil)

        let saved = Locked<[LocalAccount]>([])
        let upgraded = Messenger(
            account: account, store: store, relay: relay.makeClient(), configuration: pq,
            saveAccount: { account in saved.withLock { $0.append(account) } })
        let stored = saved.withLock { $0 }
        #expect(stored.count == 1)
        let seed = try #require(stored.first?.envelopeSeed)
        #expect(await upgraded.account.envelopeSeed == seed)
        try await upgraded.performMaintenance()
        let record = try #require(relay.envelopeKey(account.accountId))
        let publicKey = try kem.publicKey(seed: seed.seedBytes)
        #expect(record.publicKey == publicKey)

        // The stored account decodes in a build without the field, and back.
        let encoded = try JSONEncoder().encode(stored[0])
        #expect(try JSONDecoder().decode(LocalAccount.self, from: encoded).envelopeSeed == seed)
        var older = try #require(try JSONSerialization.jsonObject(with: encoded) as? [String: Any])
        older["envelopeSeed"] = nil
        let decoded = try JSONDecoder().decode(LocalAccount.self, from: JSONSerialization.data(withJSONObject: older))
        #expect(decoded.envelopeSeed == nil)
        #expect(decoded.accountId == account.accountId)
    }

    // MARK: Dating a restored key (§6.5)

    private static let password = "yedek parolam 7"

    /// `messenger`'s backup as an app from before envelope v2 would have
    /// written it: field 13 cleared, encrypted and read back.
    private func seedlessBackup(_ messenger: Messenger) async throws -> BRPAccountBackup {
        var backup = try await messenger.makeBackup(displayName: "Alice", contacts: [])
        backup.envelopeKeySeed = Data()
        let file = try AccountBackupFile.export(
            backup, password: Self.password, salt: .pattern(16), iterations: 1000, nonce: .pattern(12))
        return try AccountBackupFile.import(file, password: Self.password)
    }

    @Test("a restore's new key supersedes the old phone's even when that clock ran ahead")
    func restoreSupersedesClockAhead() async throws {
        let alice = try await register("alice_01", pq, now: Date().addingTimeInterval(2 * 3600))
        let bob = try await register("bob_02", pq)
        let aliceId = await alice.account.accountId
        let bobId = await bob.account.accountId
        try await exchange(bob, alice, "before")
        let old = try #require(relay.envelopeKey(aliceId)).createdAt
        #expect(old > Date().addingTimeInterval(3600).millisecondsSince1970, "dated by a clock two hours ahead")
        #expect(relay.envelopeVersions(to: aliceId).last == 2)
        let backup = try await seedlessBackup(alice)

        let restored = try await restore(backup, pq)
        #expect(await restored.account.envelopeSeed?.createdAt == old + 1, "dated after the record the relay held")
        #expect(relay.envelopeKey(aliceId)?.createdAt == old + 1)
        let unreached = try await restored.announceProfile(
            .profileUpdate(displayName: "Alice", username: try NormalizedUsername("alice_01"), presenceSharing: false),
            to: [(bobId, nil)])
        #expect(unreached.isEmpty)
        #expect(try await bob.receiveAll().count == 1)
        try await bob.send(.text("after"), to: aliceId, authorization: .proofOfWork)
        #expect(try await restored.receiveAll().map(\.content.textBody) == ["after"])
        #expect(relay.envelopeVersions(to: aliceId).last == 2, "bob pinned the new key")
    }

    @Test("while the relay's record cannot be read, the key replacement waits for it")
    func settleWaitsForTheRelay() async throws {
        let alice = try await register("alice_01", pq, now: Date().addingTimeInterval(2 * 3600))
        let aliceId = await alice.account.accountId
        let old = try #require(relay.envelopeKey(aliceId)).createdAt
        let backup = try await seedlessBackup(alice)
        relay.failNext("GET", "/v1/accounts/\(aliceId.string)/identity")
        let restored = try await restore(backup, pq)
        #expect(
            await restored.account.pendingSetup.contains(.replacePreKeys), "not replaced, so the record is still there")
        #expect(relay.envelopeKey(aliceId)?.createdAt == old)
        try await restored.performMaintenance()
        #expect(await restored.account.pendingSetup.contains(.replacePreKeys) == false)
        #expect(await restored.account.envelopeSeed?.createdAt == old + 1)
        #expect(relay.envelopeKey(aliceId)?.createdAt == old + 1)
    }

    @Test("without a record to supersede, a restored key is dated at the restore")
    func nothingToSupersede() async throws {
        let alice = try await register("alice_01", pq)
        let aliceId = await alice.account.accountId
        // An old phone two days ahead published this; no contact's clock accepted it.
        let far = try EnvelopeKeyRecord.create(
            seed: .generate(now: Date().addingTimeInterval(2 * 86_400)), account: aliceId,
            identity: try alice.store.identityKeyPair(context: NullContext()), kem: kem)
        relay.serveEnvelopeKey(far.entity, for: aliceId)
        var current = alice
        for older in [false, true] {
            // The second restore starts from the first one's backup: the first rotated the token.
            if older { relay.disableEnvelopeKeys() }
            let before = Date().millisecondsSince1970
            current = try await restore(try await seedlessBackup(current), pq)
            let createdAt = try #require(await current.account.envelopeSeed?.createdAt)
            #expect(
                (before...Date().millisecondsSince1970).contains(createdAt),
                Comment(rawValue: older ? "an older relay" : "a record dated too far ahead"))
        }
    }
}
