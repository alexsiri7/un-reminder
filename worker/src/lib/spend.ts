import * as Sentry from '@sentry/cloudflare'
import { COST_PER_INPUT_TOKEN, COST_PER_OUTPUT_TOKEN } from './requesty'

export function utcDay(d: Date): string {
  return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}-${String(d.getUTCDate()).padStart(2, '0')}`
}

function utcMonth(d: Date): string {
  return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}`
}

/**
 * KV keys of one scope's counters: the Worker-wide pair (`day:…`, `month:…`) when no token id
 * is given, else that token's pair under `user:<id>:`, so one user's spend lists with
 * `wrangler kv key list --prefix user:<id>:`.
 */
export function spendKeys(tokenId?: string): { daily: string; monthly: string } {
  const d = new Date()
  const prefix = tokenId === undefined ? '' : `user:${tokenId}:`
  return { daily: `${prefix}day:${utcDay(d)}`, monthly: `${prefix}month:${utcMonth(d)}` }
}

export function secondsUntilMidnightUTC(): number {
  const now = new Date()
  const midnight = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate() + 1))
  return Math.max(60, Math.floor((midnight.getTime() - now.getTime()) / 1000))
}

function secondsUntilMonthEnd(): number {
  const now = new Date()
  const nextMonth = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth() + 1, 1))
  return Math.max(60, Math.floor((nextMonth.getTime() - now.getTime()) / 1000))
}

/** Read the current daily and monthly spend totals from KV (in USD): one token's, or the Worker's. */
export async function getSpend(kv: KVNamespace, tokenId?: string): Promise<{ daily: number; monthly: number }> {
  const keys = spendKeys(tokenId)
  const [d, m] = await Promise.all([kv.get(keys.daily), kv.get(keys.monthly)])
  return {
    daily: d ? parseFloat(d) : 0,
    monthly: m ? parseFloat(m) : 0,
  }
}

async function putSpend(kv: KVNamespace, tokenId: string | undefined, dollars: number): Promise<void> {
  const keys = spendKeys(tokenId)
  const { daily, monthly } = await getSpend(kv, tokenId)
  await Promise.all([
    kv.put(keys.daily, (daily + dollars).toFixed(6), { expirationTtl: secondsUntilMidnightUTC() }),
    kv.put(keys.monthly, (monthly + dollars).toFixed(6), { expirationTtl: secondsUntilMonthEnd() }),
  ])
}

/**
 * Accumulate spend against the token's daily and monthly KV keys and the Worker-wide ones.
 *
 * NOTE: This is intentionally a soft cap — the read-modify-write is NOT atomic.
 * Concurrent requests can race and slightly under-count spend; with several users the
 * Worker-wide counter is the one most likely to race. Acceptable for a handful of friends.
 * Durable Objects would be needed for exact accounting.
 *
 * A non-finite amount is written as-is: the counters then read back non-finite, which
 * spendGate counts as cap reached until the keys expire.
 */
export async function addSpend(kv: KVNamespace, dollars: number, tokenId: string): Promise<void> {
  await Promise.all([putSpend(kv, tokenId, dollars), putSpend(kv, undefined, dollars)])
}

/**
 * Record a request's spend in the background and never reject: report a failed write, and a
 * non-finite amount (untyped upstream usage), which closes every cap it lands in until expiry.
 */
export function recordSpend(kv: KVNamespace, dollars: number, tokenId: string, component: string): Promise<void> {
  const contexts = { spend: { spendDollars: String(dollars) } }
  if (!Number.isFinite(dollars)) {
    console.error(`[${component}] non-finite spend amount, counters now read as cap reached:`, dollars)
    Sentry.captureException(new Error(`non-finite spend amount ${dollars}`), {
      tags: { component, failure: 'non-finite-spend' },
      contexts,
    })
  }
  return addSpend(kv, dollars, tokenId).catch((err) => {
    console.error(`[${component}] addSpend failed:`, err, { spendDollars: dollars })
    Sentry.captureException(err instanceof Error ? err : new Error(String(err)), {
      tags: { component, failure: 'add-spend' },
      contexts,
    })
  })
}

/**
 * Price a Requesty call and record its spend in the background, in one call: the single
 * place that turns token counts into dollars (via requesty.ts's per-token prices), so a
 * route never computes or repeats the cost formula itself.
 */
export function chargeUsage(
  kv: KVNamespace,
  usage: { inputTokens: number; outputTokens: number },
  tokenId: string,
  component: string,
): Promise<void> {
  const dollars = usage.outputTokens * COST_PER_OUTPUT_TOKEN + usage.inputTokens * COST_PER_INPUT_TOKEN
  return recordSpend(kv, dollars, tokenId, component)
}
