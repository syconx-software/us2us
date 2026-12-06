package com.syconx.us2us.runtime.vault

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.PrivateKey
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Where the quick-unlock keys live: the AndroidKeyStore on a phone, software keys in the JVM tests.
 * The current key wraps with AES-256-GCM; the legacy key is the RSA-2048 key pair earlier versions
 * wrapped under, read until the wrap it protects has been replaced ([BiometricWrap.Format]).
 */
internal interface BiometricKeys {
    /** A fresh AES-256 GCM key that needs a strong biometric match for every use, replacing the previous one. */
    fun createKey(): SecretKey

    /** The current AES key, or `null` without one. */
    fun key(): SecretKey?

    /** The RSA private key of earlier versions, or `null` without one. */
    fun legacyKey(): PrivateKey?

    /** Deletes the current AES key; the legacy key stays. */
    fun deleteKey()

    /** Deletes the legacy RSA key; the current key stays. */
    fun deleteLegacyKey()
}

/**
 * The keys in the AndroidKeyStore. The AES key is generated inside the hardware (StrongBox where
 * the phone has it, else the TEE) and never leaves it: every encryption and decryption needs a
 * strong (Class 3) biometric match through a `CryptoObject` (`setUserAuthenticationRequired`,
 * `AUTH_BIOMETRIC_STRONG` with no timeout; on API 28–29 a validity of -1), and the key is
 * invalidated as soon as a face or finger is added or removed
 * (`setInvalidatedByBiometricEnrollment`). The legacy RSA key keeps the alias earlier versions
 * created it under ([alias]); the AES key has its own ([alias] + [AES_SUFFIX]), so both can exist
 * while the wrap moves.
 */
internal class KeystoreBiometricKeys(private val alias: String) : BiometricKeys {
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) } }
    private val aesAlias = alias + AES_SUFFIX

    @Synchronized
    override fun createKey(): SecretKey {
        delete(aesAlias)
        return KeystoreKeys.generatePreferringStrongBox(::generate)
    }

    override fun key(): SecretKey? = keyStore.getKey(aesAlias, null) as? SecretKey

    override fun legacyKey(): PrivateKey? = keyStore.getKey(alias, null) as? PrivateKey

    @Synchronized
    override fun deleteKey() = delete(aesAlias)

    @Synchronized
    override fun deleteLegacyKey() = delete(alias)

    private fun delete(entry: String) {
        try {
            if (keyStore.containsAlias(entry)) keyStore.deleteEntry(entry)
        } catch (_: GeneralSecurityException) {
            // Nothing left to protect if the entry cannot even be listed.
        }
    }

    private fun generate(strongBox: Boolean): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
        val spec = KeyGenParameterSpec.Builder(aesAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(KEY_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            // The Keystore picks every nonce: a caller can never repeat one.
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .setIsStrongBoxBacked(strongBox)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            spec.setUserAuthenticationValidityDurationSeconds(-1)
        }
        init(spec.build())
    }.generateKey()

    companion object {
        const val AES_SUFFIX = ".aes-gcm"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_BITS = 256
    }
}
