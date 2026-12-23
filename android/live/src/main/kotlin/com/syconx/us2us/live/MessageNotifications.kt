package com.syconx.us2us.live

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.syconx.us2us.domain.NoticePermission
import com.syconx.us2us.domain.NotificationAvailability
import com.syconx.us2us.domain.NotificationFailure
import com.syconx.us2us.domain.NotificationFailureException
import com.syconx.us2us.domain.NotificationGateway
import com.syconx.us2us.domain.NotificationPermission
import com.syconx.us2us.runtime.facade.AwayMessageNotifying
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Notifications on Android (PROTOCOL.md §4.8, Clients): Firebase Cloud Messaging, started only
// once the user turned notifications on, and the one notification, which says “Yeni mesaj var”.

/**
 * The Firebase project a build carries: four values handed in when the app is built, never kept
 * in the repository. A build without them offers no notifications.
 */
data class FirebaseProject(val applicationId: String, val projectId: String, val apiKey: String, val senderId: String) {
    companion object {
        /** `null` unless all four values are there. */
        fun of(applicationId: String?, projectId: String?, apiKey: String?, senderId: String?): FirebaseProject? {
            val values = listOf(applicationId, projectId, apiKey, senderId).map { it?.trim().orEmpty() }
            if (values.any { it.isEmpty() }) return null
            return FirebaseProject(values[0], values[1], values[2], values[3])
        }
    }
}

/**
 * “Yeni mesaj var” on the lock screen and in the shade. The relay's message names the channel,
 * the tag and the text's key (§4.8), and Firebase shows it under id 0; the notice the app shows
 * itself during the grace period (§5.4) is the same one, so either replaces the other.
 */
internal object MessageNotice {
    const val CHANNEL_ID = "messages"
    const val TAG = "new_message"
    const val ID = 0

    /** Creates the channel, or renames it after a language change. */
    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.push_channel_name), NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.push_channel_description)
            // A channel keeps the sound it was made with; the user can change it in the phone's settings.
            setSound(
                sound(context),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * The app's own soft bubble (`res/raw/new_message.wav`, written by ios/design/sounds/generate.py),
     * named by type and entry: the channel stores this address, and an id may differ in the next build.
     */
    fun sound(context: Context): Uri {
        val resources = context.resources
        return Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(resources.getResourcePackageName(R.raw.new_message))
            .appendPath(resources.getResourceTypeName(R.raw.new_message))
            .appendPath(resources.getResourceEntryName(R.raw.new_message))
            .build()
    }

    /** Shows it; a phone whose settings refuse notifications shows nothing. [context] carries the app's language. */
    fun show(context: Context) {
        val application = context.applicationContext ?: context
        val manager = application.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(context)
        val launch = application.packageManager.getLaunchIntentForPackage(application.packageName)
        val notification = NotificationCompat.Builder(application, CHANNEL_ID)
            .setSmallIcon(R.drawable.message_notice)
            .setContentText(context.getString(R.string.push_new_message))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // Nothing in it is private: it may show on the lock screen as it is.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .apply {
                if (launch != null) {
                    setContentIntent(PendingIntent.getActivity(application, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                }
            }
            .build()
        manager.notify(TAG, ID, notification)
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(TAG, ID)
    }
}

/**
 * The grace period's notice (§5.4): a visible message arrived over the socket that is still open
 * while the app is away, so the relay sends nothing for it.
 */
class AwayMessageNotice(private val platform: LivePlatform) : AwayMessageNotifying {
    override fun messageArrivedWhileAway() = MessageNotice.show(platform.resumedActivity() ?: platform.context)
}

/**
 * Firebase's side of this phone. The notification itself is shown from the relay's fixed message
 * while the app is away; with the app in front the message is on screen already and nothing is
 * shown (§5.4).
 */
class MessageNotificationService : FirebaseMessagingService() {
    /** This phone registered, or Firebase replaced what it registered with. */
    override fun onRegistered(address: String) {
        registered?.invoke(address)
    }

    override fun onMessageReceived(message: RemoteMessage) = Unit

    companion object {
        /** Set by the gateway once Firebase runs. */
        @Volatile
        internal var registered: ((String) -> Unit)? = null
    }
}

/**
 * [NotificationGateway] on Firebase Cloud Messaging. Nothing here starts Firebase until
 * [registrationAddress] (the user turned notifications on) or [resume] (a launch of a phone that
 * holds a registration).
 *
 * The address is what the registration by installation ID returns: the Firebase installation ID,
 * or with Google Play services older than 26.12 the registration token Firebase falls back to.
 *
 * Firebase gets [patience] for a registration or its deletion; without an answer by then it counts
 * as unreachable, so the page never waits on it for good.
 */
class FirebaseNotificationGateway(
    private val platform: LivePlatform,
    private val project: FirebaseProject?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val patience: Duration = 30.seconds,
) : NotificationGateway {
    private val context: Context get() = platform.context
    private val access = NotificationAccess(platform, MessageNotice.CHANNEL_ID)
    private val main = Handler(Looper.getMainLooper())
    private val registering = Mutex()

    /** The registration [registrationAddress] is waiting to hear about. */
    private val awaited = AtomicReference<CompletableDeferred<String>?>(null)

    @Volatile
    override var onAddressChange: ((String) -> Unit)? = null

    override val availability: NotificationAvailability
        get() = when {
            project == null -> NotificationAvailability.NoProject
            playServices() in MISSING_PLAY_SERVICES -> NotificationAvailability.NoPlayServices
            else -> NotificationAvailability.Available
        }

    override suspend fun permission(): NotificationPermission = when {
        access.canBeSeen() -> NotificationPermission.Allowed
        access.isUndecided() -> NotificationPermission.NotAsked
        else -> NotificationPermission.Denied
    }

    override suspend fun requestPermission(): Boolean {
        // The channel exists before the question: an answer is about a channel the settings can show.
        MessageNotice.ensureChannel(context)
        return access.request() == NoticePermission.Allowed
    }

    override suspend fun registrationAddress(): String {
        val project = project?.takeIf { availability == NotificationAvailability.Available }
            ?: throw NotificationFailureException(NotificationFailure.Unavailable)
        try {
            return registering.withLock {
                withContext(io) {
                    start(project)
                    val answer = CompletableDeferred<String>()
                    awaited.set(answer)
                    try {
                        withTimeoutOrNull(patience) {
                            FirebaseMessaging.getInstance().register().await()
                            // The service hears what was registered; if it stays silent, the installation ID is it.
                            withTimeoutOrNull(REGISTRATION_ANSWER) { answer.await() } ?: FirebaseInstallations.getInstance().id.await()
                        } ?: throw NotificationFailureException(NotificationFailure.Failed)
                    } finally {
                        awaited.compareAndSet(answer, null)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotificationFailureException) {
            throw e
        } catch (e: Exception) {
            throw NotificationFailureException(NotificationFailure.Failed, e)
        }
    }

    override suspend fun deleteRegistration(): Boolean {
        // Nothing reaches this phone from here on, whether or not Firebase can be told now.
        setReceiving(false)
        val project = project ?: return false
        return try {
            withContext(io) {
                startFirebase(project)
                withTimeoutOrNull(patience) {
                    FirebaseMessaging.getInstance().unregister().await()
                    FirebaseInstallations.getInstance().delete().await()
                    true
                } ?: false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    override fun removeDelivered() = MessageNotice.cancel(context)

    /**
     * A launch of a phone that holds a registration: Firebase runs before a notification for this
     * process is handled, so the app can show it. A failure only means no notification this launch.
     */
    fun resume() {
        val project = project ?: return
        try {
            start(project)
        } catch (_: Exception) {
        }
    }

    private fun start(project: FirebaseProject) {
        startFirebase(project)
        MessageNotice.ensureChannel(context)
        setReceiving(true)
    }

    private fun startFirebase(project: FirebaseProject) = synchronized(LOCK) {
        MessageNotificationService.registered = ::registered
        if (FirebaseApp.getApps(context).any { it.name == FirebaseApp.DEFAULT_APP_NAME }) return@synchronized
        val options = FirebaseOptions.Builder()
            .setApplicationId(project.applicationId)
            .setProjectId(project.projectId)
            .setApiKey(project.apiKey)
            .setGcmSenderId(project.senderId)
            .build()
        FirebaseApp.initializeApp(context, options)
    }

    private fun registered(address: String) {
        if (address.isEmpty()) return
        val waiting = awaited.getAndSet(null)
        if (waiting != null) waiting.complete(address) else main.post { onAddressChange?.invoke(address) }
    }

    /** Firebase's receiver is off in the manifest: on only while this phone is registered. */
    private fun setReceiving(receiving: Boolean) {
        val state = if (receiving) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        try {
            context.packageManager.setComponentEnabledSetting(ComponentName(context, RECEIVER), state, PackageManager.DONT_KILL_APP)
        } catch (_: IllegalArgumentException) {
            // No such component in this build: nothing to turn.
        }
    }

    private fun playServices(): Int = try {
        GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context)
    } catch (_: Exception) {
        ConnectionResult.SERVICE_MISSING
    }

    private companion object {
        const val RECEIVER = "com.google.firebase.iid.FirebaseInstanceIdReceiver"
        val REGISTRATION_ANSWER = 5.seconds
        val LOCK = Any()

        /** An outdated Google Play services still registers (by token, see the class); a missing or disabled one cannot. */
        val MISSING_PLAY_SERVICES = setOf(ConnectionResult.SERVICE_MISSING, ConnectionResult.SERVICE_DISABLED, ConnectionResult.SERVICE_INVALID)
    }
}

/** Waits for a Google Play services task; its answer is taken on the thread that has it, never waiting for the main thread. */
private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener(Runnable::run) { task ->
        if (!continuation.isActive) return@addOnCompleteListener
        val failure = task.exception
        when {
            failure != null -> continuation.resumeWithException(failure)
            task.isCanceled -> continuation.cancel()
            else -> continuation.resume(task.result)
        }
    }
}
