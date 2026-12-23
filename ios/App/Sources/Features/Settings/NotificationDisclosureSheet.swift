import SwiftUI

/// “Bildirimleri açmadan önce” (PROTOCOL.md §5.4; text:
/// docs/copy/notifications.md §3): what turning notifications on shows to
/// whom, said before anything happens. A full-height C18 sheet in the
/// Terms sheet's language — a line on what it is about; the notification
/// itself, drawn as the lock screen shows it; who sees what (Apple and
/// Google, the us2us server, the contacts) as C13 rows on `bg`; what stays
/// as it is and how to go back — with “Bildirimleri aç” (C1) and “Şimdi
/// değil” (C3) pinned under the scrolling text.
///
/// It is the only way to turn notifications on, and it comes before the
/// system's permission question. “Bildirim açıkken kim ne görür?” opens the
/// same text to read (`.reading`): a close button instead of the two.
struct NotificationDisclosureSheet: View {
    enum Mode: Equatable {
        /// Before turning on: “Bildirimleri aç” · “Şimdi değil”.
        case deciding
        /// From “Bildirim açıkken kim ne görür?”: nothing to decide.
        case reading
    }

    let mode: Mode
    let onTurnOn: () -> Void
    let onClose: () -> Void

    @Environment(\.u2SafeArea) private var safeArea

    var body: some View {
        VStack(spacing: 0) {
            header
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    Text(
                        mode == .deciding ? "notifications.before.intro" : "notifications.before.intro.review",
                        table: .settings
                    )
                    .u2Font(.callout)
                    .foregroundStyle(Color.u2.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 8)
                    whatItSays
                        .padding(.top, 20)
                    whoSeesWhat
                        .padding(.top, 22)
                    whatStays
                        .padding(.top, U2Spacing.sectionGap)
                }
                .padding(EdgeInsets(top: 12, leading: 16, bottom: mode == .deciding ? 12 : 0, trailing: 16))
                .u2Bottom(mode == .deciding ? 0 : 40)
            }
            .scrollIndicators(.hidden)
            .scrollBounceBehavior(.basedOnSize)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if mode == .deciding { decisionBar }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(mode == .deciding ? "notifications.before" : "notifications.whoSeesWhat")
    }

    // MARK: Header

    @ViewBuilder private var header: some View {
        switch mode {
        case .deciding:
            // As the Terms sheet's bar: the title alone; the way out is
            // “Şimdi değil”, or pulling the sheet down.
            Text("notifications.before.title", table: .settings)
                .u2Font(.navTitle, matchLineBox: false)
                .foregroundStyle(Color.u2.text)
                .accessibilityAddTraits(.isHeader)
                .padding(.horizontal, 20)
                .frame(height: 48)
        case .reading:
            SheetCloseHeader(title: Text("notifications.before.title.review", table: .settings), onClose: onClose)
                .padding(.horizontal, 14)
                .padding(.top, 6)
        }
    }

    // MARK: Content

    /// The notification as the lock screen shows it, and that it never says more.
    private var whatItSays: some View {
        VStack(alignment: .leading, spacing: U2Spacing.sectionLabelGap) {
            SectionLabel(Text("notifications.before.says.label", table: .settings))
            NotificationPreview()
            Text("notifications.before.says.body", table: .settings)
                .u2Font(.footnote)
                .foregroundStyle(Color.u2.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 16)
                .padding(.top, 1)
        }
    }

    private var whoSeesWhat: some View {
        VStack(alignment: .leading, spacing: U2Spacing.sectionLabelGap) {
            SectionLabel(Text("notifications.before.who.label", table: .settings))
            GroupedCard(fill: Color.u2.bg) {
                row(
                    .cloud, "notifications.before.who.platforms.title", "notifications.before.who.platforms.body",
                    id: "platforms")
                GroupedSeparator()
                row(
                    .database, "notifications.before.who.server.title", "notifications.before.who.server.body",
                    id: "server")
                GroupedSeparator()
                row(
                    .users, "notifications.before.who.contacts.title", "notifications.before.who.contacts.body",
                    id: "contacts")
            }
        }
    }

    private var whatStays: some View {
        GroupedCard(fill: Color.u2.bg) {
            row(.shieldCheck, "notifications.before.same.title", "notifications.before.same.body", id: "same")
            GroupedSeparator()
            row(.arrowBendUpLeft, "notifications.before.undo.title", "notifications.before.undo.body", id: "undo")
        }
    }

    private func row(
        _ glyph: PhosphorGlyph, _ title: LocalizedStringKey, _ detail: LocalizedStringKey, id: String
    ) -> some View {
        // C13's row for a paragraph: the tile stays on the title's line
        // instead of floating beside the middle of the text (pad 12 14, gap 13).
        HStack(alignment: .top, spacing: U2Spacing.rowGap) {
            IconTile(content: .glyph(glyph))
            VStack(alignment: .leading, spacing: 2) {
                Text(title, table: .settings)
                    .u2Font(.rowTitle)
                    .foregroundStyle(Color.u2.text)
                    .frame(minHeight: U2Size.iconTileSettings, alignment: .leading)
                Text(detail, table: .settings)
                    .u2Font(.captionCompact)
                    .foregroundStyle(Color.u2.textSecondary)
            }
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("notifications.before.\(id)")
    }

    // MARK: Decision

    /// “Bildirimleri aç” and “Şimdi değil” (pad 12 16, on the sheet's
    /// `surface`; the text fades out above them).
    private var decisionBar: some View {
        VStack(spacing: 4) {
            Button(action: onTurnOn) {
                U2ButtonLabel(Text("notifications.before.turnOn", table: .settings), glyph: .bell)
            }
            .buttonStyle(.u2Primary)
            .accessibilityIdentifier("notifications.before.turnOn")
            Button(action: onClose) { U2ButtonLabel(Text("notifications.before.notNow", table: .settings)) }
                .buttonStyle(U2TextButtonStyle(tone: .accent, height: U2Size.textButtonS))
                .accessibilityIdentifier("notifications.before.notNow")
        }
        .padding(EdgeInsets(top: 12, leading: 16, bottom: safeArea.bottom(28), trailing: 16))
        .frame(maxWidth: .infinity)
        .background(Color.u2.surface)
        .background(alignment: .top) {
            LinearGradient(
                colors: [Color.u2.surface.opacity(0), Color.u2.surface], startPoint: .top, endPoint: .bottom
            )
            .frame(height: 16)
            .offset(y: -16)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
    }
}

/// The notification, as an iPhone's lock screen shows it: the app's icon,
/// “Yeni mesaj var” and “şimdi” — the same words the system will show
/// (`push.new_message`), in a card on `bg` (r22, pad 12 14, gap 12).
private struct NotificationPreview: View {
    var body: some View {
        HStack(spacing: 12) {
            AppIconTile()
            Text("push.new_message")
                .u2Font(.rowTitleEmphasis)
                .foregroundStyle(Color.u2.text)
                .frame(maxWidth: .infinity, alignment: .leading)
            Text("notifications.preview.now", table: .settings)
                .u2Font(.caption)
                .foregroundStyle(Color.u2.textSecondary)
                .lineLimit(1)
                .fixedSize()
        }
        .padding(EdgeInsets(top: 12, leading: 14, bottom: 12, trailing: 16))
        .frame(minHeight: 62)
        .background(RoundedRectangle(cornerRadius: 22, style: .continuous).fill(Color.u2.bg))
        .u2InnerStroke(Color.u2.strokeCard, width: 1, cornerRadius: 22)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text("a11y.notifications.preview", table: .settings))
        .accessibilityIdentifier("notifications.preview")
    }
}

/// The app icon in small: the line mark (two rings and the line between
/// them) on `accent900`, 38 × 38 r9.
private struct AppIconTile: View {
    var body: some View {
        let shape = RoundedRectangle(cornerRadius: 9, style: .continuous)
        ZStack {
            shape.fill(Color.u2.accent900)
            shape.strokeBorder(Color.u2.accent800, lineWidth: 1)
            // The icon's proportions: the mark spans two thirds of the tile.
            LineMark(metrics: .init(ringDiameter: 8, ringStroke: 2, width: 25, barHeight: 2))
        }
        .frame(width: 38, height: 38)
        .accessibilityHidden(true)
    }
}

/// “Bildirimler neden kapalı geliyor?” (docs/copy/notifications.md §2): a
/// full-height C18 sheet — what a notification needs from Apple and Google,
/// the three steps us2us takes instead while they are off (C13 rows with
/// numbered tiles) and the trade-off.
struct NotificationReasonSheet: View {
    let onClose: () -> Void

    var body: some View {
        VStack(spacing: 0) {
            SheetCloseHeader(title: Text("notifications.why.title", table: .settings), onClose: onClose)
                .padding(.horizontal, 14)
                .padding(.top, 6)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    paragraph("notifications.why.p1")
                    VStack(alignment: .leading, spacing: U2Spacing.sectionLabelGap) {
                        SectionLabel(Text("notifications.why.lead", table: .settings))
                        GroupedCard(fill: Color.u2.bg) {
                            step(1, "notifications.why.step1")
                            GroupedSeparator()
                            step(2, "notifications.why.step2")
                            GroupedSeparator()
                            step(3, "notifications.why.step3")
                        }
                    }
                    .padding(.top, 22)
                    paragraph("notifications.why.tradeoff")
                        .padding(.top, U2Spacing.sectionGap)
                }
                .padding(EdgeInsets(top: 12, leading: 16, bottom: 0, trailing: 16))
                .u2Bottom(40)
            }
            .scrollIndicators(.hidden)
            .scrollBounceBehavior(.basedOnSize)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("notifications.reason")
    }

    private func paragraph(_ key: LocalizedStringKey) -> some View {
        Text(key, table: .settings)
            .u2Font(.callout)
            .foregroundStyle(Color.u2.textSecondary)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 8)
    }

    /// A step: the number in C13's tile (30 × 30 r8 `accent900`, Mono
    /// `accent300`) and the sentence (`rowTitle`); pad 11 14, gap 13.
    private func step(_ number: Int, _ key: LocalizedStringKey) -> some View {
        HStack(alignment: .top, spacing: U2Spacing.rowGap) {
            NumberTile(number: number)
            Text(key, table: .settings)
                .u2Font(.label15)
                .foregroundStyle(Color.u2.text)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, minHeight: U2Size.iconTileSettings, alignment: .leading)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 11)
        .accessibilityElement(children: .combine)
    }
}

/// C13's icon tile with a number in the glyph's place.
private struct NumberTile: View {
    let number: Int

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: U2Radius.iconTile, style: .continuous)
        ZStack {
            shape.fill(Color.u2.accent900)
            shape.strokeBorder(Color.u2.accent800, lineWidth: 1)
            Text(verbatim: "\(number)")
                .u2Font(.monoMeta, matchLineBox: false)
                .foregroundStyle(Color.u2.accent300)
        }
        .frame(width: U2Size.iconTileSettings, height: U2Size.iconTileSettings)
    }
}

#Preview("Bildirimleri açmadan önce") {
    NotificationDisclosureSheet(mode: .deciding, onTurnOn: {}, onClose: {})
        .padding(.top, 40)
        .background(Color.u2.surface)
        .environment(\.locale, Locale(identifier: "tr"))
}

#Preview("Bildirimler neden kapalı geliyor?") {
    NotificationReasonSheet(onClose: {})
        .padding(.top, 40)
        .background(Color.u2.surface)
        .environment(\.locale, Locale(identifier: "tr"))
}
