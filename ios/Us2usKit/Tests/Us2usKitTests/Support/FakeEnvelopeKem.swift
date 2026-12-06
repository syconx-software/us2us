import CryptoKit
import Foundation

@testable import Us2usKit

/// An ``EnvelopeKem`` with X-Wing's sizes (seed 32, public key 1216,
/// encapsulation 1120, tag 16) for Us2usKit tests, which cannot link pqkit.
/// It is NOT a KEM: anyone holding the public key can open what it seals. It
/// only behaves like one towards honest callers: a wrong seed, another `info`
/// or `aad`, or any changed byte makes ``open(seed:enc:info:aad:ciphertext:)`` fail.
final class FakeEnvelopeKem: EnvelopeKem {
    enum Failure: Error { case invalid(String) }

    private struct State {
        var invalidPublicKeys: Set<Data> = []
        var opens = 0
    }

    private let state = Locked(State())

    /// Number of ``open(seed:enc:info:aad:ciphertext:)`` calls, to tell v2 from v1 receives.
    var opens: Int { state.withLock { $0.opens } }

    /// Makes ``isValidPublicKey(_:)`` refuse `publicKey`, as a malformed X-Wing key would be.
    func refuse(_ publicKey: Data) {
        state.withLock { _ = $0.invalidPublicKeys.insert(publicKey) }
    }

    func publicKey(seed: Data) throws -> Data {
        guard seed.count == EnvelopeKemSize.seed else { throw Failure.invalid("seed") }
        return Self.expand(Data("pk".utf8) + seed, count: EnvelopeKemSize.publicKey)
    }

    func isValidPublicKey(_ publicKey: Data) -> Bool {
        publicKey.count == EnvelopeKemSize.publicKey && !state.withLock { $0.invalidPublicKeys.contains(publicKey) }
    }

    func seal(publicKey: Data, info: Data, aad: Data, plaintext: Data) throws -> KemSealed {
        guard isValidPublicKey(publicKey) else { throw Failure.invalid("public key") }
        let nonce = SecureRandom.bytes(32)
        let enc = nonce + Self.expand(publicKey + nonce, count: EnvelopeKemSize.enc - nonce.count)
        let box = try AES.GCM.seal(
            plaintext, using: Self.key(publicKey, enc, info), nonce: try AES.GCM.Nonce(data: Data(count: 12)),
            authenticating: aad)
        return KemSealed(enc: enc, ciphertext: box.ciphertext + box.tag)
    }

    func open(seed: Data, enc: Data, info: Data, aad: Data, ciphertext: Data) throws -> Data {
        state.withLock { $0.opens += 1 }
        let enc = Data(enc)
        let ciphertext = Data(ciphertext)
        guard enc.count == EnvelopeKemSize.enc, ciphertext.count >= EnvelopeKemSize.tag else {
            throw Failure.invalid("length")
        }
        let publicKey = try publicKey(seed: seed)
        let nonce = enc.prefix(32)
        guard enc.dropFirst(32) == Self.expand(publicKey + nonce, count: EnvelopeKemSize.enc - 32) else {
            throw Failure.invalid("not for this key")
        }
        let box = try AES.GCM.SealedBox(
            nonce: try AES.GCM.Nonce(data: Data(count: 12)), ciphertext: ciphertext.dropLast(EnvelopeKemSize.tag),
            tag: ciphertext.suffix(EnvelopeKemSize.tag))
        return try AES.GCM.open(box, using: Self.key(publicKey, enc, info), authenticating: aad)
    }

    private static func key(_ publicKey: Data, _ enc: Data, _ info: Data) -> SymmetricKey {
        SymmetricKey(data: Data(SHA256.hash(data: publicKey + enc + info)))
    }

    private static func expand(_ input: Data, count: Int) -> Data {
        var out = Data()
        var counter = 0
        while out.count < count {
            let block = Data(SHA256.hash(data: input + Data([UInt8(counter & 0xff), UInt8(counter >> 8)])))
            out.append(block.prefix(count - out.count))
            counter += 1
        }
        return out
    }
}
