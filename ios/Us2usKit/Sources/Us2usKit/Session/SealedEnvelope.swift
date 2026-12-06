import Foundation
import LibSignalClient
import SwiftProtobuf

public enum SealedEnvelopeError: Error, Equatable, Sendable {
    /// An unknown version byte, or envelope v2 on a client without an envelope key.
    case unsupportedVersion
    /// HPKE open failed: not for us, or tampered with (v2: also truncated).
    case decryptionFailed
    case malformedContent
}

/// The secret half of an account's envelope key: what opens envelope v2
/// addressed to `accountId` (PROTOCOL.md §6.5).
public struct EnvelopeOpener: Sendable {
    private let kem: any EnvelopeKem
    private let seed: EnvelopeSeed
    public let accountId: AccountId

    public init(kem: any EnvelopeKem, seed: EnvelopeSeed, accountId: AccountId) {
        self.kem = kem
        self.seed = seed
        self.accountId = accountId
    }

    func open(enc: Data, ciphertext: Data) throws -> Data {
        try kem.open(
            seed: seed.seedBytes, enc: enc, info: SealedEnvelope.infoV2, aad: SealedEnvelope.aadV2(accountId),
            ciphertext: ciphertext)
    }
}

/// The sealed-sender envelope (PROTOCOL.md §6.1, §6.5), so the relay never
/// learns the sender:
///
///     v1 = 0x01 ‖ HPKE-Seal(pkR = recipient identity, info = "BRP/sealed/v1", aad = 0x01, SealedContent)
///     v2 = 0x02 ‖ enc (1120) ‖ ct,  (enc, ct) = HPKE-Seal_X-Wing(pkR = recipient envelope key,
///          info = "BRP/sealed/v2", aad = 0x02 ‖ recipient account id, pt = SealedContent)
///
/// v1 is libsignal's RFC 9180 HPKE, v2 X-Wing (X25519 + ML-KEM-768) through
/// ``EnvelopeKem``. The first byte alone selects the version.
public enum SealedEnvelope {
    public static let version: UInt8 = 0x01
    public static let version2: UInt8 = 0x02
    static let info = "BRP/sealed/v1"
    static let associatedData = Data([0x01])
    static let infoV2 = Data("BRP/sealed/v2".utf8)
    /// Relay limit for an envelope body (§4.6).
    public static let maxEnvelopeBytes = 64 * 1024
    /// The smallest well-formed v2 envelope: version, encapsulated key, AEAD tag.
    public static let minV2Bytes = 1 + EnvelopeKemSize.enc + EnvelopeKemSize.tag

    static func aadV2(_ recipient: AccountId) -> Data {
        Data([version2]) + recipient.bytes
    }

    /// Each call uses a fresh HPKE encapsulation, so envelopes are unlinkable.
    public static func seal(_ content: BRPSealedContent, to recipient: IdentityKey) throws -> Data {
        let plaintext: Data = try content.serializedBytes()
        var envelope = Data([version])
        envelope.append(recipient.publicKey.seal(plaintext, info: info, associatedData: associatedData))
        return envelope
    }

    /// Seals envelope v2 to `envelopeKey` (a verified record's public key) of `recipient`.
    public static func sealV2(
        _ content: BRPSealedContent, to recipient: AccountId, envelopeKey: Data, kem: any EnvelopeKem
    ) throws -> Data {
        let sealed = try kem.seal(
            publicKey: envelopeKey, info: infoV2, aad: aadV2(recipient), plaintext: try content.serializedBytes())
        guard sealed.enc.count == EnvelopeKemSize.enc else { throw SealedEnvelopeError.decryptionFailed }
        var envelope = Data([version2])
        envelope.append(sealed.enc)
        envelope.append(sealed.ciphertext)
        return envelope
    }

    /// Opens an envelope addressed to `identity` (v1) or to the envelope key
    /// of `opener` (v2). Without an opener — a client without an envelope
    /// key — v2 is ``SealedEnvelopeError/unsupportedVersion``.
    public static func open(
        _ envelope: Data, with identity: IdentityKeyPair, opener: EnvelopeOpener? = nil
    ) throws(SealedEnvelopeError)
        -> BRPSealedContent
    {
        let plaintext: Data
        switch envelope.first {
        case version?:
            do {
                plaintext = try identity.privateKey.open(
                    envelope.dropFirst(), info: info, associatedData: associatedData)
            } catch {
                throw .decryptionFailed
            }
        case version2?:
            guard let opener else { throw .unsupportedVersion }
            plaintext = try openV2(Data(envelope), opener: opener)
        default:
            throw .unsupportedVersion
        }
        do {
            return try BRPSealedContent(serializedBytes: plaintext)
        } catch {
            throw .malformedContent
        }
    }

    private static func openV2(_ envelope: Data, opener: EnvelopeOpener) throws(SealedEnvelopeError) -> Data {
        guard envelope.count >= minV2Bytes else { throw .decryptionFailed }
        let enc = envelope.subdata(in: 1..<(1 + EnvelopeKemSize.enc))
        let ciphertext = envelope.subdata(in: (1 + EnvelopeKemSize.enc)..<envelope.count)
        do {
            return try opener.open(enc: enc, ciphertext: ciphertext)
        } catch {
            throw .decryptionFailed
        }
    }
}
