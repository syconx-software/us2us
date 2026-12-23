package com.syconx.us2us.feature.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.syconx.us2us.domain.NotificationsModel
import com.syconx.us2us.feature.settings.R as SettingsR
import com.syconx.us2us.ui.R
import com.syconx.us2us.ui.components.CenteredTitleHeader
import com.syconx.us2us.ui.components.GroupedCard
import com.syconx.us2us.ui.components.GroupedNavigationRow
import com.syconx.us2us.ui.components.GroupedSeparator
import com.syconx.us2us.ui.components.GroupedToggleRow
import com.syconx.us2us.ui.components.IconTile
import com.syconx.us2us.ui.components.IconTileContent
import com.syconx.us2us.ui.components.U2GlassIconButton
import com.syconx.us2us.ui.components.U2PrimaryButton
import com.syconx.us2us.ui.components.U2TextButton
import com.syconx.us2us.ui.components.U2TextButtonTone
import com.syconx.us2us.ui.components.text.U2DisplayText
import com.syconx.us2us.ui.env.ExternalActivityGuard
import com.syconx.us2us.ui.env.LocalAppModel
import com.syconx.us2us.ui.env.LocalExternalActivityGuard
import com.syconx.us2us.ui.env.LocalHaptics
import com.syconx.us2us.ui.env.LocalHarnessState
import com.syconx.us2us.ui.env.u2Bottom
import com.syconx.us2us.ui.icons.PhosphorGlyph
import com.syconx.us2us.ui.icons.PhosphorIcon
import com.syconx.us2us.ui.motion.U2Transitions
import com.syconx.us2us.ui.motion.u2TransitionBlur
import com.syconx.us2us.ui.nav.LocalRouter
import com.syconx.us2us.ui.screen.U2Screen
import com.syconx.us2us.ui.sheet.U2Sheet
import com.syconx.us2us.ui.sheet.U2SheetStyle
import com.syconx.us2us.ui.sheet.U2Toast
import com.syconx.us2us.ui.theme.U2Theme
import com.syconx.us2us.ui.theme.u2InnerStroke
import com.syconx.us2us.ui.tokens.U2Radius
import com.syconx.us2us.ui.tokens.U2Size
import com.syconx.us2us.ui.tokens.U2Spacing
import com.syconx.us2us.ui.tokens.U2TextStyles
import com.syconx.us2us.ui.type.U2Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Test tags of 7.1 › Bildirimler and its sheets (the iOS identifiers). */
object NotificationTags {
    const val SCREEN = "notifications.screen"
    const val BACK = "notifications.back"
    const val SWITCH = "notifications.switch"
    const val CAPTION = "notifications.caption"
    const val FOOTNOTE = "notifications.footnote"
    const val NOTE = "notifications.note"
    const val OPEN_SETTINGS = "notifications.openSettings"
    const val WHY = "notifications.why"
    const val WHO = "notifications.who"
    const val OFF_SHEET = "notifications.off"
    const val OFF_CONFIRM = "notifications.off.confirm"
    const val OFF_CANCEL = "notifications.off.cancel"

    const val BEFORE = "notifications.before"
    const val WHO_SEES_WHAT = "notifications.whoSeesWhat"
    const val PREVIEW = "notifications.preview"
    const val TURN_ON = "notifications.before.turnOn"
    const val NOT_NOW = "notifications.before.notNow"
    const val REASON = "notifications.reason"

    /** A row of “Bildirimleri açmadan önce”: `platforms`, `server`, `contacts`, `same`, `undo`. */
    fun row(id: String): String = "notifications.before.$id"

    fun step(number: Int): String = "notifications.reason.step.$number"
}

/** The sheets of 7.1 › Bildirimler. */
private enum class NotificationSheet {
    /** “Bildirimleri açmadan önce”, with “Bildirimleri aç”. */
    Before,

    /** The same text to read, while notifications are on or off. */
    WhoSeesWhat,

    /** “Bildirimler neden kapalı geliyor?” */
    Why,
}

/**
 * 7.1 › Gizlilik › Bildirimler (PROTOCOL.md §4.8; texts: docs/copy/notifications.md): one switch,
 * off until the user turns it on.
 *
 * - Switched on, nothing changes yet: “Bildirimleri açmadan önce” rises and says what becomes
 *   visible to whom. Only its “Bildirimleri aç” goes on: the switch glides over at once, the
 *   system asks its permission, and the line under the switch says “Bildirimler açılıyor…” until
 *   the relay stored the address. Whatever fails glides it back, with the reason in a note.
 * - Switched off, a floating sheet asks first: it needs the relay, and notifications stay on if
 *   the relay cannot be reached.
 * - Under the switch: what the state means; the two explanations (why they start off, who sees
 *   what) in a C13 card; what never notifies.
 */
@Composable
internal fun NotificationSettingsScreen(modifier: Modifier = Modifier) {
    val app = LocalAppModel.current
    val router = LocalRouter.current
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val guard = LocalExternalActivityGuard.current
    val harness = LocalHarnessState.current as? SettingsUiState
    val flow = rememberSettingsFlow()
    val notifications = app.notifications
    val state by notifications.state.collectAsStateWithLifecycle()

    var sheet by remember { mutableStateOf<NotificationSheet?>(null) }
    var confirmsTurningOff by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<Int?>(null) }
    val turningOff = state.activity == NotificationsModel.Activity.TurningOff

    // The switch follows the model, never the finger: on rises the sheet, off asks first.
    fun switched(value: Boolean) {
        if (state.activity != NotificationsModel.Activity.Idle || value == state.isOn) return
        if (value) {
            if (notifications.canTurnOn()) sheet = NotificationSheet.Before
        } else {
            notifications.clearProblem()
            confirmsTurningOff = true
        }
    }

    // “Bildirimleri aç”: the sheet goes, the switch glides on and the system asks its permission over this page.
    fun turnOn() {
        sheet = null
        flow.scope.launch {
            if (notifications.turnOn()) {
                haptics.success()
                toast = R.string.settings_notifications_turnedon
            } else {
                haptics.error()
            }
        }
    }

    // “Kapat”: the sheet stays, spinning, until the relay answered.
    fun turnOff() {
        flow.scope.launch {
            val turnedOff = notifications.turnOff()
            confirmsTurningOff = false
            if (turnedOff) toast = R.string.settings_notifications_turnedoff else haptics.error()
        }
    }

    LaunchedEffect(notifications) {
        notifications.refresh()
        val taken = harness?.take("notifications") ?: return@LaunchedEffect
        when (taken) {
            // What the fixtures' phone and relay were told to answer (SettingsHarness), met on the real path.
            "notifications-denied", "notifications-failed", "notifications-unsupported", "notifications-turningOn" ->
                flow.scope.launch { notifications.turnOn() }
            "notifications-unavailable", "notifications-noplay" -> notifications.canTurnOn()
            "notifications-moved" -> notifications.accountArrived()
            else -> {
                // Sheets wait for the launch to settle.
                delay(800)
                when (taken) {
                    "notifications-before" -> sheet = NotificationSheet.Before
                    "notifications-who" -> sheet = NotificationSheet.WhoSeesWhat
                    "notifications-why" -> sheet = NotificationSheet.Why
                    "notifications-off" -> confirmsTurningOff = true
                }
            }
        }
    }
    // Back from the phone's settings: the permission may have changed.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { flow.scope.launch { notifications.refresh() } }
    DisposableEffect(notifications) { onDispose { notifications.clearProblem() } }

    U2Screen(modifier.testTag(NotificationTags.SCREEN)) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            CenteredTitleHeader(
                title = stringResource(R.string.settings_notifications),
                leading = {
                    U2GlassIconButton(
                        glyph = PhosphorGlyph.CaretLeft,
                        contentDescription = stringResource(R.string.common_a11y_back),
                        onClick = router::pop,
                        modifier = Modifier.testTag(NotificationTags.BACK),
                    )
                },
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 18.dp, end = 16.dp)
                    .u2Bottom(U2Spacing.ctaBottom),
                verticalArrangement = Arrangement.spacedBy(U2Spacing.sectionGap),
            ) {
                SwitchGroup(state, onSwitched = ::switched)
                val note = note(state)
                var shownNote by remember { mutableStateOf(note) }
                if (note != null) shownNote = note
                SettingsNoticeSlot(note != null) {
                    shownNote?.let { NotificationNote(it, onOpenSettings = { openNotificationSettings(context, guard) }) }
                }
                Explanations(onWhy = { sheet = NotificationSheet.Why }, onWho = { sheet = NotificationSheet.WhoSeesWhat })
            }
        }
        SettingsStatusBarFade()
        U2Toast(message = toast?.let { stringResource(it) }, onDismiss = { toast = null })
    }

    U2Sheet(item = sheet, onDismissRequest = { sheet = null }) { shown ->
        when (shown) {
            NotificationSheet.Before ->
                NotificationDisclosureSheet(NotificationDisclosureMode.Deciding, onTurnOn = ::turnOn, onClose = { sheet = null })
            NotificationSheet.WhoSeesWhat ->
                NotificationDisclosureSheet(NotificationDisclosureMode.Reading, onTurnOn = {}, onClose = { sheet = null })
            NotificationSheet.Why -> NotificationReasonSheet(onClose = { sheet = null })
        }
    }
    U2Sheet(
        isPresented = confirmsTurningOff,
        onDismissRequest = { if (!turningOff) confirmsTurningOff = false },
        style = U2SheetStyle.Floating,
        isDismissible = !turningOff,
    ) {
        NotificationsOffConfirmation(isWorking = turningOff, onConfirm = ::turnOff, onCancel = { confirmsTurningOff = false })
    }
}

// MARK: - Pieces

/** The switch in its own card, and under it what its state means. */
@Composable
private fun SwitchGroup(state: NotificationsModel.State, onSwitched: (Boolean) -> Unit) {
    val colors = U2Theme.colors
    val fade = U2Transitions.fade()
    val caption = when {
        state.activity == NotificationsModel.Activity.TurningOn -> R.string.settings_notifications_turningon
        state.isOn -> R.string.settings_notifications_caption_on
        else -> R.string.settings_notifications_caption_off
    }
    // What never notifies, while on; on a phone the account was moved to, that the setting stayed behind.
    val footnote = when {
        state.isOn -> R.string.settings_notifications_footnote_on
        state.showsStayedBehind -> R.string.settings_notifications_footnote_newphone
        else -> null
    }
    var shownFootnote by remember { mutableStateOf(footnote) }
    if (footnote != null) shownFootnote = footnote
    Column(verticalArrangement = Arrangement.spacedBy(U2Spacing.sectionLabelGap)) {
        GroupedCard {
            GroupedToggleRow(
                tile = { IconTile(IconTileContent.Glyph(PhosphorGlyph.Bell)) },
                title = stringResource(R.string.settings_notifications_switch),
                checked = state.showsOn,
                onCheckedChange = onSwitched,
                modifier = Modifier.testTag(NotificationTags.SWITCH),
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .semantics(mergeDescendants = true) {},
        ) {
            AnimatedContent(
                targetState = caption,
                transitionSpec = { fade.enter togetherWith fade.exit },
                contentAlignment = Alignment.TopStart,
                label = "notificationsCaption",
            ) { shown ->
                U2Text(
                    stringResource(shown),
                    U2TextStyles.footnote,
                    color = colors.textSecondary,
                    modifier = Modifier
                        .then(u2TransitionBlur(fade))
                        .testTag(NotificationTags.CAPTION),
                )
            }
            AnimatedVisibility(footnote != null, enter = fade.enter, exit = fade.exit) {
                shownFootnote?.let {
                    U2Text(
                        stringResource(it),
                        U2TextStyles.footnote,
                        color = colors.textSecondary,
                        modifier = Modifier
                            .then(u2TransitionBlur(fade))
                            .padding(top = 6.dp)
                            .testTag(NotificationTags.FOOTNOTE),
                    )
                }
            }
        }
    }
}

/** Why they start off, and who sees what once they are on. */
@Composable
private fun Explanations(onWhy: () -> Unit, onWho: () -> Unit) {
    GroupedCard {
        GroupedNavigationRow(
            tile = { IconTile(IconTileContent.Glyph(PhosphorGlyph.Info)) },
            title = stringResource(R.string.settings_notifications_why),
            onClick = onWhy,
            modifier = Modifier.testTag(NotificationTags.WHY),
        )
        GroupedSeparator()
        GroupedNavigationRow(
            tile = { IconTile(IconTileContent.Glyph(PhosphorGlyph.Eye)) },
            title = stringResource(R.string.settings_notifications_who),
            onClick = onWho,
            modifier = Modifier.testTag(NotificationTags.WHO),
        )
    }
}

/** What a note says and whether the phone's settings are the way out. */
private data class NoteContent(@StringRes val message: Int, val opensSettings: Boolean = false)

/** The reason a change did not happen, or that the phone's settings hide notifications that are on. */
private fun note(state: NotificationsModel.State): NoteContent? = when (state.problem) {
    NotificationsModel.Problem.PermissionDenied -> NoteContent(R.string.settings_notifications_denied, opensSettings = true)
    NotificationsModel.Problem.RelayUnsupported -> NoteContent(R.string.settings_notifications_unsupported)
    NotificationsModel.Problem.Unavailable -> NoteContent(R.string.settings_notifications_unavailable)
    NotificationsModel.Problem.NoPlayServices -> NoteContent(SettingsR.string.settings_android_notifications_noplay)
    NotificationsModel.Problem.CouldNotTurnOn -> NoteContent(R.string.settings_notifications_failed_on)
    NotificationsModel.Problem.CouldNotTurnOff -> NoteContent(R.string.settings_notifications_failed_off)
    null -> if (state.isBlockedBySystem) NoteContent(R.string.settings_notifications_denied, opensSettings = true) else null
}

/**
 * A note under the switch (7.1's notice style: `danger·40%` outline r20, `ph:warning-circle`): why
 * a change did not happen and, when the phone's settings are the reason, the way there.
 */
@Composable
private fun NotificationNote(note: NoteContent, onOpenSettings: () -> Unit) {
    val colors = U2Theme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .u2InnerStroke(colors.dangerStrokeSoft, 1.dp, U2Radius.cardL)
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = if (note.opensSettings) 6.dp else 16.dp)
            .testTag(NotificationTags.NOTE),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        PhosphorIcon(PhosphorGlyph.WarningCircle, size = 22.dp, tint = colors.danger)
        Column(Modifier.weight(1f)) {
            // Centred on the glyph when it is a single line.
            Box(Modifier.heightIn(min = 22.dp), contentAlignment = Alignment.CenterStart) {
                U2Text(stringResource(note.message), U2TextStyles.captionTight, color = colors.text)
            }
            if (note.opensSettings) {
                U2TextButton(
                    title = stringResource(R.string.settings_notifications_opensettings),
                    onClick = onOpenSettings,
                    tone = U2TextButtonTone.Accent,
                    height = 40.dp,
                    fillsWidth = false,
                    modifier = Modifier.testTag(NotificationTags.OPEN_SETTINGS),
                )
            }
        }
    }
}

/**
 * “Bildirimler kapatılsın mı?” in a floating sheet (3.3's layout): the Doto title, what turning
 * off does, “Kapat” (C1: nothing is lost, so not in `danger`; it spins until the relay answered)
 * and “Vazgeç” (C3).
 */
@Composable
private fun NotificationsOffConfirmation(isWorking: Boolean, onConfirm: () -> Unit, onCancel: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, top = 18.dp, end = 18.dp, bottom = 28.dp)
            .testTag(NotificationTags.OFF_SHEET),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, top = 6.dp, end = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            U2DisplayText(R.string.settings_notifications_off_title, U2TextStyles.displaySheetTitle.balanced)
            U2Text(stringResource(R.string.settings_notifications_off_body), U2TextStyles.sheetBody, color = U2Theme.colors.textSecondary)
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            U2PrimaryButton(
                title = stringResource(R.string.settings_notifications_off_confirm),
                onClick = onConfirm,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(NotificationTags.OFF_CONFIRM),
                enabled = !isWorking,
                isWorking = isWorking,
            )
            U2TextButton(
                title = stringResource(R.string.common_cancel),
                onClick = onCancel,
                tone = U2TextButtonTone.Accent,
                height = U2Size.textButtonS,
                enabled = !isWorking,
                modifier = Modifier.testTag(NotificationTags.OFF_CANCEL),
            )
        }
    }
}

/** us2us's notification settings in the phone's settings (where a refused permission is allowed), under the app's guard. */
private fun openNotificationSettings(context: Context, guard: ExternalActivityGuard) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { guard.launching { context.startActivity(intent) } }
}
