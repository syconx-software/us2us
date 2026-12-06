package com.syconx.us2us.runtime.vault

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators
import android.os.Build
import android.os.CancellationSignal
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.seconds
import android.hardware.biometrics.BiometricPrompt as FrameworkPrompt

/**
 * Biometric quick unlock on the phone: the AES key in the Keystore, which needs a real fingerprint
 * match to wrap as well as to unwrap, and the move from an RSA wrap of an earlier version.
 *
 * Needs a secure lock screen and an enrolled fingerprint; skipped otherwise. On the emulator the
 * match comes from the host while a prompt is up, once per prompt: `adb -e emu finger touch 1`.
 */
@RunWith(AndroidJUnit4::class)
class BiometricDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val alias = "us2us.biometric-unlock.test"
    private lateinit var root: File
    private lateinit var items: KeystoreItemStore

    @Before
    fun setUp() {
        root = File(context.noBackupFilesDir, "biometric-device-test").also { it.deleteRecursively() }
        items = KeystoreItemStore(File(root, "items"), "us2us.secure-items.biometric-test")
    }

    @After
    fun tearDown() {
        KeystoreBiometricProtector(context, presenter = { _, _, _ -> throw BiometricException(BiometricError.CANCELLED) }, alias = alias).deleteKey()
        items.deleteAll()
        root.deleteRecursively()
    }

    /** Without the prompt's authorization the Keystore refuses to encrypt, and the key is not kept. */
    @Test
    fun theKeyIsHardwareBoundAndEncryptingNeedsAMatch(): Unit = runBlocking {
        var level: Int? = null
        lateinit var protector: KeystoreBiometricProtector
        protector = KeystoreBiometricProtector(context, presenter = { cipher, _, _ -> cipher.also { level = protector.securityLevel() } }, alias = alias)
        val availability = protector.availability()
        Log.i(TAG, "availability: $availability")
        assumeTrue("no enrolled strong biometrics", availability.isUsable)
        try {
            protector.wrap(ByteArray(32) { it.toByte() }, "Unlock us2us", "Use code")
            fail("encrypted without a match")
        } catch (e: BiometricException) {
            assertEquals(BiometricError.KEY_FAILURE, e.error)
        }
        Log.i(TAG, "biometric key: ${securityLevelName(level)}")
        assertTrue(level != null)
        assertEquals(null, protector.securityLevel())
    }

    @Test
    fun aFingerprintMatchUnlocksTheVault(): Unit = runBlocking {
        withHostActivity { vault, _ ->
            assertTrue(vault.quickUnlockStatus() is QuickUnlockStatus.Available)
            Log.i(TAG, "prompt up: touch the sensor (adb -e emu finger touch 1)")
            val unlocked = withTimeout(90.seconds) { vault.unlockWithBiometrics("Unlock us2us", "Use code") }
            assertTrue(unlocked.matches(vault.unlock(CODE)))
            assertTrue(vault.quickUnlockStatus() is QuickUnlockStatus.Available)
            Log.i(TAG, "unlocked with the fingerprint")
        }
    }

    /**
     * Host-driven (`-e host mismatch`): after the match that turns quick unlock on, an unknown
     * finger while the prompt is up (`adb -e emu finger touch 2`), then Back. Giving up after a
     * mismatch is a failed attempt and stays counted; a plain cancel is not.
     */
    @Test
    fun aMismatchThenCancelIsAFailedAttempt(): Unit = runBlocking {
        assumeTrue("host-driven", hostStep() == "mismatch")
        withHostActivity { vault, _ ->
            Log.i(TAG, "prompt up: touch an unknown finger, then press Back")
            try {
                withTimeout(90.seconds) { vault.unlockWithBiometrics("Unlock us2us", "Use code") }
                fail("unlocked without a match")
            } catch (e: UnlockException) {
                assertEquals(UnlockError.Biometric(BiometricError.FAILED), e.error)
            }
            val sidecar = VaultSidecar.fromJson(File(File(root, "us2us/vault"), VaultController.SIDECAR_NAME).readBytes())
            assertEquals(1, sidecar.quickUnlock?.failures)
            Log.i(TAG, "mismatch then cancel counted as a failed attempt")
        }
    }

    /**
     * Host-driven (`-e host enroll`): another fingerprint is enrolled while this test waits. The
     * Keystore invalidates the key, the lock screen asks for the code, and the code with one match
     * re-arms quick unlock with a new key.
     */
    @Test
    fun anEnrollmentChangeAsksForTheCodeOnce(): Unit = runBlocking {
        assumeTrue("host-driven", hostStep() == "enroll")
        withHostActivity { vault, _ ->
            assertTrue(vault.quickUnlockStatus() is QuickUnlockStatus.Available)
            Log.i(TAG, "waiting: enroll another fingerprint now")
            val changed = QuickUnlockStatus.CodeRequired(CodeRequiredReason.ENROLLMENT_CHANGED)
            withTimeout(240.seconds) {
                while (vault.quickUnlockStatus() != changed) delay(1000)
            }
            Log.i(TAG, "enrollment change seen; prompt up: touch the sensor")
            val key = vault.unlock(CODE)
            assertTrue(withTimeout(90.seconds) { vault.rearmQuickUnlock(key, "Unlock us2us", "Use code") })
            assertTrue(vault.quickUnlockStatus() is QuickUnlockStatus.Available)
            Log.i(TAG, "code re-armed quick unlock")
        }
    }

    /**
     * A phone updated from an earlier version: an RSA key pair made as that version made it, and
     * the DEK wrapped to its public key. The RSA wrap still unlocks (one touch); the next code entry
     * moves it to AES (one touch); the first AES unlock (one touch) checks the DEK and only then
     * deletes the RSA key.
     */
    @Test
    fun anRsaWrapOfAnEarlierVersionMovesToAes(): Unit = runBlocking {
        withHostActivity(enable = false) { vault, protector ->
            val dek = vault.unlock(CODE)
            val wrapped = dek.withBytes { earlierVersionWrap(it) }
            val sidecar = File(File(root, "us2us/vault"), VaultController.SIDECAR_NAME)
            sidecar.writeBytes(VaultSidecar(lastCodeEntry = java.time.Instant.now(), quickUnlock = QuickUnlockRecord(wrapped), quickUnlockWanted = true).toJson())
            val restarted = VaultController(AppDirectories(File(root, "us2us")), items, protector, configuration = VaultController.Configuration(1000))
            assertTrue(protector.isKeyValid(wrapped))
            Log.i(TAG, "prompt up (RSA): touch the sensor")
            assertTrue(withTimeout(90.seconds) { restarted.unlockWithBiometrics("Unlock us2us", "Use code") }.matches(dek))
            Log.i(TAG, "prompt up (new wrap): touch the sensor")
            assertTrue(withTimeout(90.seconds) { restarted.rearmQuickUnlock(restarted.unlock(CODE), "Unlock us2us", "Use code") })
            assertTrue(keystore().containsAlias(alias))
            Log.i(TAG, "prompt up (AES): touch the sensor")
            assertTrue(withTimeout(90.seconds) { restarted.unlockWithBiometrics("Unlock us2us", "Use code") }.matches(dek))
            assertFalse("the RSA key outlived the move", keystore().containsAlias(alias))
            assertTrue(keystore().containsAlias(alias + KeystoreBiometricKeys.AES_SUFFIX))
            Log.i(TAG, "moved from RSA to AES")
        }
    }

    /** What an earlier version did when quick unlock was turned on: an RSA-2048 key pair in the Keystore, the secret wrapped to its public key without a prompt. */
    private fun earlierVersionWrap(secret: ByteArray): ByteArray {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(2048)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            spec.setUserAuthenticationValidityDurationSeconds(-1)
        }
        val publicKey = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply { initialize(spec.build()) }.generateKeyPair().public
        val portable = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_RSA).generatePublic(X509EncodedKeySpec(publicKey.encoded))
        val oaep = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
        return Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
            init(Cipher.ENCRYPT_MODE, portable, oaep)
            doFinal(secret)
        }
    }

    private fun keystore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun hostStep(): String? = InstrumentationRegistry.getArguments().getString("host")

    /** A vault over the test's activity, quick unlock turned on with one touch unless [enable] is false. */
    private suspend fun withHostActivity(enable: Boolean = true, body: suspend (VaultController, KeystoreBiometricProtector) -> Unit) {
        val host = Intent().setClassName(context.packageName, "androidx.test.core.app.InstrumentationActivityInvoker\$EmptyActivity")
        val scenario = ActivityScenario.launch<Activity>(host)
        try {
            val activity = AtomicReference<Activity>()
            scenario.onActivity { activity.set(it) }
            val protector = KeystoreBiometricProtector(context, FrameworkBiometricPresenter { activity.get() }, alias)
            assumeTrue("no enrolled strong biometrics", protector.availability().isUsable)
            val vault = VaultController(AppDirectories(File(root, "us2us")).also { it.prepare() }, items, protector, configuration = VaultController.Configuration(1000))
            vault.create(CODE, CODE)
            if (enable) {
                Log.i(TAG, "prompt up (turning quick unlock on): touch the sensor")
                withTimeout(90.seconds) { vault.enableQuickUnlock(CODE, "Unlock us2us", "Use code") }
            }
            body(vault, protector)
        } finally {
            scenario.close()
        }
    }

    private companion object {
        const val TAG = "us2us.vault.test"
        const val CODE = "482917"
    }
}

/**
 * The platform `BiometricPrompt` over any [Activity], for this test APK, which has no
 * FragmentActivity to host the androidx prompt the app uses. Same Keystore key, same
 * `CryptoObject`, same Class 3 rule and the same outcome mapping.
 */
private class FrameworkBiometricPresenter(private val activity: () -> Activity?) : BiometricPresenter {
    override suspend fun authenticate(cipher: Cipher, title: String, negativeButton: String): Cipher = withContext(Dispatchers.Main) {
        val host = activity() ?: throw BiometricException(BiometricError.CANCELLED)
        suspendCancellableCoroutine { continuation ->
            val cancel = CancellationSignal()
            var mismatches = 0
            var finished = false
            fun fail(code: Int) {
                if (finished) return
                finished = true
                continuation.resumeWithException(BiometricException(BiometricOutcomes.map(code, mismatches)))
            }
            val builder = FrameworkPrompt.Builder(host)
                .setTitle(title)
                .setNegativeButton(negativeButton, host.mainExecutor) { _, _ -> fail(androidx.biometric.BiometricPrompt.ERROR_NEGATIVE_BUTTON) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG)
            builder.setConfirmationRequired(false)
            builder.build().authenticate(
                FrameworkPrompt.CryptoObject(cipher),
                cancel,
                host.mainExecutor,
                object : FrameworkPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: FrameworkPrompt.AuthenticationResult) {
                        if (finished) return
                        finished = true
                        val authorized = result.cryptoObject?.cipher
                        if (authorized == null) {
                            continuation.resumeWithException(BiometricException(BiometricError.KEY_FAILURE))
                        } else {
                            continuation.resume(authorized)
                        }
                    }

                    override fun onAuthenticationFailed() {
                        mismatches += 1
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) = fail(errorCode)
                },
            )
            continuation.invokeOnCancellation { cancel.cancel() }
        }
    }
}
