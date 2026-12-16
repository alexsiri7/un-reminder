// Record side of `npm run tokens`; src/lib/tokens.ts verifies tokens and mints the ones
// self-registration hands out. Both store hex SHA-256 of `salt + token` under `token:<id>`, and
// src/lib/tokens.test.ts fails if they drift. Plain JavaScript so tokens.mjs runs under `node` without a TypeScript loader.

const hex = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
const randomHex = (byteLength) => hex(crypto.getRandomValues(new Uint8Array(byteLength)))

export const tokenKey = (id) => `token:${id}`

/** `ur1_<id>_<secret>`: 64 bits to look the record up by, 256 bits of secret. */
export function mintToken() {
  const id = randomHex(8)
  return { id, token: `ur1_${id}_${randomHex(32)}` }
}

export async function hashToken(salt, token) {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(salt + token))
  return hex(new Uint8Array(digest))
}

/** How long `mint --integrity-exempt` makes a token last unless `--days` says otherwise. */
export const EXEMPT_TOKEN_DAYS = 90
/** The least notice `backfill-expiry` gives an exempt token that was minted without an expiry. */
export const BACKFILL_GRACE_DAYS = 30

const DAY_MS = 24 * 60 * 60 * 1000
export const daysAfter = (date, days) => new Date(date.getTime() + days * DAY_MS)

/**
 * Cap overrides are in cents; a record without one falls back to the Worker's UR_USER_*_CAP_CENTS.
 * A record with [expiresAt] answers 401 from that instant on.
 */
export async function createTokenRecord(token, label, now, { integrityExempt = false, expiresAt, dailyCapCents, monthlyCapCents } = {}) {
  const salt = randomHex(16)
  return {
    hash: await hashToken(salt, token),
    salt,
    label,
    createdAt: now.toISOString(),
    enabled: true,
    ...(integrityExempt && { integrityExempt: true }),
    ...(expiresAt !== undefined && { expiresAt: expiresAt.toISOString() }),
    ...(dailyCapCents !== undefined && { dailyCapCents }),
    ...(monthlyCapCents !== undefined && { monthlyCapCents }),
  }
}

/** The record with its cap overrides replaced by exactly [caps]; an omitted cap goes back to the Worker default. */
export function applyCaps(record, caps) {
  const { dailyCapCents: _daily, monthlyCapCents: _monthly, ...rest } = record
  return { ...rest, ...caps }
}

/**
 * The expiry `backfill-expiry` gives an exempt record minted before exempt tokens expired:
 * [EXEMPT_TOKEN_DAYS] after its creation, but never sooner than [BACKFILL_GRACE_DAYS] from [now].
 * Null for a record that is not exempt or already has an expiry.
 */
export function backfilledExpiry({ integrityExempt, expiresAt, createdAt }, now) {
  if (integrityExempt !== true || expiresAt !== undefined) return null
  const lifetimeEnd = daysAfter(new Date(createdAt), EXEMPT_TOKEN_DAYS)
  const earliest = daysAfter(now, BACKFILL_GRACE_DAYS)
  return lifetimeEnd > earliest ? lifetimeEnd : earliest
}

/** One `list` line for the record stored under `token:<id>`; the hash and salt are never shown. */
export function describeToken(id, { label, createdAt, enabled, integrityExempt, expiresAt, dailyCapCents, monthlyCapCents }) {
  return [
    id,
    enabled ? 'enabled ' : 'disabled',
    createdAt,
    expiresAt === undefined ? 'no expiry' : `expires ${expiresAt}`,
    `caps ${dailyCapCents ?? 'default'}/${monthlyCapCents ?? 'default'}`,
    integrityExempt ? 'integrity-exempt' : 'integrity-gated ',
    JSON.stringify(label),
  ].join('  ')
}
