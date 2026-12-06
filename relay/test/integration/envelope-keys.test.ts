import { randomBytes, randomUUID } from 'node:crypto'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import {
  Api,
  b64u,
  eventually,
  oneTimeKeys,
  register,
  registerWithAccessKey,
  send,
  sendEphemeral,
  type TestAccount,
} from '../support/client'
import { communityApi } from '../support/community'
import { TestDb, uuidBytes } from '../support/db'
import { startRelay, type RelayProcess } from '../support/relay'
import { TestSocket } from '../support/ws'

// The default ENVELOPE_MAX_BYTES (64 KiB), as in production.
let relay: RelayProcess
let api: Api
let db: TestDb
let viewer: TestAccount

beforeAll(async () => {
  relay = await startRelay({ SUSPENSION_CHECK_SECONDS: '1' })
  api = new Api(relay.url)
  db = await TestDb.connect()
  viewer = await register(api)
})

afterAll(async () => {
  expect(relay.errors()).toEqual([])
  await db.close()
  await relay.stop()
})

/** Shaped like a client's record; the relay checks sizes only, never the signature. */
function envelopeKey(createdAt = Date.now()) {
  return { publicKey: b64u(randomBytes(1216)), createdAt, signature: b64u(randomBytes(64)) }
}

const publish = (account: TestAccount, json: unknown) => api.put('/v1/keys/envelope', { token: account.authToken, json })
const bundle = (account: TestAccount) => api.get(`/v1/keys/${account.accountId}`, { token: viewer.authToken })
const identity = (account: TestAccount) => api.get(`/v1/accounts/${account.accountId}/identity`, { token: viewer.authToken })
const directory = (account: TestAccount) => api.get(`/v1/directory/${account.usernameHash}`, { token: viewer.authToken })
const storedRows = (account: TestAccount) => db.count('envelope_keys WHERE account_id = ?', [uuidBytes(account.accountId)])

/** The record as each of the three lookups serves it; all three must agree. */
async function served(account: TestAccount): Promise<unknown> {
  const responses = await Promise.all([bundle(account), identity(account), directory(account)])
  for (const response of responses) expect(response.status).toBe(200)
  const [first, ...rest] = responses.map(response => response.body.envelopeKey)
  for (const other of rest) expect(other).toEqual(first)
  return first
}

describe('publishing an envelope key record', () => {
  it('requires a valid auth token', async () => {
    const record = envelopeKey()
    expect((await api.put('/v1/keys/envelope', { json: record })).status).toBe(401)
    const wrong = await api.put('/v1/keys/envelope', { token: b64u(randomBytes(32)), json: record })
    expect(wrong.status).toBe(401)
    expect(wrong.body.error.code).toBe('unauthorized')
    expect((await api.get('/v1/keys/envelope', { token: viewer.authToken })).status).toBe(405)
  })

  it('refuses records of the wrong shape and stores nothing', async () => {
    const account = await register(api)
    const valid = envelopeKey()
    const invalid: unknown[] = [
      { ...valid, publicKey: b64u(randomBytes(1215)) },
      { ...valid, publicKey: b64u(randomBytes(1217)) },
      { ...valid, publicKey: `${b64u(randomBytes(1216))}=` },
      { ...valid, signature: b64u(randomBytes(63)) },
      { ...valid, signature: b64u(randomBytes(65)) },
      { ...valid, createdAt: 0 },
      { ...valid, createdAt: -1 },
      { ...valid, createdAt: 1.5 },
      { ...valid, createdAt: String(valid.createdAt) },
      { ...valid, createdAt: 2 ** 53 },
      { publicKey: valid.publicKey, signature: valid.signature },
      { publicKey: valid.publicKey, createdAt: valid.createdAt },
      { createdAt: valid.createdAt, signature: valid.signature },
      [valid],
      null,
    ]
    for (const json of invalid) {
      const response = await publish(account, json)
      expect(response.status, JSON.stringify(json)?.slice(0, 80)).toBe(400)
      expect(response.body.error.code).toBe('bad_request')
    }
    const notJson = await api.put('/v1/keys/envelope', { token: account.authToken, body: 'not json', headers: { 'content-type': 'application/json' } })
    expect(notJson.status).toBe(400)
    expect(await storedRows(account)).toBe(0)
  })

  it('serves no record before one is published', async () => {
    const account = await register(api)
    expect(await served(account)).toBeNull()
    // The field is always present, and the rest of each answer is unchanged.
    expect((await identity(account)).body).toEqual({ accountId: account.accountId, identityKey: account.identityKey, envelopeKey: null })
    expect((await directory(account)).body).toEqual({ accountId: account.accountId, identityKey: account.identityKey, envelopeKey: null })
  })

  it('serves the published record in the bundle, the identity lookup and the directory', async () => {
    const account = await register(api)
    const record = envelopeKey(2 ** 53 - 1)
    const response = await publish(account, { ...record, futureField: 'ignored' })
    expect(response.status).toBe(204)
    expect(await served(account)).toEqual(record)
    expect(Buffer.from(record.publicKey, 'base64url')).toHaveLength(1216)

    const { body } = await bundle(account)
    expect(body).toMatchObject({ accountId: account.accountId, identityKey: account.identityKey, envelopeKey: record })
    expect(await storedRows(account)).toBe(1)
  })

  it('replaces the stored record with every publication, whatever its time', async () => {
    const account = await register(api)
    const first = envelopeKey(2_000_000)
    expect((await publish(account, first)).status).toBe(204)
    const second = envelopeKey(1)
    expect((await publish(account, second)).status).toBe(204)
    expect(await served(account)).toEqual(second)
    // Publishing the same record again changes nothing.
    expect((await publish(account, second)).status).toBe(204)
    expect(await served(account)).toEqual(second)
    expect(await storedRows(account)).toBe(1)
  })

  it('keeps the record on a key upload and deletes it on replaceAll', async () => {
    const account = await register(api)
    const record = envelopeKey()
    expect((await publish(account, record)).status).toBe(204)

    expect((await api.put('/v1/keys', { token: account.authToken, json: { oneTimePreKeys: oneTimeKeys(100, 3) } })).status).toBe(204)
    expect((await api.put('/v1/keys', { token: account.authToken, json: { replaceAll: false } })).status).toBe(204)
    expect(await served(account)).toEqual(record)

    expect((await api.put('/v1/keys', { token: account.authToken, json: { replaceAll: true, oneTimePreKeys: oneTimeKeys(200, 3) } })).status).toBe(204)
    expect(await served(account)).toBeNull()
    expect(await storedRows(account)).toBe(0)

    // A refused upload deletes nothing.
    const again = envelopeKey()
    expect((await publish(account, again)).status).toBe(204)
    expect((await api.put('/v1/keys', { token: account.authToken, json: { replaceAll: true, oneTimePreKeys: 'x' } })).status).toBe(400)
    expect(await served(account)).toEqual(again)

    // The restored app publishes again.
    const restored = envelopeKey()
    expect((await api.put('/v1/keys', { token: account.authToken, json: { replaceAll: true } })).status).toBe(204)
    expect((await publish(account, restored)).status).toBe(204)
    expect(await served(account)).toEqual(restored)
  })

  it('goes with the account', async () => {
    const account = await register(api)
    expect((await publish(account, envelopeKey())).status).toBe(204)
    expect((await api.delete('/v1/accounts/me', { token: account.authToken })).status).toBe(204)
    expect(await storedRows(account)).toBe(0)
    expect((await identity(account)).status).toBe(404)
    expect((await publish(account, envelopeKey())).status).toBe(401)
  })

  it('stays through a suspension, while nobody can look the account up', async () => {
    const account = await register(api)
    const record = envelopeKey()
    expect((await publish(account, record)).status).toBe(204)
    await db.query('INSERT INTO suspended_accounts (account_id, suspended_at, reason, applied_at) VALUES (?, ?, ?, NULL)',
      [uuidBytes(account.accountId), Date.now(), 'test'])
    await eventually(async () => {
      const [row] = await db.query<{ applied: number | null }>('SELECT applied_at AS applied FROM suspended_accounts WHERE account_id = ?', [uuidBytes(account.accountId)])
      return row?.applied != null
    })
    for (const response of [await bundle(account), await identity(account), await directory(account)]) expect(response.status).toBe(404)
    expect((await publish(account, envelopeKey())).status).toBe(403)
    expect(await storedRows(account)).toBe(1)

    // Lifted: the record is served again, unchanged.
    await db.query('DELETE FROM suspended_accounts WHERE account_id = ?', [uuidBytes(account.accountId)])
    expect(await eventually(async () => (await identity(account)).status === 200)).toBe(true)
    expect(await served(account)).toEqual(record)
  })
})

/** A version 2 envelope as clients build it: 0x02 ‖ enc (1120) ‖ ciphertext; the relay never looks inside. */
function v2Envelope(length: number): Buffer {
  return Buffer.concat([Buffer.from([0x02]), randomBytes(length - 1)])
}

describe('version 2 envelopes', () => {
  it('pass a sealed send and the mailbox byte for byte, up to 64 KiB', async () => {
    const recipient = await registerWithAccessKey(api)
    const envelopes = [v2Envelope(3300), v2Envelope(65_536)]
    const ids: string[] = []
    for (const envelope of envelopes) {
      const response = await send(api, recipient, envelope)
      expect(response.status).toBe(202)
      ids.push(response.body.id)
    }
    expect((await send(api, recipient, v2Envelope(65_537))).status).toBe(413)

    const fetched: Array<{ id: string, envelope: string }> = await eventually(async () => {
      const { body } = await api.get('/v1/messages', { token: recipient.authToken })
      return body.messages.length === 2 && body.messages
    })
    expect(fetched.map(message => message.id)).toEqual(ids)
    fetched.forEach((message, i) => expect(Buffer.from(message.envelope, 'base64url').equals(envelopes[i]!)).toBe(true))
    expect((await api.post('/v1/messages/ack', { token: recipient.authToken, json: { ids } })).status).toBe(204)
  })

  it('reach an online recipient over the WebSocket unchanged', async () => {
    const recipient = await registerWithAccessKey(api)
    const socket = await TestSocket.synced(relay.wsUrl, recipient.authToken)
    const envelope = v2Envelope(65_536)
    expect((await send(api, recipient, envelope)).status).toBe(202)
    const [message] = await socket.waitForMessages(1)
    expect(Buffer.from(message!.envelope!, 'base64url').equals(envelope)).toBe(true)
    socket.ack([message!.id!])
    await socket.close()
  })

  it('pass a community delivery byte for byte', async () => {
    const groups = communityApi(api)
    const owner = await register(api)
    const member = await register(api)
    const group = await groups.approve(owner, await groups.created(owner), [member])
    const envelopes = [v2Envelope(3300), v2Envelope(65_536)]
    for (const envelope of envelopes) expect((await groups.deliver(owner, member, group, randomUUID(), envelope)).status).toBe(202)

    const { status, body } = await groups.inbox(member)
    expect(status).toBe(200)
    const received = (body.envelopes as Array<{ envelope: string }>).map(entry => Buffer.from(entry.envelope, 'base64url'))
    expect(received).toHaveLength(2)
    for (const envelope of envelopes) expect(received.some(bytes => bytes.equals(envelope))).toBe(true)
  })

  it('keep the 4 KiB limit of ephemeral batches', async () => {
    const recipient = await registerWithAccessKey(api)
    const item = (length: number) => ({ to: recipient.accountId, accessKey: recipient.accessKey, envelope: b64u(v2Envelope(length)) })
    expect((await sendEphemeral(api, [item(4096)])).status).toBe(202)
    expect((await sendEphemeral(api, [item(4097)])).status).toBe(400)
  })
})
