import { randomBytes } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import type { PushOutcome, PushSender } from '../../server/lib/fcm'
import { Logger } from '../../server/lib/logger'
import { PushNotifier, type PushNotifierOptions, type PushTokens } from '../../server/services/push'

class FakeTokens implements PushTokens {
  readonly tokens = new Map<string, string>()
  readonly removed: string[] = []
  finds = 0
  failing = false
  gate: Promise<void> | null = null

  async find(accountId: Buffer): Promise<string | null> {
    this.finds++
    await this.gate
    if (this.failing) throw new Error('database down')
    return this.tokens.get(accountId.toString('hex')) ?? null
  }

  async remove(accountId: Buffer, token: string): Promise<void> {
    this.removed.push(token)
    if (this.tokens.get(accountId.toString('hex')) === token) this.tokens.delete(accountId.toString('hex'))
  }
}

class FakeSender implements PushSender {
  readonly sent: string[] = []
  outcomes: PushOutcome[] = []
  gate: Promise<void> | null = null
  running = 0
  maxRunning = 0

  async send(token: string): Promise<PushOutcome> {
    this.sent.push(token)
    this.maxRunning = Math.max(this.maxRunning, ++this.running)
    await this.gate
    this.running--
    return this.outcomes.shift() ?? 'sent'
  }
}

class QuietLogger extends Logger {
  readonly warnings: string[] = []

  constructor() {
    super('error')
  }

  override warn(message: string): void {
    this.warnings.push(message)
  }
}

function gate(): { promise: Promise<void>, open: () => void } {
  let open!: () => void
  const promise = new Promise<void>(resolve => (open = resolve))
  return { promise, open }
}

const pause = (ms = 15) => new Promise(resolve => setTimeout(resolve, ms))

async function until(condition: () => boolean): Promise<void> {
  for (let i = 0; i < 400 && !condition(); i++) await pause(5)
  expect(condition()).toBe(true)
}

function setup(options: PushNotifierOptions = {}) {
  const tokens = new FakeTokens()
  const sender = new FakeSender()
  const logger = new QuietLogger()
  const notifier = new PushNotifier(tokens, sender, logger, { retryDelayMs: 5, ...options })
  const account = (token: string | null = `token-${randomBytes(4).toString('hex')}`) => {
    const id = randomBytes(16)
    const key = id.toString('hex')
    if (token !== null) tokens.tokens.set(key, token)
    return { id, key, token }
  }
  return { tokens, sender, logger, notifier, account }
}

describe('PushNotifier', () => {
  it('asks for one notification, however many envelopes are stored while the app is away', async () => {
    const { sender, notifier, account } = setup()
    const user = account()
    notifier.stored(user.id, user.key)
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 1)
    notifier.stored(user.id, user.key)
    await pause()
    expect(sender.sent).toEqual([user.token])
  })

  it('does no work inside the call that reports the stored envelope', async () => {
    const { tokens, sender, notifier, account } = setup()
    const user = account()
    notifier.stored(user.id, user.key)
    expect(tokens.finds).toBe(0)
    expect(sender.sent).toEqual([])
    await until(() => sender.sent.length === 1)
  })

  it('asks again once the app was there', async () => {
    const { sender, notifier, account } = setup()
    const user = account()
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 1)
    notifier.present(user.key)
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 2)
    notifier.stored(user.id, user.key)
    await pause()
    expect(sender.sent).toEqual([user.token, user.token])
  })

  it('sends nothing for an account without a token, and looks it up once per absence', async () => {
    const { tokens, sender, notifier, account } = setup()
    const user = account(null)
    notifier.stored(user.id, user.key)
    await until(() => tokens.finds === 1)
    notifier.stored(user.id, user.key)
    notifier.stored(user.id, user.key)
    await pause()
    expect(tokens.finds).toBe(1)
    notifier.present(user.key)
    notifier.stored(user.id, user.key)
    await until(() => tokens.finds === 2)
    expect(sender.sent).toEqual([])
  })

  it('keeps accounts apart', async () => {
    const { sender, notifier, account } = setup()
    const first = account()
    const second = account()
    notifier.stored(first.id, first.key)
    notifier.stored(second.id, second.key)
    await until(() => sender.sent.length === 2)
    expect([...sender.sent].sort()).toEqual([first.token, second.token].sort())
  })

  it('forgets a token that Firebase reports gone', async () => {
    const { tokens, sender, notifier, account } = setup()
    const user = account()
    sender.outcomes = ['gone']
    notifier.stored(user.id, user.key)
    await until(() => tokens.removed.length === 1)
    expect(tokens.removed).toEqual([user.token])
    expect(tokens.tokens.has(user.key)).toBe(false)
    notifier.stored(user.id, user.key)
    await pause()
    expect(sender.sent).toEqual([user.token])
  })

  it('tries once more when Firebase could not take the message', async () => {
    const { sender, notifier, account } = setup()
    const user = account()
    sender.outcomes = ['retry', 'sent']
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 2)
    notifier.stored(user.id, user.key)
    await pause()
    expect(sender.sent).toEqual([user.token, user.token])
  })

  it('lets the next stored envelope ask again after a notification that was not sent', async () => {
    const { sender, logger, notifier, account } = setup()
    const user = account()
    sender.outcomes = ['retry', 'retry', 'failed']
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 2 && logger.warnings.length === 1)
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 3)
    await pause()
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 4)
    expect(logger.warnings).toEqual(['a notification could not be sent'])
  })

  it('survives a failing lookup and asks again for the next envelope', async () => {
    const { tokens, sender, logger, notifier, account } = setup()
    const user = account()
    tokens.failing = true
    notifier.stored(user.id, user.key)
    await until(() => logger.warnings.length === 1)
    expect(logger.warnings).toEqual(['sending a notification failed'])
    tokens.failing = false
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 1)
  })

  it('calls a notification off when the app connects before it is sent', async () => {
    const { tokens, sender, notifier, account } = setup()
    const user = account()
    const lookup = gate()
    tokens.gate = lookup.promise
    notifier.stored(user.id, user.key)
    await until(() => tokens.finds === 1)
    notifier.present(user.key)
    lookup.open()
    await pause()
    expect(sender.sent).toEqual([])
    // The absence after that connection is a new one.
    tokens.gate = null
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 1)
  })

  it('starts a new absence when the app connects while its notification is on the way', async () => {
    const { sender, notifier, account } = setup()
    const user = account()
    const sending = gate()
    sender.gate = sending.promise
    notifier.stored(user.id, user.key)
    await until(() => sender.sent.length === 1)
    notifier.present(user.key)
    notifier.stored(user.id, user.key)
    sending.open()
    await until(() => sender.sent.length === 2)
    notifier.stored(user.id, user.key)
    await pause()
    expect(sender.sent).toEqual([user.token, user.token])
  })

  it('runs a fixed number of sends at once', async () => {
    const { sender, notifier, account } = setup({ concurrency: 2 })
    const sending = gate()
    sender.gate = sending.promise
    for (let i = 0; i < 6; i++) {
      const user = account()
      notifier.stored(user.id, user.key)
    }
    await until(() => sender.sent.length === 2)
    await pause()
    expect(sender.maxRunning).toBe(2)
    sending.open()
    await until(() => sender.sent.length === 6)
    expect(sender.maxRunning).toBe(2)
  })

  it('skips notifications past the waiting limit and says so once', async () => {
    const { sender, logger, notifier, account } = setup({ concurrency: 1, maxWaiting: 2 })
    const sending = gate()
    sender.gate = sending.promise
    const users = Array.from({ length: 5 }, () => account())
    notifier.stored(users[0]!.id, users[0]!.key)
    await until(() => sender.sent.length === 1)
    for (const user of users.slice(1)) notifier.stored(user.id, user.key)
    expect(logger.warnings).toEqual(['notifications are skipped: too many are waiting'])
    sending.open()
    await until(() => sender.sent.length === 3)
    await pause()
    expect(sender.sent).toEqual(users.slice(0, 3).map(user => user.token))
    // A skipped account was not marked: its next envelope asks.
    notifier.stored(users[4]!.id, users[4]!.key)
    await until(() => sender.sent.length === 4)
  })

  it('remembers a bounded number of notified accounts', async () => {
    const { sender, notifier, account } = setup({ maxNotified: 2 })
    const users = Array.from({ length: 3 }, () => account())
    for (const user of users) {
      notifier.stored(user.id, user.key)
      await until(() => sender.sent.at(-1) === user.token)
    }
    // The newest two are remembered; the oldest was forgotten, so it may be notified once more.
    notifier.stored(users[2]!.id, users[2]!.key)
    notifier.stored(users[1]!.id, users[1]!.key)
    await pause()
    expect(sender.sent).toHaveLength(3)
    notifier.stored(users[0]!.id, users[0]!.key)
    await until(() => sender.sent.length === 4)
    expect(sender.sent).toEqual([...users.map(user => user.token), users[0]!.token])
  })

  it('starts nothing after stop', async () => {
    const { tokens, sender, notifier, account } = setup()
    const user = account()
    notifier.stored(user.id, user.key)
    notifier.stop()
    notifier.stored(user.id, user.key)
    await pause()
    expect(tokens.finds).toBe(0)
    expect(sender.sent).toEqual([])
  })
})
