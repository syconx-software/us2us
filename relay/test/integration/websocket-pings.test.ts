import { randomBytes } from 'node:crypto'
import { request } from 'node:http'
import type { Socket } from 'node:net'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { Api, registerWithAccessKey, sleep } from '../support/client'
import { startRelay, type RelayProcess } from '../support/relay'

/**
 * Protocol-level pings (RFC 6455 §5.5.2), which Android's OkHttp sends on its own.
 * The relay answers each with a pong, but a peer that pings without reading must not
 * make it queue pongs without bound (GHSA-37g9-w4hg-h9qr): crossws bundles its own copy
 * of ws, patched in patches/crossws@0.3.5.patch to drop such a peer after 60 unsent pongs.
 */

let relay: RelayProcess
let api: Api

beforeAll(async () => {
  relay = await startRelay({ WS_IDLE_TIMEOUT_MS: '60000' })
  api = new Api(relay.url)
})

afterAll(async () => {
  expect(relay.errors()).toEqual([])
  await relay.stop()
})

const PAYLOAD = 125 // the largest a control frame may carry

/** A masked client ping frame (FIN + opcode 0x9) carrying `PAYLOAD` bytes. */
function pingFrame(): Buffer {
  const mask = randomBytes(4)
  const data = randomBytes(PAYLOAD)
  for (let i = 0; i < data.length; i++) data[i]! ^= mask[i % 4]!
  return Buffer.concat([Buffer.from([0x89, 0x80 | PAYLOAD]), mask, data])
}

/** An upgraded raw socket for `token`, with the 101 response already consumed. */
function rawSocket(token: string): Promise<Socket> {
  return new Promise((resolve, reject) => {
    const req = request(`${relay.url}/v1/ws`, {
      headers: {
        'connection': 'Upgrade',
        'upgrade': 'websocket',
        'sec-websocket-key': randomBytes(16).toString('base64'),
        'sec-websocket-version': '13',
        'x-auth-token': token,
      },
    })
    req.on('upgrade', (_res, socket) => resolve(socket))
    req.on('response', res => reject(new Error(`upgrade refused: ${res.statusCode}`)))
    req.on('error', reject)
    req.end()
  })
}

/** Counts the pong frames (opcode 0xA) in what the relay has sent. */
function countPongs(socket: Socket): () => number {
  let buffered = Buffer.alloc(0)
  let pongs = 0
  socket.on('data', (chunk: Buffer) => {
    buffered = Buffer.concat([buffered, chunk])
    while (buffered.length >= 2) {
      const length = buffered[1]! & 0x7F
      if (length > 125 || buffered.length < 2 + length) break // pongs and the relay's small frames only
      if ((buffered[0]! & 0x0F) === 0x0A) pongs++
      buffered = buffered.subarray(2 + length)
    }
  })
  return () => pongs
}

describe('protocol-level pings', () => {
  it('answers every ping of a peer that reads, and keeps it connected', async () => {
    const account = await registerWithAccessKey(api)
    const socket = await rawSocket(account.authToken)
    const pongs = countPongs(socket)
    let closed = false
    socket.on('close', () => (closed = true))

    for (let round = 0; round < 10; round++) {
      socket.write(Buffer.concat(Array.from({ length: 20 }, pingFrame)))
      await sleep(20)
    }
    const deadline = Date.now() + 5000
    while (pongs() < 200 && Date.now() < deadline) await sleep(20)

    expect(pongs()).toBe(200)
    expect(closed).toBe(false)
    socket.destroy()
  })

  it('drops a peer that floods pings while it stops reading', async () => {
    const account = await registerWithAccessKey(api)
    const socket = await rawSocket(account.authToken)
    socket.pause() // never read: every pong the relay sends stays queued
    let closed = false
    socket.on('close', () => (closed = true))
    socket.on('error', () => (closed = true))

    const batch = Buffer.concat(Array.from({ length: 1000 }, pingFrame))
    const deadline = Date.now() + 20_000
    for (let sent = 0; !closed && sent < 400_000 && Date.now() < deadline; sent += 1000) {
      if (!socket.write(batch)) await new Promise<void>(resolve => socket.once('drain', resolve).once('close', resolve))
    }
    socket.resume() // let the end of the stream through
    const end = Date.now() + 5000
    while (!closed && Date.now() < end) await sleep(20)

    expect(closed).toBe(true)
    socket.destroy()
  }, 40_000)
})
