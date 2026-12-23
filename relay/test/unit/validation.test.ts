import { randomBytes } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import { ApiError } from '../../server/lib/errors'
import { accessKeyHashBody, envelopeIds, envelopeKeyRecord, ephemeralBatch, keyUploadRequest, pushAddressBody, registrationRequest } from '../../server/lib/validation'
import { b64u, registrationBody } from '../support/client'

const pow = { token: 't', nonce: '1' }

function rejects(run: () => unknown): string {
  try {
    run()
  } catch (error) {
    expect(error).toBeInstanceOf(ApiError)
    expect((error as ApiError).code).toBe('bad_request')
    return (error as ApiError).message
  }
  throw new Error('expected a validation error')
}

describe('registrationRequest', () => {
  it('decodes a valid request and ignores unknown fields', () => {
    const body = { ...registrationBody(), pow, futureField: true }
    const parsed = registrationRequest(body)
    expect(parsed.identityKey).toHaveLength(33)
    expect(parsed.oneTimePreKeys).toHaveLength(5)
    expect(parsed.kyberOneTimePreKeys[0]!.signature).toHaveLength(64)
    expect(parsed.pow).toEqual(pow)
  })

  it('names the offending field', () => {
    expect(rejects(() => registrationRequest({ ...registrationBody({ registrationId: 1.5 }), pow }))).toContain('registrationId')
    expect(rejects(() => registrationRequest({ ...registrationBody(), pow, signedPreKey: { keyId: 1 } }))).toContain('signedPreKey.publicKey')
    expect(rejects(() => registrationRequest({ ...registrationBody(), pow, oneTimePreKeys: [{ keyId: 1, publicKey: 'AA' }] }))).toContain('oneTimePreKeys[0].publicKey')
    expect(rejects(() => registrationRequest([]))).toContain('body')
    expect(rejects(() => registrationRequest({ ...registrationBody() }))).toContain('pow')
  })
})

describe('other bodies', () => {
  it('validates key uploads', () => {
    expect(keyUploadRequest({})).toEqual({ signedPreKey: undefined, kyberLastResortKey: undefined, oneTimePreKeys: [], kyberOneTimePreKeys: [], replaceAll: false })
    rejects(() => keyUploadRequest({ replaceAll: 1 }))
  })

  it('validates access key hashes', () => {
    expect(accessKeyHashBody({ accessKeyHash: null })).toBeNull()
    expect(accessKeyHashBody({ accessKeyHash: b64u(randomBytes(32)) })).toHaveLength(32)
    rejects(() => accessKeyHashBody({}))
  })

  it('validates ack ids', () => {
    expect(envelopeIds([b64u(randomBytes(16))])).toHaveLength(1)
    rejects(() => envelopeIds([b64u(randomBytes(15))]))
    rejects(() => envelopeIds(Array.from({ length: 501 }, () => b64u(randomBytes(16)))))
  })

  it('validates ephemeral batches', () => {
    const to = '0f5b1d2c-8c55-4c39-9b7b-3a7f5e0c9d11'
    const item = (overrides: Record<string, unknown> = {}) => ({ to, accessKey: b64u(randomBytes(16)), envelope: b64u(randomBytes(100)), ...overrides })
    const [parsed] = ephemeralBatch({ messages: [item()] })
    expect(parsed!.recipient.toString('hex')).toBe(to.replace(/-/g, ''))
    expect(parsed!.accessKey).toHaveLength(16)
    expect(ephemeralBatch({ messages: Array.from({ length: 200 }, () => item()) })).toHaveLength(200)
    expect(ephemeralBatch({ messages: [item({ envelope: b64u(randomBytes(4096)) })] })).toHaveLength(1)

    expect(rejects(() => ephemeralBatch({ messages: [] }))).toContain('messages')
    rejects(() => ephemeralBatch({ messages: Array.from({ length: 201 }, () => item()) }))
    rejects(() => ephemeralBatch({}))
    expect(rejects(() => ephemeralBatch({ messages: [item({ to: 'nope' })] }))).toContain('messages[0].to')
    expect(rejects(() => ephemeralBatch({ messages: [item(), item({ accessKey: b64u(randomBytes(15)) })] }))).toContain('messages[1].accessKey')
    expect(rejects(() => ephemeralBatch({ messages: [item({ envelope: b64u(randomBytes(4097)) })] }))).toContain('messages[0].envelope')
    rejects(() => ephemeralBatch({ messages: [item({ envelope: '' })] }))
    rejects(() => ephemeralBatch({ messages: ['x'] }))
  })
})

describe('envelopeKeyRecord', () => {
  const record = (overrides: Record<string, unknown> = {}) =>
    ({ publicKey: b64u(randomBytes(1216)), createdAt: 1_796_500_000_000, signature: b64u(randomBytes(64)), ...overrides })

  it('decodes a record of the exact sizes and ignores unknown fields', () => {
    const body = record({ futureField: { nested: true } })
    const parsed = envelopeKeyRecord(body)
    expect(parsed).toEqual({
      publicKey: Buffer.from(body.publicKey as string, 'base64url'),
      createdAt: 1_796_500_000_000,
      signature: Buffer.from(body.signature as string, 'base64url'),
    })
    expect(parsed.publicKey).toHaveLength(1216)
    expect(parsed.signature).toHaveLength(64)
    expect(envelopeKeyRecord(record({ createdAt: 1 })).createdAt).toBe(1)
    expect(envelopeKeyRecord(record({ createdAt: 2 ** 53 - 1 })).createdAt).toBe(Number.MAX_SAFE_INTEGER)
  })

  it('refuses public keys and signatures of any other length or encoding', () => {
    for (const length of [0, 32, 1184, 1215, 1217, 1569]) {
      expect(rejects(() => envelopeKeyRecord(record({ publicKey: b64u(randomBytes(length)) })))).toContain('publicKey')
    }
    for (const length of [0, 63, 65]) {
      expect(rejects(() => envelopeKeyRecord(record({ signature: b64u(randomBytes(length)) })))).toContain('signature')
    }
    const key = b64u(randomBytes(1216))
    // Padded, foreign characters, standard base64 (padded too), not a string.
    for (const encoded of [`${key}=`, key.replace(/^./, '+'), Buffer.from(key, 'base64url').toString('base64'), 1216, null]) {
      expect(rejects(() => envelopeKeyRecord(record({ publicKey: encoded })))).toContain('publicKey')
    }
  })

  it('refuses a createdAt that is not an integer in 1..2^53-1', () => {
    for (const createdAt of [0, -1, 1.5, 2 ** 53, 2 ** 64, Number.NaN, '1796500000000', null, true, [1]]) {
      expect(rejects(() => envelopeKeyRecord(record({ createdAt }))), String(createdAt)).toContain('createdAt')
    }
  })

  it('requires every field and an object body', () => {
    for (const field of ['publicKey', 'createdAt', 'signature']) {
      const body = record()
      delete (body as Record<string, unknown>)[field]
      expect(rejects(() => envelopeKeyRecord(body))).toContain(field)
    }
    for (const body of [null, [], 'x', 1, undefined]) expect(rejects(() => envelopeKeyRecord(body))).toContain('body')
  })
})

describe('pushAddressBody', () => {
  const address = 'dGVzdC1mSWQtMDEyMzQ1Ng'

  it('accepts an installation ID and the shortest and longest addresses', () => {
    expect(pushAddressBody({ address })).toBe(address)
    expect(pushAddressBody({ address: 'a_b-c:d.e'.repeat(4) })).toHaveLength(36)
    expect(pushAddressBody({ address: 'a'.repeat(16) })).toBe('a'.repeat(16))
    expect(pushAddressBody({ address: 'a'.repeat(4096) })).toHaveLength(4096)
  })

  it('refuses anything that is not one', () => {
    for (const value of ['', 'a'.repeat(15), 'a'.repeat(4097), `${'a'.repeat(40)} b`, `${'a'.repeat(40)}\n`, `${'a'.repeat(40)}/x`, `${'a'.repeat(40)}é`, 7, null, undefined, ['a'.repeat(40)]]) {
      expect(rejects(() => pushAddressBody({ address: value }))).toContain('address')
    }
    // The name the field had before installation IDs is not read.
    expect(rejects(() => pushAddressBody({ token: address }))).toContain('address')
    for (const body of [null, [], 'x', 1, undefined]) expect(rejects(() => pushAddressBody(body))).toContain('body')
  })
})
