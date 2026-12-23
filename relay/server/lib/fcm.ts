import { createPrivateKey, sign, type KeyObject } from 'node:crypto'

/**
 * Firebase Cloud Messaging, HTTP v1 (PROTOCOL.md §4.8): the one third party
 * the relay ever talks to, and only for accounts whose users turned
 * notifications on.
 *
 * What leaves the relay is a notification address (the Firebase
 * installation ID a phone registered with; from an Android phone whose
 * Google Play services cannot register by installation ID, the registration
 * token Firebase gave it instead) and one fixed message that says
 * "there is a new message": no account id, no envelope, no sender, no
 * count. The texts are in the apps; the message carries only their keys.
 *
 * An access token comes from Google's OAuth endpoint for a JWT the service
 * account signs (RS256, scope firebase.messaging) and is used for at most 50
 * minutes. The service account file's own `token_uri` is never followed.
 */

export const GOOGLE_TOKEN_URL = 'https://oauth2.googleapis.com/token'
export const FCM_ENDPOINT = 'https://fcm.googleapis.com'
const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging'
/** An access token is used at most this long. */
const ACCESS_MS = 50 * 60_000
const SEND_TIMEOUT_MS = 10_000
const MAX_ANSWER_CHARS = 16_384

/** The string keys the apps translate (iOS `Localizable`, Android `strings.xml`), and the Android channel. */
export const IOS_BODY_KEY = 'push.new_message'
export const ANDROID_BODY_KEY = 'push_new_message'
export const ANDROID_CHANNEL = 'messages'
/**
 * The app's own sound, a file in the iOS bundle; an app without it plays the
 * phone's default. On Android the sound belongs to the channel.
 */
export const IOS_SOUND = 'new_message.caf'
/** One notification replaces the previous one on the phone; none of them says more than the other. */
export const COLLAPSE_ID = 'new_message'

/** A Firebase installation ID: 22 characters of base64url. Any other address is a registration token. */
const INSTALLATION_ID = /^[A-Za-z0-9_-]{22}$/

/** How Firebase is told whom the message is for: `fid` for an installation ID, `token` for a registration token. */
export function addressField(address: string): { fid: string } | { token: string } {
  return INSTALLATION_ID.test(address) ? { fid: address } : { token: address }
}

export interface ServiceAccount {
  projectId: string
  clientEmail: string
  privateKey: KeyObject
  keyId?: string
}

/**
 * `sent`: Firebase took the message. `gone`: the address is no longer
 * registered and must be forgotten. `retry`: worth another try soon. `failed`: not
 * sent, and trying again at once would not help.
 */
export type PushOutcome = 'sent' | 'gone' | 'retry' | 'failed'

export interface PushSender {
  send(address: string): Promise<PushOutcome>
}

/** The fields of a service account file; throws a message that names the field and never its value. */
export function parseServiceAccount(text: string): ServiceAccount {
  let value: unknown
  try {
    value = JSON.parse(text)
  } catch {
    throw new Error('is not JSON')
  }
  const fields = (typeof value === 'object' && value !== null ? value : {}) as Record<string, unknown>
  if (fields.type !== 'service_account') throw new Error('type is not service_account')
  const { project_id: projectId, client_email: clientEmail, private_key: privateKey, private_key_id: keyId } = fields
  if (typeof projectId !== 'string' || !/^[a-z][a-z0-9-]{4,62}$/.test(projectId)) throw new Error('project_id is missing')
  if (typeof clientEmail !== 'string' || !/^[A-Za-z0-9._-]{1,128}@[A-Za-z0-9.-]{1,128}$/.test(clientEmail)) {
    throw new Error('client_email is missing')
  }
  if (typeof privateKey !== 'string' || !privateKey.includes('PRIVATE KEY')) throw new Error('private_key is missing')
  let key: KeyObject
  try {
    key = createPrivateKey(privateKey)
  } catch {
    throw new Error('private_key cannot be read')
  }
  if (key.asymmetricKeyType !== 'rsa') throw new Error('private_key is not an RSA key')
  return {
    projectId,
    clientEmail,
    privateKey: key,
    ...(typeof keyId === 'string' && /^[0-9a-f]{20,64}$/.test(keyId) ? { keyId } : {}),
  }
}

const jsonPart = (value: unknown) => Buffer.from(JSON.stringify(value)).toString('base64url')

/** The JWT the service account signs to get an access token. */
export function grantJwt(account: ServiceAccount, nowMs: number): string {
  const iat = Math.floor(nowMs / 1000)
  const header = { alg: 'RS256', typ: 'JWT', ...(account.keyId ? { kid: account.keyId } : {}) }
  const claims = { iss: account.clientEmail, scope: FCM_SCOPE, aud: GOOGLE_TOKEN_URL, iat, exp: iat + 3600 }
  const head = `${jsonPart(header)}.${jsonPart(claims)}`
  return `${head}.${sign('sha256', Buffer.from(head), account.privateKey).toString('base64url')}`
}

/**
 * The only message the relay sends, the same for every account and every
 * envelope: on Android a notification on the app's `messages` channel, on
 * iOS an alert with the app's sound, each with the key of the app's own
 * "New message" text.
 * Firebase keeps it for an offline phone at most as long as the relay keeps
 * the envelope (`ttlSeconds`).
 */
export function notificationBody(address: string, ttlSeconds: number, nowMs: number): string {
  return JSON.stringify({
    message: {
      ...addressField(address),
      android: {
        priority: 'HIGH',
        collapse_key: COLLAPSE_ID,
        ttl: `${ttlSeconds}s`,
        notification: { body_loc_key: ANDROID_BODY_KEY, channel_id: ANDROID_CHANNEL, tag: COLLAPSE_ID },
      },
      apns: {
        headers: {
          'apns-push-type': 'alert',
          'apns-priority': '10',
          'apns-collapse-id': COLLAPSE_ID,
          'apns-expiration': String(Math.floor(nowMs / 1000) + ttlSeconds),
        },
        payload: { aps: { alert: { 'loc-key': IOS_BODY_KEY }, sound: IOS_SOUND } },
      },
    },
  })
}

interface FcmError {
  status?: unknown
  message?: unknown
  details?: unknown
}

/** What an answer of `messages:send` means. */
export function sendOutcome(status: number, error: FcmError | undefined): PushOutcome {
  if (status === 200) return 'sent'
  const details = (Array.isArray(error?.details) ? error.details : [])
    .filter((item): item is Record<string, unknown> => typeof item === 'object' && item !== null)
  const codes = details.map(item => item.errorCode)
  const fields = details.flatMap(item => (Array.isArray(item.fieldViolations) ? item.fieldViolations : []))
    .map(item => (typeof item === 'object' && item !== null ? (item as { field?: unknown }).field : undefined))
  if (status === 404 || codes.includes('UNREGISTERED')) return 'gone'
  // The address is malformed, or belongs to another Firebase project: the address's fault, not the key's.
  if (status === 400 && (fields.includes('message.fid') || fields.includes('message.token')
    || (typeof error?.message === 'string' && /installation id|\bfid\b|registration token/i.test(error.message)))) return 'gone'
  if (status === 403 && codes.includes('SENDER_ID_MISMATCH')) return 'gone'
  if (status === 429 || status >= 500) return 'retry'
  return 'failed'
}

async function answerOf(response: Response): Promise<Record<string, unknown> | undefined> {
  const text = await response.text()
  if (text.length > MAX_ANSWER_CHARS) return undefined
  try {
    const value: unknown = JSON.parse(text)
    return typeof value === 'object' && value !== null ? value as Record<string, unknown> : undefined
  } catch {
    return undefined
  }
}

type Access = { token: string } | { outcome: PushOutcome }

export interface FcmOptions {
  /** How long Firebase may keep the message for an offline phone. */
  ttlSeconds: number
  /** Google's endpoint, or a loopback address in tests (then the access token is asked there too). */
  endpoint?: string
  fetch?: typeof fetch
  now?: () => number
  timeoutMs?: number
}

export class FcmSender implements PushSender {
  private readonly sendUrl: string
  private readonly tokenUrl: string
  private readonly call: typeof fetch
  private readonly now: () => number
  private readonly timeoutMs: number
  private access: { token: string, untilMs: number } | null = null
  private pending: Promise<Access> | null = null

  constructor(private readonly account: ServiceAccount, private readonly options: FcmOptions) {
    const endpoint = options.endpoint ?? FCM_ENDPOINT
    this.sendUrl = `${endpoint}/v1/projects/${encodeURIComponent(account.projectId)}/messages:send`
    this.tokenUrl = endpoint === FCM_ENDPOINT ? GOOGLE_TOKEN_URL : `${endpoint}/token`
    this.call = options.fetch ?? fetch
    this.now = options.now ?? Date.now
    this.timeoutMs = options.timeoutMs ?? SEND_TIMEOUT_MS
  }

  async send(address: string): Promise<PushOutcome> {
    const access = await this.accessToken()
    if ('outcome' in access) return access.outcome
    let response: Response
    try {
      response = await this.call(this.sendUrl, {
        method: 'POST',
        headers: { 'authorization': `Bearer ${access.token}`, 'content-type': 'application/json; charset=utf-8' },
        body: notificationBody(address, this.options.ttlSeconds, this.now()),
        redirect: 'error',
        signal: AbortSignal.timeout(this.timeoutMs),
      })
    } catch {
      return 'retry'
    }
    const answer = await answerOf(response).catch(() => undefined)
    // A refused access token is asked for afresh on the next send.
    if (response.status === 401) {
      this.access = null
      return 'retry'
    }
    return sendOutcome(response.status, answer?.error as FcmError | undefined)
  }

  /** An access token, or why there is none now. One request for a token at a time. */
  private accessToken(): Promise<Access> {
    if (this.access && this.now() < this.access.untilMs) return Promise.resolve({ token: this.access.token })
    this.pending ??= this.fetchToken().finally(() => {
      this.pending = null
    })
    return this.pending
  }

  private async fetchToken(): Promise<Access> {
    const at = this.now()
    let response: Response
    try {
      response = await this.call(this.tokenUrl, {
        method: 'POST',
        headers: { 'content-type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({
          grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
          assertion: grantJwt(this.account, at),
        }).toString(),
        redirect: 'error',
        signal: AbortSignal.timeout(this.timeoutMs),
      })
    } catch {
      return { outcome: 'retry' }
    }
    const answer = await answerOf(response).catch(() => undefined)
    // The key was refused: asking again with the same key cannot help.
    if (response.status === 400 || response.status === 401 || response.status === 403) return { outcome: 'failed' }
    if (!response.ok) return { outcome: 'retry' }
    const token = answer?.access_token
    const lifetimeMs = Number(answer?.expires_in ?? 3600) * 1000
    if (typeof token !== 'string' || token === '' || !Number.isFinite(lifetimeMs)) return { outcome: 'retry' }
    this.access = { token, untilMs: at + Math.min(ACCESS_MS, Math.max(60_000, lifetimeMs - 5 * 60_000)) }
    return { token }
  }
}
