package com.syconx.us2us.runtime.vault

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64

/**
 * Biometric quick unlock with the AES-GCM wrap (PROTOCOL.md §5.2): turning it on takes one match,
 * and a phone that still holds the RSA wrap of an earlier version keeps it working until a new wrap
 * has given back the DEK. The code opens the vault whatever happens to the wraps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BiometricMigrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var fixture: VaultFixture
    private val biometrics get() = fixture.biometrics
    private val fingerprint = QuickUnlockStatus.Available(BiometryKind.FINGERPRINT)

    @Before
    fun setUp() {
        fixture = VaultFixture(temporary.newFolder())
    }

    private val sidecarFile get() = File(fixture.directories.vault, VaultController.SIDECAR_NAME)

    private fun record(): QuickUnlockRecord = VaultSidecar.fromJson(sidecarFile.readBytes()).quickUnlock ?: error("no quick-unlock record")

    private fun format(wrap: ByteArray) = BiometricWrap.format(wrap)

    /**
     * A phone updated from an earlier version: the vault, and quick unlock on with an RSA wrap of
     * its DEK, in the settings file as that version wrote it. Returns a controller started on it
     * and the DEK.
     */
    private suspend fun earlierVersion(wrap: (ByteArray) -> ByteArray = biometrics::legacyWrap): Pair<VaultController, SecretKeyMaterial> {
        val dek = fixture.vault.create(CODE, CODE)
        val wrapped = Base64.getEncoder().encodeToString(dek.withBytes(wrap))
        sidecarFile.writeText(
            """{"wipeAfterTenFailures":false,"lastCodeEntry":${fixture.clock.millis()},"quickUnlockWanted":true,""" +
                """"quickUnlock":{"wrappedKey":"$wrapped","failures":0,"needsRewrap":false}}""",
        )
        return fixture.reopened() to dek
    }

    private suspend fun expectUnlockError(expected: UnlockError, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $expected")
        } catch (e: UnlockException) {
            assertEquals(expected, e.error)
        }
    }

    @Test
    fun turningItOnTakesOneMatchAndTheFirstUnlockVerifiesTheWrap() = runBlocking {
        val vault = fixture.vault
        val created = vault.create(CODE, CODE)
        vault.enableQuickUnlock(CODE, "Unlock us2us", "Use code")
        assertEquals(listOf("Unlock us2us" to "Use code"), biometrics.wrapPrompts)
        val fresh = record()
        assertEquals(BiometricWrap.Format.AES_GCM, format(fresh.wrappedKey))
        assertNotNull(fresh.check)
        assertNull(fresh.legacyKey)
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(created))
        assertNull("the check value outlived the first unlock", record().check)
        assertTrue(fixture.reopened().unlockWithBiometrics("r", "c").matches(created))
        assertEquals(1, biometrics.wrapPrompts.size)
    }

    @Test
    fun withoutAMatchQuickUnlockStaysOff() = runBlocking {
        val vault = fixture.vault
        val created = vault.create(CODE, CODE)
        biometrics.scriptWrap(BiometricError.CANCELLED)
        expectUnlockError(UnlockError.Biometric(BiometricError.CANCELLED)) { vault.enableQuickUnlock(CODE, "r", "c") }
        assertEquals(QuickUnlockStatus.NotEnabled, vault.quickUnlockStatus())
        assertFalse(biometrics.hasKey)
        // The right code was no failure, and it still opens the vault.
        assertEquals(0, vault.unlockStatus().failures)
        assertTrue(vault.unlock(CODE).matches(created))
        vault.enableQuickUnlock(CODE, "r", "c")
        assertEquals(fingerprint, vault.quickUnlockStatus())
    }

    @Test
    fun anRsaWrapOfAnEarlierVersionKeepsWorking() = runBlocking {
        val (vault, dek) = earlierVersion()
        assertEquals(fingerprint, vault.quickUnlockStatus())
        repeat(2) { assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek)) }
        // A biometric unlock moves nothing: that would take a second prompt.
        assertTrue(biometrics.wrapPrompts.isEmpty())
        assertEquals(BiometricWrap.Format.LEGACY_RSA, format(record().wrappedKey))
        assertTrue(biometrics.hasLegacyKey)
    }

    @Test
    fun theNextCodeEntryMovesTheWrapAndItsFirstUseRetiresRsa() = runBlocking {
        val (vault, dek) = earlierVersion()
        val rsa = record().wrappedKey
        val key = vault.unlock(CODE)
        assertTrue(vault.rearmQuickUnlock(key, "Unlock us2us", "Use code"))
        assertEquals(listOf("Unlock us2us" to "Use code"), biometrics.wrapPrompts)
        val moving = record()
        assertEquals(BiometricWrap.Format.AES_GCM, format(moving.wrappedKey))
        assertArrayEquals(rsa, moving.legacyKey)
        assertNotNull(moving.check)
        // Until the new wrap has given back the DEK, the RSA wrap and key stay.
        assertTrue(biometrics.hasLegacyKey)
        assertEquals(0, biometrics.legacyDeletions)
        assertTrue(fixture.reopened().unlockWithBiometrics("r", "c").matches(dek))
        assertEquals(1, biometrics.prompts.size)
        val moved = record()
        assertArrayEquals(moving.wrappedKey, moved.wrappedKey)
        assertNull(moved.legacyKey)
        assertNull(moved.check)
        assertFalse(biometrics.hasLegacyKey)
        // Nothing left to move: the next code entry shows no prompt.
        val restarted = fixture.reopened()
        assertFalse(restarted.rearmQuickUnlock(restarted.unlock(CODE), "r", "c"))
        assertTrue(restarted.unlockWithBiometrics("r", "c").matches(dek))
        assertEquals(1, biometrics.wrapPrompts.size)
    }

    @Test
    fun aMoveWithoutAMatchKeepsTheRsaWrapAndTriesAgain() = runBlocking {
        val (vault, dek) = earlierVersion()
        val rsa = record()
        biometrics.scriptWrap(BiometricError.CANCELLED, BiometricError.KEY_FAILURE)
        assertFalse(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertFalse(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertEquals(rsa, record())
        assertTrue(biometrics.hasLegacyKey)
        assertFalse(biometrics.hasCurrentKey)
        assertEquals(fingerprint, vault.quickUnlockStatus())
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertEquals(3, biometrics.wrapPrompts.size)
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
        assertFalse(biometrics.hasLegacyKey)
    }

    @Test
    fun aNewWrapThatFailsFallsBackToRsaWithASecondPrompt() = runBlocking {
        val (vault, dek) = earlierVersion()
        val rsa = record().wrappedKey
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        biometrics.currentKeyFails = true
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
        assertEquals(2, biometrics.prompts.size)
        val back = record()
        assertArrayEquals(rsa, back.wrappedKey)
        assertNull(back.legacyKey)
        assertNull(back.check)
        assertEquals(0, back.failures)
        assertTrue(biometrics.hasLegacyKey)
        // The next code entry tries again.
        biometrics.currentKeyFails = false
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
        assertFalse(biometrics.hasLegacyKey)
    }

    @Test
    fun aNewWrapGivingBackAnotherKeyIsNeverUsed() = runBlocking {
        val (vault, dek) = earlierVersion()
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        biometrics.currentKeyCorrupts = true
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
        assertEquals(BiometricWrap.Format.LEGACY_RSA, format(record().wrappedKey))
        // Without an RSA wrap behind it, the code is asked for instead.
        biometrics.currentKeyCorrupts = false
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
        vault.disableQuickUnlock()
        vault.enableQuickUnlock(CODE, "r", "c")
        biometrics.currentKeyCorrupts = true
        expectUnlockError(UnlockError.CodeRequired(CodeRequiredReason.KEY_PROBLEM)) { vault.unlockWithBiometrics("r", "c") }
        biometrics.currentKeyCorrupts = false
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
    }

    @Test
    fun aNewWrapWhoseKeyIsGoneFallsBackBeforeThePrompt() = runBlocking {
        val (vault, dek) = earlierVersion()
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        biometrics.loseCurrentKey()
        assertEquals(fingerprint, vault.quickUnlockStatus())
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
        assertEquals(1, biometrics.prompts.size)
        assertEquals(BiometricWrap.Format.LEGACY_RSA, format(record().wrappedKey))
    }

    @Test
    fun anEnrollmentChangeInvalidatesBothKeysAndTheCodeRearms() = runBlocking {
        val (vault, dek) = earlierVersion()
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        biometrics.changeEnrollment()
        val changed = UnlockError.CodeRequired(CodeRequiredReason.ENROLLMENT_CHANGED)
        assertEquals(QuickUnlockStatus.CodeRequired(CodeRequiredReason.ENROLLMENT_CHANGED), vault.quickUnlockStatus())
        expectUnlockError(changed) { vault.unlockWithBiometrics("r", "c") }
        assertTrue(biometrics.prompts.isEmpty())
        val key = vault.unlock(CODE)
        assertTrue(key.matches(dek))
        assertTrue(vault.rearmQuickUnlock(key, "r", "c"))
        // An invalidated RSA wrap is not kept as a fallback: its key goes now.
        assertNull(record().legacyKey)
        assertFalse(biometrics.hasLegacyKey)
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
    }

    @Test
    fun anEnrollmentChangeBeforeTheMoveIsRearmedByTheCode() = runBlocking {
        val (vault, dek) = earlierVersion()
        biometrics.changeEnrollment()
        assertEquals(QuickUnlockStatus.CodeRequired(CodeRequiredReason.ENROLLMENT_CHANGED), vault.quickUnlockStatus())
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertNull(record().legacyKey)
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
    }

    @Test
    fun anUnreadableWrapAsksForTheCodeOnceAndIsReplaced() = runBlocking {
        val (vault, dek) = earlierVersion { ByteArray(40) { 7 } }
        expectUnlockError(UnlockError.CodeRequired(CodeRequiredReason.KEY_PROBLEM)) { vault.unlockWithBiometrics("r", "c") }
        assertTrue(biometrics.prompts.isEmpty())
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertTrue(vault.unlockWithBiometrics("r", "c").matches(dek))
    }

    @Test
    fun theCodeOpensTheVaultWhateverHappensToTheWraps() = runBlocking {
        val (vault, dek) = earlierVersion()
        biometrics.scriptWrap(BiometricError.KEY_FAILURE)
        assertFalse(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        biometrics.currentKeyFails = true
        biometrics.changeEnrollment()
        expectUnlockError(UnlockError.CodeRequired(CodeRequiredReason.ENROLLMENT_CHANGED)) { vault.unlockWithBiometrics("r", "c") }
        biometrics.availabilityValue = BiometricAvailability.NONE
        val key = vault.unlock(CODE)
        assertTrue(key.matches(dek))
        // No usable biometrics: nothing to re-arm, no prompt.
        assertFalse(vault.rearmQuickUnlock(key, "r", "c"))
        assertEquals(2, biometrics.wrapPrompts.size)
        assertEquals(0, vault.unlockStatus().failures)
    }

    @Test
    fun turningItOffDuringTheMoveDeletesBothKeys() = runBlocking {
        val (vault, dek) = earlierVersion()
        assertTrue(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        vault.disableQuickUnlock()
        assertFalse(biometrics.hasKey)
        assertEquals(QuickUnlockStatus.NotEnabled, vault.quickUnlockStatus())
        // Off means off: the next code entry does not turn it back on.
        assertFalse(vault.rearmQuickUnlock(vault.unlock(CODE), "r", "c"))
        assertTrue(vault.unlock(CODE).matches(dek))
    }
}
