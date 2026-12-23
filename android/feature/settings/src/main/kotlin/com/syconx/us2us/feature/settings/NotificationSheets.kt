package com.syconx.us2us.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.syconx.us2us.feature.settings.R as SettingsR
import com.syconx.us2us.ui.R
import com.syconx.us2us.ui.components.GroupedCard
import com.syconx.us2us.ui.components.GroupedSeparator
import com.syconx.us2us.ui.components.IconTile
import com.syconx.us2us.ui.components.IconTileContent
import com.syconx.us2us.ui.components.LineMark
import com.syconx.us2us.ui.components.LineMarkMetrics
import com.syconx.us2us.ui.components.SectionLabel
import com.syconx.us2us.ui.components.SheetCloseHeader
import com.syconx.us2us.ui.components.U2PrimaryButton
import com.syconx.us2us.ui.components.U2TextButton
import com.syconx.us2us.ui.components.U2TextButtonTone
import com.syconx.us2us.ui.env.LocalU2SafeArea
import com.syconx.us2us.ui.env.u2Bottom
import com.syconx.us2us.ui.icons.PhosphorGlyph
import com.syconx.us2us.ui.theme.U2Theme
import com.syconx.us2us.ui.theme.u2InnerStroke
import com.syconx.us2us.ui.tokens.U2Radius
import com.syconx.us2us.ui.tokens.U2Size
import com.syconx.us2us.ui.tokens.U2Spacing
import com.syconx.us2us.ui.tokens.U2TextStyles
import com.syconx.us2us.ui.type.U2Text

/** How “Bildirimleri açmadan önce” is opened. */
internal enum class NotificationDisclosureMode {
    /** Before turning on: “Bildirimleri aç” · “Şimdi değil”. */
    Deciding,

    /** From “Bildirim açıkken kim ne görür?”: nothing to decide. */
    Reading,
}

/**
 * “Bildirimleri açmadan önce” (PROTOCOL.md §5.4; text: docs/copy/notifications.md §3): what
 * turning notifications on shows to whom, said before anything happens. A full-height C18 sheet in
 * the Terms sheet's language: a line on what it is about; the notification itself, drawn as the
 * phone shows it; who sees what (Google, the us2us server, the contacts) as C13 rows on `bg`; what
 * stays as it is and how to go back, with “Bildirimleri aç” (C1) and “Şimdi değil” (C3) pinned
 * under the scrolling text.
 *
 * It is the only way to turn notifications on, and it comes before the system's permission
 * question. “Bildirim açıkken kim ne görür?” opens the same text to read
 * ([NotificationDisclosureMode.Reading]): a close button instead of the two.
 */
@Composable
internal fun ColumnScope.NotificationDisclosureSheet(mode: NotificationDisclosureMode, onTurnOn: () -> Unit, onClose: () -> Unit) {
    val colors = U2Theme.colors
    val deciding = mode == NotificationDisclosureMode.Deciding
    Column(
        Modifier
            .weight(1f)
            .fillMaxWidth()
            .testTag(if (deciding) NotificationTags.BEFORE else NotificationTags.WHO_SEES_WHAT),
    ) {
        if (deciding) {
            // As the Terms sheet's bar: the title alone; the way out is “Şimdi değil”, or pulling the sheet down.
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                U2Text(
                    stringResource(R.string.settings_notifications_before_title),
                    U2TextStyles.navTitle,
                    color = colors.text,
                    modifier = Modifier.semantics { heading() },
                )
            }
        } else {
            SheetCloseHeader(
                title = stringResource(R.string.settings_notifications_before_title_review),
                onClose = onClose,
                modifier = Modifier
                    .padding(horizontal = 14.dp)
                    .padding(top = 6.dp),
            )
        }
        Box(Modifier.weight(1f)) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = if (deciding) 12.dp else 0.dp)
                    .then(if (deciding) Modifier else Modifier.u2Bottom(40.dp)),
            ) {
                U2Text(
                    stringResource(if (deciding) R.string.settings_notifications_before_intro else R.string.settings_notifications_before_intro_review),
                    U2TextStyles.callout,
                    color = colors.textSecondary,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                WhatItSays(Modifier.padding(top = 20.dp))
                WhoSeesWhat(Modifier.padding(top = 22.dp))
                WhatStays(Modifier.padding(top = U2Spacing.sectionGap))
            }
            if (deciding) {
                // The text fades out above the two buttons.
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(16.dp)
                        .background(Brush.verticalGradient(listOf(colors.surface.copy(alpha = 0f), colors.surface))),
                )
            }
        }
        if (deciding) DecisionBar(onTurnOn, onNotNow = onClose)
    }
}

/** The notification as the phone shows it, and that it never says more. */
@Composable
private fun WhatItSays(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(U2Spacing.sectionLabelGap)) {
        SectionLabel(stringResource(R.string.settings_notifications_before_says_label))
        NotificationPreview()
        U2Text(
            stringResource(R.string.settings_notifications_before_says_body),
            U2TextStyles.footnote,
            color = U2Theme.colors.textSecondary,
            modifier = Modifier.padding(start = 16.dp, top = 1.dp, end = 16.dp),
        )
    }
}

@Composable
private fun WhoSeesWhat(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(U2Spacing.sectionLabelGap)) {
        SectionLabel(stringResource(R.string.settings_notifications_before_who_label))
        GroupedCard(fill = U2Theme.colors.bg) {
            // On Android the notification travels through Google alone.
            DisclosureRow(
                PhosphorGlyph.Cloud,
                stringResource(SettingsR.string.settings_android_notifications_who_google_title),
                stringResource(SettingsR.string.settings_android_notifications_who_google_body),
                id = "platforms",
            )
            GroupedSeparator()
            DisclosureRow(
                PhosphorGlyph.Database,
                stringResource(R.string.settings_notifications_before_who_server_title),
                stringResource(R.string.settings_notifications_before_who_server_body),
                id = "server",
            )
            GroupedSeparator()
            DisclosureRow(
                PhosphorGlyph.Users,
                stringResource(R.string.settings_notifications_before_who_contacts_title),
                stringResource(R.string.settings_notifications_before_who_contacts_body),
                id = "contacts",
            )
        }
    }
}

@Composable
private fun WhatStays(modifier: Modifier = Modifier) {
    GroupedCard(modifier, fill = U2Theme.colors.bg) {
        DisclosureRow(
            PhosphorGlyph.ShieldCheck,
            stringResource(R.string.settings_notifications_before_same_title),
            stringResource(R.string.settings_notifications_before_same_body),
            id = "same",
        )
        GroupedSeparator()
        DisclosureRow(
            PhosphorGlyph.ArrowBendUpLeft,
            stringResource(R.string.settings_notifications_before_undo_title),
            stringResource(R.string.settings_notifications_before_undo_body),
            id = "undo",
        )
    }
}

/**
 * C13's row for a paragraph: the tile stays on the title's line instead of floating beside the
 * middle of the text (pad 12 14, gap 13).
 */
@Composable
private fun DisclosureRow(glyph: PhosphorGlyph, title: String, detail: String, id: String) {
    val colors = U2Theme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) {}
            .testTag(NotificationTags.row(id)),
        horizontalArrangement = Arrangement.spacedBy(U2Spacing.rowGap),
        verticalAlignment = Alignment.Top,
    ) {
        IconTile(IconTileContent.Glyph(glyph))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Box(Modifier.heightIn(min = U2Size.iconTileSettings), contentAlignment = Alignment.CenterStart) {
                U2Text(title, U2TextStyles.rowTitle, color = colors.text)
            }
            U2Text(detail, U2TextStyles.captionCompact, color = colors.textSecondary)
        }
    }
}

/**
 * “Bildirimleri aç” and “Şimdi değil” (pad 12 16, on the sheet's `surface`), under the scrolling
 * text.
 */
@Composable
private fun DecisionBar(onTurnOn: () -> Unit, onNotNow: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(U2Theme.colors.surface)
            .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = LocalU2SafeArea.current.bottom(28.dp)),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        U2PrimaryButton(
            title = stringResource(R.string.settings_notifications_before_turnon),
            onClick = onTurnOn,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(NotificationTags.TURN_ON),
            glyph = PhosphorGlyph.Bell,
        )
        U2TextButton(
            title = stringResource(R.string.settings_notifications_before_notnow),
            onClick = onNotNow,
            tone = U2TextButtonTone.Accent,
            height = U2Size.textButtonS,
            modifier = Modifier.testTag(NotificationTags.NOT_NOW),
        )
    }
}

/**
 * The notification, as the phone shows it: the app's icon, “Yeni mesaj var” and “şimdi” (the same
 * words the system will show, `push_new_message`), in a card on `bg` (r22, pad 12 14, gap 12).
 */
@Composable
private fun NotificationPreview() {
    val colors = U2Theme.colors
    val shape = RoundedCornerShape(22.dp)
    val description = stringResource(R.string.settings_a11y_notifications_preview)
    Row(
        Modifier
            .fillMaxWidth()
            .testTag(NotificationTags.PREVIEW)
            .clearAndSetSemantics { contentDescription = description }
            .heightIn(min = 62.dp)
            .background(colors.bg, shape)
            .u2InnerStroke(colors.strokeCard, 1.dp, shape)
            .padding(start = 14.dp, top = 12.dp, end = 16.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIconTile()
        U2Text(stringResource(R.string.common_push_new_message), U2TextStyles.rowTitleEmphasis, Modifier.weight(1f), color = colors.text)
        U2Text(
            stringResource(R.string.settings_notifications_preview_now),
            U2TextStyles.caption,
            color = colors.textSecondary,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** The app icon in small: the line mark (two rings and the line between them) on `accent900`, 38 × 38 r9. */
@Composable
private fun AppIconTile() {
    val colors = U2Theme.colors
    val shape = RoundedCornerShape(9.dp)
    Box(
        Modifier
            .size(38.dp)
            .background(colors.accent900, shape)
            .u2InnerStroke(colors.accent800, 1.dp, shape),
        contentAlignment = Alignment.Center,
    ) {
        // The icon's proportions: the mark spans two thirds of the tile.
        LineMark(metrics = LineMarkMetrics(ringDiameter = 8.dp, ringStroke = 2.dp, width = 25.dp, barHeight = 2.dp))
    }
}

/**
 * “Bildirimler neden kapalı geliyor?” (docs/copy/notifications.md §2): a full-height C18 sheet —
 * what a notification needs from Apple and Google, the three steps us2us takes instead while they
 * are off (C13 rows with numbered tiles) and the trade-off.
 */
@Composable
internal fun ColumnScope.NotificationReasonSheet(onClose: () -> Unit) {
    val colors = U2Theme.colors
    Column(
        Modifier
            .weight(1f)
            .fillMaxWidth()
            .testTag(NotificationTags.REASON),
    ) {
        SheetCloseHeader(
            title = stringResource(R.string.settings_notifications_why_title),
            onClose = onClose,
            modifier = Modifier
                .padding(horizontal = 14.dp)
                .padding(top = 6.dp),
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = 12.dp, end = 16.dp)
                .u2Bottom(40.dp),
        ) {
            U2Text(
                stringResource(R.string.settings_notifications_why_p1),
                U2TextStyles.callout,
                color = colors.textSecondary,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            Column(Modifier.padding(top = 22.dp), verticalArrangement = Arrangement.spacedBy(U2Spacing.sectionLabelGap)) {
                SectionLabel(stringResource(R.string.settings_notifications_why_lead))
                GroupedCard(fill = colors.bg) {
                    ReasonStep(1, stringResource(R.string.settings_notifications_why_step1))
                    GroupedSeparator()
                    ReasonStep(2, stringResource(R.string.settings_notifications_why_step2))
                    GroupedSeparator()
                    ReasonStep(3, stringResource(R.string.settings_notifications_why_step3))
                }
            }
            U2Text(
                stringResource(R.string.settings_notifications_why_tradeoff),
                U2TextStyles.callout,
                color = colors.textSecondary,
                modifier = Modifier.padding(start = 8.dp, top = U2Spacing.sectionGap, end = 8.dp),
            )
        }
    }
}

/**
 * A step: the number in C13's tile (30 × 30 r8 `accent900`, Mono `accent300`) and the sentence
 * (`label15`); pad 11 14, gap 13.
 */
@Composable
private fun ReasonStep(number: Int, text: String) {
    val colors = U2Theme.colors
    val shape = RoundedCornerShape(U2Radius.iconTile)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 11.dp)
            .semantics(mergeDescendants = true) {}
            .testTag(NotificationTags.step(number)),
        horizontalArrangement = Arrangement.spacedBy(U2Spacing.rowGap),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .size(U2Size.iconTileSettings)
                .background(colors.accent900, shape)
                .u2InnerStroke(colors.accent800, 1.dp, shape),
            contentAlignment = Alignment.Center,
        ) {
            U2Text(number.toString(), U2TextStyles.monoMeta, color = colors.accent300)
        }
        Box(
            Modifier
                .weight(1f)
                .heightIn(min = U2Size.iconTileSettings),
            contentAlignment = Alignment.CenterStart,
        ) {
            U2Text(text, U2TextStyles.label15, color = colors.text)
        }
    }
}
