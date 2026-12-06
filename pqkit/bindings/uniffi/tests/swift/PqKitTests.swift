// Swift calls pqkit through the generated bindings and the XCFramework's macOS slice (scripts/build.sh test-swift):
// a round trip, the errors Swift sees, and the values us2us Drive sealed.

import Foundation
import XCTest

import PqKit

final class PqKitTests: XCTestCase {
    private let info = Data("pqkit/test/v1".utf8)
    private let aad = Data("header".utf8)

    private func expect(_ expected: PqKitError, _ body: () throws -> Void, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertThrowsError(try body(), file: file, line: line) { error in
            XCTAssertEqual(error as? PqKitError, expected, file: file, line: line)
        }
    }

    private func flipped(_ data: Data, at index: Int) -> Data {
        var copy = data
        copy[copy.startIndex + index] ^= 1
        return copy
    }

    func testRoundTrip() throws {
        let seed = try generateSeed()
        XCTAssertEqual(seed.count, 32)
        XCTAssertNotEqual(seed, try generateSeed())
        let publicKey = try publicKeyFromSeed(seed: seed)
        XCTAssertEqual(publicKey.count, 1216)
        XCTAssertEqual(publicKey, try publicKeyFromSeed(seed: seed))
        try validatePublicKey(publicKey: publicKey)

        let sealed = try seal(recipientPublicKey: publicKey, info: info, aad: aad, plaintext: Data("hello from swift".utf8))
        XCTAssertEqual(sealed.enc.count, 1120)
        XCTAssertEqual(sealed.ciphertext.count, 16 + 16)
        let opened = try PqKit.open(seed: seed, enc: sealed.enc, info: info, aad: aad, ciphertext: sealed.ciphertext)
        XCTAssertEqual(String(decoding: opened, as: UTF8.self), "hello from swift")

        let empty = try seal(recipientPublicKey: publicKey, info: info, aad: Data(), plaintext: Data())
        XCTAssertEqual(try PqKit.open(seed: seed, enc: empty.enc, info: info, aad: Data(), ciphertext: empty.ciphertext), Data())

        let big = Data((0..<(1 << 20)).map { UInt8($0 % 251) })
        let bigSealed = try seal(recipientPublicKey: publicKey, info: info, aad: aad, plaintext: big)
        XCTAssertEqual(try PqKit.open(seed: seed, enc: bigSealed.enc, info: info, aad: aad, ciphertext: bigSealed.ciphertext), big)
    }

    func testErrors() throws {
        let seed = try generateSeed()
        let publicKey = try publicKeyFromSeed(seed: seed)
        let sealed = try seal(recipientPublicKey: publicKey, info: info, aad: aad, plaintext: Data("secret".utf8))
        let (enc, ciphertext) = (sealed.enc, sealed.ciphertext)
        let otherSeed = try generateSeed()

        expect(.Decrypt) { _ = try PqKit.open(seed: otherSeed, enc: enc, info: info, aad: aad, ciphertext: ciphertext) }
        expect(.Decrypt) { _ = try PqKit.open(seed: seed, enc: flipped(enc, at: 3), info: info, aad: aad, ciphertext: ciphertext) }
        expect(.Decrypt) { _ = try PqKit.open(seed: seed, enc: enc, info: info, aad: aad, ciphertext: flipped(ciphertext, at: 0)) }
        expect(.Decrypt) { _ = try PqKit.open(seed: seed, enc: enc, info: info, aad: Data("headex".utf8), ciphertext: ciphertext) }
        expect(.Decrypt) { _ = try PqKit.open(seed: seed, enc: enc, info: Data("pqkit/test/v2".utf8), aad: aad, ciphertext: ciphertext) }
        expect(.InvalidSeed) { _ = try publicKeyFromSeed(seed: Data(count: 31)) }
        expect(.InvalidPublicKey) { try validatePublicKey(publicKey: publicKey.dropLast()) }
        expect(.InvalidPublicKey) { _ = try seal(recipientPublicKey: Data(repeating: 0xff, count: 1216), info: info, aad: aad, plaintext: Data()) }
        expect(.InvalidInfo) { _ = try seal(recipientPublicKey: publicKey, info: Data(), aad: aad, plaintext: Data()) }
        expect(.InvalidLength) { _ = try PqKit.open(seed: seed, enc: enc.dropFirst(), info: info, aad: aad, ciphertext: ciphertext) }
        expect(.InvalidLength) { _ = try PqKit.open(seed: seed, enc: enc, info: info, aad: aad, ciphertext: Data(count: 15)) }
    }

    func testDriveVectorsOpen() throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "drive-interop", withExtension: "txt"))
        let text = try String(contentsOf: url, encoding: .utf8)
        let unhex = { (hex: String) -> Data in
            var data = Data()
            var index = hex.startIndex
            while index < hex.endIndex {
                let next = hex.index(index, offsetBy: 2)
                data.append(UInt8(hex[index..<next], radix: 16)!)
                index = next
            }
            return data
        }
        var count = 0
        for block in text.components(separatedBy: "\n\n") {
            var fields: [String: String] = [:]
            for line in block.split(separator: "\n") where !line.hasPrefix("#") {
                guard let colon = line.firstIndex(of: ":") else { continue }
                fields[String(line[..<colon])] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            }
            guard let name = fields["name"] else { continue }
            let value = { (key: String) in unhex(fields[key] ?? "") }
            let opened = try PqKit.open(seed: value("seed"), enc: value("enc"), info: value("info"), aad: value("aad"), ciphertext: value("ciphertext"))
            XCTAssertEqual(opened, value("plaintext"), name)
            count += 1
        }
        XCTAssertEqual(count, 5)
    }
}
