import { generateKeyPairSync } from 'node:crypto'
import { mkdtemp, rm, writeFile } from 'node:fs/promises'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

export const FAKE_PROJECT = 'us2us-test'
export const FAKE_ACCESS_TOKEN = 'fake-access-token'

export interface FakeFcmMessage {
  authorization: string | undefined
  /** The request body as the relay sent it. */
  text: string
  body: { message: { fid?: string, token?: string } & Record<string, unknown> }
}

/**
 * Stands in for Google on 127.0.0.1: the access token endpoint and Firebase
 * Cloud Messaging's `messages:send`. It records what the relay sends and
 * answers as tests tell it to. `env` holds the settings that point a test
 * relay at it, with a service account made for the run.
 */
export class FakeFcm {
  readonly messages: FakeFcmMessage[] = []
  /** Addresses answered as no longer registered. */
  readonly gone = new Set<string>()
  /** While true every send is answered with 503. */
  down = false
  tokenRequests = 0

  private constructor(
    private readonly server: Server,
    private readonly dir: string,
    readonly env: Record<string, string>,
  ) {}

  static async start(): Promise<FakeFcm> {
    const dir = await mkdtemp(join(tmpdir(), 'us2us-fcm-'))
    const { privateKey } = generateKeyPairSync('rsa', {
      modulusLength: 2048,
      privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
      publicKeyEncoding: { type: 'spki', format: 'pem' },
    })
    const file = join(dir, 'service-account.json')
    await writeFile(file, JSON.stringify({
      type: 'service_account',
      project_id: FAKE_PROJECT,
      private_key: privateKey,
      client_email: `sender@${FAKE_PROJECT}.iam.gserviceaccount.com`,
    }), { mode: 0o600 })

    const server = createServer()
    await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
    const port = (server.address() as AddressInfo).port
    const fake = new FakeFcm(server, dir, { FCM_SERVICE_ACCOUNT_FILE: file, FCM_ENDPOINT: `http://127.0.0.1:${port}` })
    server.on('request', (request, response) => {
      let text = ''
      request.on('data', (chunk: Buffer) => (text += chunk.toString()))
      request.on('end', () => {
        const [status, body] = fake.answer(request.method ?? '', request.url ?? '', request.headers.authorization, text)
        response.writeHead(status, { 'content-type': 'application/json' }).end(JSON.stringify(body))
      })
    })
    return fake
  }

  sentTo(address: string): FakeFcmMessage[] {
    return this.messages.filter(message => (message.body.message.fid ?? message.body.message.token) === address)
  }

  async stop(): Promise<void> {
    this.server.closeAllConnections()
    await new Promise(resolve => this.server.close(resolve))
    await rm(this.dir, { recursive: true, force: true })
  }

  private answer(method: string, url: string, authorization: string | undefined, text: string): [number, unknown] {
    if (method === 'POST' && url === '/token') {
      this.tokenRequests++
      const grant = new URLSearchParams(text)
      if (grant.get('grant_type') !== 'urn:ietf:params:oauth:grant-type:jwt-bearer' || !grant.get('assertion')) {
        return [400, { error: 'invalid_grant' }]
      }
      return [200, { access_token: FAKE_ACCESS_TOKEN, expires_in: 3600, token_type: 'Bearer' }]
    }
    if (method === 'POST' && url === `/v1/projects/${FAKE_PROJECT}/messages:send`) {
      const body = JSON.parse(text) as FakeFcmMessage['body']
      this.messages.push({ authorization, text, body })
      if (this.down) return [503, { error: { status: 'UNAVAILABLE' } }]
      if (this.gone.has(body.message.fid ?? body.message.token ?? '')) {
        return [404, { error: { status: 'NOT_FOUND', details: [{ errorCode: 'UNREGISTERED' }] } }]
      }
      return [200, { name: `projects/${FAKE_PROJECT}/messages/1` }]
    }
    return [404, { error: { status: 'NOT_FOUND' } }]
  }
}
