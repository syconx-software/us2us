import Foundation

/// Screens pushed on the main stack (rooted at 4.1 Sohbetler) — flows.md › Map.
enum AppRoute: Hashable, Sendable {
    /// 5.1 Sohbet.
    case conversation(ChatID)
    /// 4.3 Mesaj istekleri.
    case requests
    /// 4.4 İstek önizleme.
    case requestPreview(RequestID)
    /// 6.1 Güvenlik numarası.
    case safetyNumber(ChatID)
    /// 7.1 Ayarlar.
    case settings
    /// 7.1 › a picker row (proposed: C13 cards with a check mark).
    case settingsPicker(SettingsPicker)
    /// 7.2 Yedeği dışa aktar.
    case backupExport
    /// 7.1 › Gizli kodu değiştir, Engellenenler, Hakkında, (DEBUG) 7.3.
    case settingsPage(SettingsPage)
    /// Topluluklar (proposed): the account's communities, search, create, invitations.
    case communities
    /// One community's conversation.
    case community(CommunityID)

    /// Edge-swipe back is allowed everywhere on the main stack (flows.md › Back behaviour).
    var allowsSwipeBack: Bool { true }
}

/// Screens of onboarding (01–02), pushed after the paged welcome.
enum OnboardingRoute: Hashable, Sendable {
    /// 2.1 Kullanıcı adı.
    case username
    /// 2.2 Gizli kod.
    case secretCode
    /// 2.3 Geri dönüş yok.
    case noWayBack
    /// 7.3 Yedekten geri yükle (new device).
    case restore
    /// “Eski telefondan taşı”: this phone's code, read by the old phone (PROTOCOL.md §5.6).
    case transferReceive
}

/// The pages of section 07 beyond 7.1 itself and its pickers.
enum SettingsPage: Hashable, Sendable {
    /// 7.2 Yedeği dışa aktar (pushed as `AppRoute.backupExport`).
    case backupExport
    /// 7.1 › Gizli kodu değiştir: current code (3.2 layout) → new code ×2 (2.2 layout).
    case changeCode
    /// 7.1 › “Face ID ile aç” turned on while it is off: the code once (3.2
    /// layout, proposed), so the biometric key can wrap the vault key.
    case enableFaceID
    /// 7.1 › Hakkında: version, privacy, licences.
    case about
    /// 7.1 › Gizlilik › Engellenenler (proposed): everyone blocked, also
    /// without a chat, each with “Engeli kaldır”.
    case blocked
    /// 7.1 › Gizlilik › Bildirimler: off until turned on here, after
    /// “Bildirimleri açmadan önce” (PROTOCOL.md §4.8).
    case notifications
    /// 7.3 Yedekten geri yükle. Production entry points are 1.1 and 3.3;
    /// inside settings only the DEBUG harness opens it.
    case restore
    /// 7.1 › Yeni telefona taşı (PROTOCOL.md §5.6).
    case transferSend
}

/// The 7.1 rows that open a picker.
enum SettingsPicker: String, Hashable, Sendable, CaseIterable {
    case presence
    case autoLock
    case defaultGhost
    case defaultDisappearing
    case theme
    case language
}
