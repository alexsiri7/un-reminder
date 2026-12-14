import { env, createExecutionContext, waitOnExecutionContext } from 'cloudflare:test'
import { describe, it, expect, beforeEach } from 'vitest'
import app from '../index'
import { parseTokenId, tokenKey } from '../lib/tokens'
import { createTokenRecord } from '../../scripts/tokenRecord.mjs'

const TOKEN = 'ur1_00000000000000f1_' + '1'.repeat(64)

const testEnv = () => ({
  ...env,
  REQUEST_LIMITER: { limit: async () => ({ success: true }) } as RateLimit,
})

async function send(path: string, init: { method?: string; token?: string; body?: string } = {}) {
  const req = new Request(`http://localhost${path}`, {
    method: init.method ?? 'POST',
    headers: {
      'CF-Connecting-IP': '203.0.113.7',
      'Content-Type': 'application/json',
      ...(init.token && { Authorization: `Bearer ${init.token}` }),
    },
    body: init.body,
  })
  const ctx = createExecutionContext()
  const res = await app.fetch(req, testEnv(), ctx)
  await waitOnExecutionContext(ctx)
  return res
}

const callTool = (args: object) =>
  JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'read_trigger_history', arguments: args } })

beforeEach(async () => {
  const record = await createTokenRecord(TOKEN, 'history', new Date('2026-12-01T00:00:00Z'), { integrityExempt: true })
  await env.UR_TOKENS.put(tokenKey(parseTokenId(TOKEN)!), JSON.stringify(record))
})

describe('history routes', () => {
  it.each(['/v1/history', '/mcp'])('%s refuses a request without a token', async (path) => {
    const res = await send(path, { body: callTool({ from: '2026-12-01', to: '2026-12-31' }) })
    expect(res.status).toBe(401)
  })

  it('stores nothing from a malformed upload', async () => {
    const res = await send('/v1/history', {
      token: TOKEN,
      body: JSON.stringify({ triggers: [{ id: 1, scheduledAt: '2026-12-10T09:00:00Z' }, { id: 2 }], habits: [], windows: [] }),
    })
    expect(res.status).toBe(400)
    expect((await env.UR_HISTORY.list()).keys).toEqual([])
  })

  it.each([
    ['a reversed date range', { from: '2026-12-31', to: '2026-12-01' }],
    ['a month that does not exist', { from: '2026-13-01', to: '2026-13-31' }],
    ['a day the month does not have', { from: '2026-02-30', to: '2026-03-01' }],
  ])('answers %s with a tool error', async (_, args) => {
    const res = await send('/mcp', { token: TOKEN, body: callTool(args) })
    expect(res.status).toBe(200)
    const { result } = (await res.json()) as { result: { isError?: boolean } }
    expect(result.isError).toBe(true)
  })

  it('serves no SSE stream on GET /mcp', async () => {
    expect((await send('/mcp', { method: 'GET', token: TOKEN })).status).toBe(405)
  })
})
