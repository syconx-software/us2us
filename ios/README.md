# iOS — Us2usKit

`Us2usKit` is the Swift package with everything protocol- and crypto-related
for the us2us iOS app: BRP (docs/PROTOCOL.md) on top of libsignal's official
Swift binding, the relay client, the secret-code vault and local storage
crypto. The SwiftUI app (`ios/App`) is a thin layer on top of it, through
`ios/Us2usAppCore`.

> **Türkçe özet** bu dosyanın sonunda.

```
ios/
  scripts/fetch-libsignal.sh   vendors libsignal (prebuilt FFI + matching Swift sources)
  scripts/gen-proto.sh         regenerates Proto/brp.pb.swift and the bundled secret-code list
  scripts/keychain-smoke.sh    checks the Keychain device secret on a Simulator (see "Keychain test")
  scripts/tls-probe.py         TLS server for the unlinkability test (see "TLS isolation test")
  Vendor/                      created by fetch-libsignal.sh, git-ignored
  Us2usKit/
    Package.swift
    Vendor -> ../Vendor        committed symlink (SwiftPM forbids target paths outside the package)
    Sources/Us2usKit/          the kit (see "Module tour")
    Tests/Us2usKitTests/       unit, session, tamper, fake-relay, live-relay and test-vector tests
  Us2usAppCore/Vendor/PqKit/   pqkit for sealed envelope v2, committed (see "Sealed envelope v2 and pqkit")
```

## Requirements

* Xcode 27 (Swift 6.x toolchain, Swift 6 language mode, strict concurrency).
* iOS only: the package declares iOS 15 (libsignal's minimum); Xcode may raise
  the effective minimum to the oldest iOS it still supports.
* No Rust toolchain: libsignal comes from Signal's official iOS prebuild.

## 1. Vendor libsignal

```sh
ios/scripts/fetch-libsignal.sh            # download, verify, assemble (idempotent)
ios/scripts/fetch-libsignal.sh --force    # rebuild even if the existing copy matches
ios/scripts/fetch-libsignal.sh --verify   # only check ios/Vendor; downloads and changes nothing
```

The script pins **libsignal v0.105.0** (the same version as `android/core`,
PROTOCOL.md §2), the SHA-256 of
`https://build-artifacts.signal.org/libraries/libsignal-client-ios-build-v0.105.0.tar.gz`,
the commit the `v0.105.0` tag points to (`4beb029d8a941f81e7d9c6d8af1ed25a677569a8`;
the tag is unsigned and could be moved, the commit cannot) and, in the
committed `scripts/libsignal-vendor.sha256`, the SHA-256 of every vendored file
a device build compiles, links or bundles (the `lipo`-merged simulator archive
is left out; it never ships). It then

1. verifies the tarball checksum (cached in `~/Library/Caches/org.signal.libsignal`,
   the same cache Signal's CocoaPods integration uses);
2. clones `signalapp/libsignal` at tag `v0.105.0`, requires the checkout to be
   exactly the pinned commit with no local changes in the copied files, and
   checks the podspec version;
3. `lipo`-merges the arm64 and x86_64 simulator slices;
4. assembles `Vendor/SignalFfi.xcframework` (device + simulator) with the
   `SignalFfi` headers and `module.modulemap` of the same tag. The Info.plist is
   written directly because `xcodebuild -create-xcframework` cannot read the
   LLVM-bitcode members Signal's LTO build leaves in the archives;
5. copies the `LibSignalClient` Swift sources of the same tag to
   `Vendor/LibSignalClient`, plus `LICENSE.libsignal` and
   `acknowledgments-ios.plist` (the app must show both);
6. checks the new copy against `scripts/libsignal-vendor.sha256` and only
   then replaces `Vendor/` and writes `Vendor/libsignal.version`.

`Vendor/` is git-ignored, so the manifest is what keeps it honest: a run
without flags keeps an existing copy only if it still matches (otherwise it
rebuilds), `--verify` fails on any changed, added or missing file, and
`ios/App/scripts/archive.sh` refuses to archive until `--verify` passes. The
App Store build is not reproducible (Apple re-signs and encrypts it), so this
is release provenance for us, not a way for others to check the store binary:
`archive.sh` also writes `provenance.txt` (git HEAD and whether the tree was
clean, the libsignal stamp, commit and manifest hash, the `Package.resolved`
pins, the Xcode version and the `.ipa` hash) next to the archive.

Offline or behind a proxy, point it at local copies:

```sh
LIBSIGNAL_TARBALL=/path/libsignal-client-ios-build-v0.105.0.tar.gz \
LIBSIGNAL_SRC=/path/to/libsignal-checkout-at-v0.105.0 \
ios/scripts/fetch-libsignal.sh
```

There is no macOS slice (Signal does not ship one), so `swift build` /
`swift test` on the Mac **do not work**; build and test for the iOS Simulator.

## 2. Generated sources

`Sources/Us2usKit/Proto/brp.pb.swift` and
`Sources/Us2usKit/Resources/common-secret-codes.txt` are generated from `spec/`
and committed. After changing `spec/proto/brp.proto` or
`spec/common-secret-codes.txt` run:

```sh
ios/scripts/gen-proto.sh
```

It uses `protoc` / `protoc-gen-swift` from `$PROTOC` / `$PROTOC_GEN_SWIFT` or
`PATH`; otherwise it downloads protoc 36.2 from Maven Central (SHA-1 checked)
and builds `protoc-gen-swift` from apple/swift-protobuf at the version pinned in
`Package.resolved`, so generator and runtime always match. The secret-code list
is copied rather than symlinked because SwiftPM resources must live inside the
package; `SecretCodeTests.bundledListMatchesSpec` fails if the copy drifts.

## 3. Tests

```sh
cd ios/Us2usKit
xcodebuild test -scheme Us2usKit -destination 'platform=iOS Simulator,name=iPhone 17,OS=27.0'
```

(Name the OS when several runtimes have an "iPhone 17". Add
`-collect-test-diagnostics never` to skip the multi-minute `simctl diagnose`
that xcodebuild runs after a failure.) The suite uses Swift Testing and covers:

* every component in isolation (encodings, usernames, PoW, padding,
  attachments, vault, key slots, items, backups, store, safety numbers,
  localization, relay client against a stub server);
* full Swift↔Swift sessions without network: bundle → PreKeySignalMessage →
  replies, out-of-order delivery, replays, identity change on send and on
  receive, one-time Kyber key deletion, last-resort reuse rejection;
* tamper tests for sealed envelopes, attachments, vault, key slots, items and backups;
* `Messenger` end to end against an in-memory relay (`FakeRelay`) that enforces
  the request shapes of §4 (e.g. a sealed send carrying `X-Auth-Token` fails);
* **cross-implementation test vectors**: the tests write
  `spec/test-vectors/swift/*.json` (simulator processes can write to the host
  file system, so no copy step is needed) and verify every category present in
  `spec/test-vectors/kotlin/`; missing Kotlin categories are reported as skipped.
  Files are only rewritten when their content changes; `sealed.json` (HPKE is
  randomized) is kept while it still verifies. `sealed-v2.json` needs pqkit,
  so `Us2usAppCore`'s `SealedV2VectorTests` writes and verifies it (Us2usKit
  tests envelope v2 with `FakeEnvelopeKem`, which has X-Wing's sizes but is no KEM). A failing Kotlin category after
  a spec change usually means one side has not regenerated yet; that is the
  point of the check.

**Live relay test.** `LiveRelayTests` runs registration, message request,
acceptance, HTTP and WebSocket delivery, typing and presence (ephemeral),
attachments, a username change, backup and restore on a "new phone" (token
rotation, unchanged safety number) and account deletion against a real relay.
It is skipped unless `RELAY_URL` is set. xcodebuild only forwards variables
with the `TEST_RUNNER_` prefix (and strips it):

```sh
TEST_RUNNER_RELAY_URL=http://127.0.0.1:3000 \
  xcodebuild test -scheme Us2usKit -destination 'platform=iOS Simulator,name=iPhone 17,OS=27.0'
```

**Live interop with Kotlin.** Two more live suites talk to a client on the
other platform through a real relay, using the echo contract of the Kotlin
`us2us-bot` (android/README.md; `EchoContractTests` pins the formats offline):

* `LiveEchoBotTests` is the initiator: it registers, finds the bot by
  username, sends a message request with proof-of-work, receives ACCEPT and
  the bot's access key, sends Turkish text, an attachment and a location and
  checks the echoes and delivery receipts, exchanges profiles and presence,
  sends ghost-mode settings and a `ConversationWipe`, and deletes its
  account. Skipped unless `BOT_STATE` (the bot's `--state` file) is set too.
* `LiveEchoResponderTests` is the responder for the reverse direction: it
  registers, writes `{"accountId", "username"}` to `ECHO_STATE` and answers
  the Kotlin `LiveEchoBotTest` until its `ConversationWipe`
  (`ECHO_TIMEOUT_SECONDS`, default 300).

```sh
TEST_RUNNER_RELAY_URL=http://127.0.0.1:3000 TEST_RUNNER_BOT_STATE=/tmp/echo-bot.json \
  xcodebuild test -scheme Us2usKit -destination 'platform=iOS Simulator,name=iPhone 17,OS=27.0' \
  -only-testing:Us2usKitTests/LiveEchoBotTests
```

`scripts/interop.sh` at the repository root runs both, with the relay and
the bot, in one command (root `README.md`).

**TLS isolation test.** `TLSIsolationTests` checks PROTOCOL.md §4.6
"Unlinkability" with the session factory `RelayClient` uses: anonymous
requests must never share a connection or resume a TLS session of the
authenticated session. It needs a local TLS server that reports connection
reuse and resumption per request, and is skipped otherwise:

```sh
ios/scripts/tls-probe.py 8443 &
TEST_RUNNER_TLS_PROBE_URL=https://127.0.0.1:8443 \
  xcodebuild test -scheme Us2usKit -destination 'platform=iOS Simulator,name=iPhone 17,OS=27.0' \
  -only-testing:Us2usKitTests/TLSIsolationTests
```

Measured on iOS 27: connections are pooled per `URLSession`; TLS 1.2 sessions
are resumed within a `URLSession` and never by another one (with and without a
delegate, ephemeral and default configurations alike); TLS 1.3 sessions were
not resumed at all, so the probe speaks TLS 1.2.

**Keychain test.** Package tests run inside Apple's `xctest` runner, which has
no keychain entitlement in the Simulator (every `SecItem*` call returns
`errSecMissingEntitlement`, -34018). `KeychainDeviceSecretTests` probes for
that and is skipped there; it runs in app-hosted test targets and on devices.
To check the Keychain provider on the Simulator anyway, run

```sh
ios/scripts/keychain-smoke.sh            # optional argument: simulator name
```

It compiles `KeychainDeviceSecretProvider` with `scripts/keychain-smoke/main.swift`
into a minimal app that carries a keychain entitlement, runs it on the
Simulator and checks store/replace/delete, `WhenUnlockedThisDeviceOnly` and
that the item is not synchronizable (exit status 0 = pass). The vault logic
itself is fully tested with `InMemoryDeviceSecretProvider`.

## Module tour

| Area | Files | Spec |
|---|---|---|
| Encodings, account ids, libsignal addresses | `Support/Encoding.swift`, `Account/AccountId.swift` | §2 |
| Usernames (normalize, validate, PBKDF2 hash) | `Username/NormalizedUsername.swift` | §3 |
| Proof-of-work (all cores, cancellable) | `ProofOfWork/ProofOfWork.swift` | §4.2 |
| Relay client, WebSocket, JSON models, errors | `Relay/*` | §2.1, §4 |
| Pre-key generation, upload entities | `Keys/PreKeys.swift` | §4.3, §4.5, §5 |
| Protocol store protocol + in-memory reference | `Store/*` | §5 |
| Content padding, builders, limits, LWW settings | `Content/*` | §5.1, brp.proto |
| Sessions, sealed envelope, sender verification, message requests | `Session/*` | §5, §6 |
| Sealed envelope v2: KEM protocol, seed, signed envelope keys, v1/v2 choice | `Session/EnvelopeKem.swift`, `EnvelopeKeyRecord.swift`, `EnvelopeKeys.swift`, `Messenger/Messenger+EnvelopeKeys.swift` | §6.5 |
| Presence ("active now": eligibility, tracker, labels) | `Session/Presence.swift` | §8.6 |
| Contact profiles (complete updates, username claims) | `Session/ContactProfile.swift` | §3.3, §8.7 |
| Profile pictures (checks), avatar records for search (KDF, AES-GCM, padding) | `Profile/ProfilePicture.swift`, `Profile/AvatarRecord.swift`, `Messenger/Messenger+Avatar.swift` | §4.12, §8.9, §8.10 |
| Delivery receipts (which messages, batching, ≤ 1000 ids) | `Session/DeliveryReceipts.swift` | §8.4 |
| Attachments (streaming AES-CBC + HMAC, P(n)) | `Attachments/AttachmentCipher.swift` | §7 |
| Secret code, vault, device secret, attempt delays | `Vault/SecretCode.swift`, `VaultFormat.swift`, `LocalVault.swift`, `DeviceSecretProvider.swift` | §5.2 |
| Vault v2 hardware step (protocol, hash-to-curve PRF) | `Vault/VaultHardwareKey.swift` (the Secure Enclave key itself is in Us2usAppCore) | §5.2 |
| dbKey, key slots, items, ghost wipe schedule | `Vault/ConversationKeys.swift` | §5.3, §8.2 |
| Account backup file | `Vault/AccountBackupFile.swift` | §5.5 |
| Safety numbers | `SafetyNumber/SafetyNumber.swift` | §5 |
| High-level facade | `Messenger/*` | all of the above |
| Turkish/English strings | `Localization/Localizer.swift`, `Resources/Localizable.xcstrings` | ARCHITECTURE "Languages" |

`NormalizedUsername` is deliberately not called `Username`: LibSignalClient
exports a `Username` type, and apps that implement a persistent store import
both modules.

What a user types (2.1, the 4.2 search, invite links) goes through the app's
`UsernameRules` (`ios/App/Sources/Domain`): trim, one leading `@` dropped,
then `NormalizedUsername.normalize`, and every §3.1 rule the result breaks,
without turning it into another name. It is the counterpart of the Kotlin
core's `UsernameRules`; both are tested against the same case table,
`spec/username-rules.json`.

## Consuming the kit from the app

* Add `ios/Us2usKit` as a local package and link the `Us2usKit` library.
  Run `scripts/fetch-libsignal.sh` once per checkout (CI: before building).
* **Startup order** (§5.4): unlock `LocalVault` → `KeySlotStore.destroyExpiredSlots()`
  → open the database with `LocalKeyDerivation.databaseKey(dek:)` →
  `Messenger.performMaintenance()` (also finishes any `LocalAccount.pendingSetup`
  left by registration or restore) → `relay.connect()` + `Messenger.run(_:deliver:)`
  until `queue_empty`, then live → `Messenger.sendPresence(PresencePolicy.online(), to:)`
  for eligible contacts (one request, §8.6). Pass an `AccountSaver` to
  `register`, `restore` and `init`: the messenger saves `LocalAccount` through it
  whenever it changes, before relying on the change. `run` retries unfinished
  relay setup after the backlog and with every `pong`.
* **Restore** (§5.5): `AccountBackupFile.import` (which already verifies every
  field, so a backup that opens is one a restore accepts) → before replacing
  anything already on the phone, `Messenger.checkBackup(_:relay:)` (one
  read-only request with the backup's token) → `Messenger.restore(from:…)`,
  which validates again, writes the contacts' identity keys as they were (an
  unaccepted change stays blocked), stores a new token it chose next to the
  backup's, rotates to it and saves the outcome, then uploads fresh keys. If
  the rotation's answer is lost, the restore returns with both tokens kept and
  none used; `Messenger.finishPendingTokenRotation()` (called by
  `performMaintenance()` and before connecting) settles it. Then create the app's contacts from
  `backup.contacts` (`presence_sharing` included) and call
  `announceProfile(_:to:)` with every accepted contact. `makeBackup` takes the
  app's contacts and fills in their identity fields from the store.
* **Profiles and receipts**: keep a `ContactProfile` per contact and replace it
  with `applying(_:)` for every `ProfileUpdate` (§8.7); show its username as
  verified only after `usernameOwner(_:)` confirmed it, checked lazily when the
  conversation opens (§3.3). Feed stored messages to a `DeliveryReceiptBatch`
  and send what `drain()` returns (per contact, ≤ 1000 ids per receipt, §8.4).
* **Profile pictures** (§8.9, §8.10): `setProfilePicture(_:showInSearch:)`
  saves the picture and "Show in search" with `LocalAccount`, then
  `syncAvatarRecord()` publishes, replaces or deletes the avatar record (also
  done after a username change, after a restore, at each `queue_empty` and by
  `performMaintenance()`). Send `ownProfileUpdate(…)` to accepted contacts when
  the picture changed. For a search result call
  `searchAvatar(username:account:)` after the exact directory hit; every
  failure is `.initials`. Photos must be made with Us2usAppCore's
  `AvatarPhotoProcessor` (≤ 256 px, no metadata).
* **Background** (§5.4): keep the socket for the 30-second grace period
  (`beginBackgroundTask`), then send `PresencePolicy.offline()` to
  `PresenceTracker.onlineContacts()` and close the connection. Run CPU-heavy
  calls (vault unlock, backup export) off the main thread.
* **Ephemeral sends** (typing, live-location ticks, presence) require the
  contact's access key; `Messenger.send(…, ephemeral: true)` refuses
  proof-of-work locally, so nothing ephemeral goes to message requests.
* **Persistent store**: implement `ProtocolStore` on SQLCipher with exactly the
  semantics of `InMemoryProtocolStore` (its tests are the contract). Commit
  the session-state changes of a decryption in the same transaction as the
  message stored by `deliver`; otherwise a crash between the two loses the
  message (libsignal rejects the redelivered copy as a duplicate).
* **Notifications are optional and off by default; no Notification Service
  Extension.** The app receives while open. Only when the user turns
  notifications on (PROTOCOL.md §4.8, §5.4) does the app register this
  phone's notification address with `RelayClient.setNotificationAddress`
  and tell its contacts (`ProfileUpdate.notify`); the relay then sends one
  fixed “New message” through Firebase, with no sender and no content, so
  there is nothing for an extension to decrypt. The kit links no Firebase:
  the app does (ios/App/README.md › Notifications).
  Overdue ghost-mode wipes run from a `BGTaskScheduler` task or at the next
  launch via `KeySlotStore.destroyExpiredSlots()`, which needs no DEK.
  In-app banners use `Localizer.current.string(.newMessage)`.
* **Extensions and the App Group.** The App Group `group.com.syconx.us2us` is
  reserved for future extensions (e.g. share extension, widget). If one ever
  links the kit, do not link the static library into both binaries: create one
  embedded dynamic framework target in the app project that links `Us2usKit`,
  and link that framework from the app and every extension, so libsignal is in
  the bundle once (Signal uses one framework for its app and extensions for the
  same reason). Pass the shared keychain access group to
  `KeychainDeviceSecretProvider(accessGroup:)` and put vault and key-slot
  files in the group container.
* **Localization**: every user-facing string the kit returns (error
  descriptions, safety-number warnings, ghost-mode notices, `NEW_MESSAGE`)
  exists in `en` and `tr`; English is the fallback. The app keeps its own
  String Catalog for its UI.
* **Licences**: ship `Vendor/LICENSE.libsignal` and
  `Vendor/acknowledgments-ios.plist` in the app's acknowledgements (AGPL-3.0-only),
  and pqkit's `LICENSE.pqkit.txt` (`ios/App/Resources/Licenses`).

## Upgrading libsignal

libsignal has no stability guarantees (≈2 breaking releases a month), so
upgrade deliberately and together with Android:

1. Pick a tag that has the `libsignal-client-ios-build-v<ver>.tar.gz.sha256`
   release asset (not every tag has an iOS prebuild); read `RELEASE_NOTES.md`
   and the annotated tag message for Swift and store-protocol changes.
2. Update `LIBSIGNAL_VERSION`, `LIBSIGNAL_TARBALL_SHA256` (first field of the
   `.sha256` asset) and `LIBSIGNAL_COMMIT` (the commit the tag points to:
   `git ls-remote https://github.com/signalapp/libsignal.git 'refs/tags/v<ver>^{}'`)
   in `scripts/fetch-libsignal.sh`.
3. `scripts/fetch-libsignal.sh --force --write-manifest`, review the diff of
   `scripts/libsignal-vendor.sha256` and commit it with the script, fix compile
   errors, run the test suite.
4. Bump `android/core` to the same version, update "libsignal version" in
   PROTOCOL.md §2, and make sure both test-vector directories still verify.
5. If the Xcode used by Signal's release runner is newer than yours, linking
   may fail on the LTO bitcode; use a current Xcode.

## Sealed envelope v2 and pqkit

Envelope v2 (PROTOCOL.md §6.5) keeps the sender hidden from the relay also
against someone who records traffic today and has a quantum computer later.
v1 seals to the recipient's X25519 identity key (libsignal HPKE); v2 is
`0x02 ‖ enc (1120) ‖ ciphertext`, HPKE with X-Wing (X25519 + ML-KEM-768),
info `BRP/sealed/v2` and aad `0x02 ‖ recipient account id`: 1087 bytes more
than v1. Receivers dispatch on the first byte, so both stay readable.

* Every account has a 32-byte envelope seed, saved with `LocalAccount` before
  it is used and carried in the account backup (field 13). Its public key is
  signed with the identity key (record `BRP/envelope-key/v1` ‖ account ‖
  createdAt ‖ key), published with `PUT /v1/keys/envelope` once per process,
  and also sent in-band: in every non-ephemeral PreKey envelope and the first
  non-ephemeral envelope to each contact.
* A contact's record is pinned (`envelope_keys`, schema v13) only if its
  signature verifies under the identity key stored for that contact, and is
  used only while that identity stays. A valid record pins when nothing is
  pinned, when it is newer, or when it has the pinned key (the newest time
  is kept); a valid older record with another key unpins (v1 is safe). In a
  message, an invalid or unparsable record unpins too, and so does a PreKey
  message without one (other than typing, presence or a live-location tick):
  that app cannot open v2. An absent or invalid record from the relay
  changes nothing. Pin writes never commit staged inbound ratchet state
  (`EncryptedDatabase.writeDetached`).
* Before the restore's key replacement deletes it, and before publishing,
  the app reads the record the relay holds for its own account and dates its
  seed after it (1 ms after another key, never more than 24 h ahead of now;
  a record not signed by our identity or dated beyond 24 h counts as none).
  The new time is saved before it is used, so a restored key supersedes the
  old phone's even if that phone's clock ran ahead. If the lookup fails, the
  key replacement stays pending and is retried.
* v2 goes to contacts with a pin, v1 to everyone else; an ephemeral v2
  envelope over 4 KiB goes as v1. Without pqkit (or if its self-test fails)
  the app publishes nothing, pins nothing, sends v1 and is never sent v2.

**pqkit** (`Us2usAppCore/Vendor/PqKit`, provenance in `SOURCE.json`) is the
us2us apps' own Rust library (`pqkit/` in this repository) on the
`hpke`, `x-wing` and `ml-kem` crates, vendored as built: the static
`PqKitFFI.xcframework` (iOS, simulator, macOS) and its generated UniFFI
`Swift/PqKit.swift`, unmodified. It is a dependency because libsignal has no
X-Wing HPKE, and because Android links the same library, so both apps produce
and open the same bytes (`spec/test-vectors/{swift,kotlin}/sealed-v2.json`).
Only `Us2usRuntime` links it (`Crypto/PqKitEnvelopeKem.swift`, loaded once and
handed to every messenger as `Messenger.Configuration.envelopeKem` by
`RelayBackendFactory`); `Us2usKit` only defines the `EnvelopeKem` protocol.
Licences: MIT OR Apache-2.0, with BSD-3-Clause (dalek, subtle) and MPL-2.0
(UniFFI runtime) code inside; the app shows `LICENSE.pqkit.txt`.

Updating the vendored copy:

1. Build it: `pqkit/scripts/build.sh apple` (needs the Rust iOS targets);
   the output is `pqkit/dist/apple/` with `pqkit/dist/MANIFEST.txt`.
2. Replace `Vendor/PqKit/PqKitFFI.xcframework` with
   `pqkit/dist/apple/PqKitFFI.xcframework` (`cp -R`, keeping the macOS
   framework's symbolic links) and `Vendor/PqKit/Swift/PqKit.swift` with
   `pqkit/dist/apple/swift/PqKit.swift`. Do not edit either.
3. Check every copied file's size and SHA-256 against `MANIFEST.txt`
   (`apple/<path>`), and record them, the commit and the toolchain in
   `SOURCE.json`.
4. Copy pqkit's licence file again if it changed (Android ships the same
   `LICENSE.pqkit.txt`), then run `Us2usAppCore`'s tests on a simulator:
   `PqKitEnvelopeKemTests`, and `SealedV2VectorTests`, which rewrites
   `spec/test-vectors/swift/sealed-v2.json` only if the existing file no
   longer verifies and checks Kotlin's.

---

## Türkçe özet

`Us2usKit`, us2us iOS uygulamasının protokol ve kriptografi katmanıdır: BRP
(docs/PROTOCOL.md), libsignal'in resmi Swift bağlaması, relay istemcisi, gizli
kod kasası ve yerel depolama şifrelemesi.

* **libsignal'i getir:** `ios/scripts/fetch-libsignal.sh`. Signal'in resmi iOS
  derlemesini (v0.105.0) indirir, SHA-256'yı doğrular, simülatör dilimlerini
  birleştirir, `Vendor/SignalFfi.xcframework` ve aynı etiketin Swift
  kaynaklarını oluşturur. İnternet yoksa `LIBSIGNAL_TARBALL` ve `LIBSIGNAL_SRC`
  ile yerel kopyalar verilebilir. `Vendor/` git'e girmez; bu yüzden etiketin
  işaret ettiği commit betikte, kopyalanan her dosyanın SHA-256 değeri de
  commit'lenen `scripts/libsignal-vendor.sha256` dosyasında sabitlenmiştir.
  `--verify` yalnızca denetler, `ios/App/scripts/archive.sh` bu denetim
  geçmeden arşiv almaz ve arşivin yanına `provenance.txt` yazar. Sürüm
  yükseltirken `--force --write-manifest` çalıştırılır ve fark incelenir.
* **Kod üretimi:** `ios/scripts/gen-proto.sh`, `brp.proto`'dan Swift kodunu
  üretir ve `common-secret-codes.txt` listesini pakete kopyalar. İkisi de
  commit'lenir; liste kayarsa bir test başarısız olur.
* **Testler:** yalnızca iOS Simülatörü'nde çalışır (macOS dilimi yok, `swift test`
  çalışmaz):
  `xcodebuild test -scheme Us2usKit -destination 'platform=iOS Simulator,name=iPhone 17,OS=27.0'`.
  Testler `spec/test-vectors/swift/` altına vektör yazar ve
  `spec/test-vectors/kotlin/` altındaki her dosyayı doğrular. Gerçek relay testi
  için `TEST_RUNNER_RELAY_URL=http://127.0.0.1:3000` verin. Kotlin yankı
  botuyla iki yönlü canlı test (`LiveEchoBotTests`, `LiveEchoResponderTests`)
  depo kökündeki `scripts/interop.sh` ile tek komutta çalışır. Keychain testi
  simülatördeki host'suz paket testlerinde yetki olmadığı için atlanır; bunun
  yerine `ios/scripts/keychain-smoke.sh` Keychain sağlayıcısını simülatörde
  yetkili küçük bir uygulamayla dener.
* **Gizli kod:** tüm yerel veriler kullanıcının hesap açarken belirlediği gizli
  koddan (ve cihaza bağlı bir sırdan) türetilen anahtarla şifrelenir; kullanıcı
  adı hiçbir yerel anahtarda kullanılmaz, bu yüzden kullanıcı adı istenildiği
  zaman değiştirilebilir. (Yalnızca aramada gösterilen profil resminin relay'deki
  kaydı kullanıcı adından türetilen bir anahtarla şifrelenir; ad değişince
  yeni adla yeniden yayınlanır, PROTOCOL.md §8.10.)
* **Kullanıcı adı kuralı:** yazılan ad (2.1, 4.2 araması, davet bağlantıları)
  uygulamanın `UsernameRules`'undan geçer: baştaki ve sondaki boşluklar ve
  baştaki tek bir `@` atılır, `NormalizedUsername.normalize` uygulanır ve
  PROTOCOL.md §3.1'in kırılan her kuralı bildirilir (3–24 karakter, harfle
  başlar, yalnızca a-z, 0-9 ve alt çizgi); ad başka bir ada çevrilmez. Kotlin
  çekirdeğindeki `UsernameRules` ile aynı `spec/username-rules.json`
  tablosuyla test edilir.
* **Yedekten geri yükleme:** yedek her alanıyla doğrulanır, yeni oturum
  anahtarı relay'den alınıp anahtar yüklemesinden önce kaydedilir
  (`AccountSaver`), yükleme başarılı olana kadar yeniden denenir; ardından
  `announceProfile` ile tüm kişilere profil gönderilir. Kabul edilmemiş bir
  güvenlik numarası değişikliği yeni telefonda da gönderimi engeller.
* **Bağlantı ayrımı:** gönderenin kimliğini gizleyen istekler ayrı bir
  `URLSession` üzerinden gider; bağlantı ve TLS oturumu kimlik doğrulamalı
  isteklerle paylaşılmaz (`TLSIsolationTests`, `ios/scripts/tls-probe.py`).
* **Uygulamada kullanım:** yerel paket olarak ekleyin. Bildirimler isteğe
  bağlıdır ve kapalı gelir; Notification Service Extension yoktur. Kullanıcı
  açmadıkça mesajlar yalnızca uygulama açıkken alınır; açarsa sunucu,
  göndereni ve içeriği olmayan tek bir “Yeni mesaj var” bildirimi yollar. İleride bir uzantı kütüphaneyi kullanırsa, uygulama ve uzantılar tek
  bir dinamik framework üzerinden bağlanmalı (App Group: `group.com.syconx.us2us`).
* **Diller:** kütüphanenin gösterdiği her metin Türkçe ve İngilizcedir;
  varsayılan İngilizcedir.
* **Mühürlü zarf v2 (kuantum sonrası):** her hesabın 32 baytlık bir zarf
  tohumu vardır (hesapla birlikte saklanır, yedeğe girer); açık anahtarı
  kimlik anahtarıyla imzalanıp relay'e yayınlanır ve mesajların içinde de
  gönderilir. İmzası doğrulanan kişilere v2 (X-Wing HPKE), diğerlerine v1
  gider; ikisi de okunur. Daha eski tarihli başka bir anahtar sabitlemeyi
  kaldırır (v1 güvenlidir). Geri yüklenen anahtar, relay'deki eski kaydın
  1 ms sonrasına tarihlenir; böylece eski telefonun saati ileride olsa da
  yeni anahtar geçerli olur.
  X-Wing, depodaki `pqkit/` kütüphanesinden derlenip
  `Us2usAppCore/Vendor/PqKit` altına olduğu gibi konmuştur (kaynak ve
  SHA-256'lar `SOURCE.json`'da); güncelleme adımları "Sealed envelope v2 and
  pqkit" bölümündedir. pqkit yüklenemezse uygulama yalnızca v1 kullanır.
* **libsignal güncellemesi:** betikteki sürüm ve SHA-256'yı değiştirin,
  `--force` ile çalıştırın, testleri koşun, Android tarafını aynı sürüme çekin.
