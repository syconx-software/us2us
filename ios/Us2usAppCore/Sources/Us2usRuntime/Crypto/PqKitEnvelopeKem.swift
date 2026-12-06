import Foundation
import PqKit
import Security
import Us2usKit

/// The ``EnvelopeKem`` of sealed envelope v2 (PROTOCOL.md §6.5) on pqkit:
/// HPKE base mode with X-Wing (X25519 + ML-KEM-768), HKDF-SHA256 and
/// ChaCha20-Poly1305, in the static library vendored under
/// `Us2usAppCore/Vendor/PqKit`.
public struct PqKitEnvelopeKem: EnvelopeKem {
    private static let selfTestInfo = Data("BRP/sealed/v2/self-test".utf8)

    /// pqkit once it passed a self-test, checked once per process.
    private static let loaded: PqKitEnvelopeKem? = {
        let kem = PqKitEnvelopeKem()
        return kem.selfTest() ? kem : nil
    }()

    private init() {}

    /// pqkit if it passed a self-test; `nil` otherwise. Without it the
    /// messenger stays on envelope v1: no envelope key is published, so
    /// nobody sends it v2.
    public static func loadOrNull() -> (any EnvelopeKem)? { loaded }

    public func publicKey(seed: Data) throws -> Data {
        try publicKeyFromSeed(seed: seed)
    }

    public func isValidPublicKey(_ publicKey: Data) -> Bool {
        guard publicKey.count == EnvelopeKemSize.publicKey else { return false }
        return (try? validatePublicKey(publicKey: publicKey)) != nil
    }

    public func seal(publicKey: Data, info: Data, aad: Data, plaintext: Data) throws -> KemSealed {
        let sealed = try PqKit.seal(recipientPublicKey: publicKey, info: info, aad: aad, plaintext: plaintext)
        return KemSealed(enc: sealed.enc, ciphertext: sealed.ciphertext)
    }

    public func open(seed: Data, enc: Data, info: Data, aad: Data, ciphertext: Data) throws -> Data {
        try PqKit.open(seed: seed, enc: enc, info: info, aad: aad, ciphertext: ciphertext)
    }

    /// One seal that must open, and must not open under another `aad`: a
    /// library that fails this is not used.
    private func selfTest() -> Bool {
        var seed = Data(count: EnvelopeKemSize.seed)
        let status = seed.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, $0.count, $0.baseAddress!) }
        guard status == errSecSuccess else { return false }
        let info = Self.selfTestInfo
        let plaintext = Data([1, 2, 3])
        do {
            let publicKey = try publicKey(seed: seed)
            guard isValidPublicKey(publicKey) else { return false }
            let sealed = try seal(publicKey: publicKey, info: info, aad: Data([0]), plaintext: plaintext)
            guard sealed.enc.count == EnvelopeKemSize.enc,
                try open(seed: seed, enc: sealed.enc, info: info, aad: Data([0]), ciphertext: sealed.ciphertext)
                    == plaintext
            else { return false }
            let opened = try? open(
                seed: seed, enc: sealed.enc, info: info, aad: Data([1]), ciphertext: sealed.ciphertext)
            return opened == nil
        } catch {
            return false
        }
    }
}
