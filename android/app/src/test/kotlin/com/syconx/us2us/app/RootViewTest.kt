package com.syconx.us2us.app

import android.content.Context
import android.content.Intent
import android.view.HapticFeedbackConstants
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.syconx.us2us.domain.DesignClock
import com.syconx.us2us.domain.MessengerService
import com.syconx.us2us.domain.harness.HarnessPlan
import com.syconx.us2us.domain.nav.AppRoute
import com.syconx.us2us.domain.nav.ChatId
import com.syconx.us2us.domain.nav.LaunchConfig
import com.syconx.us2us.domain.nav.Overlay
import com.syconx.us2us.domain.nav.Phase
import com.syconx.us2us.domain.nav.StartScreen
import com.syconx.us2us.fixtures.FixturesMessengerService
import com.syconx.us2us.ui.env.ExternalActivityGuard
import com.syconx.us2us.ui.env.U2Haptic
import com.syconx.us2us.ui.env.U2SafeArea
import com.syconx.us2us.ui.env.u2BottomPadding
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The root on the test clock: the phase cross-fades (onboarding kept while it fades out over
 * 4.1), the lock dissolving only after the content's first frames, the cover drawn the moment the
 * app pauses; and the environment's small rules (haptics, safe area, the guard).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w402dp-h874dp-xxhdpi")
class RootViewTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var model: AppModel? = null

    private object Services : AppServices {
        override fun usesFixtures(configuration: LaunchConfig) = true

        override fun fixtures(configuration: LaunchConfig, clock: DesignClock, english: Boolean, scope: CoroutineScope): MessengerService =
            FixturesMessengerService(hasAccount = configuration.start != StartScreen.Welcome, clock = clock, latency = Duration.ZERO, scope = scope)

        override fun live(configuration: LaunchConfig): MessengerService = error("no live service in tests")

        override fun harnessPlan(configuration: LaunchConfig, messenger: MessengerService): HarnessPlan? = null
    }

    /** What the relay said about this version (PROTOCOL §2.2), as the service reports it; raised by the test. */
    private val updateRequired = MutableStateFlow(false)

    /** The design's data, with [updateRequired] in place of the fixtures' own answer. */
    private val gated = object : AppServices by Services {
        override fun fixtures(configuration: LaunchConfig, clock: DesignClock, english: Boolean, scope: CoroutineScope): MessengerService =
            object : MessengerService by Services.fixtures(configuration, clock, english, scope) {
                override val updateRequired: StateFlow<Boolean> get() = this@RootViewTest.updateRequired
            }
    }

    private var back: OnBackPressedDispatcher? = null

    private fun show(
        start: StartScreen,
        path: List<AppRoute> = emptyList(),
        acceptedTerms: String? = com.syconx.us2us.ui.env.TermsOfUse.VERSION,
        services: AppServices = Services,
    ): AppModel {
        val prefs = AppPreferences(context.getSharedPreferences("root", Context.MODE_PRIVATE), appliesLanguage = false)
        prefs.acceptedTermsVersion = acceptedTerms
        val config = LaunchConfig(start = start, usesFixtures = true, frozenClock = true, designInsets = true)
        val model = AppModel(config, prefs, services)
        this.model = model
        if (path.isNotEmpty()) model.router.setPath(path)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            AppRoot(model)
        }
        advance(100)
        return model
    }

    private fun shows(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @After
    fun tearDown() {
        model?.close()
    }

    private fun advance(millis: Long) {
        compose.mainClock.advanceTimeBy(millis)
        compose.waitForIdle()
    }

    private fun act(block: () -> Unit) {
        compose.runOnIdle {
            block()
            Snapshot.sendApplyNotifications()
        }
    }

    @Test
    fun anOpenAccountThatNeverAcceptedTheTermsIsCoveredUntilItDoes() {
        val model = show(StartScreen.Chats, acceptedTerms = null)
        advance(1_000)
        compose.onAllNodes(androidx.compose.ui.test.hasTestTag(com.syconx.us2us.ui.common.TermsTags.REQUIRED), useUnmergedTree = true)
            .fetchSemanticsNodes().let { assertTrue("the required terms cover the app (as on iOS)", it.isNotEmpty()) }
        compose.onNode(androidx.compose.ui.test.hasTestTag(com.syconx.us2us.ui.common.TermsTags.AGREE), useUnmergedTree = true).performClick()
        advance(1_000)
        assertEquals(com.syconx.us2us.ui.env.TermsOfUse.VERSION, model.preferences.acceptedTermsVersion)
        compose.onAllNodes(androidx.compose.ui.test.hasTestTag(com.syconx.us2us.ui.common.TermsTags.REQUIRED), useUnmergedTree = true)
            .fetchSemanticsNodes().let { assertTrue("and gone once accepted", it.isEmpty()) }
    }

    /** §2.2 during onboarding: the same screen, back does not leave it, and its button opens the store page. */
    @Test
    fun updateRequiredCoversOnboardingAndLeadsToTheStore() {
        show(StartScreen.Welcome, services = gated)
        advance(1_000)
        assertFalse(shows(UpdateRequiredTags.SCREEN))
        act { updateRequired.value = true }
        advance(1_000)
        assertTrue("over onboarding", shows(UpdateRequiredTags.SCREEN))
        compose.onNodeWithTag(RootTags.ONBOARDING).assertExists()

        act { back!!.onBackPressed() }
        advance(1_000)
        assertTrue("back does not leave it", shows(UpdateRequiredTags.SCREEN))

        compose.onNode(hasTestTag(UpdateRequiredTags.ACTION), useUnmergedTree = true).performClick()
        advance(100)
        val opened = shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened?.action)
        assertEquals(PLAY_STORE_URL, opened?.dataString)
        assertTrue("still there after the store opened", shows(UpdateRequiredTags.SCREEN))
    }

    /** §2.2 with the account open: the screen covers the stack, and back changes nothing under it. */
    @Test
    fun updateRequiredCoversTheOpenAccountAndBackChangesNothing() {
        val model = show(StartScreen.Chats, path = listOf(AppRoute.Settings), services = gated)
        advance(1_000)
        assertFalse(shows(UpdateRequiredTags.SCREEN))
        act { updateRequired.value = true }
        advance(1_000)
        assertTrue(shows(UpdateRequiredTags.SCREEN))
        compose.onNodeWithTag(RootTags.MAIN_STACK).assertExists()

        act { back!!.onBackPressed() }
        advance(1_000)
        assertEquals(listOf<AppRoute>(AppRoute.Settings), model.router.path)
        assertTrue(shows(UpdateRequiredTags.SCREEN))

        // The control: without the screen the same back leaves Settings.
        act { updateRequired.value = false }
        advance(1_000)
        assertFalse(shows(UpdateRequiredTags.SCREEN))
        act { back!!.onBackPressed() }
        advance(1_000)
        assertTrue(model.router.isAtRoot)
    }

    @Test
    fun onboardingFadesOutOverTheChats() {
        val model = show(StartScreen.Welcome)
        compose.onNodeWithTag(RootTags.ONBOARDING).assertExists()
        compose.onNodeWithTag(RootTags.MAIN_STACK).assertDoesNotExist()
        act { model.didFinishOnboarding() }
        advance(100)
        // 4.1 is there at once, under the fading onboarding.
        compose.onNodeWithTag(RootTags.MAIN_STACK).assertExists()
        compose.onNodeWithTag(RootTags.ONBOARDING).assertExists()
        advance(700)
        assertFalse(model.isLeavingOnboarding)
        advance(100)
        compose.onNodeWithTag(RootTags.ONBOARDING).assertDoesNotExist()
    }

    @Test
    fun erasingCrossFadesToOnboardingAndEmptiesTheStackAfterwards() {
        val model = show(StartScreen.Chats, path = listOf(AppRoute.Settings))
        compose.onNodeWithTag(RootTags.MAIN_STACK).assertExists()
        act { model.scope.launch { model.eraseEverything() } }
        advance(100)
        assertEquals(Phase.Onboarding, model.phase)
        assertEquals("the stack goes only once it has faded out", listOf<AppRoute>(AppRoute.Settings), model.router.path)
        advance(800)
        compose.onNodeWithTag(RootTags.MAIN_STACK).assertDoesNotExist()
        compose.onNodeWithTag(RootTags.ONBOARDING).assertExists()
        assertTrue(model.router.isAtRoot)
    }

    @Test
    fun theLockDissolvesAfterTheContentIsOnScreen() {
        val model = show(StartScreen.Locked)
        compose.onNodeWithTag(RootTags.LOCK).assertExists()
        compose.onNodeWithTag(RootTags.MAIN_STACK).assertDoesNotExist()
        act { model.didUnlock() }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        // The content is built under the still opaque lock.
        compose.onNodeWithTag(RootTags.MAIN_STACK).assertExists()
        assertEquals(Overlay.Lock, model.overlay)
        advance(100)
        assertEquals(Overlay.None, model.overlay)
        advance(500)
        compose.onNodeWithTag(RootTags.SECURITY).assertDoesNotExist()
    }

    @Test
    fun thePauseCoverIsDrawnAtOnceAndTheLockReplacesIt() {
        val model = show(StartScreen.Chats)
        act { model.sceneWillResignActive { null } }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.onNodeWithTag(RootTags.PRIVACY_COVER).assertExists()
        act {
            model.sceneDidEnterBackground()
            model.sceneWillEnterForeground()
        }
        advance(600)
        compose.onNodeWithTag(RootTags.LOCK).assertExists()
        compose.onNodeWithTag(RootTags.PRIVACY_COVER).assertDoesNotExist()
    }

    @Test
    fun hapticsMapToTheAndroidConstants() {
        assertEquals(HapticFeedbackConstants.KEYBOARD_TAP, U2Haptic.KeypadTap.feedbackConstant(36))
        assertEquals(HapticFeedbackConstants.LONG_PRESS, U2Haptic.LongPress.feedbackConstant(36))
        assertEquals(HapticFeedbackConstants.SEGMENT_TICK, U2Haptic.Selection.feedbackConstant(34))
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, U2Haptic.Selection.feedbackConstant(33))
        assertEquals(HapticFeedbackConstants.REJECT, U2Haptic.Error.feedbackConstant(30))
        assertEquals(HapticFeedbackConstants.CONFIRM, U2Haptic.Success.feedbackConstant(30))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, U2Haptic.Send.feedbackConstant(36))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, U2Haptic.Voice.feedbackConstant(36))
    }

    @Test
    fun theSafeAreaMapsDesignCoordinates() {
        assertEquals(56f, U2SafeArea.Design.top(56.dp).value, 0.001f)
        assertEquals(44f, u2BottomPadding(44.dp, U2SafeArea.Design).value, 0.001f)
        // A phone with a 24 dp status bar and a 16 dp navigation bar: everything moves up by the difference.
        val phone = U2SafeArea(top = 24.dp, bottom = 16.dp)
        assertEquals(18f, phone.top(56.dp).value, 0.001f)
        assertEquals(26f, u2BottomPadding(44.dp, phone).value, 0.001f)
        // Never less than the padding above the design's home indicator.
        assertEquals(10f, u2BottomPadding(44.dp, U2SafeArea(top = 24.dp, bottom = 0.dp)).value, 0.001f)
    }

    /** No focused field (and so no keyboard) stays under the cover or comes back with the lock (iOS resigns the first responder). */
    @Test
    fun theCoverTakesTheFocusAway() {
        val model = show(StartScreen.Chats, path = listOf(AppRoute.Conversation(ChatId("deniz"))))
        advance(1_000)
        compose.onNodeWithTag("composer.input").performSemanticsAction(SemanticsActions.RequestFocus)
        advance(100)
        compose.onNodeWithTag("composer.input").assertIsFocused()
        act { model.sceneWillResignActive { null } }
        advance(100)
        compose.onNodeWithTag("composer.input").assertIsNotFocused()
    }

    @Test
    fun theGuardCountsLaunchesAndResumes() {
        var now = 0L
        val guard = ExternalActivityGuard(elapsedRealtime = { now })
        assertFalse(guard.isActive)
        guard.begin()
        guard.begin()
        guard.end()
        assertTrue(guard.isActive)
        guard.end()
        assertFalse(guard.isActive)
        guard.beginUntilResume()
        assertTrue(guard.isActive)
        guard.resumed()
        assertFalse(guard.isActive)
        assertTrue(guard.covers(4 * 60_000L))
        assertFalse(guard.covers(5 * 60_000L))
    }
}
