package com.syconx.us2us.live

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import com.syconx.us2us.domain.LocalNetworkAccess

/**
 * Android 17 (API 37): an app that targets it reaches other devices on the local network only with
 * the runtime permission ACCESS_LOCAL_NETWORK. A direct transfer (PROTOCOL.md §5.6) needs it on
 * both phones: the new one listens for the old one, which connects to it. On earlier Android, and
 * while the app targets an earlier level, it is not needed and nothing is asked.
 */
class LocalNetworkPermission(
    private val platform: LivePlatform,
    private val deviceSdk: Int = Build.VERSION.SDK_INT,
    private val targetSdk: Int = platform.context.applicationInfo.targetSdkVersion,
) {
    private val context: Context get() = platform.context
    private val preferences = context.getSharedPreferences(LIVE_PREFERENCES, Context.MODE_PRIVATE)

    /** Whether this phone and this build need the permission at all. */
    val isRequired: Boolean
        get() = deviceSdk >= Build.VERSION_CODES.CINNAMON_BUN && targetSdk >= Build.VERSION_CODES.CINNAMON_BUN

    fun isGranted(): Boolean = !isRequired || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    val access: LocalNetworkAccess
        get() {
            if (isGranted()) return LocalNetworkAccess.Allowed
            if (!preferences.getBoolean(ASKED_KEY, false)) return LocalNetworkAccess.NotAsked
            val activity = platform.resumedActivity()
            val asksAgain = activity != null && activity.shouldShowRequestPermissionRationale(PERMISSION)
            return if (asksAgain) LocalNetworkAccess.Refused else LocalNetworkAccess.InSettings
        }

    /**
     * The system's question over the activity in front, as long as Android still asks it; refused
     * for good, only the app's settings can allow it. Without an activity in front nothing is asked.
     * Main thread.
     */
    suspend fun request(): LocalNetworkAccess {
        val now = access
        if (now == LocalNetworkAccess.Allowed || now == LocalNetworkAccess.InSettings) return now
        val activity = platform.resumedActivity() as? ComponentActivity ?: return now
        preferences.edit { putBoolean(ASKED_KEY, true) }
        requestPermissions(platform, activity, arrayOf(PERMISSION))
        return access
    }

    internal companion object {
        /** `Manifest.permission.ACCESS_LOCAL_NETWORK`, which exists from API 37 on. */
        const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        const val ASKED_KEY = "localNetwork.asked"
    }
}
