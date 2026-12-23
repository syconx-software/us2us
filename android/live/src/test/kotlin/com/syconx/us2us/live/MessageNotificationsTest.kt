package com.syconx.us2us.live

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.os.Looper
import androidx.activity.ComponentActivity
import com.google.firebase.FirebaseApp
import com.syconx.us2us.domain.NotificationAvailability
import com.syconx.us2us.domain.NotificationFailure
import com.syconx.us2us.domain.NotificationFailureException
import com.syconx.us2us.domain.NotificationPermission
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Notifications on Android (PROTOCOL.md §4.8, Clients): the build's Firebase project, a phone
 * that cannot register, the system's answer, and the one notification, which says only
 * “Yeni mesaj var”. Nothing here starts Firebase unless the test says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageNotificationsTest {
    private val context: Application = org.robolectric.RuntimeEnvironment.getApplication()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val activity: ComponentActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    private val platform = LivePlatform(context, { activity })
    private val project = FirebaseProject("1:1234567890:android:abcdef0123456789", "us2us-test", "test-key-not-a-secret", "1234567890")
    private val receiver = ComponentName(context, "com.google.firebase.iid.FirebaseInstanceIdReceiver")

    private fun gateway(project: FirebaseProject? = this.project) =
        FirebaseNotificationGateway(platform, project, Dispatchers.Unconfined, patience = 2.seconds)

    private fun firebaseRuns() = FirebaseApp.getApps(context).isNotEmpty()

    private fun shown(): Notification? = shadowOf(manager).getNotification(MessageNotice.TAG, MessageNotice.ID)

    @After
    fun tearDown() {
        MessageNotificationService.registered = null
        FirebaseApp.clearInstancesForTest()
    }

    // MARK: The build's Firebase project

    @Test
    fun aProjectNeedsAllFourValues() {
        assertEquals(project, FirebaseProject.of(" ${project.applicationId} ", project.projectId, project.apiKey, "${project.senderId}\n"))
        assertNull(FirebaseProject.of(null, project.projectId, project.apiKey, project.senderId))
        assertNull(FirebaseProject.of(project.applicationId, "", project.apiKey, project.senderId))
        assertNull(FirebaseProject.of(project.applicationId, project.projectId, "   ", project.senderId))
        assertNull(FirebaseProject.of(project.applicationId, project.projectId, project.apiKey, null))
        assertNull("a build as the repository is: no values at all", FirebaseProject.of("", "", "", ""))
    }

    @Test
    fun aBuildWithoutAProjectOffersNothingAndStartsNothing() = runBlocking {
        val gateway = gateway(project = null)
        assertEquals(NotificationAvailability.NoProject, gateway.availability)
        try {
            gateway.registrationAddress()
            fail("registered without a project")
        } catch (e: NotificationFailureException) {
            assertEquals(NotificationFailure.Unavailable, e.failure)
        }
        gateway.resume()
        assertFalse("nothing to delete with", gateway.deleteRegistration())
        assertFalse(firebaseRuns())
    }

    @Test
    fun aPhoneWithoutGooglePlayServicesSaysSoAndStartsNothing() = runBlocking {
        // This test phone has no Google Play services.
        val gateway = gateway()
        assertEquals(NotificationAvailability.NoPlayServices, gateway.availability)
        try {
            gateway.registrationAddress()
            fail("registered without Google Play services")
        } catch (e: NotificationFailureException) {
            assertEquals(NotificationFailure.Unavailable, e.failure)
        }
        assertFalse(firebaseRuns())
    }

    // MARK: Firebase only once this phone registered

    @Test
    fun nothingOfFirebaseRunsUntilThisPhoneRegisters() {
        gateway()
        assertFalse("making the gateway starts nothing", firebaseRuns())
        assertNull(MessageNotificationService.registered)
        assertNull(manager.getNotificationChannel(MessageNotice.CHANNEL_ID))
        val state = context.packageManager.getComponentEnabledSetting(receiver)
        assertTrue("Firebase's receiver is not turned on", state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
    }

    @Test
    fun aLaunchThatHoldsARegistrationStartsFirebaseAndItsReceiver() = runBlocking {
        val gateway = gateway()
        gateway.resume()
        assertTrue(firebaseRuns())
        val app = FirebaseApp.getInstance()
        assertEquals(project.projectId, app.options.projectId)
        assertEquals(project.applicationId, app.options.applicationId)
        assertEquals(project.senderId, app.options.gcmSenderId)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, context.packageManager.getComponentEnabledSetting(receiver))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(MessageNotice.CHANNEL_ID)?.importance)
        // A second launch path in the same process changes nothing.
        gateway.resume()
        assertEquals(1, FirebaseApp.getApps(context).size)
    }

    @Test
    fun anAddressFirebaseReplacedReachesTheApp() {
        val gateway = gateway()
        val heard = ArrayList<String>()
        gateway.onAddressChange = { heard += it }
        gateway.resume()
        val service = checkNotNull(MessageNotificationService.registered) { "the service has nobody to tell" }
        service("")
        service("replaced-address")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("replaced-address"), heard)
    }

    @Test
    fun turningOffStopsReceivingWhateverFirebaseAnswers() = runBlocking {
        val gateway = gateway()
        gateway.resume()
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, context.packageManager.getComponentEnabledSetting(receiver))
        // Whether Firebase confirms or not (it answers within the gateway's patience either way),
        // nothing reaches this phone from here on.
        gateway.deleteRegistration()
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, context.packageManager.getComponentEnabledSetting(receiver))
    }

    // MARK: The system's answer

    @Test
    fun thePermissionIsReadWithoutAsking() = runBlocking {
        val gateway = gateway()
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals("Android has not asked yet", NotificationPermission.NotAsked, gateway.permission())
        assertNull(shadowOf(activity).lastRequestedPermission)

        context.getSharedPreferences(LIVE_PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean("notifications.asked", true).commit()
        assertEquals(NotificationPermission.Denied, gateway.permission())

        shadowOf(manager).setNotificationsEnabled(true)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(NotificationPermission.Allowed, gateway.permission())

        // “Mesajlar” turned off in the phone's settings: nothing would be seen.
        manager.createNotificationChannel(NotificationChannel(MessageNotice.CHANNEL_ID, "x", NotificationManager.IMPORTANCE_NONE))
        assertEquals(NotificationPermission.Denied, gateway.permission())
    }

    @Test
    fun askingMakesTheChannelFirstAndAnAllowedPhoneIsNotAskedAgain() = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val gateway = gateway()
        assertTrue(gateway.requestPermission())
        assertNotNull("the settings can show what was allowed", manager.getNotificationChannel(MessageNotice.CHANNEL_ID))
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertFalse("asking for the permission starts nothing of Firebase", firebaseRuns())
    }

    // MARK: The notification

    @Test
    fun theNotificationSaysOnlyThatThereIsANewMessage() {
        MessageNotice.show(context)
        val notification = checkNotNull(shown())
        assertEquals("New message", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        // Nobody's name, no count, nothing of a message.
        for (key in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_BIG_TEXT, Notification.EXTRA_INFO_TEXT, Notification.EXTRA_SUMMARY_TEXT)) {
            assertNull(key, notification.extras.getCharSequence(key))
        }
        assertEquals(0, notification.number)
        assertEquals(MessageNotice.CHANNEL_ID, notification.channelId)
        assertEquals(Notification.CATEGORY_MESSAGE, notification.category)
        assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
        assertTrue("a tap takes it away", notification.flags and Notification.FLAG_AUTO_CANCEL != 0)

        val channel = checkNotNull(manager.getNotificationChannel(MessageNotice.CHANNEL_ID))
        assertEquals("Messages", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
    }

    @Test
    fun theChannelPlaysTheAppsOwnSound() {
        MessageNotice.ensureChannel(context)
        val channel = checkNotNull(manager.getNotificationChannel(MessageNotice.CHANNEL_ID))
        // Named by type and entry: the phone keeps this address, and an id may differ in the next build.
        assertEquals("android.resource://${context.packageName}/raw/new_message", channel.sound.toString())
        assertEquals(AudioAttributes.USAGE_NOTIFICATION, channel.audioAttributes.usage)
        // 16-bit mono at 44.1 kHz, in a container every Android plays; short, as a notification's sound is.
        val bytes = context.resources.openRawResource(R.raw.new_message).use { it.readBytes() }
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        val seconds = (bytes.size - 44) / 2 / 44_100.0
        assertTrue("$seconds s", seconds > 0.2 && seconds < 2.0)
    }

    @Test
    fun aTapOpensTheAppAndCarriesNothing() {
        // The app's launcher, as the installed app has it.
        val launcher = ComponentName(context, ComponentActivity::class.java)
        shadowOf(context.packageManager).addActivityIfNotPresent(launcher)
        shadowOf(context.packageManager).addIntentFilterForActivity(launcher, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })

        MessageNotice.show(context)
        val opened = shadowOf(checkNotNull(checkNotNull(shown()).contentIntent) { "a tap does nothing" }).savedIntent
        assertEquals(launcher, opened.component)
        assertEquals(Intent.ACTION_MAIN, opened.action)
        assertTrue("nothing about a message travels with the tap", opened.extras == null || opened.extras!!.isEmpty)
        assertNull(opened.data)
    }

    @Test
    @Config(sdk = [36], qualifiers = "tr")
    fun inTurkishItSaysYeniMesajVar() {
        MessageNotice.show(context)
        assertEquals("Yeni mesaj var", checkNotNull(shown()).extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Mesajlar", manager.getNotificationChannel(MessageNotice.CHANNEL_ID)?.name.toString())
    }

    @Test
    fun howeverManyMessagesArriveThereIsOneNotification() {
        val away = AwayMessageNotice(platform)
        away.messageArrivedWhileAway()
        away.messageArrivedWhileAway()
        away.messageArrivedWhileAway()
        assertEquals(1, shadowOf(manager).size())

        // The app in front: what it announced is on screen.
        gateway().removeDelivered()
        assertEquals(0, shadowOf(manager).size())
        // Taking away what is not there is fine.
        gateway().removeDelivered()
        assertNull(shown())
    }

    @Test
    fun theRelaysMessageFindsItsTextChannelAndIconInTheApp() {
        // What the relay's fixed message names (§4.8): body_loc_key, channel_id, and the manifest's icon.
        assertTrue(context.resources.getIdentifier("push_new_message", "string", context.packageName) != 0)
        assertEquals("messages", MessageNotice.CHANNEL_ID)
        assertEquals("new_message", MessageNotice.TAG)
        val meta = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
        assertEquals("messages", meta.getString("com.google.firebase.messaging.default_notification_channel_id"))
        assertEquals(R.drawable.message_notice, meta.getInt("com.google.firebase.messaging.default_notification_icon"))
        // Off until the user says so: Firebase registers nothing on its own and reports nothing.
        assertFalse(meta.getBoolean("firebase_messaging_auto_init_enabled", true))
        assertTrue(meta.getBoolean("firebase_messaging_installation_id_enabled", false))
        assertFalse(meta.getBoolean("firebase_messaging_notification_delegation_enabled", true))
        assertFalse(meta.getBoolean("delivery_metrics_exported_to_big_query_enabled", true))
    }
}
