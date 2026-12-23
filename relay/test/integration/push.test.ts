import { randomBytes } from 'node:crypto'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { Api, b64u, eventually, register, registerWithAccessKey, send, sleep, solvedPow, type TestAccount } from '../support/client'
import { TestDb, uuidBytes } from '../support/db'
import { FAKE_ACCESS_TOKEN, FakeFcm } from '../support/fcm'
import { startRelay, type RelayProcess } from '../support/relay'
import { TestSocket } from '../support/ws'

const ACK_TIMEOUT_MS = 400
/** Long enough for a notification that must not be sent to have shown up. */
const QUIET_MS = 300

type Contact = TestAccount & { accessKey: string }
type Notified = Contact & { address: string }

let fcm: FakeFcm
let relay: RelayProcess
let api: Api
let db: TestDb

beforeAll(async () => {
  fcm = await FakeFcm.start()
  relay = await startRelay({ ...fcm.env, WS_ACK_TIMEOUT_MS: String(ACK_TIMEOUT_MS) })
  api = new Api(relay.url)
  db = await TestDb.connect()
})

afterAll(async () => {
  expect(relay.errors()).toEqual([])
  // One access token served every notification of the run.
  expect(fcm.tokenRequests).toBe(1)
  await db.close()
  await relay.stop()
  await fcm.stop()
})

/** Shaped like a Firebase installation ID; they are opaque to the relay. */
const newAddress = () => b64u(randomBytes(16))
const setAddress = (account: TestAccount, address: unknown, on = api) => on.put('/v1/accounts/me/push', { token: account.authToken, json: { address } })
const clearAddress = (account: TestAccount) => api.delete('/v1/accounts/me/push', { token: account.authToken })
const sendMarked = (recipient: Contact, on = api) => send(on, recipient, randomBytes(160), '?notify=1')
const sent = (address: string) => fcm.sentTo(address).length

async function storedAddress(account: TestAccount): Promise<string | null> {
  const rows = await db.query<{ token: Buffer }>('SELECT token FROM push_tokens WHERE account_id = ?', [uuidBytes(account.accountId)])
  return rows[0]?.token.toString('ascii') ?? null
}

/** An account whose user turned notifications on. */
async function notified(): Promise<Notified> {
  const account = await registerWithAccessKey(api)
  const address = newAddress()
  expect((await setAddress(account, address)).status).toBe(204)
  return { ...account, address }
}

/** How many notifications went to the address, once any that was on its way has arrived. */
async function settled(address: string, waitMs = QUIET_MS): Promise<number> {
  await sleep(waitMs)
  return sent(address)
}

describe('the notification address', () => {
  it('requires a valid auth token and a notification address, and stores nothing otherwise', async () => {
    const account = await register(api)
    const address = newAddress()
    expect((await api.put('/v1/accounts/me/push', { json: { address } })).status).toBe(401)
    expect((await api.put('/v1/accounts/me/push', { token: b64u(randomBytes(32)), json: { address } })).status).toBe(401)
    expect((await api.delete('/v1/accounts/me/push')).status).toBe(401)
    expect((await api.get('/v1/accounts/me/push', { token: account.authToken })).status).toBe(405)
    for (const value of ['', 'short', `${address} `, `${address}/`, 'a'.repeat(4097), 7, null]) {
      const refused = await setAddress(account, value)
      expect(refused.status).toBe(400)
      expect(refused.body.error.code).toBe('bad_request')
    }
    expect((await api.put('/v1/accounts/me/push', { token: account.authToken, body: 'not json', headers: { 'content-type': 'application/json' } })).status).toBe(400)
    expect(await storedAddress(account)).toBeNull()
  })

  it('keeps one address per account and gives an address to the account that registered it last', async () => {
    const first = await register(api)
    const second = await register(api)
    const address = newAddress()
    const stored = await setAddress(first, address)
    expect(stored.status).toBe(204)
    expect(stored.body).toHaveLength(0)
    expect(await storedAddress(first)).toBe(address)
    expect((await setAddress(first, address)).status).toBe(204)

    const replacement = newAddress()
    expect((await setAddress(first, replacement)).status).toBe(204)
    expect(await storedAddress(first)).toBe(replacement)
    expect(await db.count('push_tokens WHERE account_id = ?', [uuidBytes(first.accountId)])).toBe(1)

    // The phone got another account: the old one no longer notifies it.
    expect((await setAddress(second, replacement)).status).toBe(204)
    expect(await storedAddress(second)).toBe(replacement)
    expect(await storedAddress(first)).toBeNull()
  })

  it('stores the token and its hash and nothing about time or use', async () => {
    const columns = await db.query<{ name: string }>(
      'SELECT column_name AS name FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ? ORDER BY ordinal_position',
      ['push_tokens'],
    )
    expect(columns.map(column => column.name)).toEqual(['account_id', 'token', 'token_hash'])
  })

  it('is forgotten on DELETE, which succeeds whether or not one is stored', async () => {
    const recipient = await notified()
    expect((await clearAddress(recipient)).status).toBe(204)
    expect(await storedAddress(recipient)).toBeNull()
    expect((await clearAddress(recipient)).status).toBe(204)
    expect((await sendMarked(recipient)).status).toBe(202)
    expect(await settled(recipient.address)).toBe(0)
  })

  it('is forgotten when the auth token is rotated, and goes with the account', async () => {
    const moved = await notified()
    const next = b64u(randomBytes(32))
    expect((await api.post('/v1/accounts/me/token', { token: moved.authToken, json: { newAuthToken: next } })).status).toBe(204)
    expect(await storedAddress(moved)).toBeNull()
    expect((await sendMarked(moved)).status).toBe(202)
    expect(await settled(moved.address)).toBe(0)

    const deleted = await notified()
    expect((await api.delete('/v1/accounts/me', { token: deleted.authToken })).status).toBe(204)
    expect(await db.count('push_tokens WHERE token_hash = SHA2(?, 256) OR account_id = ?', [deleted.address, uuidBytes(deleted.accountId)])).toBe(0)
  })

  it('is limited per account', async () => {
    const limited = await startRelay({ ...fcm.env, RATE_LIMIT_PUSH_WRITE: '2/hour' })
    try {
      const limitedApi = new Api(limited.url)
      const [busy, other] = [await register(limitedApi), await register(limitedApi)]
      expect((await setAddress(busy, newAddress(), limitedApi)).status).toBe(204)
      expect((await limitedApi.delete('/v1/accounts/me/push', { token: busy.authToken })).status).toBe(204)
      const refused = await setAddress(busy, newAddress(), limitedApi)
      expect(refused.status).toBe(429)
      expect(refused.body.error.code).toBe('rate_limited')
      expect((await setAddress(other, newAddress(), limitedApi)).status).toBe(204)
      expect(limited.errors()).toEqual([])
    } finally {
      await limited.stop()
    }
  })
})

describe('a marked envelope stored for an account that is away', () => {
  it('asks Firebase for one fixed message, however many envelopes follow', async () => {
    const recipient = await notified()
    const plain = await send(api, recipient, randomBytes(160))
    const first = await sendMarked(recipient)
    expect(first.status).toBe(202)
    // The mark changes nothing about the answer.
    expect(Object.keys(first.body)).toEqual(Object.keys(plain.body))
    await eventually(() => sent(recipient.address) === 1)
    const more = [await sendMarked(recipient), await sendMarked(recipient)]
    expect(await settled(recipient.address)).toBe(1)

    const [message] = fcm.sentTo(recipient.address)
    expect(message!.authorization).toBe(`Bearer ${FAKE_ACCESS_TOKEN}`)
    expect(message!.body).toEqual({
      message: {
        fid: recipient.address,
        android: {
          priority: 'HIGH',
          collapse_key: 'new_message',
          ttl: '1209600s',
          notification: { body_loc_key: 'push_new_message', channel_id: 'messages', tag: 'new_message' },
        },
        apns: {
          headers: {
            'apns-push-type': 'alert',
            'apns-priority': '10',
            'apns-collapse-id': 'new_message',
            'apns-expiration': expect.stringMatching(/^\d{10}$/),
          },
          payload: { aps: { alert: { 'loc-key': 'push.new_message' }, sound: 'new_message.caf' } },
        },
      },
    })
    // Nothing that names the account or an envelope leaves the relay.
    for (const secret of [recipient.accountId, recipient.accountId.replace(/-/g, ''), b64u(uuidBytes(recipient.accountId)), first.body.id, ...more.map(response => response.body.id)]) {
      expect(message!.text).not.toContain(secret)
    }
    expect(await eventually(async () => await db.count('envelopes WHERE recipient = ?', [uuidBytes(recipient.accountId)]) === 4)).toBe(true)
  })

  it('asks again once the app was there: on its socket, or fetching its mailbox', async () => {
    const recipient = await notified()
    await sendMarked(recipient)
    await eventually(() => sent(recipient.address) === 1)

    const socket = await TestSocket.synced(relay.wsUrl, recipient.authToken)
    socket.ack(socket.messages.map(frame => frame.id!))
    await socket.close()
    await eventually(async () => {
      await sendMarked(recipient)
      return sent(recipient.address) === 2
    })
    expect(await settled(recipient.address)).toBe(2)

    expect((await api.get('/v1/messages', { token: recipient.authToken })).status).toBe(200)
    await sendMarked(recipient)
    await eventually(() => sent(recipient.address) === 3)
    await sendMarked(recipient)
    expect(await settled(recipient.address)).toBe(3)
  })

  it('sends nothing for an unmarked envelope, a stranger, an ephemeral envelope, or an account without an address', async () => {
    const recipient = await notified()
    const path = `/v1/messages/${recipient.accountId}`
    expect((await send(api, recipient, randomBytes(160))).status).toBe(202)
    expect((await send(api, recipient, randomBytes(160), '?notify=true')).status).toBe(202)
    expect((await send(api, recipient, randomBytes(160), '?notify=0')).status).toBe(202)
    expect((await send(api, recipient, randomBytes(160), '?ephemeral=1&notify=1')).status).toBe(202)
    const pow = await solvedPow(api, `purpose=message&to=${recipient.accountId}`)
    expect((await api.put(`${path}?notify=1`, { body: randomBytes(160), headers: { 'x-pow': `${pow.token}:${pow.nonce}` } })).status).toBe(202)
    expect((await api.put(`${path}?notify=1`, { body: randomBytes(160), headers: { 'x-access-key': b64u(randomBytes(16)) } })).status).toBe(403)
    expect(await settled(recipient.address)).toBe(0)

    const without = await registerWithAccessKey(api)
    const before = fcm.messages.length
    expect((await sendMarked(without)).status).toBe(202)
    await sleep(QUIET_MS)
    expect(fcm.messages).toHaveLength(before)

    // None of those used up the account's one notification.
    await sendMarked(recipient)
    await eventually(() => sent(recipient.address) === 1)
  })

  it('forgets an address that Firebase reports gone', async () => {
    const recipient = await notified()
    fcm.gone.add(recipient.address)
    await sendMarked(recipient)
    await eventually(async () => await storedAddress(recipient) === null)
    expect(sent(recipient.address)).toBe(1)
    await sendMarked(recipient)
    expect(await settled(recipient.address)).toBe(1)
  })

  it('keeps accepting envelopes while Firebase is down, and asks again for the next one', async () => {
    const recipient = await notified()
    fcm.down = true
    try {
      const started = Date.now()
      expect((await sendMarked(recipient)).status).toBe(202)
      expect(Date.now() - started).toBeLessThan(1000)
      // One send and one more after a pause, then the relay gives up on this one.
      await eventually(() => sent(recipient.address) === 2)
    } finally {
      fcm.down = false
    }
    expect(await storedAddress(recipient)).toBe(recipient.address)
    await eventually(async () => {
      await sendMarked(recipient)
      return sent(recipient.address) === 3
    })
    expect(await settled(recipient.address)).toBe(3)
  })
})

describe('a marked envelope for an account whose socket is open', () => {
  it('sends nothing while the app acknowledges', async () => {
    const recipient = await notified()
    const socket = await TestSocket.synced(relay.wsUrl, recipient.authToken)
    await sendMarked(recipient)
    const [frame] = await socket.waitForMessages(1)
    socket.ack([frame!.id!])
    expect(await settled(recipient.address, ACK_TIMEOUT_MS + QUIET_MS)).toBe(0)
    await socket.close()
    expect(await settled(recipient.address)).toBe(0)
  })

  it('notifies when the envelope is not acknowledged in time, and again only after the socket answered', async () => {
    const recipient = await notified()
    const socket = await TestSocket.synced(relay.wsUrl, recipient.authToken)
    await sendMarked(recipient)
    await eventually(() => sent(recipient.address) === 1)
    await sendMarked(recipient)
    expect(await settled(recipient.address, ACK_TIMEOUT_MS + QUIET_MS)).toBe(1)

    socket.send({ type: 'ping' })
    await socket.waitFor(frame => frame.type === 'pong')
    await sendMarked(recipient)
    await eventually(() => sent(recipient.address) === 2)
    await socket.close()
    expect(await settled(recipient.address)).toBe(2)
  })

  it('notifies when the socket closes with the envelope unacknowledged', async () => {
    const recipient = await notified()
    const socket = await TestSocket.synced(relay.wsUrl, recipient.authToken)
    await sendMarked(recipient)
    await socket.waitForMessages(1)
    await socket.close()
    await eventually(() => sent(recipient.address) === 1)
    expect(await settled(recipient.address, ACK_TIMEOUT_MS + QUIET_MS)).toBe(1)
  })
})

describe('a relay without a Firebase key', () => {
  it('stores no address, says so, and ignores the mark', async () => {
    const plain = await startRelay()
    try {
      const plainApi = new Api(plain.url)
      const account = await registerWithAccessKey(plainApi)
      const refused = await setAddress(account, newAddress(), plainApi)
      expect(refused.status).toBe(404)
      expect(refused.body.error.code).toBe('not_found')
      expect(await storedAddress(account)).toBeNull()
      expect((await plainApi.delete('/v1/accounts/me/push', { token: account.authToken })).status).toBe(204)
      const before = fcm.messages.length
      expect((await sendMarked(account, plainApi)).status).toBe(202)
      await sleep(QUIET_MS)
      expect(fcm.messages).toHaveLength(before)
      expect(plain.errors()).toEqual([])
    } finally {
      await plain.stop()
    }
  })

  it('refuses to start with a key file it cannot use', async () => {
    await expect(startRelay({ FCM_SERVICE_ACCOUNT_FILE: '/nonexistent/us2us-service-account.json' }))
      .rejects.toThrow('FCM_SERVICE_ACCOUNT_FILE cannot be read')
  })
})
