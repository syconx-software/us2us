// us2us — AGPL-3.0-only

import Foundation
import Testing
import Us2usKit
import Us2usStorage

@testable import Us2usRuntime

/// Notifications (PROTOCOL.md §4.8, §5.4): off unless the user turns them
/// on; on only while the relay holds this phone's address; the contacts are
/// told in the profile; and only messages to a contact who asked are marked.
@Suite("Notifications (§4.8)")
@MainActor
struct NotificationTests {
    static let token = "fcm-registration-token:APA91b_example-0123456789abcdef"
    static let password = "yedek-parolasi-42"
    static let restoredCode = "730415"

    private func profiles(_ fixture: EngineFixture, to peer: AccountId) -> [BRPProfileUpdate] {
        fixture.backend.sent(to: peer).compactMap { sent -> BRPProfileUpdate? in
            if case .profile(let update)? = sent.control { return update }
            return nil
        }
    }

    @Test("off by default: no address, nothing marked, and the profile says so")
    func offByDefault() async throws {
        let fixture = try EngineFixture()
        await fixture.start()
        let peer = try fixture.acceptedContact()
        #expect(await fixture.engine.currentSettings().notifications == false)
        #expect(await fixture.engine.notificationAddress() == nil)

        try await fixture.engine.send(.text("merhaba"), to: peer)
        try await eventually { fixture.backend.sent(to: peer).contains { $0.data != nil } }
        #expect(fixture.backend.sent(to: peer).allSatisfy { !$0.notify })
        try await fixture.engine.updateUserSettings { $0.displayName = "Selin" }
        try await eventually { !self.profiles(fixture, to: peer).isEmpty }
        #expect(profiles(fixture, to: peer).allSatisfy { !$0.notify })
        #expect(fixture.backend.notificationAddressWrites.isEmpty)
        await fixture.engine.stop()
    }

    @Test("turning them on stores the address first, then tells the accepted contacts; off undoes both")
    func onAndOff() async throws {
        let fixture = try EngineFixture()
        await fixture.start()
        let peer = try fixture.acceptedContact()

        try await fixture.engine.registerNotificationAddress(Self.token)
        #expect(fixture.backend.notificationAddress == Self.token)
        #expect(await fixture.engine.currentSettings().notifications)
        #expect(await fixture.engine.notificationAddress() == Self.token)
        try await eventually { self.profiles(fixture, to: peer).last?.notify == true }
        let announced = profiles(fixture, to: peer).count

        // The same token again (every launch): nothing is sent, nobody is told again.
        try await fixture.engine.registerNotificationAddress(Self.token)
        await settle()
        #expect(fixture.backend.notificationAddressWrites == [Self.token])
        #expect(profiles(fixture, to: peer).count == announced)

        // Firebase issued a new one: the relay gets it, the contacts hear nothing new.
        try await fixture.engine.registerNotificationAddress(Self.token + "-2")
        await settle()
        #expect(fixture.backend.notificationAddressWrites == [Self.token, Self.token + "-2"])
        #expect(profiles(fixture, to: peer).count == announced)

        try await fixture.engine.turnNotificationsOff()
        #expect(fixture.backend.notificationAddress == nil)
        #expect(await fixture.engine.currentSettings().notifications == false)
        #expect(await fixture.engine.notificationAddress() == nil)
        try await eventually { self.profiles(fixture, to: peer).count == announced + 1 }
        #expect(profiles(fixture, to: peer).last?.notify == false)

        // Off again when already off: nothing to do.
        try await fixture.engine.turnNotificationsOff()
        await settle()
        #expect(profiles(fixture, to: peer).count == announced + 1)
        await fixture.engine.stop()
    }

    @Test("nothing stays half-on: a relay that cannot store or forget the address changes nothing")
    func relayFailures() async throws {
        let fixture = try EngineFixture()
        await fixture.start()
        let peer = try fixture.acceptedContact()

        // A relay without a Firebase key answers 404.
        fixture.backend.failNextNotificationAddressCall(with: .server(status: 404, code: .notFound, message: nil))
        await #expect(throws: RelayError.self) { try await fixture.engine.registerNotificationAddress(Self.token) }
        #expect(await fixture.engine.currentSettings().notifications == false)
        #expect(await fixture.engine.notificationAddress() == nil)
        await settle()
        #expect(profiles(fixture, to: peer).isEmpty)

        try await fixture.engine.registerNotificationAddress(Self.token)
        try await eventually { self.profiles(fixture, to: peer).last?.notify == true }
        let announced = profiles(fixture, to: peer).count

        // No connection while turning them off: they stay on, the user is not told "off".
        fixture.backend.failNextNotificationAddressCall(with: .network(.notConnectedToInternet))
        await #expect(throws: RelayError.self) { try await fixture.engine.turnNotificationsOff() }
        #expect(await fixture.engine.currentSettings().notifications)
        #expect(fixture.backend.notificationAddress == Self.token)
        await settle()
        #expect(profiles(fixture, to: peer).count == announced)

        // A settings change alone can never turn them on or off.
        try await fixture.engine.updateUserSettings { $0.notifications = false }
        #expect(await fixture.engine.currentSettings().notifications)
        await fixture.engine.stop()
    }

    @Test("only messages to a contact who asked are marked, and what the contact last said counts")
    func marking() async throws {
        let fixture = try EngineFixture()
        await fixture.start()
        let asking = try fixture.acceptedContact()
        let quiet = try fixture.acceptedContact()
        var update = BRPProfileUpdate()
        update.displayName = "Deniz"
        update.presenceSharing = true
        update.notify = true
        update.updatedAt = fixture.clock.now().millisecondsSince1970
        try await fixture.receive(BRPContent(control: .profile(update)), from: asking)
        #expect(try fixture.contact(asking)?.profile.notify == true)

        try await fixture.engine.send(.text("orada mısın?"), to: asking)
        try await fixture.engine.send(.text("selam"), to: quiet)
        try await eventually {
            fixture.backend.sent(to: asking).contains { $0.data != nil }
                && fixture.backend.sent(to: quiet).contains { $0.data != nil }
        }
        #expect(fixture.backend.sent(to: asking).filter { $0.data != nil }.allSatisfy { $0.notify })
        #expect(fixture.backend.sent(to: quiet).allSatisfy { !$0.notify })

        // A receipt, a typing indicator and our own profile to the same contact are never marked.
        try await fixture.receive(.textMessage("buradayım"), from: asking)
        await fixture.engine.setTyping(true, peer: asking)
        try await fixture.engine.updateUserSettings { $0.displayName = "Selin" }
        try await eventually {
            let sent = fixture.backend.sent(to: asking)
            return sent.contains { $0.receipt != nil } && sent.contains { $0.isProfile }
                && sent.contains { $0.ephemeral }
        }
        #expect(fixture.backend.sent(to: asking).filter { $0.data == nil }.allSatisfy { !$0.notify })

        // The contact turned notifications off: the next message goes unmarked.
        update.notify = false
        update.updatedAt += 1000
        try await fixture.receive(BRPContent(control: .profile(update)), from: asking)
        let before = fixture.backend.sent(to: asking).count
        try await fixture.engine.send(.text("peki"), to: asking)
        try await eventually { fixture.backend.sent(to: asking).dropFirst(before).contains { $0.data != nil } }
        #expect(fixture.backend.sent(to: asking).dropFirst(before).allSatisfy { !$0.notify })
        await fixture.engine.stop()
    }

    @Test("a message that waited in the queue is marked by what the contact says when it is sent")
    func queuedSends() async throws {
        let fixture = try EngineFixture()
        await fixture.start()
        let peer = try fixture.acceptedContact()
        // The first attempt fails; the message waits for its retry.
        fixture.backend.failNextSend(to: peer, with: RelayError.network(.timedOut))
        try await fixture.engine.send(.text("duydun mu?"), to: peer)
        await settle()
        #expect(fixture.backend.sent(to: peer).isEmpty)

        var update = BRPProfileUpdate()
        update.notify = true
        update.updatedAt = fixture.clock.now().millisecondsSince1970
        try await fixture.receive(BRPContent(control: .profile(update)), from: peer)
        fixture.clock.advance(by: 120)
        try await eventually("the queued message") { fixture.backend.sent(to: peer).contains { $0.data != nil } }
        #expect(fixture.backend.sent(to: peer).first { $0.data != nil }?.notify == true)
        await fixture.engine.stop()
    }

    @Test("a message request is never marked, whatever the stranger's profile would say")
    func requestsAreNeverMarked() async throws {
        let fixture = try EngineFixture()
        await fixture.start()
        let bob = AccountId(uuid: UUID())
        fixture.backend.register("bob_02", as: bob)
        _ = try await fixture.engine.startConversation(username: try NormalizedUsername("bob_02"))
        try await fixture.engine.send(.text("hey bob"), to: bob)
        try await eventually { !fixture.backend.sent(to: bob).isEmpty }
        #expect(fixture.backend.sent(to: bob).allSatisfy { !$0.notify })
        await fixture.engine.stop()
    }

    @Test("the setting lives in the vault of this phone: it survives a relaunch, encrypted")
    func survivesARelaunch() async throws {
        let fixture = try RuntimeFixture()
        try await fixture.onboard()
        #expect(fixture.runtime.settings.notifications == false)
        try await fixture.runtime.registerNotificationAddress(Self.token)
        #expect(fixture.runtime.settings.notifications)
        #expect(fixture.backend.notificationAddress == Self.token)

        await fixture.runtime.lockNow()
        // Locked: the runtime cannot change it, in either direction.
        await #expect(throws: RuntimeError.locked) { try await fixture.runtime.turnNotificationsOff() }
        await #expect(throws: RuntimeError.locked) { try await fixture.runtime.registerNotificationAddress(Self.token) }
        fixture.relaunch()
        try await fixture.runtime.unlock(code: RuntimeFixture.code)
        #expect(fixture.runtime.settings.notifications)
        // The same token after the relaunch is not sent again.
        try await fixture.runtime.registerNotificationAddress(Self.token)
        #expect(fixture.backend.notificationAddressWrites == [Self.token])

        // Neither the setting nor the address is readable in the state file.
        let state = fixture.environment.directories.runtime.appendingPathComponent(RuntimeStateFile.fileName)
        let bytes = try Data(contentsOf: state)
        #expect(bytes.range(of: Data(Self.token.utf8)) == nil)
        #expect(bytes.range(of: Data("notifications".utf8)) == nil)

        try await fixture.runtime.turnNotificationsOff()
        #expect(fixture.runtime.settings.notifications == false)
        #expect(fixture.backend.notificationAddress == nil)
    }

    @Test("a restore on a new phone starts with notifications off, and still knows which contacts asked")
    func restoredOnANewPhone() async throws {
        let old = try RuntimeFixture()
        try await old.onboard()
        let peer = try old.acceptedContact()
        let oldStorage = try #require(old.runtime.session?.storage)
        try oldStorage.write { tx in
            try tx.contacts.setProfile(
                ContactProfile(displayName: "Deniz", presenceSharing: true, notify: true), for: peer)
        }
        try await old.runtime.registerNotificationAddress(Self.token)
        #expect(old.runtime.settings.notifications)

        let contacts = try oldStorage.read { try AccountBackupService.backupContacts($0) }
        let backup = old.backend.fullBackup(displayName: "Selin", contacts: contacts)
        let file = old.directory.url.appendingPathComponent("backup.brpb")
        try AccountBackupFile.export(backup, password: Self.password).write(to: file)

        let newPhone = try RuntimeFixture()
        try await newPhone.runtime.restore(
            backupFile: file, password: Self.password, code: Self.restoredCode, confirmation: Self.restoredCode)
        #expect(newPhone.runtime.lockState == .unlocked)
        // The setting belongs to the phone: off here, and no address was sent for this one.
        #expect(newPhone.runtime.settings.notifications == false)
        #expect(newPhone.backend.notificationAddressWrites.isEmpty)
        // What the contact asked for came along with its profile.
        let restored = try #require(newPhone.runtime.session?.storage)
        #expect(try restored.read { try $0.contacts.get(peer) }?.profile.notify == true)
    }

    // MARK: The local notification of the background grace period (§5.4)

    @Test("still receiving in the background: one local notification per background period, for visible messages only")
    func localNotificationInTheGracePeriod() async throws {
        let notifier = RecordingAwayNotifier()
        let fixture = try RuntimeFixture(awayNotifier: notifier)
        try await fixture.onboard()
        try await fixture.connect()
        let deniz = try fixture.acceptedContact()
        try await fixture.runtime.registerNotificationAddress(Self.token)

        // In front and unlocked: the in-app banner, never a notification.
        fixture.push(.textMessage("ön planda"), from: deniz)
        try await eventually { fixture.runtime.chats.first { $0.id == deniz }?.unreadCount == 1 }
        #expect(notifier.count == 0)

        fixture.runtime.scenePhaseChanged(.background)
        #expect(fixture.runtime.lockState == .locked)
        // A reaction is not what a notification announces.
        var reaction = BRPReaction()
        reaction.targetMessageID = RandomId.make()
        reaction.emoji = "👍"
        fixture.push(.data(.reaction(reaction)), from: deniz)
        // Neither is a first message from someone not accepted yet.
        let stranger = AccountId(uuid: UUID())
        let storage = try #require(fixture.runtime.session?.storage)
        try storage.write { tx in
            try tx.contacts.create(stranger, state: .incomingRequest, now: fixture.clock.now())
        }
        fixture.push(.textMessage("tanışalım mı"), from: stranger)
        fixture.push(.textMessage("arka planda"), from: deniz)
        try await eventually { notifier.count == 1 }
        // Once per background period, like the relay's own.
        fixture.push(.textMessage("bir tane daha"), from: deniz)
        try await eventually { fixture.backend.latestStream?.delivered.count == 5 }
        await settle()
        #expect(notifier.count == 1)

        // Back and unlocked, then away again: the next period announces again.
        fixture.runtime.scenePhaseChanged(.active)
        try await fixture.runtime.unlock(code: RuntimeFixture.code)
        fixture.runtime.scenePhaseChanged(.background)
        fixture.push(.textMessage("ikinci kez"), from: deniz)
        try await eventually { notifier.count == 2 }
    }

    @Test("no local notification while notifications are off")
    func noLocalNotificationWhenOff() async throws {
        let notifier = RecordingAwayNotifier()
        let fixture = try RuntimeFixture(awayNotifier: notifier)
        try await fixture.onboard()
        try await fixture.connect()
        let deniz = try fixture.acceptedContact()
        fixture.runtime.scenePhaseChanged(.background)
        fixture.push(.textMessage("arka planda"), from: deniz)
        try await eventually { fixture.backend.latestStream?.delivered.count == 1 }
        await settle()
        #expect(notifier.count == 0)

        // Turned on and off again: still none.
        fixture.runtime.scenePhaseChanged(.active)
        try await fixture.runtime.unlock(code: RuntimeFixture.code)
        try await fixture.runtime.registerNotificationAddress(Self.token)
        try await fixture.runtime.turnNotificationsOff()
        fixture.runtime.scenePhaseChanged(.background)
        fixture.push(.textMessage("yine"), from: deniz)
        try await eventually { fixture.backend.latestStream?.delivered.count == 2 }
        await settle()
        #expect(notifier.count == 0)
    }
}

/// Counts the local notifications the runtime asked for.
final class RecordingAwayNotifier: AwayMessageNotifying, @unchecked Sendable {
    private let calls = LockedState(0)
    var count: Int { calls.withLock { $0 } }
    func messageArrivedWhileAway() { calls.withLock { $0 += 1 } }
}
