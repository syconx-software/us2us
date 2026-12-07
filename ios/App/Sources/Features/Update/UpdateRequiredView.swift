import SwiftUI
import UIKit

extension AppModel {
    /// The relay no longer serves this version of the app (PROTOCOL §2.2):
    /// “Güncelleme gerekli” covers everything — onboarding, the unlocked app —
    /// for the rest of the process. Nothing is retried and nothing on this
    /// phone is deleted; what waits to be sent goes out from the updated app.
    var showsUpdateRequired: Bool {
        messenger.connection == .updateRequired
    }
}

/// “Güncelleme gerekli” (proposed): the relay answered `426
/// app_update_required` to a request or refused the WebSocket upgrade with
/// `426` (PROTOCOL §2.2). In AccountSuspendedView's language — the 52 pt
/// badge, the Doto title, the sentence in `calloutL` — with one action:
/// the app's page in the App Store. Nothing can be dismissed; an update
/// starts the app again without it.
struct UpdateRequiredView: View {
    /// The app's App Store page (`APP_STORE_URL` of the website).
    static let appStoreURL = URL(string: "https://apps.apple.com/app/id6820878567")!

    @Environment(\.locale) private var locale
    @Environment(\.openURL) private var openURL

    var body: some View {
        U2Screen(background: Color.u2.bg) {
            OnboardingFitOrScroll {
                VStack(spacing: 0) {
                    notice
                        .padding(.horizontal, U2Spacing.screenGutterL)
                        .u2Top(106)

                    Spacer(minLength: 28)

                    Button {
                        openURL(Self.appStoreURL)
                    } label: {
                        Text("update.action")
                    }
                    .buttonStyle(.u2Primary)
                    .accessibilityIdentifier("update.action")
                    .padding(.horizontal, U2Spacing.screenGutterS)
                    .u2Bottom(U2Spacing.ctaBottomOnboarding)
                }
            }
        }
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("update.screen")
        .onAppear(perform: announce)
    }

    private var notice: some View {
        VStack(spacing: 16) {
            PhosphorIcon(.warningCircle, size: 24)
                .foregroundStyle(Color.u2.accent)
                .frame(width: U2Size.lockIcon, height: U2Size.lockIcon)
                .background(Circle().fill(Color.u2.accent.opacity(0.12)))
                .accessibilityHidden(true)
            U2DisplayText(
                verbatim: L10n.string("update.title", locale: locale),
                style: .displayTitleXS.balanced, alignment: .center, isHeader: true)
            Text("update.message")
                .u2Font(.calloutL)
                .foregroundStyle(Color.u2.textSecondary)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: 340)
                .accessibilityIdentifier("update.message")
        }
    }

    /// VoiceOver hears what happened as soon as the screen is there.
    private func announce() {
        guard UIAccessibility.isVoiceOverRunning else { return }
        let text = L10n.string("update.title", locale: locale) + " " + L10n.string("update.message", locale: locale)
        UIAccessibility.post(notification: .announcement, argument: text)
    }
}

#Preview("Güncelleme gerekli") {
    UpdateRequiredView()
        .environment(\.locale, Locale(identifier: "tr"))
}
