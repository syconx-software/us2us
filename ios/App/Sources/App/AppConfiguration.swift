import Foundation

/// Launch configuration. Every flag is a launch argument so previews, UI tests
/// and design comparisons can start the app in an exact, repeatable state
/// (`xcrun simctl launch … com.syconx.us2us -U2Route conversation:deniz/5.3 -U2Theme light`).
///
/// | argument | values | effect |
/// |---|---|---|
/// | `-U2Route` | see `LaunchRoute` | opens any screen, in any drawn state (states: DEBUG) |
/// | `-U2Start` | `welcome` · `locked` · `chats` | first screen (default: from the route, else `welcome` on a fresh fixture install) |
/// | `-U2Theme` | `system` · `dark` · `light` | overrides the saved theme for this launch |
/// | `-U2Language` | `system` · `tr` · `en` | overrides the saved language for this launch |
/// | `-U2FrozenClock` | `YES` | freezes time at the design's moment (8 Oct 2026, 18:52) — counters show 23:41:07, rings and packets pause like the references |
/// | `-U2GhostUrgent` | `YES` | the design's “Ghost — last hour” variant (deniz 00:42:10) |
/// | `-U2Gallery` | `YES` · `stickers` | opens the design-system gallery · the built-in sticker gallery (DEBUG builds) |
/// | `-U2ResetPreferences` | `YES` | forgets saved theme / language |
/// | `-U2Fixtures` | `YES` | DEBUG: the design's data (`DesignFixturesService`) instead of the live service — previews, screenshots, UI tests |
/// | `-U2RelayURL` | `<url>` | DEBUG: a local relay (`http` only for loopback) instead of the production relay |
/// | `-U2Terms` | `accepted` · `ask` | DEBUG: the Terms of Use as accepted on this phone, or not yet (default: accepted with `-U2Fixtures`, else as saved) |
struct AppConfiguration: Sendable {
    enum Start: String, Sendable {
        case welcome
        case locked
        case chats
    }

    var start: Start = .welcome
    var theme: ThemePreference?
    var language: AppLanguage?
    var frozenClock = false
    var ghostUrgent = false
    /// `-U2Route`, parsed.
    var launchRoute: LaunchRoute?
    var showsGallery = false
    /// `-U2Gallery stickers`: every built-in sticker, both languages and themes.
    var showsStickerGallery = false
    /// `-U2Gallery avatars`: every preset avatar, a photo and the picker sheet.
    var showsAvatarGallery = false
    var resetPreferences = false
    /// The design's data instead of the live service (DEBUG only; Release
    /// always runs the live service).
    var usesFixtures = false
    /// The relay the live service talks to (the only network endpoint).
    var relayURL: URL = RelayEndpoint.production
    /// `-U2Terms`: the Terms of Use accepted on this phone, or not yet.
    var terms: TermsLaunchState?

    /// What this launch sets about the Terms of Use: the argument, else —
    /// for the design's data — accepted (screenshots and UI tests start
    /// where they mean to), else nothing (the saved acceptance stands).
    var termsOverride: TermsLaunchState? {
        terms ?? (usesFixtures ? .accepted : nil)
    }

    /// The main-stack screens the route opens (pushed without animation at
    /// start, or after the first unlock).
    var routePath: [AppRoute] { launchRoute?.path ?? [] }

    /// Release (App Store) builds read no launch argument at all: the live
    /// service, the production relay, the wall clock and the saved
    /// preferences only.
    static func fromLaunchArguments(_ defaults: UserDefaults = .standard) -> AppConfiguration {
        #if DEBUG
        var config = AppConfiguration()
        config.launchRoute = defaults.string(forKey: "U2Route").flatMap(LaunchRoute.init(argument:))
        if let start = defaults.string(forKey: "U2Start").flatMap(Start.init(rawValue:)) {
            config.start = start
        } else if let implied = config.launchRoute?.impliedStart {
            config.start = implied
        }
        // The lock harness always starts locked (its states live in the lock).
        if config.launchRoute?.feature == .lock { config.start = .locked }
        config.theme = defaults.string(forKey: "U2Theme").flatMap(ThemePreference.init(rawValue:))
        config.language = defaults.string(forKey: "U2Language").flatMap { value in
            switch value {
            case "tr": .turkish
            case "en": .english
            case "system": .system
            default: nil
            }
        }
        config.frozenClock = defaults.bool(forKey: "U2FrozenClock")
        config.ghostUrgent = defaults.bool(forKey: "U2GhostUrgent")
        config.showsGallery = defaults.bool(forKey: "U2Gallery")
        config.showsStickerGallery = defaults.string(forKey: "U2Gallery") == "stickers"
        config.showsAvatarGallery = defaults.string(forKey: "U2Gallery") == "avatars"
        config.resetPreferences = defaults.bool(forKey: "U2ResetPreferences")
        config.usesFixtures = defaults.bool(forKey: "U2Fixtures")
        config.relayURL = RelayEndpoint.debugOverride(defaults.string(forKey: "U2RelayURL")) ?? RelayEndpoint.production
        config.terms = defaults.string(forKey: "U2Terms").flatMap(TermsLaunchState.init(rawValue:))
        return config
        #else
        return AppConfiguration()
        #endif
    }
}

/// `-U2Route <feature>[:<target>][/<state>]` — one argument opens every
/// screen of the app, in every drawn state:
///
/// | route | opens |
/// |---|---|
/// | `onboarding:<state>` | 1.1–2.3, 7.3 from 1.1 (`1.1` … `2.3-error`, `7.3`, `restore-2.2`, `demo` …) |
/// | `lock:<state>` | 3.1–3.4 (`faceid` `touchid` `code` `typing` `wrong` `lastchance` `throttled` `forgot` `erase` `restore` `cover` `switcher`) |
/// | `chats` · `chats:<state>` | 4.1–4.4 (`4.1` `4.1-empty` `4.2` `4.2-notfound` `4.3` `4.4-link` …) |
/// | `newChat` · `newChat:<username>` | the 4.2 sheet (with that query) |
/// | `requests` · `request:<id>` | 4.3 · 4.4 over 4.3 |
/// | `conversation:<chat>[/<state>]` | 5.1–5.6 (`deniz/5.3`, `mert_k/5.2-ended` …) |
/// | `safety:<chat>[/<state>]` | 6.1–6.3, add by QR (`deniz/scan`, `deniz/verified`, `deniz/contact-scan` …) |
/// | `settings` · `settings:<state>` | 7.1–7.3, pickers, code change, Hakkında (`7.2`, `7.3-wrong`, `code-new`, `theme` …) |
/// | `backup` | 7.2 over 7.1 |
/// | `invite` · `invite:<state>` | the invite sheet over 4.1 (`edit` `edited` `copied` `sent` · `link` `link-unknown`: an invite link arrives; see `InviteHarness`) |
/// | `communities` · `community:<id>` | DEBUG with `-U2Communities YES`: Topluluklar · a community's conversation (`DesignFixtureCommunities`) |
///
/// Without `-U2Start` the route picks the start: `onboarding` → welcome,
/// `lock` → locked, everything else → chats. The full state lists are in
/// README › Launch arguments and in each feature's harness. States are read
/// only by DEBUG builds; Release opens the screen in its plain state.
struct LaunchRoute: Equatable, Sendable {
    enum Feature: String, Sendable, CaseIterable {
        case onboarding, lock, chats, newChat, requests, request, conversation, safety, settings, backup, invite
        /// DEBUG, with `-U2Communities YES`: Topluluklar · one community's conversation.
        case communities, community
    }

    let feature: Feature
    /// The chat, request or username a route is about.
    let target: String?
    /// The drawn state (a harness id such as `5.3` or `7.2-empty`).
    let state: String?

    /// The process's route (`-U2Route`), parsed once.
    /// Always `nil` in Release builds (no launch arguments there).
    static let current: LaunchRoute? = {
        #if DEBUG
            UserDefaults.standard.string(forKey: "U2Route").flatMap(LaunchRoute.init(argument:))
        #else
            nil
        #endif
    }()

    init(feature: Feature, target: String? = nil, state: String? = nil) {
        self.feature = feature
        self.target = target
        self.state = state
    }

    init?(argument: String) {
        let parts = argument.split(separator: ":", maxSplits: 1).map(String.init)
        guard let name = parts.first, let feature = Feature(rawValue: name) else { return nil }
        let rest = parts.count == 2 && !parts[1].isEmpty ? parts[1] : nil
        switch feature {
        case .conversation, .safety, .request, .community:
            guard let rest else { return nil }
            let pieces = rest.split(separator: "/", maxSplits: 1).map(String.init)
            self.init(feature: feature, target: pieces[0], state: pieces.count == 2 ? pieces[1] : nil)
        case .newChat:
            self.init(feature: feature, target: rest ?? "")
        case .onboarding, .lock, .chats, .requests, .settings, .backup, .invite, .communities:
            self.init(feature: feature, state: rest)
        }
    }

    /// The harness state when the route is `feature`'s.
    func state(for feature: Feature) -> String? {
        self.feature == feature ? state : nil
    }

    var impliedStart: AppConfiguration.Start {
        switch feature {
        case .onboarding: .welcome
        case .lock: .locked
        default: .chats
        }
    }

    /// The main-stack screens under 4.1.
    var path: [AppRoute] {
        switch feature {
        case .conversation: target.map { [.conversation($0)] } ?? []
        case .safety: target.map { [.safetyNumber($0)] } ?? []
        case .requests: [.requests]
        case .request: target.map { [.requests, .requestPreview($0)] } ?? []
        case .settings: [.settings]
        case .backup: [.settings, .backupExport]
        case .communities: [.communities]
        case .community: target.map { [.communities, .community($0)] } ?? []
        case .onboarding, .lock, .chats, .newChat, .invite: []
        }
    }
}

/// `-U2Terms` (DEBUG): the Terms of Use as accepted on this phone, or not yet.
enum TermsLaunchState: String, Sendable {
    case accepted
    /// Not accepted: 1.1's three ways in, and the app after unlocking, ask first.
    case ask
}

/// Device-level preferences that must be readable before unlocking (the lock
/// screen is themed and localized too): theme, language, screen-awake opt-in,
/// the Terms of Use version accepted on this phone and whether this phone
/// registered for notifications. Not sensitive, so they live in
/// UserDefaults; everything else is in the vault.
@Observable
@MainActor
final class AppPreferences {
    fileprivate let defaults: UserDefaults
    private static let themeKey = "u2.theme"
    private static let languageKey = "u2.language"
    private static let keepScreenOnKey = "u2.keepScreenOn"
    private static let acceptedTermsKey = "u2.acceptedTerms"
    private static let notificationRegistrationKey = "u2.notifications.registered"
    private static let notificationsStayedBehindKey = "u2.notifications.stayedBehind"

    var keepScreenOn: Bool {
        didSet { defaults.set(keepScreenOn, forKey: Self.keepScreenOnKey) }
    }

    var theme: ThemePreference {
        didSet { defaults.set(theme.rawValue, forKey: Self.themeKey) }
    }

    var language: AppLanguage {
        didSet { defaults.set(language.rawValue, forKey: Self.languageKey) }
    }

    /// The Terms of Use version accepted on this phone (`TermsOfUse.version`),
    /// `nil` before the first “Kabul ediyorum”. It stays with the phone, not
    /// the account: erasing everything does not ask again.
    var acceptedTermsVersion: String? {
        didSet { defaults.set(acceptedTermsVersion, forKey: Self.acceptedTermsKey) }
    }

    /// This phone registered with Firebase for notifications (the user
    /// turned them on here; PROTOCOL §4.8). Kept outside the vault so that
    /// the registration is deleted even when the vault that held the
    /// setting is gone (a wipe, an erase, a restore over it). It says only
    /// that notifications were turned on on this phone.
    var holdsNotificationRegistration: Bool {
        didSet { defaults.set(holdsNotificationRegistration, forKey: Self.notificationRegistrationKey) }
    }

    /// The account came to this phone by a restore or a transfer and
    /// notifications have not been turned on here: 7.1 › Bildirimler says
    /// that the setting does not move with the account.
    var notificationsStayedBehind: Bool {
        didSet { defaults.set(notificationsStayedBehind, forKey: Self.notificationsStayedBehindKey) }
    }

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        keepScreenOn = defaults.bool(forKey: Self.keepScreenOnKey)
        theme = defaults.string(forKey: Self.themeKey).flatMap(ThemePreference.init(rawValue:)) ?? .system
        language = defaults.string(forKey: Self.languageKey).flatMap(AppLanguage.init(rawValue:)) ?? .system
        acceptedTermsVersion = defaults.string(forKey: Self.acceptedTermsKey)
        holdsNotificationRegistration = defaults.bool(forKey: Self.notificationRegistrationKey)
        notificationsStayedBehind = defaults.bool(forKey: Self.notificationsStayedBehindKey)
    }

    func reset() {
        defaults.removeObject(forKey: Self.themeKey)
        defaults.removeObject(forKey: Self.languageKey)
        defaults.removeObject(forKey: Self.keepScreenOnKey)
        defaults.removeObject(forKey: SaveNoticePreference.key)
        defaults.removeObject(forKey: Self.acceptedTermsKey)
        defaults.removeObject(forKey: Self.notificationsStayedBehindKey)
        notificationsStayedBehind = false
        theme = .system
        language = .system
        keepScreenOn = false
        acceptedTermsVersion = nil
    }
}

/// The one-time explanation before the first save from a viewer (“<kişi>
/// kaydettiğini görecek”, `MediaSaver`) was acknowledged with “Kaydet”: a
/// device preference like theme and language. It only says that the
/// explanation was seen, never what was saved or from whom. It goes with
/// the account — “Her şeyi sil”, the wipe after wrong codes, a restore that
/// replaces the vault, or a launch without an account — so a new account is
/// told again.
extension AppPreferences: SaveNoticeMemory {
    var hasAcknowledgedSaveNotice: Bool {
        get { SaveNoticePreference.isAcknowledged(in: defaults) }
        set { SaveNoticePreference.setAcknowledged(newValue, in: defaults) }
    }
}
