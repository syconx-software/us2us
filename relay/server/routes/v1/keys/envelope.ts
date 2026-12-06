import { defineApiRoute, limitByAccount, readJson, requireAccount } from '../../../http/api'
import { SMALL_BODY_LIMIT } from '../../../http/limits'
import { unauthorized } from '../../../lib/errors'
import { envelopeKeyRecord } from '../../../lib/validation'
import { useRelay } from '../../../relay'

/**
 * §4.5 Publish the account's envelope key record, in place of any stored
 * one. The relay checks sizes only (a 1216-byte X-Wing public key, a 64-byte
 * signature, `createdAt` in 1..2^53-1) and never the signature, which
 * clients verify with the identity key before they use the key. Served with
 * the bundle, the identity lookup and the directory; deleted by a key
 * upload with `replaceAll` and with the account.
 */
export default defineApiRoute({
  PUT: async (event) => {
    const accountId = await requireAccount(event)
    const relay = useRelay()
    limitByAccount(accountId, 'envelope-key-write', relay.config.rateLimits.envelopeKeyWrite)
    const record = envelopeKeyRecord(await readJson(event, SMALL_BODY_LIMIT))
    // Deleted while this request waited for it; nothing was stored.
    if (!await relay.envelopeKeys.publish(accountId, record)) throw unauthorized()
    return null
  },
})
