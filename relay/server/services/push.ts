import { and, eq, ne } from 'drizzle-orm'
import { retryOnDeadlock, type Database } from '../db/client'
import { pushTokens } from '../db/schema'
import { sha256 } from '../lib/crypto'
import { describeError } from '../lib/errors'
import type { PushOutcome, PushSender } from '../lib/fcm'
import type { Logger } from '../lib/logger'
import { lockAccount } from './accounts'

/** What the notifier needs from the stored notification addresses. */
export interface PushTokens {
  /** The account's token, or null if its user has notifications off. */
  find(accountId: Buffer): Promise<string | null>
  /** Forgets `token` if it is still the account's. */
  remove(accountId: Buffer, token: string): Promise<void>
}

const hashOf = (token: string) => sha256(Buffer.from(token, 'ascii'))

/**
 * Notification addresses (PROTOCOL.md §4.8): at most one per account, only
 * for accounts whose users turned notifications on. A token belongs to one
 * account at a time: registering it takes it away from any other account,
 * so a phone that got a new account never gets the old one's notifications.
 */
export class PushTokenStore implements PushTokens {
  constructor(private readonly database: Database) {}

  /**
   * Stores the account's token in place of any stored one; false if the
   * account is gone. The account row is locked first, like every write that
   * adds a row belonging to an account.
   */
  async register(accountId: Buffer, token: string): Promise<boolean> {
    const bytes = Buffer.from(token, 'ascii')
    const tokenHash = sha256(bytes)
    return retryOnDeadlock(() => this.database.transaction(async (tx) => {
      if (!await lockAccount(tx, accountId)) return false
      await tx.delete(pushTokens).where(and(eq(pushTokens.tokenHash, tokenHash), ne(pushTokens.accountId, accountId)))
      await tx.insert(pushTokens).values({ accountId, token: bytes, tokenHash })
        .onDuplicateKeyUpdate({ set: { token: bytes, tokenHash } })
      return true
    }))
  }

  async unregister(accountId: Buffer): Promise<void> {
    await this.database.db.delete(pushTokens).where(eq(pushTokens.accountId, accountId))
  }

  async find(accountId: Buffer): Promise<string | null> {
    const [row] = await this.database.db.select({ token: pushTokens.token }).from(pushTokens)
      .where(eq(pushTokens.accountId, accountId))
    return row ? row.token.toString('ascii') : null
  }

  async remove(accountId: Buffer, token: string): Promise<void> {
    await this.database.db.delete(pushTokens)
      .where(and(eq(pushTokens.accountId, accountId), eq(pushTokens.tokenHash, hashOf(token))))
  }
}

interface Job {
  account: Buffer
  accountKey: string
  /** The account's app showed up, or its token or the account itself went away, while the job waited or ran. */
  cancelled: boolean
}

const DEFAULT_CONCURRENCY = 4
const DEFAULT_MAX_WAITING = 10_000
const DEFAULT_MAX_NOTIFIED = 500_000
const DEFAULT_RETRY_DELAY_MS = 2000

export interface PushNotifierOptions {
  concurrency?: number
  maxWaiting?: number
  maxNotified?: number
  retryDelayMs?: number
}

/**
 * Asks Firebase for the one notification an account gets per absence
 * (PROTOCOL.md §4.8): when an envelope marked `notify=1` is stored instead
 * of delivered, and none was asked for since the account's app was last
 * there.
 *
 * Which accounts are waiting for their user is remembered in memory only
 * (`notified`), so nothing about it is ever stored, the app connecting
 * costs no database work, and a restart of the relay simply forgets it: an
 * account that is still away may then be notified once more.
 *
 * Nothing here runs inside a request: `stored` and `present` only note the
 * account and return, so no answer of the relay depends on whether a
 * notification is sent. The work is bounded: one job per account, a fixed
 * number of them running, and a limit on those waiting; past it a
 * notification is skipped, never queued without end.
 */
export class PushNotifier {
  /** Accounts that were notified (or found to have no token) and whose app has not been there since. */
  private readonly notified = new Set<string>()
  private readonly jobs = new Map<string, Job>()
  private readonly waiting: Job[] = []
  private running = 0
  private skipped = 0
  private unsent = 0
  private stopped = false

  constructor(
    private readonly tokens: PushTokens,
    private readonly sender: PushSender,
    private readonly logger: Logger,
    private readonly options: PushNotifierOptions = {},
  ) {}

  /** A `notify=1` envelope for the account went to the mailbox instead of its phone. */
  stored(account: Buffer, accountKey: string): void {
    if (this.stopped || this.notified.has(accountKey)) return
    if (this.waiting.length >= (this.options.maxWaiting ?? DEFAULT_MAX_WAITING)) {
      if (this.skipped++ === 0) this.logger.warn('notifications are skipped: too many are waiting')
      return
    }
    this.remember(accountKey)
    const job: Job = { account, accountKey, cancelled: false }
    this.jobs.set(accountKey, job)
    this.waiting.push(job)
    // After the request that caused it has been answered, like every write to a socket.
    setImmediate(() => this.pump())
  }

  /**
   * The account's app is there (it connected, fetched its mailbox, or
   * registered a token), or the account or its token went away: whatever is
   * on its way to it is called off, and its next absence starts afresh.
   */
  present(accountKey: string): void {
    this.notified.delete(accountKey)
    const job = this.jobs.get(accountKey)
    if (job) job.cancelled = true
  }

  /** Stops taking and starting work; a send that is under way finishes on its own. */
  stop(): void {
    this.stopped = true
    this.waiting.length = 0
  }

  private remember(accountKey: string): void {
    if (this.notified.size >= (this.options.maxNotified ?? DEFAULT_MAX_NOTIFIED)) {
      // The oldest goes: at worst that account is notified once more.
      const oldest = this.notified.values().next()
      if (!oldest.done) this.notified.delete(oldest.value)
    }
    this.notified.add(accountKey)
  }

  private pump(): void {
    while (this.running < (this.options.concurrency ?? DEFAULT_CONCURRENCY) && this.waiting.length > 0) {
      const job = this.waiting.shift()!
      this.running++
      void this.notify(job)
        .catch((error: unknown) => {
          this.release(job)
          this.logger.warn('sending a notification failed', { error: describeError(error) })
        })
        .finally(() => {
          if (this.jobs.get(job.accountKey) === job) this.jobs.delete(job.accountKey)
          this.running--
          if (this.waiting.length === 0) this.skipped = 0
          this.pump()
        })
    }
  }

  private async notify(job: Job): Promise<void> {
    if (job.cancelled) return
    // An account without a token stays in `notified`, so it is looked up once per absence.
    const token = await this.tokens.find(job.account)
    if (token === null || job.cancelled) return
    const outcome = await this.send(token)
    if (outcome === 'sent') {
      this.unsent = 0
      return
    }
    if (outcome === 'gone') return this.tokens.remove(job.account, token)
    this.release(job)
    // Told once, then every hundredth time: a refused key would otherwise fill the log.
    if (this.unsent++ % 100 === 0) this.logger.warn('a notification could not be sent', { outcome, unsent: this.unsent })
  }

  /** Not sent: the account's next stored message asks again. */
  private release(job: Job): void {
    if (!job.cancelled) this.notified.delete(job.accountKey)
  }

  /** One send, and one more after a pause if Firebase could not take it. */
  private async send(token: string): Promise<PushOutcome> {
    const first = await this.sender.send(token)
    if (first !== 'retry' || this.stopped) return first
    await new Promise(resolve => setTimeout(resolve, this.options.retryDelayMs ?? DEFAULT_RETRY_DELAY_MS))
    return this.stopped ? 'retry' : this.sender.send(token)
  }
}
