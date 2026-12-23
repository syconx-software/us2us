import Foundation
import Testing

@testable import us2us

// Notifications (PROTOCOL.md §4.8, Clients): off until the user turns them
// on; on only once the relay stored this phone's address; whatever fails
// leaves nothing behind; without the account that turned them on the
// registration goes too. Firebase is touched from one file, and never
// before the switch.

@MainActor
private func freshDefaults() -> UserDefaults {
    UserDefaults(suiteName: "us2us.tests.\(UUID().uuidString)")!
}

/// The model on the design's data: a simulated relay and a counted gateway.
@MainActor
private struct Setup {
    let service = DesignFixturesService(
        hasAccount: true, clock: .frozen(at: DesignFixtures.referenceDate), latency: .zero)
    let gateway = FixtureNotificationGateway()
    let defaults = freshDefaults()
    let preferences: AppPreferences
    let model: NotificationsModel

    init() {
        preferences = AppPreferences(defaults: defaults)
        model = NotificationsModel(messenger: service, preferences: preferences, gateway: gateway)
    }
}

/// Waits for work the model started on its own (an address change, a cleanup).
@MainActor
private func eventually(_ condition: () -> Bool) async {
    for _ in 0..<200 where !condition() {
        try? await Task.sleep(for: .milliseconds(5))
    }
}

// MARK: - Turning on

@Suite("Notifications · turning on")
@MainActor
struct NotificationsTurningOnTests {
    @Test func offByDefaultAndNothingIsAskedOfThePhone() {
        let setup = Setup()
        #expect(!setup.model.isOn)
        #expect(!setup.model.showsOn)
        #expect(setup.model.problem == nil)
        #expect(setup.gateway.permissionRequests == 0)
        #expect(setup.gateway.addressRequests == 0, "Firebase does not start before the switch")
        #expect(!setup.preferences.holdsNotificationRegistration)
    }

    @Test func permissionThenFirebaseThenTheRelay() async {
        let setup = Setup()
        #expect(await setup.model.turnOn())
        #expect(setup.gateway.permissionRequests == 1)
        #expect(setup.gateway.addressRequests == 1)
        #expect(setup.service.notifications.addresses == ["fixture-installation-id"])
        #expect(setup.model.isOn)
        #expect(setup.model.problem == nil)
        #expect(setup.model.activity == .idle)
        #expect(setup.preferences.holdsNotificationRegistration)
        #expect(AppPreferences(defaults: setup.defaults).holdsNotificationRegistration, "kept across launches")
    }

    @Test func aRefusedPermissionStartsNothing() async {
        let setup = Setup()
        setup.gateway.grantsPermission = false
        #expect(!(await setup.model.turnOn()))
        #expect(setup.model.problem == .permissionDenied)
        #expect(!setup.model.isOn)
        #expect(setup.gateway.addressRequests == 0, "no Firebase without the permission")
        #expect(setup.service.notifications.addresses.isEmpty)
        #expect(!setup.preferences.holdsNotificationRegistration)
    }

    @Test func aRelayWithoutNotificationsSaysSoAndLeavesNothingBehind() async {
        let setup = Setup()
        setup.service.notifications.failure = .relayUnsupported
        #expect(!(await setup.model.turnOn()))
        #expect(setup.model.problem == .relayUnsupported)
        #expect(!setup.model.isOn)
        #expect(setup.gateway.deletedRegistrations == 1, "the registration made for it is deleted")
        #expect(!setup.preferences.holdsNotificationRegistration)
    }

    @Test func noAddressFromFirebaseSendsNothingToTheRelay() async {
        let setup = Setup()
        setup.gateway.address = .failure(.failed)
        #expect(!(await setup.model.turnOn()))
        #expect(setup.model.problem == .couldNotTurnOn)
        #expect(setup.service.notifications.addresses.isEmpty)
        #expect(setup.gateway.deletedRegistrations == 1)
        #expect(!setup.preferences.holdsNotificationRegistration)
    }

    @Test func anUnreachableRelayLeavesThemOff() async {
        let setup = Setup()
        setup.service.notifications.failure = .failed
        #expect(!(await setup.model.turnOn()))
        #expect(setup.model.problem == .couldNotTurnOn)
        #expect(!setup.model.isOn)
        // The next try, with the relay back, goes through.
        setup.service.notifications.failure = nil
        #expect(await setup.model.turnOn())
        #expect(setup.model.problem == nil)
        #expect(setup.gateway.permissionRequests == 2, "asked again; the system answers what was decided")
    }

    /// An open-source build without its own Firebase project.
    @Test func aBuildWithoutAFirebaseProjectSaysSoBeforeAnythingIsAsked() async {
        let setup = Setup()
        setup.gateway.isAvailable = false
        #expect(!setup.model.canTurnOn())
        #expect(setup.model.problem == .unavailable)
        #expect(!(await setup.model.turnOn()))
        #expect(setup.gateway.permissionRequests == 0)
        #expect(setup.gateway.addressRequests == 0)
    }

    @Test func aDeletionFirebaseDidNotConfirmIsTriedAgainAtTheNextUnlock() async {
        let setup = Setup()
        setup.service.notifications.failure = .failed
        setup.gateway.deletesRegistration = false
        #expect(!(await setup.model.turnOn()))
        #expect(setup.preferences.holdsNotificationRegistration, "still marked: the deletion did not arrive")
        setup.gateway.deletesRegistration = true
        await setup.model.didUnlock()
        #expect(setup.gateway.deletedRegistrations == 2)
        #expect(!setup.preferences.holdsNotificationRegistration)
        // Nothing is left to delete at the unlock after that.
        await setup.model.didUnlock()
        #expect(setup.gateway.deletedRegistrations == 2)
    }
}

// MARK: - Turning off

@Suite("Notifications · turning off")
@MainActor
struct NotificationsTurningOffTests {
    @Test func theRelayFirstThenThisPhone() async {
        let setup = Setup()
        await setup.model.turnOn()
        let removedBefore = setup.gateway.removedDelivered
        #expect(await setup.model.turnOff())
        #expect(!setup.model.isOn)
        #expect(setup.service.notifications.removals == 1)
        #expect(setup.gateway.deletedRegistrations == 1)
        #expect(setup.gateway.removedDelivered > removedBefore, "“Yeni mesaj var” leaves the lock screen")
        #expect(!setup.preferences.holdsNotificationRegistration)
        #expect(setup.model.problem == nil)
    }

    @Test func withoutTheRelayTheyStayOn() async {
        let setup = Setup()
        await setup.model.turnOn()
        setup.service.notifications.failure = .failed
        #expect(!(await setup.model.turnOff()))
        #expect(setup.model.problem == .couldNotTurnOff)
        #expect(setup.model.isOn, "the relay still holds the address, so the phone keeps its registration")
        #expect(setup.gateway.deletedRegistrations == 0)
        #expect(setup.preferences.holdsNotificationRegistration)
        setup.model.clearProblem()
        #expect(setup.model.problem == nil)
    }

    @Test func turningOffWhatIsOffAsksNobody() async {
        let setup = Setup()
        #expect(await setup.model.turnOff())
        #expect(setup.service.notifications.removals == 0)
        #expect(setup.gateway.deletedRegistrations == 0)
    }
}

// MARK: - While on, and without the account

@Suite("Notifications · the address and the account")
@MainActor
struct NotificationsLifecycleTests {
    @Test func everyUnlockSendsTheCurrentAddressWhileOn() async {
        let setup = Setup()
        await setup.model.turnOn()
        setup.gateway.address = .success("fixture-installation-id-2")
        await setup.model.didUnlock()
        #expect(setup.service.notifications.addresses == ["fixture-installation-id", "fixture-installation-id-2"])
    }

    @Test func anUnlockWhileOffSendsNothing() async {
        let setup = Setup()
        await setup.model.didUnlock()
        #expect(setup.gateway.addressRequests == 0)
        #expect(setup.service.notifications.addresses.isEmpty)
        #expect(setup.gateway.deletedRegistrations == 0, "nothing was ever registered")
    }

    @Test func anAddressFirebaseReplacesReachesTheRelay() async {
        let setup = Setup()
        await setup.model.turnOn()
        setup.gateway.onAddressChange?("replaced-installation-id")
        await eventually { setup.service.notifications.addresses.count == 2 }
        #expect(setup.service.notifications.addresses.last == "replaced-installation-id")
    }

    @Test func anAddressChangeWhileOffIsNotSent() async {
        let setup = Setup()
        setup.gateway.onAddressChange?("stray-installation-id")
        try? await Task.sleep(for: .milliseconds(30))
        #expect(setup.service.notifications.addresses.isEmpty)
    }

    @Test func comingToTheFrontClearsWhatTheNotificationAnnounced() {
        let setup = Setup()
        setup.model.appBecameActive()
        #expect(setup.gateway.removedDelivered == 1)
    }

    @Test func aPermissionTakenBackInThePhonesSettingsIsShownWhileOn() async {
        let setup = Setup()
        await setup.model.turnOn()
        #expect(!setup.model.isBlockedBySystem)
        setup.gateway.permissionState = .denied
        await setup.model.refresh()
        #expect(setup.model.isBlockedBySystem)
        setup.gateway.permissionState = .allowed
        await setup.model.refresh()
        #expect(!setup.model.isBlockedBySystem)
    }

    @Test func aRefusalStopsBeingShownOnceThePhoneAllows() async {
        let setup = Setup()
        setup.gateway.grantsPermission = false
        await setup.model.turnOn()
        #expect(setup.model.problem == .permissionDenied)
        setup.gateway.permissionState = .allowed
        await setup.model.refresh()
        #expect(setup.model.problem == nil)
    }

    @Test func withoutTheAccountItsRegistrationGoes() async {
        let setup = Setup()
        await setup.model.turnOn()
        // The vault is gone (erased, wiped, replaced); the mark outlives it.
        setup.service.notifications.isOn = false
        setup.model.accountGone()
        await eventually { !setup.preferences.holdsNotificationRegistration }
        #expect(setup.gateway.deletedRegistrations == 1)
        #expect(!setup.preferences.holdsNotificationRegistration)
    }

    @Test func anAccountThatNeverTurnedThemOnHasNothingToDelete() async {
        let setup = Setup()
        setup.model.accountGone()
        try? await Task.sleep(for: .milliseconds(30))
        #expect(setup.gateway.deletedRegistrations == 0)
    }

    /// The setting does not move with the account (a restore, a transfer).
    @Test func aMovedAccountStartsOffAndThePageSaysWhy() async {
        let setup = Setup()
        #expect(!setup.model.stayedBehind)
        setup.model.accountArrived()
        #expect(setup.model.stayedBehind)
        #expect(AppPreferences(defaults: setup.defaults).notificationsStayedBehind)
        await setup.model.turnOn()
        #expect(!setup.model.stayedBehind, "turned on here: nothing left to explain")
        #expect(!setup.preferences.notificationsStayedBehind)
    }

    @Test func theNoteAboutAMovedAccountGoesWithTheAccount() {
        let setup = Setup()
        setup.model.accountArrived()
        setup.model.accountGone()
        #expect(!setup.preferences.notificationsStayedBehind)
    }
}

// MARK: - The app around it

@Suite("Notifications · in the app")
@MainActor
struct NotificationsAppTests {
    private func makeApp(
        gateway: FixtureNotificationGateway, defaults: UserDefaults
    ) -> (AppModel, DesignFixturesService) {
        var configuration = AppConfiguration()
        configuration.start = .chats
        let service = DesignFixturesService(
            hasAccount: true, clock: .frozen(at: DesignFixtures.referenceDate), latency: .zero)
        let app = AppModel(
            configuration: configuration, preferences: AppPreferences(defaults: defaults), messenger: service,
            notificationGateway: gateway)
        return (app, service)
    }

    @Test func erasingTheAccountDeletesItsRegistration() async {
        let gateway = FixtureNotificationGateway()
        let (app, service) = makeApp(gateway: gateway, defaults: freshDefaults())
        #expect(await app.notifications.turnOn())
        service.notifications.isOn = false
        app.forgetAccountPreferences()
        await eventually { gateway.deletedRegistrations == 1 }
        #expect(gateway.deletedRegistrations == 1)
        #expect(!app.preferences.holdsNotificationRegistration)
    }

    @Test func theAppInFrontClearsTheLockScreen() {
        let gateway = FixtureNotificationGateway()
        let (app, _) = makeApp(gateway: gateway, defaults: freshDefaults())
        app.sceneDidBecomeActive()
        #expect(gateway.removedDelivered == 1)
    }

    /// Resetting the app's preferences must not orphan a registration: the
    /// mark stays until Firebase confirmed the deletion.
    @Test func resettingPreferencesKeepsTheMarkOfARegistration() {
        let defaults = freshDefaults()
        let preferences = AppPreferences(defaults: defaults)
        preferences.holdsNotificationRegistration = true
        preferences.notificationsStayedBehind = true
        preferences.reset()
        #expect(AppPreferences(defaults: defaults).holdsNotificationRegistration)
        #expect(!AppPreferences(defaults: defaults).notificationsStayedBehind)
    }

    /// A restore and a transfer both end in 2.3: the page then says that
    /// notifications stayed on the old phone.
    @Test func aRestoredAccountIsToldThatNotificationsStayedBehind() {
        let gateway = FixtureNotificationGateway()
        let (app, _) = makeApp(gateway: gateway, defaults: freshDefaults())
        #expect(!app.notifications.stayedBehind)
        app.notifications.accountArrived()
        #expect(app.notifications.stayedBehind)
    }
}

// MARK: - The build's Firebase project and what is said

@Suite("Notifications · the build")
@MainActor
struct NotificationsBuildTests {
    private let complete: [String: Any] = [
        FirebaseProject.appIDKey: "1:1234567890:ios:0123456789abcdef",
        FirebaseProject.senderIDKey: "1234567890",
        FirebaseProject.apiKeyKey: " test-key ",
        FirebaseProject.projectIDKey: "example-project",
    ]

    @Test func allFourValuesMakeAProject() throws {
        let project = try #require(FirebaseProject(info: complete))
        #expect(project.appID == "1:1234567890:ios:0123456789abcdef")
        #expect(project.senderID == "1234567890")
        #expect(project.apiKey == "test-key", "trimmed")
        #expect(project.projectID == "example-project")
    }

    @Test(arguments: [
        FirebaseProject.appIDKey, FirebaseProject.senderIDKey, FirebaseProject.apiKeyKey, FirebaseProject.projectIDKey,
    ])
    func aMissingBlankOrUnexpandedValueMeansNoProject(key: String) {
        var info = complete
        info[key] = nil
        #expect(FirebaseProject(info: info) == nil)
        info[key] = "  "
        #expect(FirebaseProject(info: info) == nil)
        info[key] = "$(U2_FIREBASE_VALUE)"
        #expect(FirebaseProject(info: info) == nil)
        info[key] = 42
        #expect(FirebaseProject(info: info) == nil)
    }

    /// Firebase starts only when the app starts it: nothing on its own at
    /// launch, no swizzling, and the registration is by installation ID.
    @Test func firebaseStartsNothingOnItsOwn() throws {
        let info = try #require(Bundle.main.infoDictionary)
        #expect(info["FirebaseMessagingAutoInitEnabled"] as? Bool == false)
        #expect(info["FirebaseAppDelegateProxyEnabled"] as? Bool == false)
        #expect(info["FirebaseMessagingInstallationIdEnabled"] as? Bool == true)
    }

    @Test func onlyTheGatewayTouchesFirebase() throws {
        let sources = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("Sources")
        var importers: [String] = []
        let enumerator = FileManager.default.enumerator(at: sources, includingPropertiesForKeys: nil)
        while let url = enumerator?.nextObject() as? URL {
            guard url.pathExtension == "swift" else { continue }
            let text = try String(contentsOf: url, encoding: .utf8)
            if text.contains("import Firebase") { importers.append(url.lastPathComponent) }
        }
        #expect(importers == ["FirebaseNotificationGateway.swift"])
    }

    /// The lock screen says two words and nothing else, in both languages.
    @Test func theNotificationSaysOnlyNewMessage() {
        #expect(L10n.string("push.new_message", locale: Locale(identifier: "tr")) == "Yeni mesaj var")
        #expect(L10n.string("push.new_message", locale: Locale(identifier: "en")) == "New message")
    }

    /// The relay names the sound (§4.8, `aps.sound`) and the app's own
    /// notice of the grace period plays the same file; a name the bundle
    /// does not hold would fall back to the phone's default without a word.
    @Test func theNotificationPlaysTheAppsOwnSound() throws {
        #expect(LocalNewMessageNotifier.soundName == "new_message.caf")
        let url = try #require(Bundle.main.url(forResource: "new_message", withExtension: "caf"))
        let data = try Data(contentsOf: url)
        #expect(String(decoding: data.prefix(4), as: UTF8.self) == "caff")
        // 16-bit mono at 44.1 kHz behind the two chunk headers: short, as a
        // notification's sound is (past 30 seconds iOS plays its own).
        let seconds = Double(data.count - (8 + 12 + 32 + 16)) / 2 / 44_100
        #expect(seconds > 0.2 && seconds < 2)
    }

    @Test func everyNotificationTextIsInBothLanguages() throws {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("Sources/Features/Settings/Settings.xcstrings")
        let catalog = try #require(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        let strings = try #require(catalog["strings"] as? [String: [String: Any]])
        let keys = strings.keys.filter { $0.contains("notifications") }
        #expect(keys.count >= 49)
        for key in keys {
            let localizations = try #require(strings[key]?["localizations"] as? [String: Any], "\(key)")
            for language in ["tr", "en"] {
                let unit = (localizations[language] as? [String: Any])?["stringUnit"] as? [String: Any]
                let value = unit?["value"] as? String ?? ""
                #expect(!value.isEmpty, "\(key) has no \(language)")
            }
        }
        // What “Bildirimleri açmadan önce” must name: who sees what.
        let tr = Locale(identifier: "tr")
        #expect(StringTable.settings.string("notifications.before.who.platforms.body", locale: tr).contains("Firebase"))
        #expect(StringTable.settings.string("notifications.before.says.body", locale: tr).contains("Yeni mesaj var"))
    }
}
