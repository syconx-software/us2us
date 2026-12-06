package com.syconx.us2us.runtime.vault

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Hands the biometric prompt the activity it is shown over. */
fun interface ActivityProvider {
    /** The app's resumed activity, or `null` when none is in the foreground. */
    fun resumedActivity(): FragmentActivity?
}

/** Shows a biometric prompt that authorizes [cipher] for one operation and returns it. */
fun interface BiometricPresenter {
    /** @throws BiometricException when the prompt ends without a match. */
    suspend fun authenticate(cipher: Cipher, title: String, negativeButton: String): Cipher
}

/**
 * The production protector: the DEK is wrapped with AES-256-GCM under an AndroidKeyStore key that
 * is generated in StrongBox where the phone has it, else in the TEE, never leaves that hardware,
 * needs a strong biometric match for every use and is invalidated by any change of the enrolled
 * faces or fingers ([KeystoreBiometricKeys]). A symmetric Keystore key needs the match to encrypt
 * as well, so [wrap] shows the prompt too; both directions go through a `BiometricPrompt` with a
 * `CryptoObject` that allows Class 3 biometrics only (no device-credential fallback: the app's own
 * code keypad is the fallback).
 *
 * Earlier versions wrapped with RSA-OAEP (SHA-256, MGF1-SHA-1) under an RSA-2048 Keystore key with
 * the same rules, which needed no prompt to wrap. Such a wrap is still unwrapped here
 * ([BiometricWrap.Format.LEGACY_RSA]) until [VaultController] has replaced it with a verified AES
 * wrap and calls [deleteLegacyKey]; nothing is wrapped with RSA any more.
 */
class KeystoreBiometricProtector internal constructor(
    private val context: Context,
    private val presenter: BiometricPresenter,
    private val keys: BiometricKeys,
) : BiometricKeyProtector {
    constructor(context: Context, presenter: BiometricPresenter, alias: String = DEFAULT_ALIAS) : this(context, presenter, KeystoreBiometricKeys(alias))

    constructor(context: Context, activities: ActivityProvider) : this(context, FragmentBiometricPresenter(activities))

    override fun availability(): BiometricAvailability {
        val kind = hardwareKind()
        return when (BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS ->
                BiometricAvailability(if (kind == BiometryKind.NONE) BiometryKind.FINGERPRINT else kind, enrolled = true)
            else -> BiometricAvailability(kind, enrolled = false)
        }
    }

    /** Fingerprint where the phone has a sensor, else face, else iris (the strong modalities). */
    private fun hardwareKind(): BiometryKind {
        val packages = context.packageManager
        return when {
            packages.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) -> BiometryKind.FINGERPRINT
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && packages.hasSystemFeature(PackageManager.FEATURE_FACE) -> BiometryKind.FACE
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && packages.hasSystemFeature(PackageManager.FEATURE_IRIS) -> BiometryKind.IRIS
            else -> BiometryKind.NONE
        }
    }

    override suspend fun wrap(secret: ByteArray, reason: String, cancelTitle: String): ByteArray {
        if (secret.isEmpty() || secret.size > BiometricWrap.MAX_SECRET_LENGTH) throw BiometricException(BiometricError.KEY_FAILURE)
        val cipher = withContext(Dispatchers.IO) {
            keystore(cleanup = keys::deleteKey) {
                // The Keystore picks the nonce when the operation begins.
                Cipher.getInstance(AES_GCM).apply { init(Cipher.ENCRYPT_MODE, keys.createKey()) }
            }
        }
        val authorized = try {
            presenter.authenticate(cipher, reason, cancelTitle)
        } catch (e: Throwable) {
            // A key that wraps nothing is not kept.
            keys.deleteKey()
            throw e
        }
        return withContext(Dispatchers.IO) {
            keystore(cleanup = keys::deleteKey) {
                authorized.updateAAD(BiometricWrap.AAD)
                val ciphertext = authorized.doFinal(secret)
                BiometricWrap.seal(authorized.iv ?: throw BiometricException(BiometricError.KEY_FAILURE), ciphertext)
            }
        }
    }

    override fun isKeyValid(wrapped: ByteArray): Boolean = try {
        decryptCipher(wrapped)
        true
    } catch (e: BiometricException) {
        // Only a key that is gone or invalidated counts; other trouble shows at the prompt.
        e.error != BiometricError.INVALIDATED
    }

    override suspend fun unwrap(wrapped: ByteArray, reason: String, cancelTitle: String): ByteArray {
        val cipher = withContext(Dispatchers.IO) { decryptCipher(wrapped) }
        val authorized = presenter.authenticate(cipher, reason, cancelTitle)
        return withContext(Dispatchers.IO) {
            keystore {
                val sealed = BiometricWrap.open(wrapped)
                if (sealed == null) {
                    authorized.doFinal(wrapped)
                } else {
                    authorized.updateAAD(BiometricWrap.AAD)
                    authorized.doFinal(sealed.ciphertext)
                }
            }
        }
    }

    override fun deleteKey() {
        keys.deleteKey()
        keys.deleteLegacyKey()
    }

    override fun deleteLegacyKey() = keys.deleteLegacyKey()

    /** The cipher that decrypts [wrapped], ready for the prompt to authorize; the blob's format picks the key. */
    private fun decryptCipher(wrapped: ByteArray): Cipher = keystore {
        val sealed = BiometricWrap.open(wrapped)
        when {
            sealed != null -> {
                val key = keys.key() ?: throw BiometricException(BiometricError.INVALIDATED)
                Cipher.getInstance(AES_GCM).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed.nonce)) }
            }
            BiometricWrap.format(wrapped) == BiometricWrap.Format.LEGACY_RSA -> {
                val key = keys.legacyKey() ?: throw BiometricException(BiometricError.INVALIDATED)
                Cipher.getInstance(LEGACY_TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, LEGACY_OAEP) }
            }
            else -> throw BiometricException(BiometricError.KEY_FAILURE)
        }
    }

    /**
     * Runs a Keystore step; its failures become [BiometricException] ([BiometricError.INVALIDATED]
     * for a key invalidated by an enrollment change), after [cleanup].
     */
    private inline fun <T> keystore(cleanup: () -> Unit = {}, step: () -> T): T = try {
        step()
    } catch (e: BiometricException) {
        cleanup()
        throw e
    } catch (e: GeneralSecurityException) {
        cleanup()
        val invalidated = e is KeyPermanentlyInvalidatedException || e.cause is KeyPermanentlyInvalidatedException
        throw BiometricException(if (invalidated) BiometricError.INVALIDATED else BiometricError.KEY_FAILURE, e)
    } catch (e: ProviderException) {
        cleanup()
        throw BiometricException(BiometricError.KEY_FAILURE, e)
    } catch (e: IllegalStateException) {
        // No secure lock screen or nothing enrolled: the Keystore refuses the key.
        cleanup()
        throw BiometricException(BiometricError.KEY_FAILURE, e)
    } catch (e: IllegalArgumentException) {
        cleanup()
        throw BiometricException(BiometricError.KEY_FAILURE, e)
    }

    /** The security level of the AES key (`KeyProperties.SECURITY_LEVEL_*`), or `null` without one. */
    fun securityLevel(): Int? = try {
        keys.key()?.let(KeystoreKeys::securityLevel)
    } catch (_: GeneralSecurityException) {
        null
    }

    companion object {
        const val DEFAULT_ALIAS = "us2us.biometric-unlock"
        private const val AES_GCM = "AES/GCM/NoPadding"
        private const val TAG_BITS = BiometricWrap.TAG_LENGTH * 8
        private const val LEGACY_TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding"

        /** SHA-256 for OAEP and SHA-1 for MGF1: what earlier versions wrapped with. */
        private val LEGACY_OAEP = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
    }
}

/**
 * The androidx `BiometricPrompt` over the app's resumed [FragmentActivity]: Class 3 biometrics
 * only, the negative button as the way back to the code keypad, no confirmation step after a
 * face match. No activity in the foreground is a system cancel.
 */
class FragmentBiometricPresenter(private val activities: ActivityProvider) : BiometricPresenter {
    override suspend fun authenticate(cipher: Cipher, title: String, negativeButton: String): Cipher = withContext(Dispatchers.Main.immediate) {
        val activity = activities.resumedActivity() ?: throw BiometricException(BiometricError.CANCELLED)
        suspendCancellableCoroutine { continuation ->
            var mismatches = 0
            var finished = false
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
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

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (finished) return
                    finished = true
                    continuation.resumeWithException(BiometricException(BiometricOutcomes.map(errorCode, mismatches)))
                }
            }
            val prompt = BiometricPrompt(activity, callback)
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setNegativeButtonText(negativeButton)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .setConfirmationRequired(false)
                .build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
            continuation.invokeOnCancellation {
                Handler(Looper.getMainLooper()).post {
                    finished = true
                    prompt.cancelAuthentication()
                }
            }
        }
    }
}
