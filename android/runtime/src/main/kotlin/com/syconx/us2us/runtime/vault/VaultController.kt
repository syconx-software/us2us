package com.syconx.us2us.runtime.vault

import com.syconx.us2us.core.vault.BootClock
import com.syconx.us2us.core.vault.UnlockStatus
import com.syconx.us2us.core.vault.Vault
import com.syconx.us2us.core.vault.VaultHardwareKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Clock
import kotlin.coroutines.cancellation.CancellationException

/**
 * The vault lifecycle of PROTOCOL.md §5.2 with the app's own rules: a six-digit code entered twice at
 * creation, attempts recorded as failures *before* the code is checked ([LocalVault]), increasing
 * delays after two wrong codes, an optional wipe after 10, biometric quick unlock through a
 * Keystore key bound to the current biometric enrollment (an RSA wrap of an earlier version moves to
 * AES-GCM at a code unlock and is retired once the new wrap has opened the vault), re-wrapping on a
 * code change, and crypto-shredding for "forgot code" / "erase everything". Verified secure hardware enables
 * vault format v2; v1 moves after a successful code unlock without changing the DEK.
 *
 * The controller never keeps the DEK: every successful unlock returns a fresh [SecretKeyMaterial]
 * that the caller wipes when the app locks.
 *
 * Every call is serialized; the slow ones (key derivation takes about a second by design) run on
 * [dispatcher]. While the biometric prompt is up other calls go on, and a second unlock is refused
 * with [UnlockError.Busy].
 *
 * @param clock the wall clock, for the 7-day rule and for telling the user when the next attempt is
 *   allowed.
 * @param bootClock time since boot including sleep; the wrong-code delays are measured with it.
 */
class VaultController(
    private val directories: AppDirectories,
    private val secureItems: SecureItemStore,
    private val biometrics: BiometricKeyProtector,
    private val clock: Clock = Clock.systemUTC(),
    private val configuration: Configuration = Configuration(),
    private val bootClock: BootClock = AndroidBootClock,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val hardwareKey: VaultHardwareKey? = (secureItems as? KeystoreItemStore)?.vaultHardwareKey(),
) {
    data class Configuration(val iterations: Int = Vault.ITERATIONS)

    private val lock = Any()
    private val sidecarFile: File get() = File(directories.vault, SIDECAR_NAME)

    /** Written under [lock] only; read without it by the cheap getters, which must not wait for a key derivation. */
    @Volatile private var sidecar: VaultSidecar = loadSidecar()
    private var unlockInFlight = false

    private fun vault(): LocalVault = LocalVault(
        directory = directories.vault,
        deviceSecrets = DeviceSecretItem(secureItems),
        configuration = LocalVault.Configuration(configuration.iterations, sidecar.wipeAfterTenFailures),
        clock = clock,
        bootClock = bootClock,
        hardwareKey = hardwareKey,
    )

    /** Whether a vault file exists; a file check that never waits for a running unlock. */
    val hasVault: Boolean get() = File(directories.vault, LocalVault.FILE_NAME).exists()

    /**
     * What the secure hardware adds to the code on this phone (M-6): the vault format (a failed
     * hardware upgrade leaves v1), the Android version and the device-secret key's security level.
     */
    suspend fun deviceProtection(sdk: Int = android.os.Build.VERSION.SDK_INT): DeviceProtection = serialized {
        val level = try {
            (secureItems as? KeystoreItemStore)?.securityLevel()
        } catch (_: Exception) {
            null // Unknown is not proof of software: only a known software key reads as basic.
        }
        DeviceProtection.of(vault().formatVersion, sdk, level)
    }

    // Create

    /**
     * Creates the vault for a new installation (the code entered twice) and returns the fresh DEK.
     * Leftovers of an earlier installation (a device secret, a biometric key) are removed first.
     *
     * @throws VaultException
     */
    suspend fun create(code: String, confirmation: String): SecretKeyMaterial = serialized {
        val vault = vault()
        if (vault.exists) throw VaultException(VaultError.AlreadyExists)
        SecretCodeError.check(code, confirmation)?.let { throw VaultException(VaultError.InvalidNewCode(it)) }
        removeLeftovers()
        val dek = vault().create(code, confirmation)
        sidecar = VaultSidecar(lastCodeEntry = clock.instant())
        saveSidecar()
        maintainWrappingKey()
        VaultLog.info("vault created, format ${vault().formatVersion}")
        dek
    }

    // Code unlock

    /**
     * Wrong codes so far, the current wait and what further wrong codes cost.
     *
     * @throws VaultException [VaultError.Storage] when the attempt counter cannot be read.
     */
    suspend fun unlockStatus(): UnlockStatus = serialized { vault().status() }

    /**
     * Opens the vault with the code. Throws `UnlockError.Vault(VaultError.Wiped)` when the optional
     * wipe fired: the caller must then erase everything else.
     *
     * @throws UnlockException
     */
    suspend fun unlock(code: String): SecretKeyMaterial = serialized { unlockLocked(code) }

    private fun unlockLocked(code: String): SecretKeyMaterial {
        if (unlockInFlight) throw UnlockException(UnlockError.Busy)
        unlockInFlight = true
        try {
            val dek = try {
                vault().unlock(code)
            } catch (e: VaultException) {
                if (e.error == VaultError.Wiped) removeLeftovers()
                VaultLog.notice("code unlock refused")
                throw UnlockException(UnlockError.Vault(e.error), e)
            }
            sidecar = sidecar.copy(
                lastCodeEntry = clock.instant(),
                quickUnlock = sidecar.quickUnlock?.copy(failures = 0),
            )
            saveSidecar()
            maintainWrappingKey()
            return dek
        } finally {
            unlockInFlight = false
        }
    }

    /**
     * Right after a code unlock, with its key: re-creates the biometric wrap when quick unlock is
     * wanted but the wrap is missing, broken, invalidated by an enrollment change (§5.2: entering
     * the code re-arms quick unlock) or still the RSA wrap of an earlier version. The Keystore key
     * needs a match to encrypt, so this shows the prompt; a cancelled or failed one leaves what
     * works (an RSA wrap) and the next code unlock asks again. Returns whether a wrap was stored.
     */
    suspend fun rearmQuickUnlock(key: SecretKeyMaterial, reason: String, cancelTitle: String): Boolean {
        val plan = serialized { startRearm() } ?: return false
        return try {
            storeNewWrap(key, reason, cancelTitle, fallback = (plan as? Rearm.Upgrade)?.legacy)
            true
        } catch (_: BiometricException) {
            VaultLog.notice("quick unlock not re-armed")
            false
        } finally {
            synchronized(lock) { unlockInFlight = false }
        }
    }

    private fun startRearm(): Rearm? {
        if (unlockInFlight || (!sidecar.quickUnlockWanted && sidecar.quickUnlock == null)) return null
        if (!biometrics.availability().isUsable) return null
        val plan = QuickUnlockPolicy.rearm(sidecar.quickUnlock, biometrics::isKeyValid)
        if (plan == Rearm.None) return null
        // The RSA wrap is the one in use while the new one is made (a new wrap whose key is gone is dropped).
        if (plan is Rearm.Upgrade) updateRecord { plan.legacy }
        unlockInFlight = true
        return plan
    }

    /**
     * Wraps the DEK under a fresh Keystore key (one prompt) and stores it with [BiometricWrap.check]
     * for its first unwrap. A [fallback] RSA wrap and its key stay until then; without one, any RSA
     * key goes now. Throws [BiometricException] after dropping a wrap under the replaced key.
     */
    private suspend fun storeNewWrap(key: SecretKeyMaterial, reason: String, cancelTitle: String, fallback: QuickUnlockRecord?) {
        val dek = key.withBytes { it.copyOf() }
        try {
            val wrapped = try {
                biometrics.wrap(dek, reason, cancelTitle)
            } catch (e: BiometricException) {
                serialized { dropWrapUnderReplacedKey() }
                throw e
            } catch (e: CancellationException) {
                withContext(NonCancellable) { serialized { dropWrapUnderReplacedKey() } }
                throw e
            }
            val record = QuickUnlockRecord(wrapped, legacyKey = fallback?.wrappedKey, check = BiometricWrap.check(dek))
            serialized {
                sidecar = sidecar.copy(quickUnlock = record, quickUnlockWanted = true)
                saveSidecar()
                if (fallback == null) biometrics.deleteLegacyKey()
                VaultLog.info(if (fallback == null) "biometric wrap created" else "biometric wrap moving from RSA")
            }
        } finally {
            dek.fill(0)
        }
    }

    /** A wrap attempt replaced the Keystore key: a wrap under the old key opens nothing any more, an RSA wrap still does. */
    private fun dropWrapUnderReplacedKey() {
        val record = sidecar.quickUnlock ?: return
        val kept = when {
            record.legacyKey != null -> record.fallback()
            BiometricWrap.format(record.wrappedKey) == BiometricWrap.Format.LEGACY_RSA -> return
            else -> null
        }
        sidecar = sidecar.copy(quickUnlock = kept)
        saveSidecar()
    }

    // Biometric quick unlock

    suspend fun quickUnlockStatus(): QuickUnlockStatus = serialized { quickUnlockStatusLocked() }

    private fun quickUnlockStatusLocked(): QuickUnlockStatus {
        if (sidecar.quickUnlockWanted && sidecar.quickUnlock == null) return QuickUnlockStatus.CodeRequired(CodeRequiredReason.KEY_PROBLEM)
        val record = sidecar.quickUnlock
        return QuickUnlockPolicy.status(record, sidecar.lastCodeEntry, biometrics.availability(), clock.instant()) {
            record != null && hasWorkingKey(record)
        }
    }

    /** The key behind the record's wrap works, or that of the RSA wrap it is replacing. */
    private fun hasWorkingKey(record: QuickUnlockRecord): Boolean =
        biometrics.isKeyValid(record.wrappedKey) || record.legacyKey?.let(biometrics::isKeyValid) == true

    /**
     * Turns quick unlock on. The code is required to set it up (§5.2), and entering it is a
     * normal, counted unlock attempt; then the prompt with [reason] and [cancelTitle] authorizes
     * the Keystore key to wrap the DEK. Without a match quick unlock stays off
     * (`UnlockError.Biometric`).
     *
     * @throws UnlockException
     */
    suspend fun enableQuickUnlock(code: String, reason: String, cancelTitle: String) {
        val key = serialized {
            if (!biometrics.availability().isUsable) throw UnlockException(UnlockError.CodeRequired(CodeRequiredReason.UNAVAILABLE))
            unlockLocked(code).also { unlockInFlight = true }
        }
        try {
            storeNewWrap(key, reason, cancelTitle, fallback = null)
        } catch (e: BiometricException) {
            throw UnlockException(UnlockError.Biometric(e.error), e)
        } finally {
            key.wipe()
            synchronized(lock) { unlockInFlight = false }
        }
    }

    suspend fun disableQuickUnlock() = serialized {
        biometrics.deleteKey()
        sidecar = sidecar.copy(quickUnlock = null, quickUnlockWanted = false)
        saveSidecar()
    }

    /**
     * Shows the biometric prompt and returns the DEK. A failed match is counted *before* the prompt
     * appears (killing the app during the prompt gains nothing) and taken back on success or
     * cancel; after 5 the code is required. A new wrap that fails or gives back another key than
     * the one it was made from falls back to the RSA wrap it replaces, with a second prompt; once
     * it gives back the DEK, the RSA wrap and its key are deleted.
     *
     * @param reason the prompt's title ("Unlock us2us").
     * @param cancelTitle its negative button, back to the code keypad ("Use code").
     * @throws UnlockException
     */
    suspend fun unlockWithBiometrics(reason: String, cancelTitle: String): SecretKeyMaterial {
        val (record, previousFailures) = serialized { startBiometricUnlock() }
        try {
            val (dek, used) = unwrapChecked(record, reason, cancelTitle, previousFailures)
            try {
                serialized {
                    updateRecord { it.copy(failures = 0) }
                    if (used.check != null) markVerified(used)
                    maintainWrappingKey()
                }
                return SecretKeyMaterial(dek)
            } finally {
                dek.fill(0)
            }
        } finally {
            synchronized(lock) { unlockInFlight = false }
        }
    }

    private fun startBiometricUnlock(): Pair<QuickUnlockRecord, Int> {
        when (val status = quickUnlockStatusLocked()) {
            QuickUnlockStatus.NotEnabled -> throw UnlockException(UnlockError.QuickUnlockNotEnabled)
            is QuickUnlockStatus.CodeRequired -> throw UnlockException(UnlockError.CodeRequired(status.reason))
            is QuickUnlockStatus.Available -> Unit
        }
        val stored = sidecar.quickUnlock
        if (unlockInFlight || stored == null) throw UnlockException(UnlockError.Busy)
        // A new wrap whose key is gone: back to the RSA wrap it replaces, before any prompt.
        val current = stored.fallback()?.takeUnless { biometrics.isKeyValid(stored.wrappedKey) } ?: stored
        unlockInFlight = true
        val counted = current.copy(failures = current.failures + 1)
        sidecar = sidecar.copy(quickUnlock = counted)
        saveSidecar()
        return counted to current.failures
    }

    /**
     * Unwraps [record] and checks the result: the DEK's length, and [QuickUnlockRecord.check] for a
     * new wrap. A new wrap that fails with a key error or gives back another key falls back to its
     * RSA wrap (a second prompt); everything else is booked by [refuseBiometricUnlock].
     *
     * @return the DEK, and the record that gave it.
     */
    private suspend fun unwrapChecked(record: QuickUnlockRecord, reason: String, cancelTitle: String, previousFailures: Int): Pair<ByteArray, QuickUnlockRecord> {
        val fallback = record.fallback()
        val dek = try {
            biometrics.unwrap(record.wrappedKey, reason, cancelTitle)
        } catch (e: BiometricException) {
            if (fallback != null && e.error in KEY_ERRORS) return fallBack(fallback, reason, cancelTitle, previousFailures)
            throw serialized { refuseBiometricUnlock(e, previousFailures) }
        } catch (e: CancellationException) {
            // The app took the prompt down itself (it locked or left): a cancel, not a failed match.
            withContext(NonCancellable) {
                serialized { updateRecord { it.copy(failures = previousFailures) } }
            }
            throw e
        }
        val check = record.check
        if (dek.size == Vault.DEVICE_SECRET_LENGTH && (check == null || BiometricWrap.matchesCheck(dek, check))) return dek to record
        dek.fill(0)
        if (fallback != null) return fallBack(fallback, reason, cancelTitle, previousFailures)
        throw serialized { refuseBiometricUnlock(BiometricException(BiometricError.KEY_FAILURE), previousFailures) }
    }

    /** The new wrap did not work: the RSA wrap is the record again (the counted attempt stays) and opens the vault this time. */
    private suspend fun fallBack(fallback: QuickUnlockRecord, reason: String, cancelTitle: String, previousFailures: Int): Pair<ByteArray, QuickUnlockRecord> {
        serialized { updateRecord { fallback.copy(failures = it.failures) } }
        VaultLog.notice("new biometric wrap failed, RSA wrap kept")
        return unwrapChecked(fallback, reason, cancelTitle, previousFailures)
    }

    /** [used] gave back the DEK: it stays without its check value, and the RSA wrap and key it replaced go. */
    private fun markVerified(used: QuickUnlockRecord) {
        val current = sidecar.quickUnlock ?: return
        if (!current.wrappedKey.contentEquals(used.wrappedKey)) return
        sidecar = sidecar.copy(quickUnlock = current.verified())
        saveSidecar()
        biometrics.deleteLegacyKey()
        VaultLog.info("biometric wrap verified")
    }

    /** Books a biometric refusal and returns what to throw. */
    private fun refuseBiometricUnlock(failure: BiometricException, previousFailures: Int): UnlockException {
        when (failure.error) {
            BiometricError.FAILED -> Unit // counted
            BiometricError.CANCELLED, BiometricError.LOCKOUT, BiometricError.UNAVAILABLE ->
                updateRecord { it.copy(failures = previousFailures) }
            BiometricError.INVALIDATED -> {
                biometrics.deleteKey()
                sidecar = sidecar.copy(quickUnlock = null)
                saveSidecar()
            }
            BiometricError.KEY_FAILURE -> updateRecord { it.copy(failures = previousFailures, needsRewrap = true) }
        }
        VaultLog.notice("biometric unlock refused")
        val error = when (failure.error) {
            BiometricError.INVALIDATED -> UnlockError.CodeRequired(CodeRequiredReason.ENROLLMENT_CHANGED)
            BiometricError.KEY_FAILURE -> UnlockError.CodeRequired(CodeRequiredReason.KEY_PROBLEM)
            BiometricError.LOCKOUT -> UnlockError.CodeRequired(CodeRequiredReason.SYSTEM_LOCKOUT)
            BiometricError.UNAVAILABLE -> UnlockError.CodeRequired(CodeRequiredReason.UNAVAILABLE)
            BiometricError.FAILED ->
                if ((sidecar.quickUnlock?.failures ?: 0) >= QuickUnlockPolicy.MAX_FAILURES) {
                    UnlockError.CodeRequired(CodeRequiredReason.TOO_MANY_FAILURES)
                } else {
                    UnlockError.Biometric(BiometricError.FAILED)
                }
            BiometricError.CANCELLED -> UnlockError.Biometric(BiometricError.CANCELLED)
        }
        return UnlockException(error, failure)
    }

    /** Changes the quick-unlock record, if there still is one (it may have been turned off meanwhile). */
    private fun updateRecord(change: (QuickUnlockRecord) -> QuickUnlockRecord) {
        val record = sidecar.quickUnlock ?: return
        sidecar = sidecar.copy(quickUnlock = change(record))
        saveSidecar()
    }

    // Settings and code change

    /** A failed optional copy/cleanup must not turn a correct PIN or biometric into a refusal. */
    private fun maintainWrappingKey() {
        try {
            secureItems.migrateAfterSuccessfulUnlock()
        } catch (_: IOException) {
            VaultLog.notice("secure item wrapping migration deferred")
        }
    }

    val wipeAfterTenFailures: Boolean get() = sidecar.wipeAfterTenFailures

    /** The optional "wipe after 10 wrong codes" (default off). The UI offers it only while unlocked. */
    suspend fun setWipeAfterTenFailures(enabled: Boolean) = serialized {
        sidecar = sidecar.copy(wipeAfterTenFailures = enabled)
        saveSidecar()
    }

    /**
     * Re-wraps the DEK under a new code (instant; no data is re-encrypted). The current code is a
     * counted attempt. Biometric quick unlock keeps working: it wraps the DEK, which does not
     * change. If the optional "wipe after 10" fires here, everything is shredded as on the lock
     * screen (the biometric key and its wrap of the DEK included) and the error is
     * [VaultError.Wiped]: the caller must erase the local data.
     *
     * @throws VaultException
     */
    suspend fun changeCode(current: String, new: String, confirmation: String) = serialized {
        try {
            vault().changeCode(current, new, confirmation)
        } catch (e: VaultException) {
            if (e.error == VaultError.Wiped) removeLeftovers()
            throw e
        }
        sidecar = sidecar.copy(lastCodeEntry = clock.instant())
        saveSidecar()
        maintainWrappingKey()
        VaultLog.info("code changed")
    }

    // Crypto-shredding

    /**
     * Destroys every key that protects local data: the device secret and its Keystore key, the
     * vault file and attempt counter, the biometric Keystore key and its wrap. Without them the
     * database, key slots and media are unreadable ciphertext; [AppDirectories.eraseAll] then
     * removes it.
     */
    suspend fun destroyKeys() = serialized {
        try {
            vault().destroy()
        } catch (_: VaultException) {
            // removeLeftovers deletes the device secret's Keystore key as well.
        }
        removeLeftovers()
        VaultLog.info("keys destroyed")
    }

    private fun removeLeftovers() {
        try {
            hardwareKey?.deleteKey()
        } catch (_: IOException) {
            VaultLog.error("vault hardware key not deleted")
        }
        try {
            secureItems.deleteAll()
        } catch (_: IOException) {
            VaultLog.error("secure items not deleted")
        }
        biometrics.deleteKey()
        sidecar = VaultSidecar()
        try {
            VaultFiles.delete(sidecarFile)
        } catch (_: IOException) {
            VaultLog.error("settings not deleted")
        }
    }

    // Sidecar file

    private fun loadSidecar(): VaultSidecar = try {
        VaultFiles.read(sidecarFile)?.let(VaultSidecar::fromJson) ?: VaultSidecar()
    } catch (_: IOException) {
        VaultSidecar()
    }

    private fun saveSidecar() {
        try {
            VaultFiles.write(sidecarFile, sidecar.toJson())
        } catch (_: IOException) {
            VaultLog.error("settings not saved")
        }
    }

    private suspend fun <T> serialized(block: () -> T): T = withContext(dispatcher) { synchronized(lock) { block() } }

    companion object {
        const val SIDECAR_NAME = "vault-settings.json"

        /** Errors of a new wrap's key, after which its RSA wrap is tried. */
        private val KEY_ERRORS = setOf(BiometricError.KEY_FAILURE, BiometricError.INVALIDATED)
    }
}
