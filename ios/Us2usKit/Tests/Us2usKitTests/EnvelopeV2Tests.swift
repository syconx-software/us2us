import Foundation
import LibSignalClient
import Testing

@testable import Us2usKit

/// Sealed envelope v2 (PROTOCOL.md §6.5): format, envelope key records and the v1/v2 choice.
@Suite("Sealed envelope v2")
struct EnvelopeV2Tests {
    let now = Date()
    let kem = FakeEnvelopeKem()
    let recipient = IdentityKeyPair.generate()
    let recipientId = AccountId(uuid: UUID())
    let sender = AccountId(uuid: UUID())
    let seed: EnvelopeSeed
    let opener: EnvelopeOpener
    let publicKey: Data

    // Two parties with sessions and envelope keys.
    let alice = TestParty()
    let bob = TestParty()
    let aliceKeys: EnvelopeKeys
    let bobSeed: EnvelopeSeed
    let bobKeys: EnvelopeKeys
    let bobRecord: EnvelopeKeyRecord

    init() throws {
        seed = EnvelopeSeed.generate(now: now)
        opener = EnvelopeOpener(kem: kem, seed: seed, accountId: recipientId)
        publicKey = try kem.publicKey(seed: seed.seedBytes)
        aliceKeys = EnvelopeKeys(
            accountId: alice.account, store: alice.store, kem: kem, seed: EnvelopeSeed.generate(now: now),
            identity: alice.identity)
        bobSeed = EnvelopeSeed.generate(now: now)
        bobKeys = EnvelopeKeys(
            accountId: bob.account, store: bob.store, kem: kem, seed: bobSeed, identity: bob.identity)
        guard let record = bobKeys.ownRecord else { throw FakeEnvelopeKem.Failure.invalid("no record") }
        bobRecord = record
    }

    private func content(type: UInt32 = 3) -> BRPSealedContent {
        var sealed = BRPSealedContent()
        sealed.senderAccountID = sender.bytes
        sealed.senderDeviceID = 1
        sealed.type = type
        sealed.ciphertext = Data((0..<40).map { UInt8($0) })
        return sealed
    }

    private var bobIdentity: IdentityKey { bob.identity.identityKey }

    private func withSessionToBob() throws {
        try alice.cipher.processBundle(try bob.bundle())
    }

    private func pinned(_ store: InMemoryProtocolStore, _ account: AccountId) throws -> Data? {
        try store.envelopeKey(for: account)?.publicKey
    }

    /// Bob's `record` arriving in a verified session message to alice.
    private func aliceReceives(_ record: EnvelopeKeyRecord?) {
        var sealed = content(type: 2)
        sealed.senderEnvelopeKey = record?.proto ?? BRPEnvelopeKey()
        aliceKeys.learnFromMessage(
            from: bob.account, identityKey: bobIdentity, sealed: sealed, content: .text("x"), preKeyMessage: false)
    }

    private func record(_ seed: EnvelopeSeed?, identity: IdentityKeyPair? = nil) throws -> EnvelopeKeyRecord {
        try EnvelopeKeyRecord.create(
            seed: try #require(seed), account: bob.account, identity: identity ?? bob.identity, kem: kem)
    }

    // MARK: Envelope format

    @Test("v2 round-trips and is v1 plus 1087 bytes")
    func roundTrip() throws {
        let v2 = try SealedEnvelope.sealV2(content(), to: recipientId, envelopeKey: publicKey, kem: kem)
        #expect(v2.first == 0x02)
        let plaintext = try content().serializedBytes() as Data
        #expect(v2.count == 1 + EnvelopeKemSize.enc + plaintext.count + EnvelopeKemSize.tag)
        #expect(try SealedEnvelope.open(v2, with: recipient, opener: opener) == content())
        // libsignal's v1 encapsulation is a 33-byte serialized key.
        let v1 = try SealedEnvelope.seal(content(), to: recipient.identityKey)
        #expect(v2.count - v1.count == 1087)
    }

    @Test("v1 still opens when an envelope key exists")
    func v1StillOpens() throws {
        let v1 = try SealedEnvelope.seal(content(), to: recipient.identityKey)
        #expect(try SealedEnvelope.open(v1, with: recipient, opener: opener) == content())
        #expect(try SealedEnvelope.open(v1, with: recipient) == content())
    }

    @Test("v2 is dropped without an envelope key, for another account or another key")
    func v2NeedsTheRightOpener() throws {
        let v2 = try SealedEnvelope.sealV2(content(), to: recipientId, envelopeKey: publicKey, kem: kem)
        #expect(throws: SealedEnvelopeError.unsupportedVersion) { try SealedEnvelope.open(v2, with: recipient) }
        let otherAccount = EnvelopeOpener(kem: kem, seed: seed, accountId: AccountId(uuid: UUID()))
        #expect(throws: SealedEnvelopeError.self) { try SealedEnvelope.open(v2, with: recipient, opener: otherAccount) }
        let otherSeed = EnvelopeOpener(kem: kem, seed: .generate(now: now), accountId: recipientId)
        #expect(throws: SealedEnvelopeError.self) { try SealedEnvelope.open(v2, with: recipient, opener: otherSeed) }
    }

    @Test("a changed version, encapsulation or ciphertext byte, or a truncated envelope, is dropped")
    func tampering() throws {
        let v2 = try SealedEnvelope.sealV2(content(), to: recipientId, envelopeKey: publicKey, kem: kem)
        for index in [0, 1, 500, EnvelopeKemSize.enc, EnvelopeKemSize.enc + 1, v2.count - 1] {
            #expect(throws: SealedEnvelopeError.self, "byte \(index)") {
                try SealedEnvelope.open(v2.flippingBit(at: index), with: recipient, opener: opener)
            }
        }
        for truncated in [v2.prefix(SealedEnvelope.minV2Bytes - 1), v2.prefix(v2.count - 1), Data([0x02])] {
            #expect(throws: SealedEnvelopeError.self) {
                try SealedEnvelope.open(Data(truncated), with: recipient, opener: opener)
            }
        }
        #expect(throws: SealedEnvelopeError.unsupportedVersion) {
            try SealedEnvelope.open(Data([0x03]) + v2.dropFirst(), with: recipient, opener: opener)
        }
    }

    // MARK: Records

    @Test("a record verifies only for its account, identity, key and time")
    func recordVerification() throws {
        let identity = IdentityKeyPair.generate()
        let record = try EnvelopeKeyRecord.create(seed: seed, account: sender, identity: identity, kem: kem)
        let key = identity.identityKey
        #expect(record.createdAt == seed.createdAt)
        #expect(record.verify(account: sender, identityKey: key, kem: kem, now: now))
        #expect(record.verify(account: sender, identityKey: key, kem: nil, now: now))
        #expect(!record.verify(account: AccountId(uuid: UUID()), identityKey: key, kem: kem, now: now))
        let stranger = IdentityKeyPair.generate().identityKey
        #expect(!record.verify(account: sender, identityKey: stranger, kem: kem, now: now))
        let otherTime = EnvelopeKeyRecord(
            publicKey: record.publicKey, createdAt: record.createdAt + 1, signature: record.signature)
        #expect(!otherTime.verify(account: sender, identityKey: key, kem: kem, now: now))
        let otherKey = EnvelopeKeyRecord(
            publicKey: record.publicKey.flippingBit(at: 7), createdAt: record.createdAt, signature: record.signature)
        #expect(!otherKey.verify(account: sender, identityKey: key, kem: kem, now: now))
        let badSignature = EnvelopeKeyRecord(
            publicKey: record.publicKey, createdAt: record.createdAt, signature: record.signature.flippingBit(at: 5))
        #expect(!badSignature.verify(account: sender, identityKey: key, kem: kem, now: now))
        // Up to a day ahead of the verifier's clock, not more.
        #expect(record.verify(account: sender, identityKey: key, kem: kem, now: now.addingTimeInterval(-86_399)))
        #expect(!record.verify(account: sender, identityKey: key, kem: kem, now: now.addingTimeInterval(-86_400.002)))
        kem.refuse(record.publicKey)
        #expect(!record.verify(account: sender, identityKey: key, kem: kem, now: now), "malformed X-Wing key")
    }

    @Test("malformed records are not even parsed, and malformed relay JSON means no record")
    func malformedRecords() throws {
        let record = try EnvelopeKeyRecord.create(seed: seed, account: sender, identity: .generate(), kem: kem)
        #expect(EnvelopeKeyRecord(proto: record.proto) == record)
        #expect(EnvelopeKeyRecord(entity: record.entity) == record)
        var shortKey = record.proto
        shortKey.publicKey = Data(count: 1215)
        var shortSignature = record.proto
        shortSignature.signature = Data(count: 63)
        var noTime = record.proto
        noTime.createdAt = 0
        var tooLate = record.proto
        tooLate.createdAt = EnvelopeKeyRecord.maxCreatedAt + 1
        for proto in [shortKey, shortSignature, noTime, tooLate, BRPEnvelopeKey()] {
            #expect(EnvelopeKeyRecord(proto: proto) == nil)
        }
        let tiny = EnvelopeKeyEntity(publicKey: Data(count: 3), createdAt: 1, signature: Data())
        #expect(EnvelopeKeyRecord(entity: tiny) == nil)
        #expect(EnvelopeKeyRecord(entity: nil) == nil)

        // A relay answer whose envelopeKey is malformed still parses, without a record.
        let bundle = try bob.bundle()
        let encoded = try JSONEncoder.relay.encode(bundle)
        var json = try #require(try JSONSerialization.jsonObject(with: encoded) as? [String: Any])
        let malformedValues: [Any] = [
            "x", ["publicKey": "+/=", "createdAt": 1, "signature": "AA"], ["createdAt": -1], 5, NSNull(),
        ]
        for malformed in malformedValues {
            json["envelopeKey"] = malformed
            let parsed = try JSONDecoder.relay.decode(
                PreKeyBundleResponse.self, from: JSONSerialization.data(withJSONObject: json))
            #expect(parsed == bundle)
            #expect(parsed.envelopeKey == nil)
            let identity = try JSONDecoder.relay.decode(
                IdentityResponse.self,
                from: JSONSerialization.data(withJSONObject: [
                    "accountId": bob.account.string, "identityKey": json["identityKey"]!, "envelopeKey": malformed,
                ]))
            #expect(identity.envelopeKey == nil)
        }
        json["envelopeKey"] = [
            "publicKey": record.publicKey.base64URLEncodedString(), "createdAt": record.createdAt,
            "signature": record.signature.base64URLEncodedString(),
        ]
        let served = try JSONDecoder.relay.decode(
            PreKeyBundleResponse.self, from: JSONSerialization.data(withJSONObject: json))
        #expect(served.envelopeKey == record.entity)
    }

    @Test("seeds never print, compare by value and keep their shape when stored")
    func seeds() throws {
        let hex = seed.seedBytes.map { String(format: "%02x", $0) }.joined()
        #expect(String(describing: seed) == "EnvelopeSeed(redacted)")
        #expect(String(reflecting: seed) == "EnvelopeSeed(redacted)")
        var dumped = ""
        dump(seed, to: &dumped)
        #expect(!dumped.lowercased().contains(hex.prefix(16)))
        #expect(!dumped.contains("bytes"))
        #expect(EnvelopeSeed(bytes: seed.seedBytes, createdAt: seed.createdAt) == seed)
        #expect(EnvelopeSeed(bytes: seed.seedBytes, createdAt: seed.createdAt + 1) != seed)
        #expect(EnvelopeSeed(bytes: Data(count: 31), createdAt: 1) == nil)
        #expect(EnvelopeSeed(bytes: seed.seedBytes, createdAt: 0) == nil)
        let stored = try JSONEncoder().encode(seed)
        #expect(try JSONDecoder().decode(EnvelopeSeed.self, from: stored) == seed)
        let short = try JSONSerialization.data(
            withJSONObject: ["seed": Data(count: 31).base64EncodedString(), "createdAt": 1])
        #expect(throws: DecodingError.self) { try JSONDecoder().decode(EnvelopeSeed.self, from: short) }
    }

    // MARK: Choosing v1 or v2, learning and forgetting keys

    @Test("v1 without a pinned key, v2 once one is pinned")
    func choice() throws {
        try withSessionToBob()
        #expect(try aliceKeys.seal(content(), to: bob.account, identityKey: bobIdentity, ephemeral: false).first == 1)
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        let v2 = try aliceKeys.seal(content(), to: bob.account, identityKey: bobIdentity, ephemeral: false)
        #expect(v2.first == 2)
        #expect(try SealedEnvelope.open(v2, with: bob.identity, opener: bobKeys.opener) == content())
    }

    @Test("a client without a KEM never pins, seals, announces or opens v2")
    func noKem() throws {
        try withSessionToBob()
        let legacy = EnvelopeKeys(
            accountId: alice.account, store: alice.store, kem: nil, seed: .generate(now: now), identity: alice.identity)
        #expect(legacy.ownRecord == nil)
        #expect(legacy.opener == nil)
        legacy.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        var sealed = content()
        sealed.senderEnvelopeKey = bobRecord.proto
        legacy.learnFromMessage(
            from: bob.account, identityKey: bobIdentity, sealed: sealed, content: .text("x"), preKeyMessage: true)
        #expect(try pinned(alice.store, bob.account) == nil)
        #expect(try legacy.seal(content(), to: bob.account, identityKey: bobIdentity, ephemeral: false).first == 1)
        #expect(legacy.recordFor(bob.account, type: 3, ephemeral: false) == nil)
    }

    @Test("a forged record from the relay changes nothing, inside the sender's own message it unpins")
    func forgedRecord() throws {
        try withSessionToBob()
        let forged = try record(.generate(now: now.addingTimeInterval(5)), identity: .generate())
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: forged.entity)
        #expect(try pinned(alice.store, bob.account) == nil)
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: forged.entity)
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: nil)
        // A record served under another identity than the stored one changes nothing either.
        let other = IdentityKeyPair.generate()
        let elsewhere = try EnvelopeKeyRecord.create(
            seed: .generate(now: now.addingTimeInterval(2)), account: bob.account, identity: other, kem: kem)
        aliceKeys.learnFromRelay(bob.account, identityKey: other.identityKey, entity: elsewhere.entity)
        #expect(try pinned(alice.store, bob.account) == bobRecord.publicKey, "absent or forged: no downgrade")
        aliceReceives(forged)
        #expect(try pinned(alice.store, bob.account) == nil, "the sender's app announced a key nobody can use: v1")
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        aliceReceives(nil)
        #expect(try pinned(alice.store, bob.account) == nil, "a record that does not even parse unpins too")
    }

    @Test("an older record never replaces a newer one, but with another key it unpins")
    func olderRecord() throws {
        try withSessionToBob()
        let newer = try record(.generate(now: now.addingTimeInterval(1)))
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: newer.entity)
        #expect(try pinned(alice.store, bob.account) == newer.publicKey)
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        #expect(
            try pinned(alice.store, bob.account) == nil,
            "the relay's record shows the pinned key is not the account's any more")
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: newer.entity)
        aliceReceives(bobRecord)
        #expect(
            try pinned(alice.store, bob.account) == nil,
            "a late message of the old key, or a new phone with a slower clock")
        aliceReceives(bobRecord)
        #expect(try pinned(alice.store, bob.account) == bobRecord.publicKey, "nothing pinned: the next record pins")
    }

    @Test("the same key keeps the newest time, so an older copy of it changes nothing")
    func sameKeyKeepsNewestTime() throws {
        try withSessionToBob()
        let later = try record(EnvelopeSeed(bytes: bobSeed.seedBytes, createdAt: bobSeed.createdAt + 500))
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: later.entity)
        aliceReceives(bobRecord)
        let pin = try #require(try alice.store.envelopeKey(for: bob.account))
        #expect(pin.publicKey == bobRecord.publicKey)
        #expect(pin.createdAt == bobSeed.createdAt + 500)
    }

    @Test("a new key is dated after the relay's record of another key, within the clock bound")
    func settledCreatedAt() {
        let ms = now.millisecondsSince1970
        let own = Data(repeating: 1, count: EnvelopeKemSize.publicKey)
        let signature = Data(count: EnvelopeKeyRecord.signatureBytes)
        let other = EnvelopeKeyRecord(
            publicKey: Data(repeating: 2, count: EnvelopeKemSize.publicKey), createdAt: ms + 3_600_000,
            signature: signature)
        let same = EnvelopeKeyRecord(publicKey: own, createdAt: ms + 3_600_000, signature: signature)
        let day = EnvelopeKeyRecord.maxClockAhead
        func settled(_ current: UInt64, _ previous: EnvelopeKeyRecord?) -> UInt64 {
            EnvelopeKeys.settledCreatedAt(current, ownPublicKey: own, previous: previous, now: now)
        }
        #expect(settled(ms, nil) == ms, "nothing at the relay: now")
        #expect(settled(ms, other) == ms + 3_600_001, "another key: just after it")
        #expect(settled(ms, same) == ms + 3_600_000, "our own key: not before it")
        #expect(settled(ms + 5_000_000, other) == ms + 5_000_000, "never earlier than it was")
        let edge = EnvelopeKeyRecord(publicKey: other.publicKey, createdAt: ms + day, signature: signature)
        #expect(settled(ms, edge) == ms + day, "never beyond what verifiers accept")
    }

    @Test("settling reads only records our own identity signed and dated within a day")
    func settle() throws {
        let fixed = now
        let keys = EnvelopeKeys(
            accountId: bob.account, store: bob.store, kem: kem, seed: bobSeed, identity: bob.identity,
            now: { fixed })
        let oldPhone = try record(.generate(now: now.addingTimeInterval(7200)))
        let settled = keys.settle(bobSeed, previous: oldPhone.entity)
        #expect(settled.seedBytes == bobSeed.seedBytes)
        #expect(settled.createdAt == oldPhone.createdAt + 1)
        let forged = try record(.generate(now: now.addingTimeInterval(7200)), identity: .generate())
        #expect(keys.settle(bobSeed, previous: forged.entity) == bobSeed, "the relay cannot push our date")
        let tooFar = try record(.generate(now: now.addingTimeInterval(25 * 3600)))
        #expect(keys.settle(bobSeed, previous: tooFar.entity) == bobSeed, "never pinned by anyone: our date stays")
        #expect(keys.settle(bobSeed, previous: nil) == bobSeed)

        #expect(keys.recordFor(alice.account, type: 2, ephemeral: false) != nil)
        keys.announced(alice.account)
        #expect(keys.recordFor(alice.account, type: 2, ephemeral: false) == nil)
        keys.redate(settled)
        #expect(keys.ownRecord?.createdAt == oldPhone.createdAt + 1)
        #expect(keys.ownRecord?.publicKey == bobRecord.publicKey)
        #expect(
            keys.recordFor(alice.account, type: 2, ephemeral: false)?.createdAt == oldPhone.createdAt + 1,
            "announced again")
    }

    @Test("a PreKey message without a record unpins, unless it may be ephemeral")
    func preKeyUnpins() throws {
        try withSessionToBob()
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        var typing = BRPContent()
        typing.typing = BRPTypingMessage()
        var liveLocation = BRPContent()
        liveLocation.data.liveLocation = BRPLiveLocation()
        for ephemeral in [typing, PresencePolicy.online(), liveLocation] {
            #expect(EnvelopeKeys.mayBeEphemeral(ephemeral))
            aliceKeys.learnFromMessage(
                from: bob.account, identityKey: bobIdentity, sealed: content(), content: ephemeral, preKeyMessage: true)
        }
        aliceKeys.learnFromMessage(
            from: bob.account, identityKey: bobIdentity, sealed: content(type: 2), content: .text("x"),
            preKeyMessage: false)
        #expect(try pinned(alice.store, bob.account) != nil, "ephemeral and session messages say nothing")
        aliceKeys.learnFromMessage(
            from: bob.account, identityKey: bobIdentity, sealed: content(), content: .text("x"), preKeyMessage: true)
        #expect(try pinned(alice.store, bob.account) == nil, "the sender's app cannot open v2")
        #expect(try aliceKeys.seal(content(), to: bob.account, identityKey: bobIdentity, ephemeral: false).first == 1)
    }

    @Test("a pin is used only under the identity key it was made for")
    func identityBinding() throws {
        try withSessionToBob()
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        let address = bob.account.protocolAddress
        let newIdentity = IdentityKeyPair.generate().identityKey
        _ = try alice.store.saveIdentity(newIdentity, for: address, context: NullContext())
        #expect(try pinned(alice.store, bob.account) == nil)
        #expect(try aliceKeys.seal(content(), to: bob.account, identityKey: newIdentity, ephemeral: false).first == 1)
        try alice.store.deleteContact(bob.account)
        _ = try alice.store.saveIdentity(bobIdentity, for: address, context: NullContext())
        #expect(try pinned(alice.store, bob.account) == nil, "forgetting a contact forgets its key")
    }

    @Test("the record rides in PreKey envelopes and the first one per contact, never in ephemeral ones")
    func recordFor() throws {
        let record = aliceKeys.ownRecord?.proto
        #expect(record != nil)
        #expect(aliceKeys.recordFor(bob.account, type: 2, ephemeral: false) == record)
        #expect(aliceKeys.recordFor(bob.account, type: 3, ephemeral: true) == nil)
        aliceKeys.announced(bob.account)
        #expect(aliceKeys.recordFor(bob.account, type: 2, ephemeral: false) == nil)
        #expect(aliceKeys.recordFor(bob.account, type: 3, ephemeral: false) == record)
        #expect(aliceKeys.recordFor(sender, type: 2, ephemeral: false) == record, "another contact is not told yet")
    }

    @Test("an ephemeral PreKey presence envelope fits the relay's limit as v2, a larger one falls back to v1")
    func ephemeralSize() throws {
        try withSessionToBob()
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        let cipher = SessionCipher(localAccount: alice.account, store: alice.store, envelopeKeys: aliceKeys)
        let presence = try cipher.seal(PresencePolicy.online(), for: bob.account, ephemeral: true)
        #expect(presence.first == 2)
        #expect(presence.count <= EnvelopeKeys.maxEphemeralEnvelopeBytes, "\(presence.count) bytes")
        let opened = try SealedEnvelope.open(presence, with: bob.identity, opener: bobKeys.opener)
        #expect(opened.type == 3)
        #expect(!opened.hasSenderEnvelopeKey)
        var large = content()
        large.ciphertext = Data(count: 3000)
        #expect(try aliceKeys.seal(large, to: bob.account, identityKey: bobIdentity, ephemeral: true).first == 1)
        #expect(try aliceKeys.seal(large, to: bob.account, identityKey: bobIdentity, ephemeral: false).first == 2)
    }

    // MARK: The receive path

    @Test("the receiver opens v2, pins the sender's record and drops tampered envelopes")
    func receive() throws {
        try withSessionToBob()
        aliceKeys.learnFromRelay(bob.account, identityKey: bobIdentity, entity: bobRecord.entity)
        let aliceCipher = SessionCipher(localAccount: alice.account, store: alice.store, envelopeKeys: aliceKeys)
        let bobCipher = SessionCipher(localAccount: bob.account, store: bob.store, envelopeKeys: bobKeys)
        let envelope = try aliceCipher.seal(.text("merhaba"), for: bob.account)
        #expect(envelope.first == 2)
        #expect(throws: SealedEnvelopeError.self) {
            try SealedEnvelope.open(envelope.flippingBit(at: 1), with: bob.identity, opener: bobKeys.opener)
        }
        let sealed = try SealedEnvelope.open(envelope, with: bob.identity, opener: bobKeys.opener)
        #expect(sealed.hasSenderEnvelopeKey)
        let decrypted = try bobCipher.decrypt(sealed)
        #expect(decrypted.content.textBody == "merhaba")
        #expect(try pinned(bob.store, alice.account) == aliceKeys.ownRecord?.publicKey)
    }
}
