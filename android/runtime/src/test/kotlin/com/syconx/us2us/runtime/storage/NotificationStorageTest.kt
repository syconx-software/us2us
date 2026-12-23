package com.syconx.us2us.runtime.storage

import com.google.protobuf.ByteString
import com.syconx.us2us.core.proto.accountBackup
import com.syconx.us2us.core.proto.backupContact
import com.syconx.us2us.core.proto.profileUpdate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Notifications in storage (PROTOCOL.md §4.8): what a contact asked for, kept with its profile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationStorageTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun version14AddsTheColumnToAVersion13DatabaseNobodyAskedYetAndEverythingElseStays() {
        val file = File(temporary.newFolder(), "main.sqlite")
        val account = ByteArray(16) { 7 }
        val old = EncryptedDatabase.open(file, ByteArray(32), Schema.migrations.take(13), PlainSqlDriver)
        old.write {
            it.run(
                "INSERT INTO contacts (account, request_state, display_name, presence_sharing, created_at) VALUES (?, ?, ?, ?, ?)",
                account, "accepted", "Deniz", 1L, 1_700_000_000_000L,
            )
        }
        old.close()

        val upgraded = EncryptedDatabase.open(file, ByteArray(32), Schema.migrations, PlainSqlDriver)
        upgraded.read { connection ->
            assertEquals(14L, connection.pragma("PRAGMA user_version"))
            assertEquals(0L, connection.scalar("SELECT notify FROM contacts"))
            assertEquals("Deniz", connection.scalar("SELECT display_name FROM contacts"))
            assertEquals(1L, connection.scalar("SELECT presence_sharing FROM contacts"))
        }
        upgraded.close()
    }

    @Test
    fun aProfileUpdateTurnsItOnAndOffAnOlderUpdateAndAStripToABlockDoNotKeepIt() {
        val storage = TestEnvironment(temporary.newFolder()).open()
        storage.saveAccount()
        val peer = storage.contactWithConversation().first
        fun asks() = storage.read { it.contacts.get(peer)!! }.profile.notify
        assertFalse("off until the contact says otherwise", asks())

        storage.write { it.contacts.applyProfileUpdate(profileUpdate { displayName = "Deniz"; notify = true; updatedAt = 2_000 }, peer) }
        assertTrue(asks())
        // The core's store reads the same row: this is what marks a send.
        assertEquals(true, storage.contactStore.get(peer)?.notify)

        // An older update is ignored as a whole.
        storage.write { it.contacts.applyProfileUpdate(profileUpdate { displayName = "Deniz"; notify = false; updatedAt = 1_000 }, peer) }
        assertTrue(asks())

        storage.write { it.contacts.applyProfileUpdate(profileUpdate { displayName = "Deniz"; notify = false; updatedAt = 3_000 }, peer) }
        assertFalse(asks())
        assertEquals(false, storage.contactStore.get(peer)?.notify)

        // On again, then only the block is kept: nothing of the profile remains.
        storage.write { it.contacts.applyProfileUpdate(profileUpdate { notify = true; updatedAt = 4_000 }, peer) }
        storage.write { tx ->
            tx.contacts.block(peer)
            tx.contacts.stripToBlock(peer)
        }
        assertFalse(asks())
        storage.close()
    }

    @Test
    fun aBackupCarriesWhatEachContactAskedForAndARestoreBringsItBack() {
        val storage = TestEnvironment(temporary.newFolder()).open()
        storage.saveAccount()
        val asking = storage.contactWithConversation().first
        val quiet = storage.contactWithConversation().first
        storage.write { tx ->
            tx.contacts.setProfile(ContactProfile(displayName = "Uyandır", notify = true), asking)
            tx.contacts.setProfile(ContactProfile(displayName = "Sessiz"), quiet)
        }
        val entries = storage.read { AccountBackupService.backupContacts(it) }
        assertTrue(entries.first { accountIdOf(it.accountId.toByteArray()) == asking }.notify)
        assertFalse(entries.first { accountIdOf(it.accountId.toByteArray()) == quiet }.notify)
        storage.close()

        val newPhone = TestEnvironment(temporary.newFolder()).open()
        newPhone.saveAccount()
        val backup = accountBackup {
            accessKey = ByteString.copyFrom(ByteArray(16) { 6 })
            contacts += entries
            // A backup written before notifications existed has no such field: nobody asked.
            contacts += backupContact { accountId = ByteString.copyFrom(newAccountId().toBytes()); username = "eski_1" }
        }
        newPhone.write { tx -> AccountBackupService.restoreContacts(backup, tx) }
        newPhone.read { tx ->
            assertTrue(tx.contacts.get(asking)!!.profile.notify)
            assertFalse(tx.contacts.get(quiet)!!.profile.notify)
            assertEquals(1, tx.contacts.all().count { it.profile.notify })
        }
        newPhone.close()
    }

    @Test
    fun theAccountKeepsThisPhonesSettingAndAnAccountSavedBeforeItExistedReadsAsOff() {
        val storage = TestEnvironment(temporary.newFolder()).open()
        val account = storage.saveAccount()
        assertFalse(storage.read { it.account.load()!! }.notify)

        storage.accountStore.save(account.copy(notify = true))
        assertTrue(storage.read { it.account.load()!! }.notify)

        // The stored form of an account from before notifications: the field is absent.
        val saved = JSONObject(String(LocalAccountCodec.encode(account.copy(notify = true)), Charsets.UTF_8))
        assertTrue(saved.getBoolean("notify"))
        saved.remove("notify")
        val before = LocalAccountCodec.decode(saved.toString().toByteArray(Charsets.UTF_8), account.identityKeyPair, account.registrationId)
        assertFalse(before.notify)
        assertEquals(account.accountId, before.accountId)
        storage.close()
    }
}
