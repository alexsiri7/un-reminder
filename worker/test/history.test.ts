import { env, createExecutionContext, waitOnExecutionContext } from 'cloudflare:test'
import { describe, it, expect, beforeEach } from 'vitest'
import app from '../src/index'
import { parseTokenId, tokenKey } from '../src/lib/tokens'
import { createTokenRecord } from '../scripts/tokenRecord.mjs'

/**
 * Acceptance tests for the trigger-history requirement "Claude can read the uploaded history"
 * (spec change #600), one per scenario. History goes in through the app's upload route and comes
 * out through the MCP server a Claude session attaches as a connector. They are skipped until
 * #602 implements both; that change removes the skips.
 */

// Each scenario uploads under its own tokens, so no scenario can read another's history.
const TOKEN_WEEK = 'ur1_00000000000000d1_' + 'd'.repeat(64)
const TOKEN_A = 'ur1_00000000000000e1_' + 'e'.repeat(64)
const TOKEN_B = 'ur1_00000000000000e2_' + 'f'.repeat(64)

/** One trigger as the app uploads it: the trigger-history spec's field list, keyed by the app's row id. */
type UploadedTrigger = {
  id: number
  habit: string
  scheduledAt: string
  firedAt: string
  outcome: string
  outcomeAt: string | null
  origin: string
  location: string | null
  activityMode: string | null
  dedicationLevel: number | null
  text: string
  style: string | null
}
type Upload = { triggers: UploadedTrigger[]; habits: object[]; windows: object[] }
type History = { triggers: UploadedTrigger[]; habits: object[]; windows: object[] }

function testEnv() {
  return {
    ...env,
    // The limiters are Cloudflare's, not under test here.
    REQUEST_LIMITER: { limit: async () => ({ success: true }) } as RateLimit,
    REGISTER_LIMITER: { limit: async () => ({ success: true }) } as RateLimit,
  }
}

async function seedToken(token: string, label: string) {
  const record = await createTokenRecord(token, label, new Date('2026-12-01T00:00:00Z'), { integrityExempt: true })
  await env.UR_TOKENS.put(tokenKey(parseTokenId(token)!), JSON.stringify(record))
}

async function send(path: string, token: string, body: unknown, headers: Record<string, string> = {}) {
  const req = new Request(`http://localhost${path}`, {
    method: 'POST',
    headers: {
      'CF-Connecting-IP': '203.0.113.7',
      'Content-Type': 'application/json',
      Authorization: `Bearer ${token}`,
      ...headers,
    },
    body: JSON.stringify(body),
  })
  const ctx = createExecutionContext()
  const res = await app.fetch(req, testEnv(), ctx)
  await waitOnExecutionContext(ctx)
  return res
}

async function upload(token: string, body: Upload) {
  const res = await send('/v1/history', token, body)
  expect(res.ok, `upload answered ${res.status}`).toBe(true)
}

/** The JSON-RPC message of an MCP response, sent either as plain JSON or as one server-sent event. */
async function rpcResult(res: Response): Promise<{ result?: Record<string, unknown>; error?: unknown }> {
  expect(res.ok, `MCP answered ${res.status}`).toBe(true)
  const text = await res.text()
  if (!(res.headers.get('Content-Type') ?? '').includes('text/event-stream')) return JSON.parse(text)
  const data = text.split('\n').filter((line) => line.startsWith('data:')).map((line) => line.slice(5).trim())
  return JSON.parse(data.join(''))
}

/** What a Claude session holding [token] gets back when it asks the history tool for [args]. */
async function readHistory(token: string, args: { from: string; to: string; habit?: string }): Promise<History> {
  const mcp = { Accept: 'application/json, text/event-stream' }
  const init = await send('/mcp', token, {
    jsonrpc: '2.0',
    id: 1,
    method: 'initialize',
    params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'acceptance', version: '0' } },
  }, mcp)
  const session = init.headers.get('Mcp-Session-Id')
  expect((await rpcResult(init)).error).toBeUndefined()
  const inSession = { ...mcp, ...(session && { 'Mcp-Session-Id': session }) }
  await send('/mcp', token, { jsonrpc: '2.0', method: 'notifications/initialized' }, inSession)

  const call = await rpcResult(
    await send('/mcp', token, {
      jsonrpc: '2.0',
      id: 2,
      method: 'tools/call',
      params: { name: 'read_trigger_history', arguments: args },
    }, inSession),
  )
  expect(call.error).toBeUndefined()
  const result = call.result as { isError?: boolean; structuredContent?: History; content?: { type: string; text: string }[] }
  expect(result.isError ?? false).toBe(false)
  return result.structuredContent ?? JSON.parse(result.content!.find((c) => c.type === 'text')!.text)
}

const trigger = (id: number, firedAt: string, outcome: string, habit = 'stretch'): UploadedTrigger => {
  const fired = Date.parse(firedAt)
  return {
    id,
    habit,
    scheduledAt: new Date(fired - 60_000).toISOString(),
    firedAt,
    outcome,
    outcomeAt: new Date(fired + 20 * 60_000).toISOString(),
    origin: 'timeWindow',
    location: id % 2 === 0 ? 'Gym' : null,
    activityMode: 'WALKING',
    dedicationLevel: 2,
    text: `nudge ${id}`,
    style: 'TEXT_ONLY',
  }
}

const byId = (triggers: UploadedTrigger[]) => [...triggers].sort((a, b) => a.id - b.id)

describe('reading the uploaded trigger history', () => {
  beforeEach(async () => {
    await seedToken(TOKEN_WEEK, 'week')
    await seedToken(TOKEN_A, 'alex')
    await seedToken(TOKEN_B, 'friend')
  })

  it.skip('Claude reads last week', async () => {
    const before = trigger(1, '2026-11-30T09:00:00+00:00', 'COMPLETED')
    const week = [
      trigger(2, '2026-12-07T09:00:00+00:00', 'COMPLETED'),
      trigger(3, '2026-12-08T13:00:00+00:00', 'DISMISSED'),
      trigger(4, '2026-12-09T18:30:00+00:00', 'EXPIRED'),
      trigger(5, '2026-12-11T08:15:00+00:00', 'LATER', 'read'),
      trigger(6, '2026-12-12T20:00:00+00:00', 'OPENED'),
      trigger(7, '2026-12-13T11:45:00+00:00', 'COMPLETED', 'read'),
    ]
    const after = trigger(8, '2026-12-15T09:00:00+00:00', 'COMPLETED')
    const firstHabits = [{ name: 'stretch', dedicationLevel: 1, active: true, dailyLimit: 3, cooldownMinutes: 60 }]
    const latestHabits = [
      { name: 'stretch', dedicationLevel: 2, active: true, dailyLimit: 3, cooldownMinutes: 60 },
      { name: 'read', dedicationLevel: 0, active: true, dailyLimit: 1, cooldownMinutes: 120 },
    ]
    const latestWindows = [{ name: 'Mornings', start: '07:00', end: '10:00', days: ['MONDAY', 'FRIDAY'], active: true }]

    await upload(TOKEN_WEEK, { triggers: [before, ...week.slice(0, 3)], habits: firstHabits, windows: [] })
    await upload(TOKEN_WEEK, { triggers: [...week.slice(3), after], habits: latestHabits, windows: latestWindows })

    const history = await readHistory(TOKEN_WEEK, { from: '2026-12-07', to: '2026-12-13' })

    expect(byId(history.triggers)).toMatchObject(week)
    expect(history.habits).toEqual(latestHabits)
    expect(history.windows).toEqual(latestWindows)

    const reading = await readHistory(TOKEN_WEEK, { from: '2026-12-07', to: '2026-12-13', habit: 'read' })
    expect(byId(reading.triggers)).toMatchObject(week.filter((t) => t.habit === 'read'))
  })

  it.skip('Another token', async () => {
    const mine = [trigger(1, '2026-12-10T09:00:00+00:00', 'COMPLETED'), trigger(2, '2026-12-11T09:00:00+00:00', 'DISMISSED')]
    const theirs = [trigger(1, '2026-12-10T10:00:00+00:00', 'EXPIRED', 'journal'), trigger(3, '2026-12-12T09:00:00+00:00', 'LATER', 'journal')]
    const habits = (name: string) => [{ name, dedicationLevel: 0, active: true, dailyLimit: 2, cooldownMinutes: 30 }]
    await upload(TOKEN_A, { triggers: mine, habits: habits('stretch'), windows: [] })
    await upload(TOKEN_B, { triggers: theirs, habits: habits('journal'), windows: [] })

    const history = await readHistory(TOKEN_A, { from: '2026-12-01', to: '2026-12-31' })

    expect(byId(history.triggers)).toMatchObject(mine)
    expect(history.habits).toEqual(habits('stretch'))
  })
})
