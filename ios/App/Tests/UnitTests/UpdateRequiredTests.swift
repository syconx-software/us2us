import Foundation
import Testing
import Us2usRuntime

@testable import us2us

// An app the relay no longer serves (PROTOCOL §2.2): the relay's `426
// app_update_required` reaches the screens as its own state, and “Güncelleme
// gerekli” covers everything — onboarding too — with one way out, the App
// Store.

@MainActor
private func makeApp(start: AppConfiguration.Start, hasAccount: Bool) -> (AppModel, DesignFixturesService) {
    var configuration = AppConfiguration()
    configuration.start = start
    let defaults = UserDefaults(suiteName: "us2us.tests.\(UUID().uuidString)")!
    let service = DesignFixturesService(
        hasAccount: hasAccount, clock: .frozen(at: DesignFixtures.referenceDate), latency: .zero)
    let app = AppModel(configuration: configuration, preferences: AppPreferences(defaults: defaults), messenger: service)
    return (app, service)
}

@Suite("Update required")
@MainActor
struct UpdateRequiredTests {
    @Test("the runtime's update-required line is its own state; the others are unchanged")
    func connectionMapping() {
        #expect(LiveMapping.connection(.init(ConnectionStatus.updateRequired)) == .updateRequired)
        #expect(LiveMapping.connection(.init(ConnectionStatus.suspended)) == .suspended)
        #expect(LiveMapping.connection(.init(ConnectionStatus.revoked)) == .revoked)
        #expect(LiveMapping.connection(.init(ConnectionStatus.open)) == .open)
    }

    @Test("the notice covers the unlocked app, and the Terms of Use stay under it")
    func noticeOverTheApp() {
        let (app, service) = makeApp(start: .chats, hasAccount: true)
        #expect(!app.showsUpdateRequired)
        #expect(app.requiresTermsAcceptance, "a fresh phone has not accepted the terms")
        service.setConnection(.updateRequired)
        #expect(app.showsUpdateRequired)
        #expect(!app.showsAccountSuspended, "not the suspension notice")
        service.setConnection(.suspended)
        #expect(!app.showsUpdateRequired)
        #expect(app.showsAccountSuspended)
    }

    @Test("the notice covers onboarding as well")
    func noticeOverOnboarding() {
        let (app, service) = makeApp(start: .welcome, hasAccount: false)
        #expect(app.phase == .onboarding)
        #expect(!app.showsUpdateRequired)
        service.setConnection(.updateRequired)
        #expect(app.showsUpdateRequired)
    }

    @Test("its one action opens the app's App Store page")
    func storePage() {
        #expect(UpdateRequiredView.appStoreURL.absoluteString == "https://apps.apple.com/app/id6820878567")
    }
}
