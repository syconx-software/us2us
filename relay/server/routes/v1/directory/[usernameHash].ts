import { bytesParam, defineApiRoute, limitByAccount, requireAccount } from '../../../http/api'
import { encodeB64u, formatUuid } from '../../../lib/encoding'
import { notFound } from '../../../lib/errors'
import { useRelay } from '../../../relay'
import { envelopeKeyJson } from '../../../services/envelope-keys'

/**
 * §4.4 Exact-match directory lookup; there is deliberately no search. The
 * entry carries the envelope key record or null (§4.5). A suspended account is not found.
 */
export default defineApiRoute({
  GET: async (event) => {
    const accountId = await requireAccount(event)
    const relay = useRelay()
    limitByAccount(accountId, 'directory', relay.config.rateLimits.directory)
    const entry = await relay.accounts.lookup(bytesParam(event, 'usernameHash', 32))
    if (!entry || await relay.suspensions.isSuspended(entry.accountId)) throw notFound('username')
    return {
      accountId: formatUuid(entry.accountId),
      identityKey: encodeB64u(entry.identityKey),
      envelopeKey: envelopeKeyJson(entry.envelopeKey),
    }
  },
})
