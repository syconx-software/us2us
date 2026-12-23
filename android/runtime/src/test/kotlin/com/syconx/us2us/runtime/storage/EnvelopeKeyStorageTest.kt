package com.syconx.us2us.runtime.storage

import com.google.protobuf.kotlin.toByteString
import com.syconx.us2us.core.messenger.InvalidBackupException
import com.syconx.us2us.core.messenger.LocalAccount
import com.syconx.us2us.core.proto.accountBackup
import com.syconx.us2us.core.session.EnvelopeSeed
import com.syconx.us2us.core.store.ProtocolStore
import com.syconx.us2us.core.vault.BackupFile
import com.syconx.us2us.runtime.facade.AccountBackupFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.libsignal.protocol.IdentityKeyPair
import java.io.File

/** Envelope keys on the encrypted database (PROTOCOL.md §6.5): schema v13, pins, the account's seed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EnvelopeKeyStorageTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var environment: TestEnvironment
    private lateinit var storage: LocalStorage
    private lateinit var account: LocalAccount
    private lateinit var store: ProtocolStore
    private val contact = newAccountId()
    private val contactIdentity = IdentityKeyPair.generate().publicKey
    private val publicKey = ByteArray(1216) { it.toByte() }

    @Before
    fun setUp() {
        environment = TestEnvironment(temporary.newFolder())
        storage = environment.open()
        account = storage.saveAccount()
        store = ProtocolStore(account.identityKeyPair, account.registrationId, storage.protocolStorage)
    }

    @After
    fun tearDown() = storage.close()

    @Test
    fun aVersion12DatabaseGainsTheEnvelopeKeyTableAndKeepsItsData() {
        val file = File(temporary.newFolder(), "main.sqlite")
        val old = EncryptedDatabase.open(file, ByteArray(32), Schema.migrations.take(12), PlainSqlDriver)
        old.write { it.run("INSERT INTO processed_envelopes (relay_id, processed_at) VALUES (?, ?)", "env-1", 1L) }
        old.close()
        val upgraded = EncryptedDatabase.open(file, ByteArray(32), Schema.migrations.take(13), PlainSqlDriver)
        upgraded.read { connection ->
            assertEquals(13L, connection.pragma("PRAGMA user_version"))
            val columns = connection.query("PRAGMA table_info(envelope_keys)").map { it.text("name") }
            assertEquals(listOf("account", "identity_key", "public_key", "created_at"), columns)
            assertEquals(1L, connection.scalar("SELECT count(*) FROM processed_envelopes"))
        }
        upgraded.close()
    }

    @Test
    fun version13RunAgainOverItsOwnTableCompletesAndKeepsThePins() {
        val file = File(temporary.newFolder(), "main.sqlite")
        val first = EncryptedDatabase.open(file, ByteArray(32), Schema.migrations.take(13), PlainSqlDriver)
        first.write {
            it.run("INSERT INTO envelope_keys (account, identity_key, public_key, created_at) VALUES (?, ?, ?, ?)", contact.toBytes(), ByteArray(33) { 5 }, publicKey, 7L)
            it.execute("PRAGMA user_version = 12")
        }
        first.close()
        val again = EncryptedDatabase.open(file, ByteArray(32), Schema.migrations.take(13), PlainSqlDriver)
        again.read { connection ->
            assertEquals(13L, connection.pragma("PRAGMA user_version"))
            assertEquals(7L, connection.scalar("SELECT created_at FROM envelope_keys"))
        }
        again.close()
    }

    @Test
    fun aVersion13ThatFailsHalfWayLeavesVersion12AndTheNextStartCompletesIt() {
        val file = File(temporary.newFolder(), "main.sqlite")
        val v12 = Schema.migrations.take(12)
        val old = EncryptedDatabase.open(file, ByteArray(32), v12, PlainSqlDriver)
        old.write { it.run("INSERT INTO processed_envelopes (relay_id, processed_at) VALUES (?, ?)", "env-1", 1L) }
        old.close()
        // The step's own table goes in, then a statement fails: the whole step is rolled back.
        val broken = Migration(13, Schema.v13.statements + "CREATE TABLE envelope_keys (x)")
        val failure = assertThrows(StorageException::class.java) { EncryptedDatabase.open(file, ByteArray(32), v12 + broken, PlainSqlDriver) }
        assertEquals(13, (failure.error as StorageError.MigrationFailed).version)
        val untouched = EncryptedDatabase.open(file, ByteArray(32), v12, PlainSqlDriver)
        untouched.read { connection ->
            assertEquals(12L, connection.pragma("PRAGMA user_version"))
            assertEquals(0L, connection.scalar("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'envelope_keys'"))
        }
        untouched.close()
        val upgraded = EncryptedDatabase.open(file, ByteArray(32), Schema.migrations.take(13), PlainSqlDriver)
        upgraded.read { connection ->
            assertEquals(13L, connection.pragma("PRAGMA user_version"))
            assertEquals(0L, connection.scalar("SELECT count(*) FROM envelope_keys"))
            assertEquals(1L, connection.scalar("SELECT count(*) FROM processed_envelopes"))
        }
        upgraded.close()
    }

    @Test
    fun aPinSurvivesARestartAndIsUsedOnlyUnderItsIdentity() {
        store.saveIdentity(contact.protocolAddress(), contactIdentity)
        assertTrue(store.pinEnvelopeKey(contact, contactIdentity, publicKey, 5))
        assertFalse("an older record", store.pinEnvelopeKey(contact, contactIdentity, publicKey, 4))
        storage.close()
        storage = environment.open()
        store = ProtocolStore(account.identityKeyPair, account.registrationId, storage.protocolStorage)
        val pinned = checkNotNull(store.envelopeKey(contact))
        assertArrayEquals(publicKey, pinned.publicKey)
        assertEquals(5L, pinned.createdAt)

        store.saveIdentity(contact.protocolAddress(), IdentityKeyPair.generate().publicKey)
        assertNull("another identity key", store.envelopeKey(contact))
    }

    @Test
    fun forgettingAContactOrItsProtocolStateRemovesThePin() {
        store.saveIdentity(contact.protocolAddress(), contactIdentity)
        store.pinEnvelopeKey(contact, contactIdentity, publicKey, 5)
        store.forget(contact)
        assertNull(storage.protocolStorage.loadEnvelopeKey(contact.toString()))

        store.saveIdentity(contact.protocolAddress(), contactIdentity)
        store.pinEnvelopeKey(contact, contactIdentity, publicKey, 6)
        storage.write { tx -> storage.protocolStorage.deleteProtocolState(contact, tx.connection) }
        assertNull(storage.protocolStorage.loadEnvelopeKey(contact.toString()))
        store.unpinEnvelopeKey(contact)
    }

    @Test
    fun aPinMadeWhileReceivingLeavesTheStagedRatchetStaged() {
        store.saveIdentity(contact.protocolAddress(), contactIdentity)
        val bob = Party.on(storage, account)
        val alice = Party.inMemory()
        alice.sessions.startSession(bob.accountId, bob.bundle())
        val envelope = alice.encryptTo(bob, "pq")
        runBlocking {
            storage.protocolStorage.withStagedInboundWrites {
                bob.sessions.decrypt(alice.accountId, envelope.type, envelope.serialize())
                assertTrue(storage.protocolStorage.hasStagedWrites)
                store.pinEnvelopeKey(contact, contactIdentity, publicKey, 7)
                store.unpinEnvelopeKey(contact)
                store.pinEnvelopeKey(contact, contactIdentity, publicKey, 8)
                assertTrue("the ratchet still waits for the message", storage.protocolStorage.hasStagedWrites)
            }
        }
        assertEquals(8L, store.envelopeKey(contact)?.createdAt)
    }

    @Test
    fun theAccountKeepsItsSeedAndAnOlderAccountHasNone() {
        val seed = EnvelopeSeed.generate(1_800_000_000_000)
        val withSeed = account.copy(envelopeSeed = seed)
        val decoded = LocalAccountCodec.decode(LocalAccountCodec.encode(withSeed), account.identityKeyPair, account.registrationId)
        assertEquals(seed, decoded.envelopeSeed)

        val older = JSONObject(String(LocalAccountCodec.encode(account), Charsets.UTF_8))
        assertFalse(older.has("envelopeSeed"))
        assertNull(LocalAccountCodec.decode(older.toString().toByteArray(), account.identityKeyPair, account.registrationId).envelopeSeed)
        // What a build from before envelope keys reads: the same fields, the seed's keys unknown to it.
        val stored = JSONObject(String(LocalAccountCodec.encode(withSeed), Charsets.UTF_8))
        assertEquals(older.keyNames() + setOf("envelopeSeed", "envelopeSeedCreatedAt"), stored.keyNames())

        storage.accountStore.save(withSeed)
        storage.close()
        storage = environment.open()
        assertEquals(seed, storage.read { it.account.load() }?.envelopeSeed)
    }

    private fun JSONObject.keyNames(): Set<String> = keys().asSequence().toSet()

    @Test
    fun aBackupWithAMalformedSeedIsRefusedBeforeAnythingChanges() {
        val password = "yedek parolam 7"
        fun backup(seed: ByteArray) = BackupFile.create(
            password,
            accountBackup {
                version = 1
                accountId = account.accountId.toBytes().toByteString()
                authToken = account.authToken.toBytes().toByteString()
                identityKeyPair = account.identityKeyPair.serialize().toByteString()
                registrationId = account.registrationId
                username = account.username.value
                accessKey = account.accessKey.toBytes().toByteString()
                envelopeKeySeed = seed.toByteString()
            }.toByteArray(),
            1000,
        )
        assertEquals(32, AccountBackupFile.import(backup(ByteArray(32) { 1 }), password).backup.envelopeKeySeed.size())
        assertTrue(AccountBackupFile.import(backup(ByteArray(0)), password).backup.envelopeKeySeed.isEmpty)
        assertThrows(InvalidBackupException::class.java) { AccountBackupFile.import(backup(ByteArray(31)), password) }
    }
}
