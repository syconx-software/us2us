import { appUpdateRequired } from './errors'

/**
 * The minimum-client gate (PROTOCOL.md §2.2). Apps send no version (the
 * User-Agent is the constant `us2us`, §4.6 "Unlinkability"), only a coarse
 * client generation that every up-to-date app on both platforms shares and
 * that changes only when old apps are to be refused.
 */

/** The request header that carries the generation. */
export const CLIENT_GENERATION_HEADER = 'x-us2us-generation'

/** What a request without the header counts as: an app from before generations. */
export const LEGACY_CLIENT_GENERATION = 1

/** The largest generation read; MIN_CLIENT_GENERATION is at most this. */
export const MAX_CLIENT_GENERATION = 1_000_000

/**
 * The generation a request declares. A missing header is generation 1, and so
 * is anything but a plain decimal number in 1..MAX_CLIENT_GENERATION: a
 * malformed header never gets past the gate.
 */
export function clientGeneration(header: string | null | undefined): number {
  const value = header?.trim()
  if (!value || !/^\d{1,7}$/.test(value)) return LEGACY_CLIENT_GENERATION
  const generation = Number(value)
  return generation >= 1 && generation <= MAX_CLIENT_GENERATION ? generation : LEGACY_CLIENT_GENERATION
}

/**
 * Throws `426 app_update_required` when the request's generation is below
 * `minimum`; `null` (MIN_CLIENT_GENERATION unset) lets everything through.
 * Reads only the header and the setting: no database, nothing changed.
 */
export function requireClientGeneration(minimum: number | null, header: string | null | undefined): void {
  if (minimum === null) return
  if (clientGeneration(header) < minimum) throw appUpdateRequired()
}
