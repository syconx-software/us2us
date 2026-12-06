import { eq } from 'drizzle-orm'
import type { Database } from '../db/client'
import { accounts, envelopeKeys } from '../db/schema'
import { encodeB64u } from '../lib/encoding'
import type { EnvelopeKey } from '../lib/validation'

/** The wire form of a record (§4.5), as `GET /v1/keys/{id}`, the identity lookup and the directory serve it. */
export interface EnvelopeKeyJson {
  publicKey: string
  createdAt: number
  signature: string
}

/**
 * The columns of a record, for reads that left-join `envelope_keys` to the
 * account row: drizzle returns null for an account without a record. The
 * bundle, the identity lookup and the directory serve the record this way,
 * in the query they make anyway.
 */
export const envelopeKeyColumns = {
  publicKey: envelopeKeys.publicKey,
  createdAt: envelopeKeys.createdAt,
  signature: envelopeKeys.signature,
}

export function envelopeKeyJson(key: EnvelopeKey | null): EnvelopeKeyJson | null {
  return key && { publicKey: encodeB64u(key.publicKey), createdAt: key.createdAt, signature: encodeB64u(key.signature) }
}

/**
 * Envelope key records (PROTOCOL.md §4.5): at most one per account, replaced
 * by every publication. The relay is blind to them: it checks sizes, never
 * the signature, and serves whatever was published last; clients verify
 * the record against the identity key and keep only newer ones.
 *
 * A key upload with `replaceAll` deletes the record (PreKeyStore.upload),
 * and the foreign key deletes it with the account. A suspension keeps it,
 * like the pre-keys; nobody can look a suspended account up anyway.
 */
export class EnvelopeKeyStore {
  constructor(private readonly database: Database) {}

  /**
   * Stores the account's record in place of the stored one; false if the
   * account is gone. The account row is locked first, like every write that
   * adds a row belonging to an account, so a publication that waited for a
   * deletion finds the account gone instead of failing on the foreign key.
   * (The lock is taken here rather than with lockAccount, because
   * accounts.ts reads this module's columns.)
   */
  async publish(accountId: Buffer, key: EnvelopeKey): Promise<boolean> {
    return this.database.transaction(async (tx) => {
      const [account] = await tx.select({ id: accounts.id }).from(accounts)
        .where(eq(accounts.id, accountId)).for('update')
      if (!account) return false
      await tx.insert(envelopeKeys).values({ accountId, ...key })
        .onDuplicateKeyUpdate({ set: { publicKey: key.publicKey, createdAt: key.createdAt, signature: key.signature } })
      return true
    })
  }
}
