import Foundation

/// The post-quantum KEM of sealed envelope v2 (PROTOCOL.md §6.5): HPKE base
/// mode with X-Wing (X25519 + ML-KEM-768), HKDF-SHA256 and ChaCha20-Poly1305.
///
/// The kit only defines this protocol: the implementation is a native
/// library (pqkit) that Us2usRuntime links and passes in through
/// ``Messenger/Configuration/envelopeKem``. A messenger without one never
/// publishes an envelope key, keeps sending and receiving envelope v1, and is
/// never sent v2.
public protocol EnvelopeKem: Sendable {
    /// The 1216-byte X-Wing public key of a 32-byte `seed`.
    func publicKey(seed: Data) throws -> Data

    /// Whether `publicKey` is a well-formed X-Wing public key (1216 bytes, valid encoding).
    func isValidPublicKey(_ publicKey: Data) -> Bool

    /// One fresh encapsulation per call: two seals of the same plaintext are unlinkable.
    func seal(publicKey: Data, info: Data, aad: Data, plaintext: Data) throws -> KemSealed

    /// Opens what ``seal(publicKey:info:aad:plaintext:)`` made for the public
    /// key of `seed`; throws if it does not open (another key, another
    /// `info` or `aad`, changed bytes).
    func open(seed: Data, enc: Data, info: Data, aad: Data, ciphertext: Data) throws -> Data
}

/// The encapsulated key (``EnvelopeKemSize/enc``) and the ciphertext
/// (plaintext + 16-byte tag) of one seal.
public struct KemSealed: Sendable, Equatable {
    public let enc: Data
    public let ciphertext: Data

    public init(enc: Data, ciphertext: Data) {
        self.enc = enc
        self.ciphertext = ciphertext
    }
}

/// X-Wing sizes in bytes (PROTOCOL.md §6.5).
public enum EnvelopeKemSize {
    public static let seed = 32
    public static let publicKey = 1216
    public static let enc = 1120
    public static let tag = 16
}
