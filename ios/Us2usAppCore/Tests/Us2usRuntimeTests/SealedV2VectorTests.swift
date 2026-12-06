import Foundation
import LibSignalClient
import Testing
import Us2usKit

@testable import Us2usRuntime

/// `spec/test-vectors/{swift,kotlin}/sealed-v2.json` (spec/test-vectors/README.md):
/// an envelope key record and a sealed envelope v2 per vector, with the real
/// pqkit. Envelopes and XEdDSA signatures are randomized, so the files are
/// verify-only: seeds, identities and contents are fixed, and the generator
/// keeps an existing file that still verifies.
@Suite("Test vectors: sealed envelope v2 (§6.5)")
struct SealedV2VectorTests {
    struct Vector: Codable {
        let recipientAccountId: String
        let seed: String
        let publicKey: String
        let identityKey: String
        let recordCreatedAt: UInt64
        let recordSignature: String
        let recordValid: Bool
        let envelope: String
        let sealedContent: String
        let valid: Bool
    }

    struct File: Codable {
        var version = 1
        var generator: String
        var category = "sealed-v2"
        var vectors: [Vector]
    }

    struct Failure: Error, CustomStringConvertible {
        let description: String
        init(_ description: String) { self.description = description }
    }

    static let createdAt: UInt64 = 1_796_000_000_000

    static var directory: URL {
        RepositoryPaths.package.deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("spec/test-vectors")
    }

    static func url(_ generator: String) -> URL {
        directory.appendingPathComponent(generator).appendingPathComponent("sealed-v2.json")
    }

    let kem: any EnvelopeKem

    init() throws {
        guard let kem = PqKitEnvelopeKem.loadOrNull() else { throw Failure("pqkit did not load") }
        self.kem = kem
    }

    @Test("the Swift vectors are written and verify, and the Kotlin ones open")
    func swiftAndKotlinFiles() throws {
        let swift = Self.url("swift")
        if (try? verifyFile(swift, generator: "swift")) == nil {
            try write(try generate(), to: swift)
        }
        try verifyFile(swift, generator: "swift")
        // The Android build writes them (PqKitEnvelopeKemTest); they are part of the spec.
        let kotlin = Self.url("kotlin")
        guard FileManager.default.fileExists(atPath: kotlin.path) else {
            throw Failure("spec/test-vectors/kotlin/sealed-v2.json is missing")
        }
        try verifyFile(kotlin, generator: "kotlin")
    }

    // MARK: Generating

    /// `(i * step + offset)` as bytes, as the Kotlin generator makes them.
    private static func pattern(_ size: Int, _ step: Int, _ offset: Int) -> Data {
        Data((0..<size).map { UInt8(truncatingIfNeeded: $0 * step + offset) })
    }

    private static func identity(_ n: Int) throws -> IdentityKeyPair {
        let privateKey = try PrivateKey(pattern(32, 7, n * 31 + 1))
        return IdentityKeyPair(publicKey: privateKey.publicKey, privateKey: privateKey)
    }

    private static func account(_ bytes: Data) throws -> AccountId {
        guard let account = AccountId(bytes: bytes) else { throw Failure("account id") }
        return account
    }

    private static func seed(_ bytes: Data, _ createdAt: UInt64) throws -> EnvelopeSeed {
        guard let seed = EnvelopeSeed(bytes: bytes, createdAt: createdAt) else { throw Failure("seed") }
        return seed
    }

    func generate() throws -> [Vector] {
        var vectors: [Vector] = []
        for n in 0..<3 {
            let account = try Self.account(Self.pattern(16, 3, n + 1))
            let seed = try Self.seed(Self.pattern(32, 5, n + 9), Self.createdAt + UInt64(n))
            let identity = try Self.identity(n)
            let record = try EnvelopeKeyRecord.create(seed: seed, account: account, identity: identity, kem: kem)
            let sender = try EnvelopeKeyRecord.create(
                seed: try Self.seed(Self.pattern(32, 11, n), Self.createdAt),
                account: try Self.account(Self.pattern(16, 13, n)), identity: try Self.identity(n + 10), kem: kem)
            var content = BRPSealedContent()
            content.senderAccountID = Self.pattern(16, 13, n)
            content.senderDeviceID = 1
            content.type = n == 1 ? 2 : 3  // WHISPER, PREKEY
            content.ciphertext = Self.pattern(64 + n * 100, 17, n)
            if n == 1 { content.senderUsername = "alice_01" } else { content.senderEnvelopeKey = sender.proto }
            var envelope = try SealedEnvelope.sealV2(content, to: account, envelopeKey: record.publicKey, kem: kem)
            var signature = record.signature
            // Vector 2 has a flipped ciphertext byte; vector 1 a flipped signature byte.
            if n == 2 { envelope[envelope.count - 3] ^= 0x40 }
            if n == 1 { signature[5] ^= 0x01 }
            let vector = Vector(
                recipientAccountId: account.bytes.hexString, seed: seed.seedBytes.hexString,
                publicKey: record.publicKey.hexString,
                identityKey: identity.identityKey.serialize().hexString, recordCreatedAt: record.createdAt,
                recordSignature: signature.hexString, recordValid: n != 1, envelope: envelope.hexString,
                sealedContent: (try content.serializedBytes() as Data).hexString, valid: n != 2)
            try verify(vector)
            vectors.append(vector)
        }
        return vectors
    }

    /// Sorted keys, as every Swift vector file; written only when the content changed.
    private func write(_ vectors: [Vector], to url: URL) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        let data = try encoder.encode(File(generator: "swift", vectors: vectors)) + Data("\n".utf8)
        if (try? Data(contentsOf: url)) == data { return }
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try data.write(to: url, options: .atomic)
    }

    // MARK: Verifying

    private func verifyFile(_ url: URL, generator: String) throws {
        let file = try JSONDecoder().decode(File.self, from: Data(contentsOf: url))
        guard file.version == 1, file.category == "sealed-v2", file.generator == generator else {
            throw Failure("\(generator)/sealed-v2.json: header")
        }
        guard !file.vectors.isEmpty, file.vectors.contains(where: { !$0.valid }),
            file.vectors.contains(where: { !$0.recordValid })
        else { throw Failure("\(generator)/sealed-v2.json: needs valid and invalid envelopes and records") }
        for (index, vector) in file.vectors.enumerated() {
            do {
                try verify(vector)
            } catch {
                throw Failure("\(generator)/sealed-v2.json vector #\(index): \(error)")
            }
        }
    }

    private func verify(_ vector: Vector) throws {
        let account = try Self.account(try bytes(vector.recipientAccountId))
        let seedBytes = try bytes(vector.seed)
        let publicKey = try bytes(vector.publicKey)
        guard try kem.publicKey(seed: seedBytes) == publicKey else { throw Failure("public key of the seed") }
        let record = EnvelopeKeyRecord(
            publicKey: publicKey, createdAt: vector.recordCreatedAt, signature: try bytes(vector.recordSignature))
        let identityKey = try IdentityKey(bytes: try bytes(vector.identityKey))
        let now = Date(timeIntervalSince1970: Double(vector.recordCreatedAt) / 1000)
        guard record.verify(account: account, identityKey: identityKey, kem: kem, now: now) == vector.recordValid
        else { throw Failure("record signature") }
        let opener = EnvelopeOpener(
            kem: kem, seed: try Self.seed(seedBytes, vector.recordCreatedAt), accountId: account)
        let anyIdentity = IdentityKeyPair.generate()
        let envelope = try bytes(vector.envelope)
        if vector.valid {
            let expected = try BRPSealedContent(serializedBytes: try bytes(vector.sealedContent))
            guard try SealedEnvelope.open(envelope, with: anyIdentity, opener: opener) == expected else {
                throw Failure("opened content")
            }
        } else if (try? SealedEnvelope.open(envelope, with: anyIdentity, opener: opener)) != nil {
            throw Failure("a tampered envelope opened")
        }
    }

    private func bytes(_ hex: String) throws -> Data {
        guard let data = Data(hexString: hex) else { throw Failure("malformed hex") }
        return data
    }
}
