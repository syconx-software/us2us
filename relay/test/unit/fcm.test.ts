import { createPublicKey, generateKeyPairSync, verify } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import {
  FCM_ENDPOINT,
  FcmSender,
  GOOGLE_TOKEN_URL,
  grantJwt,
  notificationBody,
  parseServiceAccount,
  sendOutcome,
} from '../../server/lib/fcm'

const { privateKey: pem } = generateKeyPairSync('rsa', {
  modulusLength: 2048,
  privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
  publicKeyEncoding: { type: 'spki', format: 'pem' },
})

function accountFile(overrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
    type: 'service_account',
    project_id: 'us2us-test',
    private_key_id: '0123456789abcdef0123456789abcdef01234567',
    private_key: pem,
    client_email: 'sender@us2us-test.iam.gserviceaccount.com',
    token_uri: 'https://attacker.example/token',
    ...overrides,
  })
}

const account = parseServiceAccount(accountFile())

function rejects(text: string): string {
  try {
    parseServiceAccount(text)
  } catch (error) {
    return (error as Error).message
  }
  throw new Error('accepted')
}

describe('parseServiceAccount', () => {
  it('reads the project, the address and the key', () => {
    expect(account.projectId).toBe('us2us-test')
    expect(account.clientEmail).toBe('sender@us2us-test.iam.gserviceaccount.com')
    expect(account.keyId).toBe('0123456789abcdef0123456789abcdef01234567')
    expect(account.privateKey.asymmetricKeyType).toBe('rsa')
  })

  it('names what is wrong and never repeats the file', () => {
    const reasons = [
      rejects('not json'),
      rejects('"text"'),
      rejects(accountFile({ type: 'authorized_user' })),
      rejects(accountFile({ project_id: undefined })),
      rejects(accountFile({ project_id: 'Bad Project' })),
      rejects(accountFile({ client_email: 'nobody' })),
      rejects(accountFile({ private_key: undefined })),
      rejects(accountFile({ private_key: '-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n' })),
    ]
    expect(reasons).toEqual([
      'is not JSON',
      'type is not service_account',
      'type is not service_account',
      'project_id is missing',
      'project_id is missing',
      'client_email is missing',
      'private_key is missing',
      'private_key cannot be read',
    ])
  })

  it('refuses a key that is not RSA', () => {
    const { privateKey } = generateKeyPairSync('ed25519', {
      privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
      publicKeyEncoding: { type: 'spki', format: 'pem' },
    })
    expect(rejects(accountFile({ private_key: privateKey }))).toBe('private_key is not an RSA key')
  })
})

describe('grantJwt', () => {
  it('is signed by the service account for the messaging scope, for one hour', () => {
    const jwt = grantJwt(account, 1_800_000_000_000)
    const [header, claims, signature] = jwt.split('.') as [string, string, string]
    expect(JSON.parse(Buffer.from(header, 'base64url').toString())).toEqual({
      alg: 'RS256',
      typ: 'JWT',
      kid: '0123456789abcdef0123456789abcdef01234567',
    })
    expect(JSON.parse(Buffer.from(claims, 'base64url').toString())).toEqual({
      iss: 'sender@us2us-test.iam.gserviceaccount.com',
      scope: 'https://www.googleapis.com/auth/firebase.messaging',
      aud: 'https://oauth2.googleapis.com/token',
      iat: 1_800_000_000,
      exp: 1_800_003_600,
    })
    const publicKey = createPublicKey(account.privateKey)
    expect(verify('sha256', Buffer.from(`${header}.${claims}`), publicKey, Buffer.from(signature, 'base64url'))).toBe(true)
  })
})

/** Shaped like a Firebase installation ID, and like the registration token an older Google Play services hands out. */
const INSTALLATION_ID = 'cKd3fP9xQ2-uV_7Lm1ZtAb'
const REGISTRATION_TOKEN = `${INSTALLATION_ID}:APA91b${'x'.repeat(134)}`

describe('notificationBody', () => {
  it('carries the address and one fixed message, and nothing about the account or the envelope', () => {
    expect(JSON.parse(notificationBody(INSTALLATION_ID, 1_209_600, 1_800_000_000_000))).toEqual({
      message: {
        fid: INSTALLATION_ID,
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
            'apns-expiration': '1801209600',
          },
          payload: { aps: { alert: { 'loc-key': 'push.new_message' }, sound: 'new_message.caf' } },
        },
      },
    })
  })

  it('names an installation ID as fid and any other address as a registration token, with the same message', () => {
    const byId = JSON.parse(notificationBody(INSTALLATION_ID, 60, 0)).message
    const byToken = JSON.parse(notificationBody(REGISTRATION_TOKEN, 60, 0)).message
    expect(byToken.token).toBe(REGISTRATION_TOKEN)
    expect('fid' in byToken).toBe(false)
    expect('token' in byId).toBe(false)
    const { fid: _fid, ...sameForId } = byId
    const { token: _token, ...sameForToken } = byToken
    expect(sameForToken).toEqual(sameForId)
    // One character more or less than an installation ID is not one.
    expect(JSON.parse(notificationBody(INSTALLATION_ID.slice(1), 60, 0)).message.token).toBe(INSTALLATION_ID.slice(1))
    expect(JSON.parse(notificationBody(`${INSTALLATION_ID}a`, 60, 0)).message.token).toBe(`${INSTALLATION_ID}a`)
  })
})

describe('sendOutcome', () => {
  it('tells an address that is gone from a message that may be tried again', () => {
    expect(sendOutcome(200, undefined)).toBe('sent')
    expect(sendOutcome(404, { status: 'NOT_FOUND' })).toBe('gone')
    expect(sendOutcome(400, { details: [{ errorCode: 'UNREGISTERED' }] })).toBe('gone')
    expect(sendOutcome(400, { details: [{ fieldViolations: [{ field: 'message.fid' }] }] })).toBe('gone')
    expect(sendOutcome(400, { message: 'The FID is not a valid Firebase installation ID' })).toBe('gone')
    expect(sendOutcome(400, { details: [{ fieldViolations: [{ field: 'message.token' }] }] })).toBe('gone')
    expect(sendOutcome(400, { message: 'The registration token is not a valid FCM registration token' })).toBe('gone')
    expect(sendOutcome(403, { details: [{ errorCode: 'SENDER_ID_MISMATCH' }] })).toBe('gone')
    expect(sendOutcome(429, { details: [{ errorCode: 'QUOTA_EXCEEDED' }] })).toBe('retry')
    expect(sendOutcome(500, undefined)).toBe('retry')
    expect(sendOutcome(503, { details: [{ errorCode: 'UNAVAILABLE' }] })).toBe('retry')
  })

  it('never takes a refused message or key for an address that is gone', () => {
    expect(sendOutcome(400, { details: [{ fieldViolations: [{ field: 'message.android.ttl' }] }] })).toBe('failed')
    expect(sendOutcome(400, { message: 'Invalid JSON payload received' })).toBe('failed')
    expect(sendOutcome(403, { status: 'PERMISSION_DENIED' })).toBe('failed')
    expect(sendOutcome(400, { details: 'text' })).toBe('failed')
  })
})

interface Call {
  url: string
  headers: Record<string, string>
  body: string
}

/** A fetch that answers from a script, token requests and sends alike. */
function fakeFetch(answers: Array<{ status: number, body?: unknown } | Error>) {
  const calls: Call[] = []
  const call = (async (url: string | URL | Request, init?: RequestInit) => {
    calls.push({ url: String(url), headers: init?.headers as Record<string, string>, body: String(init?.body) })
    const answer = answers.shift() ?? { status: 200, body: {} }
    if (answer instanceof Error) throw answer
    return new Response(JSON.stringify(answer.body ?? {}), { status: answer.status })
  }) as typeof fetch
  return { calls, call }
}

const granted = { status: 200, body: { access_token: 'access-1', expires_in: 3600 } }

describe('FcmSender', () => {
  it('asks Google for an access token once and sends with it', async () => {
    const { calls, call } = fakeFetch([granted])
    const sender = new FcmSender(account, { ttlSeconds: 60, fetch: call, now: () => 1_800_000_000_000 })
    expect(await sender.send('token-a')).toBe('sent')
    expect(await sender.send('token-b')).toBe('sent')
    expect(calls.map(entry => entry.url)).toEqual([
      GOOGLE_TOKEN_URL,
      `${FCM_ENDPOINT}/v1/projects/us2us-test/messages:send`,
      `${FCM_ENDPOINT}/v1/projects/us2us-test/messages:send`,
    ])
    const grant = new URLSearchParams(calls[0]!.body)
    expect(grant.get('grant_type')).toBe('urn:ietf:params:oauth:grant-type:jwt-bearer')
    expect(grant.get('assertion')).toBe(grantJwt(account, 1_800_000_000_000))
    expect(calls[1]!.headers.authorization).toBe('Bearer access-1')
    expect(JSON.parse(calls[1]!.body).message.token).toBe('token-a')
    expect(JSON.parse(calls[2]!.body).message.token).toBe('token-b')
  })

  it('never follows the token address of the key file', async () => {
    const { calls, call } = fakeFetch([granted])
    await new FcmSender(account, { ttlSeconds: 60, fetch: call }).send('token')
    expect(calls.some(entry => entry.url.includes('attacker.example'))).toBe(false)
  })

  it('asks for a new access token after fifty minutes', async () => {
    let now = 1_800_000_000_000
    const { calls, call } = fakeFetch([granted, { status: 200 }, { status: 200 }, { status: 200, body: { access_token: 'access-2', expires_in: 3600 } }])
    const sender = new FcmSender(account, { ttlSeconds: 60, fetch: call, now: () => now })
    await sender.send('token')
    now += 49 * 60_000
    await sender.send('token')
    now += 2 * 60_000
    await sender.send('token')
    expect(calls.map(entry => entry.headers.authorization)).toEqual([undefined, 'Bearer access-1', 'Bearer access-1', undefined, 'Bearer access-2'])
  })

  it('asks for one access token when several sends start together', async () => {
    const { calls, call } = fakeFetch([granted])
    const sender = new FcmSender(account, { ttlSeconds: 60, fetch: call })
    expect(await Promise.all([sender.send('a'), sender.send('b'), sender.send('c')])).toEqual(['sent', 'sent', 'sent'])
    expect(calls.filter(entry => entry.url === GOOGLE_TOKEN_URL)).toHaveLength(1)
  })

  it('drops an access token that Firebase refuses and tries with a new one', async () => {
    const { calls, call } = fakeFetch([granted, { status: 401 }, { status: 200, body: { access_token: 'access-2' } }])
    const sender = new FcmSender(account, { ttlSeconds: 60, fetch: call })
    expect(await sender.send('token')).toBe('retry')
    expect(await sender.send('token')).toBe('sent')
    expect(calls.at(-1)!.headers.authorization).toBe('Bearer access-2')
  })

  it('reports a refused key as failed and an unreachable Google as worth another try', async () => {
    const refused = fakeFetch([{ status: 400, body: { error: 'invalid_grant' } }])
    expect(await new FcmSender(account, { ttlSeconds: 60, fetch: refused.call }).send('token')).toBe('failed')
    expect(refused.calls).toHaveLength(1)

    const down = fakeFetch([new Error('unreachable')])
    expect(await new FcmSender(account, { ttlSeconds: 60, fetch: down.call }).send('token')).toBe('retry')

    const busy = fakeFetch([{ status: 503 }])
    expect(await new FcmSender(account, { ttlSeconds: 60, fetch: busy.call }).send('token')).toBe('retry')

    const empty = fakeFetch([{ status: 200, body: {} }])
    expect(await new FcmSender(account, { ttlSeconds: 60, fetch: empty.call }).send('token')).toBe('retry')
  })

  it('reports what Firebase answered to the send', async () => {
    const { call } = fakeFetch([granted, { status: 404, body: { error: { status: 'NOT_FOUND' } } }, new Error('reset'), { status: 500 }])
    const sender = new FcmSender(account, { ttlSeconds: 60, fetch: call })
    expect(await sender.send('token')).toBe('gone')
    expect(await sender.send('token')).toBe('retry')
    expect(await sender.send('token')).toBe('retry')
  })

  it('asks a test endpoint for both the access token and the send', async () => {
    const { calls, call } = fakeFetch([granted])
    await new FcmSender(account, { ttlSeconds: 60, endpoint: 'http://127.0.0.1:9', fetch: call }).send('token')
    expect(calls.map(entry => entry.url)).toEqual([
      'http://127.0.0.1:9/token',
      'http://127.0.0.1:9/v1/projects/us2us-test/messages:send',
    ])
  })
})
