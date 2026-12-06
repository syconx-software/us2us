import Foundation
import LibSignalClient
import Testing
import Us2usKit
import Us2usStorage

@testable import Us2usRuntime

/// The vendored pqkit behind sealed envelope v2 (PROTOCOL.md §6.5).
@Suite("pqkit envelope KEM (§6.5)")
struct PqKitEnvelopeKemTests {
    struct NotLoaded: Error {}

    let kem: any EnvelopeKem
    let recipient = IdentityKeyPair.generate()
    let account = AccountId(uuid: UUID())
    let seed = EnvelopeSeed.generate()
    let sender = AccountId(uuid: UUID())

    init() throws {
        guard let kem = PqKitEnvelopeKem.loadOrNull() else { throw NotLoaded() }
        self.kem = kem
    }

    /// The same content on every call, so an opened envelope compares equal to it.
    private func content() -> BRPSealedContent {
        var sealed = BRPSealedContent()
        sealed.senderAccountID = sender.bytes
        sealed.senderDeviceID = 1
        sealed.type = 3
        sealed.ciphertext = Data((0..<200).map { UInt8($0) })
        return sealed
    }

    @Test("pqkit loads, passes its self-test, and every messenger of the app gets it")
    func loads() throws {
        #expect(PqKitEnvelopeKem.loadOrNull() != nil)
        let directory = try TemporaryDirectory()
        let directories = directory.directories
        try directories.prepare()
        let storage = try LocalStorage.open(layout: directories.storage, dek: randomKey()).storage
        defer { storage.close() }
        #expect(RelayBackendFactory.configuration(for: storage).envelopeKem != nil)
    }

    @Test("keys have X-Wing's sizes, and malformed public keys are refused")
    func sizes() throws {
        let publicKey = try kem.publicKey(seed: seed.seedBytes)
        #expect(publicKey.count == EnvelopeKemSize.publicKey)
        #expect(try kem.publicKey(seed: seed.seedBytes) == publicKey, "deterministic in the seed")
        #expect(kem.isValidPublicKey(publicKey))
        #expect(!kem.isValidPublicKey(publicKey.prefix(1215)))
        #expect(!kem.isValidPublicKey(publicKey + Data([0])))
        #expect(!kem.isValidPublicKey(Data(repeating: 0xff, count: EnvelopeKemSize.publicKey)))
        #expect(throws: (any Error).self) { try kem.publicKey(seed: Data(count: 31)) }
    }

    @Test("envelope v2 round-trips through pqkit and is v1 plus 1087 bytes")
    func roundTrip() throws {
        let publicKey = try kem.publicKey(seed: seed.seedBytes)
        let opener = EnvelopeOpener(kem: kem, seed: seed, accountId: account)
        let v2 = try SealedEnvelope.sealV2(content(), to: account, envelopeKey: publicKey, kem: kem)
        #expect(v2.first == 0x02)
        #expect(try SealedEnvelope.open(v2, with: recipient, opener: opener) == content())
        let v1 = try SealedEnvelope.seal(content(), to: recipient.identityKey)
        #expect(v2.count - v1.count == 1087)
        // A fresh encapsulation every time.
        let again = try SealedEnvelope.sealV2(content(), to: account, envelopeKey: publicKey, kem: kem)
        #expect(again != v2)
        #expect(try SealedEnvelope.open(again, with: recipient, opener: opener) == content())
    }

    @Test("a changed byte, another account or another seed does not open")
    func tampering() throws {
        let publicKey = try kem.publicKey(seed: seed.seedBytes)
        let opener = EnvelopeOpener(kem: kem, seed: seed, accountId: account)
        let v2 = try SealedEnvelope.sealV2(content(), to: account, envelopeKey: publicKey, kem: kem)
        for index in [1, 600, EnvelopeKemSize.enc, EnvelopeKemSize.enc + 1, v2.count - 3, v2.count - 1] {
            var tampered = v2
            tampered[index] ^= 0x40
            #expect(throws: SealedEnvelopeError.self, "byte \(index)") {
                try SealedEnvelope.open(tampered, with: recipient, opener: opener)
            }
        }
        let otherAccount = EnvelopeOpener(kem: kem, seed: seed, accountId: AccountId(uuid: UUID()))
        #expect(throws: SealedEnvelopeError.self) { try SealedEnvelope.open(v2, with: recipient, opener: otherAccount) }
        let otherSeed = EnvelopeOpener(kem: kem, seed: .generate(), accountId: account)
        #expect(throws: SealedEnvelopeError.self) { try SealedEnvelope.open(v2, with: recipient, opener: otherSeed) }
        #expect(throws: SealedEnvelopeError.self) { try SealedEnvelope.open(v2, with: recipient) }
    }

    @Test("a signed record verifies with pqkit's key check")
    func record() throws {
        let identity = IdentityKeyPair.generate()
        let record = try EnvelopeKeyRecord.create(seed: seed, account: account, identity: identity, kem: kem)
        #expect(record.verify(account: account, identityKey: identity.identityKey, kem: kem, now: Date()))
        let flipped = EnvelopeKeyRecord(
            publicKey: record.publicKey, createdAt: record.createdAt,
            signature: Data(record.signature.enumerated().map { $0.offset == 5 ? $0.element ^ 1 : $0.element }))
        #expect(!flipped.verify(account: account, identityKey: identity.identityKey, kem: kem, now: Date()))
    }
}
