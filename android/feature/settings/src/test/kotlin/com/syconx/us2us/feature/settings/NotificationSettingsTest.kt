package com.syconx.us2us.feature.settings

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.syconx.us2us.domain.NotificationAvailability
import com.syconx.us2us.domain.NotificationFailure
import com.syconx.us2us.domain.nav.AppRoute
import com.syconx.us2us.domain.nav.SettingsPage
import com.syconx.us2us.shot.ShotHost
import com.syconx.us2us.shot.ShotPaths
import com.syconx.us2us.shot.ShotTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 7.1 › Gizlilik › Bildirimler (PROTOCOL.md §4.8; iOS `NotificationSettingsView`): off until the
 * user turns them on, only through “Bildirimleri açmadan önce”; what a refusal, a failure and a
 * phone that cannot notify say; turning off asks first and needs the relay.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [ShotHost.SDK])
class NotificationSettingsTest {
    @get:Rule
    val host = ShotHost()

    private lateinit var fixture: SettingsFixture

    private val phone get() = fixture.service.notificationGateway

    private fun click(tag: String) {
        host.compose.onNodeWithTag(tag, useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun shows(tag: String) {
        host.compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun says(text: String) {
        host.compose.onNodeWithText(text, substring = true, useUnmergedTree = true).assertIsDisplayed()
    }

    /** What a tagged row or card reads, as TalkBack reads the merged node. */
    private fun text(tag: String): String {
        val node = host.compose.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
    }

    private fun switchIsOn(): Boolean {
        val node = host.compose.onNodeWithTag(NotificationTags.SWITCH).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
    }

    private fun open(route: String) {
        host.render { SettingsApp(route, onFixture = { fixture = it }) }
        host.settle(1_000)
    }

    @Test
    fun theStatesAreShotInBothThemes() {
        val states = SettingsHarness.states.filter { it.startsWith("notifications") }
        assertEquals(14, states.size)
        for (state in states) {
            val route = "settings:$state"
            for (theme in ShotTheme.entries) {
                val file = host.shoot(ShotPaths.routeName(route), theme, "tr") { SettingsApp(route, onFixture = { fixture = it }) }
                assertTrue("$route was not written", file.isFile)
                check(state)
            }
        }
        for (state in listOf("notifications", "notifications-on", "notifications-before", "notifications-who", "notifications-why", "notifications-off")) {
            val route = "settings:$state"
            val file = host.shoot(ShotPaths.routeName(route), ShotTheme.Dark, "en") { SettingsApp(route) }
            assertTrue("$route was not written in English", file.isFile)
        }
        says("Turn notifications off?")
    }

    private fun check(state: String) {
        when (state) {
            "notifications" -> {
                assertFalse(switchIsOn())
                says("Kapalı. Mesajların uygulamayı açtığında gelir")
                assertTrue(host.gone(NotificationTags.NOTE))
                assertTrue(host.gone(NotificationTags.FOOTNOTE))
                shows(NotificationTags.WHY)
                shows(NotificationTags.WHO)
            }
            "notifications-on" -> {
                assertTrue(switchIsOn())
                says("Açık. Uygulama kapalıyken yeni mesaj gelince yalnızca “Yeni mesaj var”")
                shows(NotificationTags.FOOTNOTE)
                assertTrue(host.gone(NotificationTags.NOTE))
            }
            "notifications-before" -> {
                shows(NotificationTags.BEFORE)
                shows(NotificationTags.PREVIEW)
                shows(NotificationTags.TURN_ON)
                shows(NotificationTags.NOT_NOW)
                // On Android the notification travels through Google alone.
                assertTrue(text(NotificationTags.row("platforms")), text(NotificationTags.row("platforms")).startsWith("Google Bildirim, Google'ın Firebase servisinden geçer."))
                assertTrue(host.has(NotificationTags.row("server")))
                assertTrue(host.has(NotificationTags.row("contacts")))
                assertFalse(switchIsOn())
            }
            "notifications-who" -> {
                shows(NotificationTags.WHO_SEES_WHAT)
                shows(NotificationTags.PREVIEW)
                assertTrue(host.gone(NotificationTags.TURN_ON))
                assertTrue(host.gone(NotificationTags.NOT_NOW))
            }
            "notifications-why" -> {
                shows(NotificationTags.REASON)
                shows(NotificationTags.step(1))
                shows(NotificationTags.step(3))
            }
            "notifications-off" -> {
                shows(NotificationTags.OFF_CONFIRM)
                shows(NotificationTags.OFF_CANCEL)
                says("Bildirim adresin sunucumuzdan silinir.")
                assertTrue(switchIsOn())
            }
            "notifications-turningOn" -> {
                assertTrue(switchIsOn())
                says("Bildirimler açılıyor…")
                assertFalse(fixture.service.notificationsEnabled.value)
            }
            "notifications-denied" -> {
                assertFalse(switchIsOn())
                shows(NotificationTags.NOTE)
                shows(NotificationTags.OPEN_SETTINGS)
                says("Telefonun us2us için bildirim izni kapalı.")
            }
            "notifications-blocked" -> {
                assertTrue(switchIsOn())
                shows(NotificationTags.NOTE)
                shows(NotificationTags.OPEN_SETTINGS)
            }
            "notifications-failed" -> {
                assertFalse(switchIsOn())
                says("Bildirimler şu an açılamadı.")
                assertTrue(host.gone(NotificationTags.OPEN_SETTINGS))
            }
            "notifications-unsupported" -> {
                assertFalse(switchIsOn())
                says("Bu sunucu bildirim sunmuyor.")
            }
            "notifications-unavailable" -> {
                assertFalse(switchIsOn())
                says("Bu sürümde bildirimler kullanılamıyor.")
            }
            "notifications-noplay" -> {
                assertFalse(switchIsOn())
                says("Bu telefonda Google Play hizmetleri yok")
                assertTrue(host.gone(NotificationTags.OPEN_SETTINGS))
            }
            "notifications-moved" -> {
                assertFalse(switchIsOn())
                shows(NotificationTags.FOOTNOTE)
                says("Bildirimler bu telefonda kapalı.")
            }
            else -> error("no check for $state")
        }
    }

    @Test
    fun theyAreOffAndGoOnOnlyFromTheSheet() {
        open("settings")
        assertTrue(text(SettingsTags.NOTIFICATIONS), text(SettingsTags.NOTIFICATIONS).contains("Kapalı"))
        click(SettingsTags.NOTIFICATIONS)
        host.settle(1_000)
        assertEquals(AppRoute.Page(SettingsPage.Notifications), fixture.router.top)
        assertFalse(switchIsOn())

        // The switch asks nothing of the phone or the relay: it opens what has to be read first.
        click(NotificationTags.SWITCH)
        host.settle(1_000)
        shows(NotificationTags.BEFORE)
        assertFalse(switchIsOn())
        assertEquals(0, phone.permissionRequests)

        // “Şimdi değil” leaves everything as it was.
        click(NotificationTags.NOT_NOW)
        host.settle(1_000)
        assertTrue(host.gone(NotificationTags.BEFORE))
        assertFalse(switchIsOn())
        assertEquals(0, phone.permissionRequests)
        assertEquals(0, phone.registrations)
        assertFalse(fixture.service.notificationsEnabled.value)

        // “Bildirimleri aç”: the permission, the registration, the relay.
        click(NotificationTags.SWITCH)
        host.settle(1_000)
        click(NotificationTags.TURN_ON)
        host.settle(600)
        assertTrue(fixture.service.notificationsEnabled.value)
        assertEquals(1, phone.permissionRequests)
        assertEquals(1, phone.registrations)
        assertTrue(switchIsOn())
        says("Bildirimler açık. Uygulama kapalıyken yeni mesaj gelince haber alırsın.")
        host.settle(1_000)
        assertTrue(host.gone(NotificationTags.BEFORE))
        shows(NotificationTags.FOOTNOTE)

        click(NotificationTags.BACK)
        host.settle(1_000)
        assertTrue(text(SettingsTags.NOTIFICATIONS), text(SettingsTags.NOTIFICATIONS).contains("Açık"))
    }

    @Test
    fun turningOffAsksFirstAndStaysOnWithoutTheRelay() {
        open("settings:notifications-on")
        assertTrue(switchIsOn())

        // “Vazgeç” keeps them on.
        click(NotificationTags.SWITCH)
        host.settle(1_000)
        shows(NotificationTags.OFF_CONFIRM)
        click(NotificationTags.OFF_CANCEL)
        host.settle(1_000)
        assertTrue(host.gone(NotificationTags.OFF_CONFIRM))
        assertTrue(fixture.service.notificationsEnabled.value)

        // The relay cannot be reached: still on, and the page says why.
        fixture.service.notificationFailure = NotificationFailure.Failed
        click(NotificationTags.SWITCH)
        host.settle(1_000)
        click(NotificationTags.OFF_CONFIRM)
        host.settle(1_000)
        assertTrue(fixture.service.notificationsEnabled.value)
        assertTrue(switchIsOn())
        says("Bildirimler kapatılamadı.")
        assertEquals(0, phone.deletions)

        // Reachable again: the relay first, then this phone's registration.
        fixture.service.notificationFailure = null
        click(NotificationTags.SWITCH)
        host.settle(1_000)
        click(NotificationTags.OFF_CONFIRM)
        host.settle(600)
        assertFalse(fixture.service.notificationsEnabled.value)
        assertFalse(switchIsOn())
        assertEquals(1, phone.deletions)
        says("Bildirimler kapalı.")
        host.settle(1_000)
        assertTrue(host.gone(NotificationTags.NOTE))
    }

    @Test
    fun aRefusedPermissionLeavesThemOffAndPointsToThePhonesSettings() {
        open("settings:notifications")
        phone.grantsPermission = false
        click(NotificationTags.SWITCH)
        host.settle(1_000)
        click(NotificationTags.TURN_ON)
        host.settle(1_000)
        assertFalse(switchIsOn())
        assertFalse(fixture.service.notificationsEnabled.value)
        assertEquals(1, phone.permissionRequests)
        // Nothing was registered anywhere for a refusal.
        assertEquals(0, phone.registrations)
        shows(NotificationTags.NOTE)
        shows(NotificationTags.OPEN_SETTINGS)
    }

    @Test
    fun aPhoneThatCannotNotifySaysSoBeforeAnythingIsRead() {
        open("settings:notifications")
        phone.availability = NotificationAvailability.NoPlayServices
        click(NotificationTags.SWITCH)
        host.settle(1_000)
        assertTrue(host.gone(NotificationTags.BEFORE))
        assertFalse(switchIsOn())
        says("Bu telefonda Google Play hizmetleri yok")
        assertEquals(0, phone.permissionRequests)
    }
}
