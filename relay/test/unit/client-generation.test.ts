import { createHash, randomBytes } from 'node:crypto'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { createApp, createRouter, toNodeListener } from 'h3'
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineApiRoute } from '../../server/http/api'
import { clientGeneration, requireClientGeneration } from '../../server/lib/client-generation'
import type { Rate } from '../../server/lib/config'
import { ApiError } from '../../server/lib/errors'
import { Logger } from '../../server/lib/logger'
import { ConcurrencyLimiter, RateLimiter } from '../../server/lib/rate-limit'
import { relayWebSocketHooks } from '../../server/realtime/websocket'
import health from '../../server/routes/v1/health'
import ws from '../../server/routes/v1/ws'
import { AccountCache } from '../../server/services/account-cache'
import type { AccountStore } from '../../server/services/accounts'
import { Api, b64u } from '../support/client'

// The health route reads Nitro's auto-imported useRuntimeConfig, stubbed below.
declare global {
  function useRuntimeConfig(): { relayVersion: string }
}

// The handlers reach the relay through useRelay(); each test assembles one
// with the setting under test and an account store that counts its lookups.
const fakeRelay = vi.hoisted(() => ({ current: undefined as unknown }))
vi.mock('../../server/relay', () => ({ useRelay: () => fakeRelay.current }))

const UNLIMITED: Rate = { limit: Number.POSITIVE_INFINITY, windowMs: 60_000 }
const UPDATE_REQUIRED = {
  error: { code: 'app_update_required', message: 'This version is no longer supported. Please update the app to continue.' },
}

/** One account, and every token lookup counted: a refused request must make none. */
class FakeAccounts {
  readonly id = randomBytes(16)
  readonly token = randomBytes(32)
  lookups = 0

  async findByAuthTokenHash(hash: Buffer): Promise<Buffer | null> {
    this.lookups++
    return createHash('sha256').update(this.token).digest().equals(hash) ? this.id : null
  }

  async touch(): Promise<void> {}
}

let accounts: FakeAccounts
let handled: number

function assembleRelay(minClientGeneration: number | null): void {
  accounts = new FakeAccounts()
  const logger = new Logger('error')
  fakeRelay.current = {
    config: {
      minClientGeneration,
      trustProxy: false,
      trustProxyFrom: ['127.0.0.1', '::1'],
      trustProxyHeader: 'x-forwarded-for',
      rateLimits: { authFail: UNLIMITED, account: UNLIMITED, wsConnect: UNLIMITED },
    },
    limiter: new RateLimiter(),
    inFlight: new ConcurrencyLimiter(),
    accountCache: new AccountCache(accounts as unknown as AccountStore, logger),
    suspensions: { isSuspended: async () => false },
    logger,
    noteRateLimitedAddress: () => {},
  }
}

describe('clientGeneration', () => {
  it('reads a decimal generation and counts a missing or malformed header as 1', () => {
    expect(clientGeneration('2')).toBe(2)
    expect(clientGeneration(' 17 ')).toBe(17)
    expect(clientGeneration('1000000')).toBe(1_000_000)
    for (const header of [undefined, null, '', ' ', '0', '-2', '2.0', '0x2', 'two', '2, 2', '1000001', '99999999']) {
      expect(clientGeneration(header), String(header)).toBe(1)
    }
  })

  it('lets everything through while the gate is off', () => {
    expect(() => requireClientGeneration(null, undefined)).not.toThrow()
    expect(() => requireClientGeneration(null, 'garbage')).not.toThrow()
  })

  it('refuses generations below the minimum with 426 app_update_required', () => {
    expect(() => requireClientGeneration(2, '2')).not.toThrow()
    expect(() => requireClientGeneration(2, '3')).not.toThrow()
    expect(() => requireClientGeneration(1, undefined)).not.toThrow()
    for (const header of [undefined, '1', 'x']) {
      let thrown: unknown
      try {
        requireClientGeneration(2, header)
      } catch (error) {
        thrown = error
      }
      expect(thrown).toBeInstanceOf(ApiError)
      expect((thrown as ApiError).status).toBe(426)
      expect((thrown as ApiError).toBody()).toEqual(UPDATE_REQUIRED)
    }
  })
})

describe('HTTP API', () => {
  let server: Server
  let api: Api

  beforeAll(async () => {
    vi.stubGlobal('useRuntimeConfig', () => ({ relayVersion: '9.9.9' }))
    const probe = defineApiRoute({
      GET: () => {
        handled++
        return { ok: true }
      },
    })
    const router = createRouter()
      .use('/v1/health', health)
      .use('/v1/ws', ws)
      .use('/v1/probe', probe)
    server = createServer(toNodeListener(createApp().use(router)))
    await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
    api = new Api(`http://127.0.0.1:${(server.address() as AddressInfo).port}`)
  })

  afterAll(async () => {
    vi.unstubAllGlobals()
    server.closeAllConnections()
    await new Promise(resolve => server.close(resolve))
  })

  beforeEach(() => {
    handled = 0
  })

  it('serves every client while MIN_CLIENT_GENERATION is unset', async () => {
    assembleRelay(null)
    expect((await api.get('/v1/probe')).status).toBe(200)
    expect((await api.get('/v1/probe', { headers: { 'x-us2us-generation': '1' } })).status).toBe(200)
    expect((await api.get('/v1/probe', { headers: { 'x-us2us-generation': 'junk' } })).status).toBe(200)
    expect(handled).toBe(3)
  })

  it('serves a client of the minimum generation or newer', async () => {
    assembleRelay(2)
    expect((await api.get('/v1/probe', { headers: { 'x-us2us-generation': '2' } })).status).toBe(200)
    expect((await api.get('/v1/probe', { headers: { 'X-Us2us-Generation': '3' } })).status).toBe(200)
    expect(handled).toBe(2)
  })

  it('refuses an older or unmarked client with 426 before the handler runs', async () => {
    assembleRelay(2)
    const refused: Array<Record<string, string>> = [{}, { 'x-us2us-generation': '1' }, { 'x-us2us-generation': 'junk' }]
    for (const headers of refused) {
      const response = await api.get('/v1/probe', { headers })
      expect(response.status, JSON.stringify(headers)).toBe(426)
      expect(response.body).toEqual(UPDATE_REQUIRED)
      expect(response.headers.get('cache-control')).toBe('no-store')
    }
    // Also before the method check, and before any token is looked up.
    expect((await api.post('/v1/probe', { token: b64u(accounts.token) })).status).toBe(426)
    expect(handled).toBe(0)
    expect(accounts.lookups).toBe(0)
  })

  it('never gates /v1/health', async () => {
    assembleRelay(5)
    const response = await api.get('/v1/health')
    expect(response.status).toBe(200)
    expect(response.body).toEqual({ ok: true, version: '9.9.9' })
  })

  it('keeps a plain GET /v1/ws from an up-to-date client apart by its code', async () => {
    assembleRelay(2)
    const current = await api.get('/v1/ws', { headers: { 'x-us2us-generation': '2' } })
    expect(current.status).toBe(426)
    expect(current.body.error.code).toBe('bad_request')
    const old = await api.get('/v1/ws')
    expect(old.status).toBe(426)
    expect(old.body.error.code).toBe('app_update_required')
  })
})

describe('WebSocket upgrade', () => {
  const upgrade = relayWebSocketHooks.upgrade!

  function upgradeRequest(headers: Record<string, string>) {
    return {
      url: 'http://relay.test/v1/ws',
      headers: new Headers(headers),
      context: {} as Record<string, unknown>,
      _req: { socket: { remoteAddress: '203.0.113.7' } },
    }
  }

  async function attempt(headers: Record<string, string>) {
    const request = upgradeRequest(headers)
    const response = await upgrade(request as unknown as Parameters<typeof upgrade>[0])
    return { request, response: response as Response | undefined }
  }

  it('upgrades a client of the minimum generation', async () => {
    assembleRelay(2)
    const { request, response } = await attempt({ 'x-auth-token': b64u(accounts.token), 'x-us2us-generation': '2' })
    expect(response).toBeUndefined()
    expect(request.context.account).toEqual(accounts.id)
  })

  it('upgrades any client while the gate is off', async () => {
    assembleRelay(null)
    const { request, response } = await attempt({ 'x-auth-token': b64u(accounts.token) })
    expect(response).toBeUndefined()
    expect(request.context.account).toEqual(accounts.id)
  })

  it('refuses an older or unmarked client with 426 before its token is looked up', async () => {
    assembleRelay(2)
    for (const generation of [undefined, '1']) {
      const headers: Record<string, string> = { 'x-auth-token': b64u(accounts.token) }
      if (generation) headers['x-us2us-generation'] = generation
      const { request, response } = await attempt(headers)
      expect(response?.status).toBe(426)
      expect(response?.headers.get('connection')).toBe('close')
      expect(JSON.parse(new TextDecoder().decode(await response!.arrayBuffer()))).toEqual(UPDATE_REQUIRED)
      expect(request.context.account).toBeUndefined()
    }
    expect(accounts.lookups).toBe(0)
  })
})
