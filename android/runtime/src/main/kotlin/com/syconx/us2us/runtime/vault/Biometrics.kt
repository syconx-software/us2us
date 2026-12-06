package com.syconx.us2us.runtime.vault

import androidx.biometric.BiometricPrompt

/** The biometric hardware the phone offers for quick unlock. */
enum class BiometryKind { NONE, FINGERPRINT, FACE, IRIS }

/** Why a biometric unlock did not produce the key. */
enum class BiometricError {
    /** No biometric hardware, nothing enrolled, or no secure lock screen. */
    UNAVAILABLE,

    /** The user or the system cancelled (e.g. the app went to the background). Does not count as a failed attempt. */
    CANCELLED,

    /** The face or finger was not recognized. Counts towards the limit of 5. */
    FAILED,

    /** The system locked biometrics after too many failures; the code is required. */
    LOCKOUT,

    /** The enrolled biometrics changed or the key is gone; the code is required and the wrap is discarded. */
    INVALIDATED,

    /** Creating or using the key failed for another reason. */
    KEY_FAILURE,
}

class BiometricException(val error: BiometricError, cause: Throwable? = null) : Exception("biometric: $error", cause)

/** The current biometric situation of the phone. */
data class BiometricAvailability(
    val kind: BiometryKind,
    /** Biometrics of [kind] are enrolled and usable for a strong (Class 3) match. */
    val enrolled: Boolean,
    /** The system has locked biometrics (too many failures). */
    val lockedOut: Boolean = false,
) {
    val isUsable: Boolean get() = kind != BiometryKind.NONE && enrolled && !lockedOut

    companion object {
        val NONE = BiometricAvailability(BiometryKind.NONE, enrolled = false)
    }
}

/**
 * A hardware-bound key that wraps the DEK and can only be used after a biometric match (PROTOCOL.md
 * §5.2 "Biometric quick unlock"). Wraps are stored in the forms of [BiometricWrap].
 */
interface BiometricKeyProtector {
    fun availability(): BiometricAvailability

    /**
     * Creates a fresh key (replacing the previous one; a legacy key stays until [deleteLegacyKey])
     * and returns [secret] wrapped under it as [BiometricWrap.Format.AES_GCM]. The key needs a
     * match to encrypt as well, so this shows the prompt with [reason] as its title and
     * [cancelTitle] on its negative button. A wrap under the replaced key no longer opens, even
     * when this fails.
     *
     * @throws BiometricException
     */
    suspend fun wrap(secret: ByteArray, reason: String, cancelTitle: String): ByteArray

    /**
     * Whether the key behind [wrapped] still exists and was not invalidated by an enrollment
     * change; checked without a prompt.
     */
    fun isKeyValid(wrapped: ByteArray): Boolean

    /**
     * Shows the biometric prompt with [reason] as its title and [cancelTitle] on its negative
     * button, and decrypts [wrapped], whichever of the [BiometricWrap] forms it has.
     *
     * @throws BiometricException
     */
    suspend fun unwrap(wrapped: ByteArray, reason: String, cancelTitle: String): ByteArray

    /** Deletes every key: the current one and the legacy one. */
    fun deleteKey()

    /** Deletes only the legacy key, once a wrap under the current key has replaced its wrap. */
    fun deleteLegacyKey()
}

/** How a finished biometric prompt maps to [BiometricError]. */
object BiometricOutcomes {
    /**
     * Maps a `BiometricPrompt.ERROR_*` code. The prompt lets the user try again after a finger or
     * face is not recognized, so a prompt that ends without a match after at least one [mismatches]
     * counts as [BiometricError.FAILED]; one closed without trying is [BiometricError.CANCELLED].
     */
    fun map(errorCode: Int, mismatches: Int): BiometricError = when (errorCode) {
        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
        BiometricPrompt.ERROR_USER_CANCELED,
        BiometricPrompt.ERROR_CANCELED,
        BiometricPrompt.ERROR_TIMEOUT,
        -> if (mismatches > 0) BiometricError.FAILED else BiometricError.CANCELLED

        BiometricPrompt.ERROR_LOCKOUT,
        BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
        -> BiometricError.LOCKOUT

        BiometricPrompt.ERROR_HW_NOT_PRESENT,
        BiometricPrompt.ERROR_HW_UNAVAILABLE,
        BiometricPrompt.ERROR_NO_BIOMETRICS,
        BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL,
        BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED,
        -> BiometricError.UNAVAILABLE

        else -> BiometricError.FAILED
    }
}

/** A stand-in for phones and builds without quick unlock: never available, never wraps. */
object NoBiometrics : BiometricKeyProtector {
    override fun availability() = BiometricAvailability.NONE

    override suspend fun wrap(secret: ByteArray, reason: String, cancelTitle: String): ByteArray =
        throw BiometricException(BiometricError.UNAVAILABLE)

    override fun isKeyValid(wrapped: ByteArray) = false

    override suspend fun unwrap(wrapped: ByteArray, reason: String, cancelTitle: String): ByteArray =
        throw BiometricException(BiometricError.UNAVAILABLE)

    override fun deleteKey() = Unit

    override fun deleteLegacyKey() = Unit
}
