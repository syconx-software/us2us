package com.syconx.us2us.live

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import com.syconx.us2us.domain.LocalNetworkAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The local network permission of a direct transfer (Android 17, apps targeting API 37): not needed
 * before, the system's question once, the settings after a refusal for good. Robolectric runs up to
 * API 36, so the levels are handed in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalNetworkPermissionTest {
    private val context: Application = org.robolectric.RuntimeEnvironment.getApplication()
    private val activity: ComponentActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    private val platform = LivePlatform(context, { activity })
    private val required = LocalNetworkPermission(platform, deviceSdk = 37, targetSdk = 37)

    private fun asked() = context.getSharedPreferences(LIVE_PREFERENCES, Context.MODE_PRIVATE).getBoolean(LocalNetworkPermission.ASKED_KEY, false)

    private fun markAsked() {
        context.getSharedPreferences(LIVE_PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(LocalNetworkPermission.ASKED_KEY, true).commit()
    }

    @Test
    fun theNameIsThePlatformsOwn() {
        assertEquals(Manifest.permission.ACCESS_LOCAL_NETWORK, LocalNetworkPermission.PERMISSION)
    }

    @Test
    fun notNeededBeforeAndroid17NorWhileTheAppTargetsLess() = runBlocking {
        for ((device, target) in listOf(36 to 37, 37 to 36, 28 to 36)) {
            val access = LocalNetworkPermission(platform, deviceSdk = device, targetSdk = target)
            assertFalse(access.isRequired)
            assertEquals(LocalNetworkAccess.Allowed, access.access)
            assertEquals(LocalNetworkAccess.Allowed, access.request())
        }
        assertNull("nothing asked", shadowOf(activity).lastRequestedPermission)
        assertFalse(asked())
    }

    @Test
    fun theDefaultsAreThisDeviceAndThisBuild() {
        // Robolectric's device and the tests' target are API 36.
        assertEquals(36, context.applicationInfo.targetSdkVersion)
        assertFalse(LocalNetworkPermission(platform).isRequired)
    }

    @Test
    fun grantedNeedsNoQuestion() = runBlocking {
        shadowOf(context).grantPermissions(LocalNetworkPermission.PERMISSION)
        assertTrue(required.isRequired)
        assertEquals(LocalNetworkAccess.Allowed, required.request())
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test
    fun theFirstTimeTheSystemAsks() {
        assertEquals(LocalNetworkAccess.NotAsked, required.access)
        var answer: LocalNetworkAccess? = null
        val asking = CoroutineScope(Dispatchers.Unconfined).launch { answer = required.request() }
        val question = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(LocalNetworkPermission.PERMISSION), question.requestedPermissions.toList())
        assertTrue(asked())
        assertNull("waits for the answer", answer)
        asking.cancel()
    }

    @Test
    fun refusedOnceTheSystemAsksAgain() {
        markAsked()
        shadowOf(context.packageManager).setShouldShowRequestPermissionRationale(LocalNetworkPermission.PERMISSION, true)
        assertEquals(LocalNetworkAccess.Refused, required.access)
        val asking = CoroutineScope(Dispatchers.Unconfined).launch { required.request() }
        assertEquals(listOf(LocalNetworkPermission.PERMISSION), shadowOf(activity).lastRequestedPermission.requestedPermissions.toList())
        asking.cancel()
    }

    @Test
    fun refusedForGoodOnlyTheSettingsCanAllowIt() = runBlocking {
        markAsked()
        shadowOf(context.packageManager).setShouldShowRequestPermissionRationale(LocalNetworkPermission.PERMISSION, false)
        assertEquals(LocalNetworkAccess.InSettings, required.access)
        assertEquals(LocalNetworkAccess.InSettings, required.request())
        assertNull("no question the system would not show", shadowOf(activity).lastRequestedPermission)
        // Allowed there, the transfer goes on.
        shadowOf(context).grantPermissions(LocalNetworkPermission.PERMISSION)
        assertEquals(LocalNetworkAccess.Allowed, required.access)
    }

    @Test
    fun withoutAnActivityInFrontNothingIsAsked() = runBlocking {
        val away = LocalNetworkPermission(LivePlatform(context, { null }), deviceSdk = 37, targetSdk = 37)
        assertEquals(LocalNetworkAccess.NotAsked, away.request())
        assertFalse(asked())
    }
}
