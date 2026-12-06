package com.syconx.us2us.runtime.vault

import com.syconx.us2us.core.encoding.Hex
import com.syconx.us2us.core.vault.BootClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * A Keystore stand-in: wraps by remembering, unwraps by script. Its blobs have the stored forms of
 * [BiometricWrap] (random bytes of the right shape), so the controller tells them apart as it does
 * on a phone: new wraps are AES-GCM blobs under the current key, [legacyWrap] makes the RSA wrap
 * of an earlier version under the legacy key.
 */
class FakeBiometrics : BiometricKeyProtector {
    @Volatile var availabilityValue = BiometricAvailability(BiometryKind.FINGERPRINT, enrolled = true)
    private val keys = mutableMapOf<String, ByteArray>()
    private val legacyKeys = mutableMapOf<String, ByteArray>()
    private val script = ArrayDeque<BiometricError?>()
    private val wrapScript = ArrayDeque<BiometricError?>()
    private var invalidated = false
    private var legacyInvalidated = false
    private val random = SecureRandom()

    /** The unwrap prompts, in order. */
    val prompts = mutableListOf<Pair<String, String>>()

    /** The wrap prompts, in order. */
    val wrapPrompts = mutableListOf<Pair<String, String>>()
    var deletions = 0
        private set
    var legacyDeletions = 0
        private set

    /** The current key gives back a different secret than it wrapped (a broken key). */
    @Volatile var currentKeyCorrupts = false

    /** The current key fails every unwrap with [BiometricError.KEY_FAILURE]. */
    @Volatile var currentKeyFails = false

    /** Held open until completed: the prompt is up. */
    @Volatile var gate: CompletableDeferred<Unit>? = null

    /** The next unwrap outcomes: `null` = success. */
    @Synchronized
    fun script(vararg outcomes: BiometricError?) {
        script.addAll(outcomes)
    }

    /** The next wrap outcomes: `null` = success. */
    @Synchronized
    fun scriptWrap(vararg outcomes: BiometricError?) {
        wrapScript.addAll(outcomes)
    }

    val hasKey: Boolean @Synchronized get() = keys.isNotEmpty() || legacyKeys.isNotEmpty()
    val hasCurrentKey: Boolean @Synchronized get() = keys.isNotEmpty()
    val hasLegacyKey: Boolean @Synchronized get() = legacyKeys.isNotEmpty()

    /** Faces or fingers changed: the Keystore invalidates every key bound to the enrollment, the RSA key too. */
    @Synchronized
    fun changeEnrollment() {
        invalidated = true
        legacyInvalidated = true
    }

    /** The current key is gone (the RSA key of an earlier version stays). */
    @Synchronized
    fun loseCurrentKey() {
        keys.clear()
    }

    /** What an earlier version stored: an RSA wrap (no prompt), under a fresh legacy key. */
    @Synchronized
    fun legacyWrap(secret: ByteArray): ByteArray {
        val blob = ByteArray(BiometricWrap.LEGACY_RSA_LENGTH).also(random::nextBytes)
        legacyKeys.clear()
        legacyKeys[Hex.encode(blob)] = secret.copyOf()
        legacyInvalidated = false
        return blob
    }

    override fun availability() = availabilityValue

    override suspend fun wrap(secret: ByteArray, reason: String, cancelTitle: String): ByteArray {
        synchronized(this) {
            wrapPrompts += reason to cancelTitle
            // The fresh key replaces the current one before the prompt, whatever the prompt says.
            keys.clear()
            if (wrapScript.isNotEmpty()) wrapScript.removeFirst()?.let { throw BiometricException(it) }
            val nonce = ByteArray(BiometricWrap.NONCE_LENGTH).also(random::nextBytes)
            val blob = BiometricWrap.seal(nonce, ByteArray(secret.size + BiometricWrap.TAG_LENGTH).also(random::nextBytes))
            keys[Hex.encode(blob)] = secret.copyOf()
            invalidated = false
            return blob
        }
    }

    /** As on a phone, a blob of no known form has nothing to say about the key; unwrapping it fails before any prompt. */
    @Synchronized
    override fun isKeyValid(wrapped: ByteArray): Boolean =
        BiometricWrap.format(wrapped) == BiometricWrap.Format.UNKNOWN || (!isInvalidated(wrapped) && entry(wrapped) != null)

    override suspend fun unwrap(wrapped: ByteArray, reason: String, cancelTitle: String): ByteArray {
        if (BiometricWrap.format(wrapped) == BiometricWrap.Format.UNKNOWN) throw BiometricException(BiometricError.KEY_FAILURE)
        synchronized(this) { prompts += reason to cancelTitle }
        gate?.await()
        synchronized(this) {
            if (script.isNotEmpty()) script.removeFirst()?.let { throw BiometricException(it) }
            if (isInvalidated(wrapped)) throw BiometricException(BiometricError.INVALIDATED)
            val secret = entry(wrapped) ?: throw BiometricException(BiometricError.INVALIDATED)
            if (BiometricWrap.format(wrapped) == BiometricWrap.Format.AES_GCM) {
                if (currentKeyFails) throw BiometricException(BiometricError.KEY_FAILURE)
                if (currentKeyCorrupts) return secret.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            }
            return secret.copyOf()
        }
    }

    private fun isInvalidated(wrapped: ByteArray): Boolean =
        if (BiometricWrap.format(wrapped) == BiometricWrap.Format.LEGACY_RSA) legacyInvalidated else invalidated

    private fun entry(wrapped: ByteArray): ByteArray? = when (BiometricWrap.format(wrapped)) {
        BiometricWrap.Format.AES_GCM -> keys[Hex.encode(wrapped)]
        BiometricWrap.Format.LEGACY_RSA -> legacyKeys[Hex.encode(wrapped)]
        BiometricWrap.Format.UNKNOWN -> null
    }

    @Synchronized
    override fun deleteKey() {
        keys.clear()
        legacyKeys.clear()
        deletions += 1
    }

    @Synchronized
    override fun deleteLegacyKey() {
        legacyKeys.clear()
        legacyDeletions += 1
    }
}

/** A wall clock the test moves. */
class ManualClock(private var now: Instant = Instant.parse("2026-10-08T18:52:00Z")) : Clock() {
    @Synchronized
    fun advance(by: Duration) {
        now = now.plus(by.toJavaDuration())
    }

    @Synchronized
    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this
}

/** Time since boot the test moves (the vault measures delays with it). */
class ManualBootClock(private var reading: Duration = 1000.seconds) : BootClock {
    @Synchronized
    fun advance(by: Duration) {
        reading += by
    }

    /** The phone restarted [since] ago. */
    @Synchronized
    fun reboot(since: Duration = Duration.ZERO) {
        reading = since
    }

    @Synchronized
    override fun sinceBoot(): Duration = reading
}

class VaultFixture(root: File) {
    val directories = AppDirectories(File(root, "us2us")).also { it.prepare() }
    val items = InMemorySecureItemStore()
    val biometrics = FakeBiometrics()
    val clock = ManualClock()
    val bootClock = ManualBootClock()
    val vault = reopened()

    /** Another controller on the same files, items and biometrics: the app started again. */
    fun reopened() = VaultController(
        directories = directories,
        secureItems = items,
        biometrics = biometrics,
        clock = clock,
        configuration = VaultController.Configuration(iterations = 1000),
        bootClock = bootClock,
        dispatcher = Dispatchers.Unconfined,
    )

    val vaultFile: File get() = File(directories.vault, "vault.brpv")

    fun pass(duration: Duration) {
        clock.advance(duration)
        bootClock.advance(duration)
    }
}

const val CODE = "482917"
const val OTHER_CODE = "730415"
