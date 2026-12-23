package com.syconx.us2us.app

import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.syconx.us2us.domain.DesignClock
import com.syconx.us2us.domain.MessengerService
import com.syconx.us2us.domain.NotificationGateway
import com.syconx.us2us.domain.NotificationPermission
import com.syconx.us2us.domain.harness.FixtureNotificationGateway
import com.syconx.us2us.domain.harness.HarnessPlan
import com.syconx.us2us.domain.nav.LaunchConfig
import com.syconx.us2us.domain.nav.StartScreen
import com.syconx.us2us.fixtures.FixturesMessengerService
import java.util.Locale
import java.util.UUID
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Notifications in the app's life (PROTOCOL.md §4.8, Clients): what this phone keeps about its
 * registration, and what a launch, an unlock, coming to the front and losing the account do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppNotificationsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val store = context.getSharedPreferences("notifications-${UUID.randomUUID()}", Context.MODE_PRIVATE)
    private val models = mutableListOf<AppModel>()

    private fun preferences() = AppPreferences(store, appliesLanguage = false)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The design's data: its own phone, and nothing kept about a registration. */
    private class DesignServices : AppServices {
        override fun usesFixtures(configuration: LaunchConfig) = true

        override fun fixtures(configuration: LaunchConfig, clock: DesignClock, english: Boolean, scope: CoroutineScope): MessengerService =
            FixturesMessengerService(hasAccount = configuration.start != StartScreen.Welcome, clock = clock, latency = Duration.ZERO, scope = scope)

        override fun live(configuration: LaunchConfig): MessengerService = error("no live service in this test")

        override fun harnessPlan(configuration: LaunchConfig, messenger: MessengerService): HarnessPlan? = null
    }

    /** A service the app takes for the live one (it is not the design's), over [phone]. */
    private class LiveServices(private val hasAccount: Boolean, val phone: FixtureNotificationGateway) : AppServices {
        lateinit var account: FixturesMessengerService

        override fun usesFixtures(configuration: LaunchConfig) = false

        override fun fixtures(configuration: LaunchConfig, clock: DesignClock, english: Boolean, scope: CoroutineScope): MessengerService =
            error("no fixtures in this test")

        override fun live(configuration: LaunchConfig): MessengerService {
            account = FixturesMessengerService(hasAccount = hasAccount, clock = DesignClock.Live, latency = Duration.ZERO, scope = CoroutineScope(Dispatchers.Unconfined))
            return object : MessengerService by account {}
        }

        override fun harnessPlan(configuration: LaunchConfig, messenger: MessengerService): HarnessPlan? = null

        override fun notificationGateway(messenger: MessengerService): NotificationGateway = phone
    }

    private fun model(services: AppServices, start: StartScreen = StartScreen.Chats, usesFixtures: Boolean = true): AppModel =
        AppModel(LaunchConfig(start = start, usesFixtures = usesFixtures, frozenClock = usesFixtures), preferences(), services).also { models += it }

    @After
    fun tearDown() {
        models.forEach(AppModel::close)
        store.edit().clear().commit()
    }

    // MARK: What this phone keeps

    @Test
    fun theRegistrationMarkSurvivesAReopenAndAResetOfThePreferences() {
        val first = preferences()
        assertFalse("a phone that never turned them on", first.holdsNotificationRegistration)
        assertFalse(first.notificationsStayedBehind)
        first.holdsNotificationRegistration = true
        first.notificationsStayedBehind = true
        assertTrue(store.getBoolean("u2.notifications.registered", false))

        val reopened = preferences()
        assertTrue(reopened.holdsNotificationRegistration)
        assertTrue(reopened.notificationsStayedBehind)

        // Only deleting the registration clears its mark: a reset would leave Firebase holding it for nobody.
        reopened.reset()
        assertTrue(reopened.holdsNotificationRegistration)
        assertFalse(reopened.notificationsStayedBehind)
        reopened.holdsNotificationRegistration = false
        assertFalse(store.contains("u2.notifications.registered"))
    }

    // MARK: The design's data

    @Test
    fun theDesignsDataNeverTouchesWhatThisPhoneKeeps() = runBlocking {
        val model = model(DesignServices())
        val service = model.messenger as FixturesMessengerService
        assertSame("the page and the model share the fixture's phone", service.notificationGateway, DesignServices().notificationGateway(service))

        assertTrue(model.notifications.turnOn())
        assertTrue(service.notificationsEnabled.value)
        assertEquals(1, service.notificationGateway.registrations)
        assertFalse("a design run leaves no mark of a registration", preferences().holdsNotificationRegistration)
    }

    @Test
    fun comingToTheFrontTakesTheNotificationAway() {
        val model = model(DesignServices())
        val phone = (model.messenger as FixturesMessengerService).notificationGateway
        val before = phone.removals
        model.sceneDidBecomeActive()
        assertEquals(before + 1, phone.removals)
    }

    @Test
    fun anUnlockSendsTheAddressAgainWhileTheyAreOn() = runBlocking {
        val model = model(DesignServices(), start = StartScreen.Locked)
        val service = model.messenger as FixturesMessengerService
        val phone = service.notificationGateway

        // Off: an unlock asks Firebase for nothing.
        model.didUnlock()
        idle()
        assertEquals(0, phone.registrations)

        phone.permissionState = NotificationPermission.Allowed
        assertTrue(model.notifications.turnOn())
        assertEquals(1, phone.registrations)
        model.sceneDidEnterBackground()
        model.sceneWillEnterForeground()
        model.didUnlock()
        idle()
        assertEquals("the relay gets this phone's current address", 2, phone.registrations)
        assertTrue(service.notificationsEnabled.value)
    }

    @Test
    fun erasingTheAccountDeletesThisPhonesRegistration() = runBlocking {
        val model = model(DesignServices())
        val service = model.messenger as FixturesMessengerService
        val phone = service.notificationGateway
        assertTrue(model.notifications.turnOn())
        assertTrue(phone.isRegistered)

        model.eraseEverything()
        idle()
        assertFalse(service.notificationsEnabled.value)
        assertFalse("Firebase no longer holds this phone", phone.isRegistered)
        assertEquals(1, phone.deletions)
    }

    // MARK: The notification in the app

    @Test
    fun thePagesPreviewAndTheNotificationSayTheSameWords() {
        // Firebase reads the live module's text (the relay names its key); 7.1 previews the design system's.
        for (language in listOf("en", "tr")) {
            val localized = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) })
            assertEquals(
                language,
                localized.getString(com.syconx.us2us.ui.R.string.common_push_new_message),
                localized.getString(com.syconx.us2us.live.R.string.push_new_message),
            )
        }
        val turkish = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("tr")) })
        assertEquals("Yeni mesaj var", turkish.getString(com.syconx.us2us.live.R.string.push_new_message))
    }

    // MARK: A launch of the real app

    @Test
    fun aLaunchWithoutAnAccountDeletesARegistrationLeftBehind() {
        // A wipe the app did not live to finish: the mark is all that says Firebase still holds this phone.
        preferences().holdsNotificationRegistration = true
        preferences().notificationsStayedBehind = true
        val services = LiveServices(hasAccount = false, phone = FixtureNotificationGateway())
        model(services, start = StartScreen.Welcome, usesFixtures = false)
        idle()
        assertEquals(1, services.phone.deletions)
        assertFalse(preferences().holdsNotificationRegistration)
        assertFalse(preferences().notificationsStayedBehind)
    }

    @Test
    fun aDeletionFirebaseDidNotHearIsTriedAgainAtTheNextLaunch() {
        preferences().holdsNotificationRegistration = true
        val offline = LiveServices(hasAccount = false, phone = FixtureNotificationGateway().apply { failsDeletion = true })
        model(offline, start = StartScreen.Welcome, usesFixtures = false)
        idle()
        assertEquals(1, offline.phone.deletions)
        assertTrue("the mark stays until Firebase confirmed", preferences().holdsNotificationRegistration)

        val online = LiveServices(hasAccount = false, phone = FixtureNotificationGateway())
        model(online, start = StartScreen.Welcome, usesFixtures = false)
        idle()
        assertEquals(1, online.phone.deletions)
        assertFalse(preferences().holdsNotificationRegistration)
    }

    @Test
    fun aLaunchWithAnAccountKeepsItsRegistration() {
        preferences().holdsNotificationRegistration = true
        val services = LiveServices(hasAccount = true, phone = FixtureNotificationGateway())
        model(services, start = StartScreen.Locked, usesFixtures = false)
        idle()
        assertEquals(0, services.phone.deletions)
        assertTrue(preferences().holdsNotificationRegistration)
    }

    @Test
    fun aLaunchOfAPhoneThatNeverTurnedThemOnAsksFirebaseForNothing() {
        val services = LiveServices(hasAccount = false, phone = FixtureNotificationGateway())
        model(services, start = StartScreen.Welcome, usesFixtures = false)
        idle()
        assertEquals(0, services.phone.deletions)
        assertEquals(0, services.phone.registrations)
        assertEquals(0, services.phone.permissionRequests)
    }
}
