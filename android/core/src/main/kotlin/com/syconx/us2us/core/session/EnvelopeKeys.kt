package com.syconx.us2us.core.session

import com.syconx.us2us.core.AccountId
import com.syconx.us2us.core.proto.Content
import com.syconx.us2us.core.proto.EnvelopeKey
import com.syconx.us2us.core.proto.SealedContent
import com.syconx.us2us.core.relay.EnvelopeKeyEntity
import com.syconx.us2us.core.store.ProtocolStore
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.message.CiphertextMessage
import java.time.Clock
import java.util.Collections

/**
 * Which envelope version goes to whom, and what this account tells others about its own envelope
 * key (PROTOCOL.md §6.5).
 *
 * * Sending: envelope v2 to a contact whose verified envelope key is pinned under the identity key
 *   stored for it, v1 otherwise. An ephemeral v2 envelope over the relay's ephemeral limit goes out
 *   as v1 instead.
 * * Announcing: [ownRecord] rides in every non-ephemeral PreKey envelope and in the first
 *   non-ephemeral envelope to each contact in this process.
 * * Learning: a valid record pins when nothing is pinned, when it is newer, or when it has the pinned
 *   key. Any other record in a verified message unpins (invalid, or older with another key: the
 *   sender's app does not hold the pinned key, or this message is older than the pin, and v1 is
 *   safe either way), and so does a PreKey message without one, other than typing, presence or a
 *   live-location tick. The relay's record pins the same way; one with another key that is not newer
 *   unpins (the relay holds only the account's latest record), while a relay that serves nothing
 *   or something invalid changes nothing. No rule ever pins a key that is not the newest one seen.
 * * Dating: before our record reaches the relay or anyone ([settle]), its time is moved past the
 *   record the relay holds for this account, so a key made by a restore supersedes the one it
 *   replaces even when the old phone's clock ran ahead.
 *
 * Without a [kem] (a JVM client) nothing is announced, pinned or sealed as v2, and v2 is not opened.
 */
class EnvelopeKeys(
    private val accountId: AccountId,
    private val store: ProtocolStore,
    private val kem: EnvelopeKem?,
    seed: EnvelopeSeed?,
    private val identity: IdentityKeyPair,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** Opens envelope v2 addressed to this account; `null` without a KEM or a seed. */
    val opener: EnvelopeOpener? = if (kem != null && seed != null) EnvelopeOpener(kem, seed, accountId) else null

    /** This account's signed envelope key; `null` without a KEM or a seed. Re-dated by [redate]. */
    @Volatile
    var ownRecord: EnvelopeKeyRecord? = if (kem != null && seed != null) EnvelopeKeyRecord.create(seed, accountId, identity, kem) else null
        private set

    private val announced = Collections.synchronizedSet(HashSet<AccountId>())

    /**
     * [seed] dated after [previous], the record the relay holds for this account (§6.5): with
     * another key, 1 ms after it; with the same key, not before it; never further ahead of now
     * than verifiers accept. A previous record that does not verify under our own identity key
     * (forged, or dated too far ahead for anyone to have pinned it) changes nothing.
     */
    fun settle(seed: EnvelopeSeed, previous: EnvelopeKeyEntity?): EnvelopeSeed {
        val kem = kem ?: return seed
        val now = clock.millis()
        val record = EnvelopeKeyRecord.fromEntity(previous)?.takeIf { it.verify(accountId, identity.publicKey, kem, now) }
        val createdAt = settledCreatedAt(seed.createdAt, kem.publicKey(seed.toBytes()), record, now)
        return if (createdAt == seed.createdAt) seed else EnvelopeSeed(seed.toBytes(), createdAt)
    }

    /** Uses [seed] (the same secret, another time) for [ownRecord] from now on, and announces it again. */
    fun redate(seed: EnvelopeSeed) {
        val kem = kem ?: return
        ownRecord = EnvelopeKeyRecord.create(seed, accountId, identity, kem)
        announced.clear()
    }

    /**
     * The record to put into a [SealedContent] of message [type] to [to], or `null`. Ephemeral
     * envelopes never carry it; see [announced] for when a contact counts as told.
     */
    fun recordFor(to: AccountId, type: Int, ephemeral: Boolean): EnvelopeKey? {
        val record = ownRecord ?: return null
        if (ephemeral) return null
        return if (type == CiphertextMessage.PREKEY_TYPE || to !in announced) record.toProto() else null
    }

    /** [to] received a non-ephemeral envelope with [ownRecord]: later envelopes of this process leave it out. */
    fun announced(to: AccountId) {
        if (ownRecord != null) announced += to
    }

    /**
     * Seals [content] for [to], whose stored identity key is [identityKey]: v2 when a valid envelope
     * key of [to] is pinned, v1 otherwise.
     */
    fun seal(content: SealedContent, to: AccountId, identityKey: IdentityKey, ephemeral: Boolean): ByteArray {
        val kem = kem
        val pinned = if (kem != null) store.envelopeKey(to) else null
        if (kem != null && pinned != null) {
            val v2 = SealedEnvelope.sealV2(content, to, pinned.publicKey, kem)
            if (!ephemeral || v2.size <= MAX_EPHEMERAL_ENVELOPE_BYTES) return v2
        }
        return SealedEnvelope.seal(content, identityKey)
    }

    /**
     * Pins the record the relay served for [account] next to [identityKey] (a pre-key bundle, an
     * identity lookup), if it verifies and [identityKey] is the identity stored for [account]. Never
     * unpins: a relay that serves nothing, or an older record, changes nothing.
     */
    fun learnFromRelay(account: AccountId, identityKey: IdentityKey, entity: EnvelopeKeyEntity?) {
        if (kem == null || account == accountId) return
        val record = EnvelopeKeyRecord.fromEntity(entity) ?: return
        val stored = store.identity(account)?.identityKey ?: return
        if (!stored.serialize().contentEquals(identityKey.serialize())) return
        learn(account, identityKey, record, unpinIfInvalid = false)
    }

    /**
     * After a message from [sender] decrypted under [identityKey] and the sender was verified
     * (§6.3): pins the record it carried, or unpins when a PreKey message came without one. Never
     * throws: the message is already decrypted and must reach the app.
     */
    fun learnFromMessage(sender: AccountId, identityKey: IdentityKey?, sealed: SealedContent, content: Content, preKeyMessage: Boolean) {
        if (kem == null || identityKey == null || sender == accountId) return
        runCatching {
            if (sealed.hasSenderEnvelopeKey()) {
                val record = EnvelopeKeyRecord.fromProto(sealed.senderEnvelopeKey)
                if (record != null) learn(sender, identityKey, record, unpinIfInvalid = true) else store.unpinEnvelopeKey(sender)
            } else if (preKeyMessage && !mayBeEphemeral(content)) {
                store.unpinEnvelopeKey(sender)
            }
        }
    }

    /**
     * Pins [record] if it is valid and nothing usable is pinned, it is newer, or it has the pinned
     * key; otherwise unpins, unless the record is invalid and [unpinIfInvalid] is false.
     */
    private fun learn(account: AccountId, identityKey: IdentityKey, record: EnvelopeKeyRecord, unpinIfInvalid: Boolean) {
        val valid = record.verify(account, identityKey, kem, clock.millis())
        val pinned = store.envelopeKey(account)
        val publicKey = record.publicKey
        when {
            valid && (pinned == null || record.createdAt > pinned.createdAt || pinned.publicKey.contentEquals(publicKey)) ->
                store.pinEnvelopeKey(account, identityKey, publicKey, maxOf(record.createdAt, pinned?.createdAt ?: 0))
            valid || unpinIfInvalid -> store.unpinEnvelopeKey(account)
        }
    }

    companion object {
        /** The relay's limit for one ephemeral envelope (PROTOCOL.md §4.6). */
        const val MAX_EPHEMERAL_ENVELOPE_BYTES = 4 * 1024

        /**
         * The time for a record of our key [ownPublicKey], now dated [current], once the relay holds
         * [previous] (already verified): after [previous] with another key, not before it with the
         * same key, and at most [EnvelopeKeyRecord.MAX_CLOCK_AHEAD_MS] ahead of [now].
         */
        fun settledCreatedAt(current: Long, ownPublicKey: ByteArray, previous: EnvelopeKeyRecord?, now: Long): Long {
            previous ?: return current
            val after = if (previous.publicKey.contentEquals(ownPublicKey)) previous.createdAt else previous.createdAt + 1
            val bound = (now + EnvelopeKeyRecord.MAX_CLOCK_AHEAD_MS).coerceAtMost(EnvelopeKeyRecord.MAX_CREATED_AT)
            return maxOf(current, minOf(after, bound))
        }

        /** Contents a sender may send as ephemeral envelopes, which never carry the record. */
        fun mayBeEphemeral(content: Content): Boolean =
            content.hasTyping() || content.hasPresence() || (content.hasData() && content.data.hasLiveLocation())
    }
}
