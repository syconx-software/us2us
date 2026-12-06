# pqkit

Post-quantum public-key encryption shared by the us2us apps (Messenger, Pad), in Rust, with bindings for Swift,
Kotlin and JavaScript. It uses the same construction and the same pinned crates as us2us Drive, so a value sealed by
one opens in the other.

## License

pqkit is dual-licensed under **MIT OR Apache-2.0** ([LICENSE-MIT](LICENSE-MIT), [LICENSE-APACHE](LICENSE-APACHE)),
Copyright (c) 2026 SyconX LLC.

This folder is a self-contained library. It is **not** covered by the AGPL-3.0 license of the rest of this repository,
and it does not depend on any code outside `pqkit/`. The binaries it builds also contain third-party crates under their
own licenses: mostly MIT or Apache-2.0; BSD-3-Clause for `x25519-dalek`, `curve25519-dalek` and `subtle`; MPL-2.0 for
the UniFFI runtime (Swift and Kotlin builds only, used unmodified).

## Construction

HPKE (RFC 9180), base mode, single shot:

| Part | Choice |
|---|---|
| KEM | X-Wing: X25519 + ML-KEM-768 (HPKE KEM ID `0x647a`, IETF draft) |
| KDF | HKDF-SHA256 |
| AEAD | ChaCha20-Poly1305 |
| Crates | `hpke` 0.15.1, `x-wing` 0.1.1, `ml-kem` 0.3.4, pinned in `Cargo.toml` and `Cargo.lock` (pre-1.0: a version change is a deliberate review) |

| Value | Length |
|---|---|
| Seed (the only secret an app stores) | 32 bytes |
| Public key (`XWing::derive_keypair(seed)`) | 1216 bytes |
| Encapsulated key `enc` | 1120 bytes |
| Ciphertext | plaintext + 16 bytes |

Drive stores `enc ‖ ciphertext` as one value; pqkit returns the two parts and leaves framing to the caller.

## API

| Rust (`pqkit`) | Swift (`PqKit`) | Kotlin (`com.syconx.pqkit`) | JavaScript |
|---|---|---|---|
| `generate_seed()` | `generateSeed()` | `generateSeed()` | `generateSeed()` |
| `public_key(seed)` | `publicKeyFromSeed(seed:)` | `publicKeyFromSeed(seed)` | `publicKeyFromSeed(seed)` |
| `validate_public_key(pk)` | `validatePublicKey(publicKey:)` | `validatePublicKey(publicKey)` | `validatePublicKey(publicKey)` |
| `seal(pk, info, aad, plaintext)` → `Sealed { enc, ciphertext }` | `seal(recipientPublicKey:info:aad:plaintext:)` | `seal(...)` | `seal(...)` |
| `open(seed, enc, info, aad, ciphertext)` → plaintext | `PqKit.open(seed:enc:info:aad:ciphertext:)` | `open(...)` | `open(...)` |

Errors are typed: `InvalidSeed`, `InvalidPublicKey`, `InvalidInfo`, `InvalidLength`, `Decrypt`, `Random` (Swift
`PqKitError`, Kotlin `PqKitException.*`, JavaScript `Error` whose `message` is the name). A value that does not open is
always `Decrypt`, whatever the cause. Bad input is an error, never a panic.

Rules for callers:

- **`info` names the context and must not be empty**, for example `us2us-messenger/envelope/v2` followed by the
  identifiers the value belongs to. A value sealed under one `info` never opens under another.
- **`aad`** binds data sent beside the ciphertext (a header); it may be empty, and must be the same to open.
- **Base mode does not authenticate the sender**: anyone who has the public key can seal to it. Sign, or otherwise
  authenticate, what needs a known sender.
- **Check public keys** with `validatePublicKey` when they are received, and bind them to an identity (a signed card,
  a safety number) before sealing to them.
- pqkit wipes the secrets it holds (seeds, private keys, opened plaintexts) when it drops them. The buffers UniFFI
  uses to carry bytes across the Swift and Kotlin boundary are freed without wiping, and the app's own copies are the
  app's to protect (Keychain, Android Keystore). The WebAssembly binding wipes its copies on both sides of a call.

Hybrid signatures (ML-DSA with Ed25519) are planned as a separate `sign` module beside `keys` and `seal`; they are not
implemented yet.

## Build

```sh
scripts/build.sh            # tests, every package, the smoke tests, dist/MANIFEST.txt
scripts/build.sh test       # cargo fmt --check, cargo test, cargo clippy -D warnings (host and wasm32)
```

| Output (`dist/`) | Contents |
|---|---|
| `apple/PqKitFFI.xcframework`, `apple/swift/PqKit.swift` | Static frameworks: iOS arm64, iOS simulator arm64 + x86_64, macOS arm64 + x86_64; iOS 17, macOS 14 |
| `android/jniLibs/<abi>/libpqkit_uniffi.so`, `android/kotlin/` | arm64-v8a, armeabi-v7a, x86_64, x86; API 26, 16 KB pages; the app adds `net.java.dev.jna:jna` (`@aar`) |
| `wasm/node/` | `pqkit_wasm.js`, `pqkit_wasm_bg.wasm`, `pqkit_wasm.d.ts` for Node (Electron main process), CommonJS |
| `MANIFEST.txt` | Toolchain, size and SHA-256 of every file |

Needs the Rust targets (the script names any that are missing), Xcode, the Android NDK (`ANDROID_NDK_HOME`, else the
newest under `~/Library/Android/sdk/ndk`), `wasm-bindgen-cli` 0.2.130 and Node. `test-kotlin` also needs `kotlinc` (or
`KOTLINC`) and `JNA_JAR`. `dist/` and `target/` are not committed; the apps vendor from `dist/`.

## Tests

- `tests/seal.rs`: round trips (empty, short, 1 MiB), randomized sealing, wrong key, changed `enc`, ciphertext,
  `aad` and `info`, bad public keys, seeds and lengths, error names.
- `tests/drive_vectors.rs`: values sealed by us2us Drive core (`tests/vectors/drive-interop.txt`, throwaway test keys
  only) open in pqkit and refuse to open once changed. The Swift, Kotlin and Node smoke tests open them too.
