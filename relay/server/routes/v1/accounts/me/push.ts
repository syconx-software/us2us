import { defineApiRoute, limitByAccount, readJson, requireAccount } from '../../../../http/api'
import { SMALL_BODY_LIMIT } from '../../../../http/limits'
import { notFound, unauthorized } from '../../../../lib/errors'
import { pushAddressBody } from '../../../../lib/validation'
import { useRelay } from '../../../../relay'

/**
 * §4.8 The account's notification address: the Firebase installation ID
 * the phone it lives on registered with Firebase Cloud Messaging. Stored only for a user who
 * turned notifications on, one per account, in place of any stored one;
 * `DELETE` forgets it, and is the whole of turning notifications off as far
 * as the relay is concerned. A relay that sends no notifications answers
 * `404` to `PUT` and stores nothing.
 */
export default defineApiRoute({
  PUT: async (event) => {
    const accountId = await requireAccount(event)
    const relay = useRelay()
    limitByAccount(accountId, 'push-write', relay.config.rateLimits.pushWrite)
    const address = pushAddressBody(await readJson(event, SMALL_BODY_LIMIT))
    if (!relay.push) throw notFound('notifications')
    // Deleted while this request waited for it; nothing was stored.
    if (!await relay.pushTokens.register(accountId, address)) throw unauthorized()
    relay.push.present(accountId.toString('hex'))
    return null
  },

  DELETE: async (event) => {
    const accountId = await requireAccount(event)
    const relay = useRelay()
    limitByAccount(accountId, 'push-write', relay.config.rateLimits.pushWrite)
    relay.push?.present(accountId.toString('hex'))
    await relay.pushTokens.unregister(accountId)
    return null
  },
})
