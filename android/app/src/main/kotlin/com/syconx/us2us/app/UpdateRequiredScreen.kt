package com.syconx.us2us.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.syconx.us2us.ui.R
import com.syconx.us2us.ui.components.U2PrimaryButton
import com.syconx.us2us.ui.components.text.U2DisplayText
import com.syconx.us2us.ui.env.LocalExternalActivityGuard
import com.syconx.us2us.ui.env.u2Bottom
import com.syconx.us2us.ui.env.u2Top
import com.syconx.us2us.ui.icons.PhosphorGlyph
import com.syconx.us2us.ui.icons.PhosphorIcon
import com.syconx.us2us.ui.screen.U2Screen
import com.syconx.us2us.ui.theme.U2Theme
import com.syconx.us2us.ui.theme.u2InnerStroke
import com.syconx.us2us.ui.tokens.U2Size
import com.syconx.us2us.ui.tokens.U2Spacing
import com.syconx.us2us.ui.tokens.U2TextStyles
import com.syconx.us2us.ui.type.U2Text

/** Test tags of the “Update required” screen. */
object UpdateRequiredTags {
    const val SCREEN = "update.screen"
    const val ACTION = "update.action"
}

/** Where “Uygulamayı güncelle” leads: the app's page on Google Play. */
internal const val PLAY_STORE_URL = "https://play.google.com/store/apps/details?id=com.syconx.us2us"

/**
 * “Güncelleme gerekli”, over everything the app shows (onboarding, the open account and its sheets;
 * the lock and the privacy cover stay above it): the relay no longer serves this version of the app
 * (PROTOCOL §2.2). The line stays closed and nothing is deleted; messages waiting to be sent stay
 * queued for the new version. Its one button opens the app's store page; back does not leave it and
 * nothing under it can be touched or reached by accessibility.
 *
 * Laid out like the lock's wiped outcome: the 52 dp badge at the design's y 106, the title in
 * `displayTitleXS`, the sentence in `calloutL` · `text·68%`, and the primary button at the bottom.
 */
@Composable
fun UpdateRequiredScreen(modifier: Modifier = Modifier) {
    val colors = U2Theme.colors
    val context = LocalContext.current
    val guard = LocalExternalActivityGuard.current
    BackHandler {}
    U2Screen(
        modifier
            // Nothing below takes a touch.
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .semantics { isTraversalGroup = true }
            .testTag(UpdateRequiredTags.SCREEN),
    ) {
        BoxWithConstraints {
            val minHeight = maxHeight
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = minHeight),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = U2Spacing.screenGutterL)
                        .u2Top(106.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Box(
                        Modifier
                            .size(U2Size.lockIcon)
                            .background(colors.accent900, CircleShape)
                            .u2InnerStroke(colors.accent800, 1.dp, CircleShape)
                            .clearAndSetSemantics {},
                        contentAlignment = Alignment.Center,
                    ) {
                        PhosphorIcon(PhosphorGlyph.Info, size = 24.dp, tint = colors.accent300)
                    }
                    U2DisplayText(
                        stringResource(R.string.common_update_title),
                        U2TextStyles.displayTitleXS.balanced,
                        textAlign = TextAlign.Center,
                        isHeader = true,
                    )
                    U2Text(
                        stringResource(R.string.common_update_message),
                        U2TextStyles.calloutL,
                        color = colors.textSecondary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.widthIn(max = 320.dp),
                    )
                }
                Spacer(Modifier.height(28.dp))
                Spacer(Modifier.weight(1f))
                U2PrimaryButton(
                    title = stringResource(R.string.common_update_action),
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PLAY_STORE_URL))
                        try {
                            guard.launching { context.startActivity(intent) }
                        } catch (_: ActivityNotFoundException) {
                            // Neither Google Play nor a browser on this phone: the screen still says what to do.
                        }
                    },
                    modifier = Modifier
                        .padding(horizontal = U2Spacing.screenGutter)
                        .u2Bottom(U2Spacing.ctaBottom)
                        .testTag(UpdateRequiredTags.ACTION),
                )
            }
        }
    }
}
