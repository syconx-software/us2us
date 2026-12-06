import { createHash, randomBytes } from 'node:crypto'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { createApp, createRouter, toNodeListener } from 'h3'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Rate } from '../../server/lib/config'
import { Logger } from '../../server/lib/logger'
import { ConcurrencyLimiter, RateLimiter } from '../../server/lib/rate-limit'
import type { EnvelopeKey } from '../../server/lib/validation'
import envelopeKeyRoute from '../../server/routes/v1/keys/envelope'
import { AccountCache } from '../../server/services/account-cache'
import type { AccountStore } from '../../server/services/accounts'
import { Api, b64u } from '../support/client'

// The route reaches the relay through useRelay(); each test assembles one
// from the real token check, cache and limiters around an in-memory store.
const fakeRelay = vi.hoisted(() => ({ current: undefined as unknown }))
vi.mock('../../server/relay', () => ({ useRelay: () => fakeRelay.current }))

const sha256 = (bytes: Uint8Array) => createHash('sha256').update(bytes).digest()
const HOUR = 3_600_000
const UNLIMITED: Rate = { limit: Number.POSITIVE_INFINITY, windowMs: HOUR }

/** Accounts by token hash, and the envelope_keys table, in memory. */
class FakeStore {
  readonly tokenHashes = new Map<string, Buffer>()
  readonly records = new Map<string, EnvelopeKey>()
  publishes = 0

  add(): { id: Buffer, token: string } {
    const token = randomBytes(32)
    const id = randomBytes(16)
    this.tokenHashes.set(id.toString('hex'), sha256(token))
    return { id, token: b64u(token) }
  }

  async findByAuthTokenHash(hash: Buffer): Promise<Buffer | null> {
    for (const [id, tokenHash] of this.tokenHashes) {
      if (tokenHash.equals(hash)) return Buffer.from(id, 'hex')
    }
    return null
  }

  async touch(): Promise<void> {}

  /** Like EnvelopeKeyStore.publish: false once the account is gone. */
  async publish(accountId: Buffer, key: EnvelopeKey): Promise<boolean> {
    this.publishes++
    if (!this.tokenHashes.has(accountId.toString('hex'))) return false
    this.records.set(accountId.toString('hex'), key)
    return true
  }
}

let store: FakeStore
let server: Server
let api: Api

beforeAll(async () => {
  const router = createRouter().use('/v1/keys/envelope', envelopeKeyRoute)
  server = createServer(toNodeListener(createApp().use(router)))
  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
  api = new Api(`http://127.0.0.1:${(server.address() as AddressInfo).port}`)
})

afterAll(async () => {
  server.closeAllConnections()
  await new Promise(resolve => server.close(resolve))
})

function assembleRelay(envelopeKeyWrite: Rate = UNLIMITED): void {
  store = new FakeStore()
  const logger = new Logger('error')
  fakeRelay.current = {
    config: { trustProxy: false, rateLimits: { authFail: UNLIMITED, account: UNLIMITED, envelopeKeyWrite } },
    limiter: new RateLimiter(),
    inFlight: new ConcurrencyLimiter(),
    accountCache: new AccountCache(store as unknown as AccountStore, logger),
    suspensions: { isSuspended: async () => false },
    envelopeKeys: store,
    logger,
    noteRateLimitedAddress: () => {},
  }
}

beforeEach(() => assembleRelay())

afterEach(() => {
  vi.restoreAllMocks()
})

const record = () => ({ publicKey: b64u(randomBytes(1216)), createdAt: Date.now(), signature: b64u(randomBytes(64)) })
const publish = (token: string | undefined, json: unknown) => api.put('/v1/keys/envelope', { token, json })

describe('PUT /v1/keys/envelope', () => {
  it('stores the record of the authenticated account and answers 204', async () => {
    const account = store.add()
    const body = record()
    const response = await publish(account.token, { ...body, extra: 1 })
    expect(response.status).toBe(204)
    expect(store.records.get(account.id.toString('hex'))).toEqual({
      publicKey: Buffer.from(body.publicKey, 'base64url'),
      createdAt: body.createdAt,
      signature: Buffer.from(body.signature, 'base64url'),
    })
  })

  it('answers 401 without a token, with an unknown one, and for an account deleted meanwhile', async () => {
    expect((await publish(undefined, record())).status).toBe(401)
    expect((await publish(b64u(randomBytes(32)), record())).status).toBe(401)
    const account = store.add()
    store.tokenHashes.delete(account.id.toString('hex'))
    expect((await publish(account.token, record())).status).toBe(401)
    expect(store.records.size).toBe(0)
  })

  it('refuses a malformed record before it reaches the store', async () => {
    const account = store.add()
    for (const json of [{ ...record(), publicKey: b64u(randomBytes(1215)) }, { ...record(), signature: b64u(randomBytes(65)) }, { ...record(), createdAt: 0 }, {}]) {
      const response = await publish(account.token, json)
      expect(response.status).toBe(400)
      expect(response.body.error.code).toBe('bad_request')
    }
    const huge = await api.put('/v1/keys/envelope', { token: account.token, body: Buffer.alloc(16 * 1024 + 1, 0x20), headers: { 'content-type': 'application/json' } })
    expect(huge.status).toBe(413)
    expect(store.publishes).toBe(0)
  })

  it('limits publications per account (RATE_LIMIT_ENVELOPE_KEY_WRITE)', async () => {
    assembleRelay({ limit: 2, windowMs: HOUR })
    const account = store.add()
    const other = store.add()
    expect((await publish(account.token, record())).status).toBe(204)
    expect((await publish(account.token, record())).status).toBe(204)
    const limited = await publish(account.token, record())
    expect(limited.status).toBe(429)
    expect(limited.body.error.code).toBe('rate_limited')
    expect(Number(limited.headers.get('retry-after'))).toBeGreaterThan(0)
    expect((await publish(other.token, record())).status).toBe(204)
    expect(store.publishes).toBe(3)
  })

  it('accepts PUT only', async () => {
    const account = store.add()
    const response = await api.get('/v1/keys/envelope', { token: account.token })
    expect(response.status).toBe(405)
    expect(response.headers.get('allow')).toBe('PUT')
  })
})
