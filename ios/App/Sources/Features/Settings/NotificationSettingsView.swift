import SwiftUI

/// 7.1 › Gizlilik › Bildirimler (PROTOCOL.md §4.8; texts:
/// docs/copy/notifications.md): one switch, off until the user turns it on.
///
/// * Switched on, nothing changes yet: “Bildirimleri açmadan önce” rises
///   and says what becomes visible to whom. Only its “Bildirimleri aç”
///   goes on — the switch glides over at once, the system asks its
///   permission, and the line under the switch says “Bildirimler
///   açılıyor…” until the relay stored the address. Whatever fails glides
///   it back, with the reason in a note.
/// * Switched off, a floating sheet asks first: it needs the relay, and
///   notifications stay on if the relay cannot be reached.
/// * Under the switch: what the state means; the two explanations (why
///   they start off, who sees what) in a C13 card; what never notifies.
struct NotificationSettingsView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.locale) private var locale
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase

    @State private var sheet: NotificationSheet?
    @State private var confirmsTurningOff = false
    @State private var toast: Text?

    private var notifications: NotificationsModel { model.notifications }

    var body: some View {
        let notifications = notifications
        U2Screen {
            ScrollView {
                VStack(spacing: 0) {
                    CenteredTitleHeader(Text("settings.notifications", table: .settings)) {
                        U2GlassIconButton(.caretLeft, label: Text("a11y.back"), action: model.router.pop)
                            .accessibilityIdentifier("notifications.back")
                    }
                    VStack(alignment: .leading, spacing: U2Spacing.sectionGap) {
                        switchGroup
                        if let note = note(for: notifications) {
                            NotificationNote(
                                message: note.message, opensSettings: note.opensSettings,
                                onOpenSettings: openPhoneSettings
                            )
                            .transition(.u2Rise)
                        }
                        explanations
                    }
                    .padding(EdgeInsets(top: 18, leading: 16, bottom: 0, trailing: 16))
                    .u2Bottom(U2Spacing.ctaBottom)
                    .u2Animation(U2Motion.state, value: notifications.problem)
                    .u2Animation(U2Motion.state, value: notifications.isBlockedBySystem)
                }
            }
            .scrollIndicators(.hidden)
            .overlay(alignment: .top) { SettingsStatusBarFade() }
        }
        .task {
            await notifications.refresh()
            applyHarness()
        }
        .onChange(of: scenePhase) { _, phase in
            // Back from the phone's settings: the permission may have changed.
            guard phase == .active else { return }
            Task { await notifications.refresh() }
        }
        .onDisappear(perform: notifications.clearProblem)
        .u2Toast($toast)
        .u2Sheet(item: $sheet) { sheet in
            switch sheet {
            case .before:
                NotificationDisclosureSheet(mode: .deciding, onTurnOn: turnOn) { self.sheet = nil }
            case .whoSeesWhat:
                NotificationDisclosureSheet(mode: .reading, onTurnOn: {}) { self.sheet = nil }
            case .why:
                NotificationReasonSheet { self.sheet = nil }
            }
        }
        .u2Sheet(
            isPresented: $confirmsTurningOff, style: .floating, isDismissible: notifications.activity != .turningOff
        ) {
            NotificationsOffConfirmation(
                isWorking: notifications.activity == .turningOff, onConfirm: turnOff,
                onCancel: { confirmsTurningOff = false })
        }
    }

    // MARK: Pieces

    /// The switch in its own card, and under it what its state means.
    private var switchGroup: some View {
        VStack(alignment: .leading, spacing: U2Spacing.sectionLabelGap) {
            GroupedCard {
                GroupedToggleRow(
                    tile: IconTile(content: .glyph(.bell)), title: Text("notifications.switch", table: .settings),
                    isOn: switchBinding
                )
                .accessibilityIdentifier("notifications.switch")
            }
            VStack(alignment: .leading, spacing: 6) {
                caption
                    .id(captionKey)
                    .transition(.u2Fade)
                if notifications.isOn {
                    Text("notifications.footnote.on", table: .settings)
                        .transition(.u2Fade)
                } else if notifications.stayedBehind {
                    Text("notifications.footnote.newPhone", table: .settings)
                        .transition(.u2Fade)
                }
            }
            .u2Font(.footnote)
            .foregroundStyle(Color.u2.textSecondary)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 16)
            .u2Animation(U2Motion.state, value: captionKey)
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("notifications.caption")
        }
    }

    private var caption: Text {
        switch captionKey {
        case .turningOn: Text("notifications.turningOn", table: .settings)
        case .on: Text("notifications.caption.on", table: .settings)
        case .off: Text("notifications.caption.off", table: .settings)
        }
    }

    private enum CaptionKey: Equatable {
        case off
        case turningOn
        case on
    }

    private var captionKey: CaptionKey {
        if notifications.activity == .turningOn { return .turningOn }
        return notifications.isOn ? .on : .off
    }

    /// Why they start off, and who sees what once they are on.
    private var explanations: some View {
        GroupedCard {
            GroupedNavigationRow(
                tile: IconTile(content: .glyph(.info)), title: Text("notifications.why", table: .settings)
            ) {
                sheet = .why
            }
            .accessibilityIdentifier("notifications.why")
            GroupedSeparator()
            GroupedNavigationRow(
                tile: IconTile(content: .glyph(.eye)), title: Text("notifications.who", table: .settings)
            ) {
                sheet = .whoSeesWhat
            }
            .accessibilityIdentifier("notifications.who")
        }
    }

    /// The reason a change did not happen, or that the phone's settings
    /// hide notifications that are on.
    private func note(for notifications: NotificationsModel) -> (message: Text, opensSettings: Bool)? {
        switch notifications.problem {
        case .permissionDenied: (Text("notifications.denied", table: .settings), true)
        case .relayUnsupported: (Text("notifications.unsupported", table: .settings), false)
        case .unavailable: (Text("notifications.unavailable", table: .settings), false)
        case .couldNotTurnOn: (Text("notifications.failed.on", table: .settings), false)
        case .couldNotTurnOff: (Text("notifications.failed.off", table: .settings), false)
        case nil: notifications.isBlockedBySystem ? (Text("notifications.denied", table: .settings), true) : nil
        }
    }

    // MARK: Actions

    /// The switch follows the model, never the finger: on rises the sheet,
    /// off asks first.
    private var switchBinding: Binding<Bool> {
        Binding {
            notifications.showsOn
        } set: { value in
            guard notifications.activity == .idle, value != notifications.isOn else { return }
            if value {
                guard notifications.canTurnOn() else { return }
                sheet = .before
            } else {
                notifications.clearProblem()
                confirmsTurningOff = true
            }
        }
    }

    /// “Bildirimleri aç”: the sheet goes, the switch glides on and the
    /// system asks its permission over this page.
    private func turnOn() {
        sheet = nil
        let notifications = notifications
        Task {
            guard await notifications.turnOn() else { return U2Haptics.error() }
            U2Haptics.success()
            toast = Text("notifications.turnedOn", table: .settings)
        }
    }

    /// “Kapat”: the sheet stays, spinning, until the relay answered.
    private func turnOff() {
        let notifications = notifications
        Task {
            let turnedOff = await notifications.turnOff()
            confirmsTurningOff = false
            guard turnedOff else { return U2Haptics.error() }
            toast = Text("notifications.turnedOff", table: .settings)
        }
    }

    private func openPhoneSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        openURL(url)
    }

    private func applyHarness() {
        #if DEBUG
            guard let state = SettingsHarness.take(prefix: "notifications") else { return }
            Task {
                // Sheets wait for the launch push to settle.
                try? await Task.sleep(for: .milliseconds(800))
                switch state {
                case "notifications-before": sheet = .before
                case "notifications-who": sheet = .whoSeesWhat
                case "notifications-why": sheet = .why
                case "notifications-off": confirmsTurningOff = true
                default: break
                }
            }
        #endif
    }
}

/// The sheets of 7.1 › Bildirimler.
private enum NotificationSheet: String, Identifiable, Equatable {
    /// “Bildirimleri açmadan önce”, with “Bildirimleri aç”.
    case before
    /// The same text to read, while notifications are on or off.
    case whoSeesWhat
    /// “Bildirimler neden kapalı geliyor?”
    case why

    var id: String { rawValue }
}

/// A note under the switch (7.1's notice style: `danger·40%` outline r20,
/// `ph:warning-circle`): why a change did not happen and, when the phone's
/// settings are the reason, the way there.
private struct NotificationNote: View {
    let message: Text
    let opensSettings: Bool
    let onOpenSettings: () -> Void

    var body: some View {
        HStack(alignment: .top, spacing: 14) {
            PhosphorIcon(.warningCircle, size: 22)
                .foregroundStyle(Color.u2.danger)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 0) {
                message
                    .u2Font(.captionTight)
                    .foregroundStyle(Color.u2.text)
                    .fixedSize(horizontal: false, vertical: true)
                    // Centred on the glyph when it is a single line.
                    .frame(minHeight: 22, alignment: .leading)
                if opensSettings {
                    Button(action: onOpenSettings) {
                        U2ButtonLabel(Text("notifications.openSettings", table: .settings))
                    }
                    .buttonStyle(U2TextButtonStyle(tone: .accent, height: 40, fillsWidth: false))
                    .accessibilityIdentifier("notifications.openSettings")
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(EdgeInsets(top: 16, leading: 16, bottom: opensSettings ? 6 : 16, trailing: 16))
        .u2InnerStroke(Color.u2.dangerStrokeSoft, width: 1, cornerRadius: U2Radius.cardL)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("notifications.note")
    }
}

/// “Bildirimler kapatılsın mı?” in a floating sheet (3.3's layout): the
/// Doto title, what turning off does, “Kapat” (C1 — nothing is lost, so not
/// in `danger`; it spins until the relay answered) and “Vazgeç” (C3).
private struct NotificationsOffConfirmation: View {
    let isWorking: Bool
    let onConfirm: () -> Void
    let onCancel: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            VStack(alignment: .leading, spacing: 10) {
                U2DisplayText(
                    StringTable.settings.resource("notifications.off.title"), style: .displaySheetTitle.balanced)
                Text("notifications.off.body", table: .settings)
                    .u2Font(.sheetBody)
                    .foregroundStyle(Color.u2.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(EdgeInsets(top: 6, leading: 4, bottom: 0, trailing: 4))
            VStack(spacing: 8) {
                Button(action: onConfirm) {
                    U2ButtonLabel(Text("notifications.off.confirm", table: .settings), isWorking: isWorking)
                }
                .buttonStyle(.u2Primary)
                .disabled(isWorking)
                .accessibilityIdentifier("notifications.off.confirm")
                Button(action: onCancel) { U2ButtonLabel(Text("common.cancel")) }
                    .buttonStyle(U2TextButtonStyle(tone: .accent, height: U2Size.textButtonS))
                    .disabled(isWorking)
                    .accessibilityIdentifier("notifications.off.cancel")
            }
        }
        .padding(EdgeInsets(top: 18, leading: 18, bottom: 28, trailing: 18))
    }
}

#Preview("7.1 · Bildirimler") {
    let model = AppModel.preview()
    return NotificationSettingsView()
        .environment(model)
        .environment(\.locale, model.locale)
}
