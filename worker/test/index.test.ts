import {
  env,
  createExecutionContext,
  waitOnExecutionContext,
} from 'cloudflare:test'
import { describe, it, expect, beforeAll, beforeEach, afterEach, vi } from 'vitest'
import * as Sentry from '@sentry/cloudflare'
import app from '../src/index'
import { sha256Hex, type TokenPayload } from '../src/lib/integrity'
import { parseTokenId, tokenKey } from '../src/lib/tokens'
import { spendKeys } from '../src/lib/spend'
import { registrationsKey } from '../src/lib/registrations'
import { REGISTRATION_CAP_ERROR } from '../src/types'
import { createTokenRecord } from '../scripts/tokenRecord.mjs'
import { generateTestServiceAccount } from './serviceAccount'
import { integrityWire } from './integrityWire'
import { spendWire } from './spendWire'
import { registerWire } from './registerWire'

// A and B are integrity-exempt so the generation tests exercise only the route under test;
// C is a Play user whose requests must carry a verified integrity token.
const TOKEN_A = 'ur1_000000000000000a_' + 'a'.repeat(64)
const TOKEN_B = 'ur1_000000000000000b_' + 'b'.repeat(64)
const TOKEN_C = 'ur1_000000000000000c_' + 'c'.repeat(64)
const bearer = (token: string) => ({ Authorization: `Bearer ${token}` })
const CLIENT_IP = '203.0.113.7'

async function seedToken(
  token: string,
  label: string,
  enabled = true,
  integrityExempt = true,
  caps: { dailyCapCents?: number; monthlyCapCents?: number } = {},
) {
  const record = await createTokenRecord(token, label, new Date('2026-09-15T00:00:00Z'), { integrityExempt, ...caps })
  await env.UR_TOKENS.put(tokenKey(parseTokenId(token)!), JSON.stringify({ ...record, enabled }))
}

/** Today's UR_SPEND daily key: the Worker-wide one, or [token]'s own. */
const dailySpendKey = (token?: string) => spendKeys(token === undefined ? undefined : parseTokenId(token)!).daily

async function postBatch(e: ReturnType<typeof testEnv>, token: string) {
  const req = makeRequest('/v1/generate/batch', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...bearer(token) },
    body: validBody(1),
  })
  const ctx = createExecutionContext()
  const res = await app.fetch(req, e, ctx)
  await waitOnExecutionContext(ctx)
  return res
}

async function postHabitFields(e: ReturnType<typeof testEnv>, token: string) {
  const req = makeRequest('/v1/habit-fields', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...bearer(token) },
    body: { title: 'Meditate' },
  })
  const ctx = createExecutionContext()
  const res = await app.fetch(req, e, ctx)
  await waitOnExecutionContext(ctx)
  return res
}

async function postRegister(e: ReturnType<typeof testEnv>, body: unknown, integrityToken?: string) {
  const req = makeRequest(registerWire.path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...(integrityToken && { [integrityWire.header]: integrityToken }) },
    body,
  })
  const ctx = createExecutionContext()
  const res = await app.fetch(req, e, ctx)
  await waitOnExecutionContext(ctx)
  return res
}

const tokenCount = async () => (await env.UR_TOKENS.list()).keys.length

const registerBody = (deviceLabel: unknown = 'Pixel 8') => ({ [registerWire.deviceLabelField]: deviceLabel })

type SpendCapBody = { error: string; capType: string; capScope: string }

let saKeyJson: string

const originalFetch = globalThis.fetch

function makeRequest(
  path: string,
  opts?: { method?: string; headers?: Record<string, string>; body?: unknown },
) {
  const url = `http://localhost${path}`
  // Cloudflare's edge sets CF-Connecting-IP on every real request; rateLimitMiddleware refuses one without it.
  const init: RequestInit = { method: opts?.method ?? 'GET', headers: { 'CF-Connecting-IP': CLIENT_IP, ...opts?.headers } }
  if (opts?.body) init.body = JSON.stringify(opts.body)
  return new Request(url, init)
}

function validBody(n = 3) {
  return {
    habitTitle: 'Morning stretch',
    habitTags: ['fitness', 'morning'],
    locationName: 'Home',
    timeOfDay: 'morning',
    n,
  }
}

let fetchCallIndex = 0
const fetchResponses: Array<{ status: number; body: string; headers?: Record<string, string> }> = []

function enqueueResponse(status: number, body: string, headers?: Record<string, string>) {
  fetchResponses.push({ status, body, headers })
}

function mockRequestySuccess(content: unknown) {
  enqueueResponse(
    200,
    JSON.stringify({
      choices: [{ message: { content: JSON.stringify(content) } }],
      usage: { prompt_tokens: 100, completion_tokens: 50 },
    }),
    { 'Content-Type': 'application/json' },
  )
}

function mockRequestyMalformed() {
  enqueueResponse(
    200,
    JSON.stringify({
      choices: [{ message: { content: 'this is not json' } }],
      usage: { prompt_tokens: 100, completion_tokens: 50 },
    }),
    { 'Content-Type': 'application/json' },
  )
}

/** Google's answer to a decode, vouching for a Play install that sent exactly [body]. */
async function mockIntegrityDecode(body: unknown, overrides: Partial<TokenPayload> = {}, exchangeStatus = 200) {
  enqueueResponse(exchangeStatus, JSON.stringify({ access_token: 'ya29.test' }))
  const payload: TokenPayload = {
    requestDetails: { requestPackageName: 'net.interstellarai.unreminder', requestHash: await sha256Hex(JSON.stringify(body)), timestampMillis: String(Date.now()) },
    appIntegrity: { appRecognitionVerdict: 'PLAY_RECOGNIZED', packageName: 'net.interstellarai.unreminder', versionCode: '42' },
    deviceIntegrity: { deviceRecognitionVerdict: ['MEETS_DEVICE_INTEGRITY'] },
    accountDetails: { appLicensingVerdict: 'LICENSED' },
    ...overrides,
  }
  enqueueResponse(200, JSON.stringify({ tokenPayloadExternal: payload }))
}

function testEnv() {
  return {
    ...env,
    // Every request here comes from CLIENT_IP and this file sends more than 60 a minute, and
    // more than one registration; the limiters are Cloudflare's, not under test here.
    REQUEST_LIMITER: { limit: async () => ({ success: true }) } as RateLimit,
    REGISTER_LIMITER: { limit: async () => ({ success: true }) } as RateLimit,
    UR_REQUESTY_KEY: 'test-requesty-key',
    UR_PLAY_INTEGRITY_SA_KEY: saKeyJson,
    UR_MODEL: 'vertex/gemini-3.8-flash',
    UR_DAILY_CAP_CENTS: '50',
    UR_MONTHLY_CAP_CENTS: '500',
    UR_USER_DAILY_CAP_CENTS: '20',
    UR_USER_MONTHLY_CAP_CENTS: '200',
    UR_MAX_REGISTRATIONS_PER_DAY: '20',
  }
}

describe('un-reminder-worker', () => {
  beforeAll(async () => {
    saKeyJson = (await generateTestServiceAccount()).keyJson
  })

  beforeEach(async () => {
    fetchCallIndex = 0
    fetchResponses.length = 0
    globalThis.fetch = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => {
      const queued = fetchResponses[fetchCallIndex++]
      if (!queued) {
        return new Response('No mock response queued', { status: 500 })
      }
      return new Response(queued.body, {
        status: queued.status,
        headers: queued.headers ?? { 'Content-Type': 'application/json' },
      })
    }) as typeof fetch

    // Clean KV state between tests (best-effort: workerd WebSocket may have restarted, leaving KV already empty)
    try {
      const e = testEnv()
      const spendListing = await e.UR_SPEND.list()
      for (const key of spendListing.keys) {
        await e.UR_SPEND.delete(key.name)
      }
      const tokenListing = await e.UR_TOKENS.list()
      for (const key of tokenListing.keys) {
        await e.UR_TOKENS.delete(key.name)
      }
    } catch {
      // Miniflare KV is in-memory; a workerd restart clears it automatically
    }

    // Outside the silent catch above: a seed failure must surface as itself, not as 401s
    await seedToken(TOKEN_A, 'alex')
    await seedToken(TOKEN_B, 'friend')
    await seedToken(TOKEN_C, 'play-user', true, false)
  })

  afterEach(() => {
    globalThis.fetch = originalFetch
  })

  // ---- Auth tests ----

  it('returns 401 on missing Authorization', async () => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(401)
  })

  it('returns 401 on the wrong secret for a known id', async () => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer('ur1_000000000000000a_' + 'c'.repeat(64)),
      },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(401)
  })

  it.each([
    ['a malformed token', { Authorization: 'Bearer not-a-token' }],
    ['a non-Bearer scheme', { Authorization: `Basic ${TOKEN_A}` }],
    ['a well-formed token nobody minted', bearer('ur1_00000000000000ff_' + 'f'.repeat(64))],
  ])('returns 401 on %s', async (_name, headers) => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...headers },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(401)
    expect(fetchCallIndex).toBe(0)
  })

  it('accepts two users\' tokens without naming either in logs or Sentry tags', async () => {
    const log = vi.spyOn(console, 'log').mockImplementation(() => {})
    const setTag = vi.spyOn(Sentry, 'setTag')
    try {
      for (const token of [TOKEN_A, TOKEN_B]) {
        mockRequestySuccess({ descriptionLadder: Array(6).fill('A description.') })
        const req = makeRequest('/v1/habit-fields', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', ...bearer(token) },
          body: { title: 'Meditate' },
        })
        const ctx = createExecutionContext()
        const res = await app.fetch(req, testEnv(), ctx)
        await waitOnExecutionContext(ctx)
        expect(res.status).toBe(200)
      }
      const logged = JSON.stringify(log.mock.calls)
      for (const identifier of ['000000000000000a', '000000000000000b', 'alex', 'friend']) {
        expect(logged).not.toContain(identifier)
      }
      const tagged = setTag.mock.calls.map(([key]) => key)
      expect(tagged).not.toContain('token_id')
      expect(tagged).not.toContain('token_label')
    } finally {
      setTag.mockRestore()
      log.mockRestore()
    }
  })

  it('rejects a disabled token while the others keep working', async () => {
    await seedToken(TOKEN_B, 'friend', false)
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      mockRequestySuccess({ descriptionLadder: Array(6).fill('A description.') })
      for (const [token, status] of [[TOKEN_B, 401], [TOKEN_A, 200]] as const) {
        const req = makeRequest('/v1/habit-fields', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', ...bearer(token) },
          body: { title: 'Meditate' },
        })
        const ctx = createExecutionContext()
        const res = await app.fetch(req, testEnv(), ctx)
        await waitOnExecutionContext(ctx)
        expect(res.status).toBe(status)
      }
    } finally {
      warn.mockRestore()
    }
  })

  it('returns 503 without calling upstream when the token store is unreachable', async () => {
    const get = vi.spyOn(env.UR_TOKENS, 'get').mockRejectedValue(new Error('kv down'))
    const error = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
        body: validBody(),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(503)
      expect(fetchCallIndex).toBe(0)
    } finally {
      get.mockRestore()
      error.mockRestore()
    }
  })

  // ---- Play Integrity tests ----

  it('lets an exempt token through without an integrity header or a Google call', async () => {
    const log = vi.spyOn(console, 'log').mockImplementation(() => {})
    try {
      mockRequestySuccess([{ text: 'Stretch!', shape: 'TERSE' }])
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
        body: validBody(1),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(200)
      expect(fetchCallIndex).toBe(1)
      expect(log).toHaveBeenCalledWith('[integrity] exempt token')
    } finally {
      log.mockRestore()
    }
  })

  it('verifies a Play user\'s token with Google, then generates', async () => {
    const log = vi.spyOn(console, 'log').mockImplementation(() => {})
    try {
      const body = validBody(1)
      await mockIntegrityDecode(body)
      mockRequestySuccess([{ text: 'Stretch!', shape: 'TERSE' }])
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C), [integrityWire.header]: 'play-token' },
        body,
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(200)
      expect(fetchCallIndex).toBe(3)

      const fetchMock = globalThis.fetch as unknown as { mock: { calls: Array<[string, RequestInit]> } }
      expect(fetchMock.mock.calls[0][0]).toBe('https://oauth2.googleapis.com/token')
      expect(fetchMock.mock.calls[1][0]).toContain(':decodeIntegrityToken')
      expect(JSON.parse(fetchMock.mock.calls[1][1].body as string)).toEqual({ integrityToken: 'play-token' })
      expect(log).toHaveBeenCalledWith('[integrity] verified', { device: ['MEETS_DEVICE_INTEGRITY'] })
      // The handler still parsed the body the middleware had already read for hashing.
      expect(JSON.parse(fetchMock.mock.calls[2][1].body as string).messages[0].content).toContain('Habit: "Morning stretch"')
    } finally {
      log.mockRestore()
    }
  })

  it('returns 403 missing for a Play user without an integrity header, without calling Google', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C) },
        body: validBody(1),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'missing' })
      expect(fetchCallIndex).toBe(0)
      expect(warn).toHaveBeenCalledWith('[integrity] rejected', { id: '000000000000000c', label: 'play-user', reason: 'missing' })
    } finally {
      warn.mockRestore()
    }
  })

  it.each<[string, Partial<TokenPayload>, string]>([
    ['an unrecognised build', { appIntegrity: { appRecognitionVerdict: 'UNRECOGNIZED_VERSION' } }, 'unrecognized-app'],
    ['an unlicensed install', { accountDetails: { appLicensingVerdict: 'UNLICENSED' } }, 'unlicensed'],
  ])('returns 403 for %s and never reaches the LLM', async (_name, overrides, reason) => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      const body = validBody(1)
      await mockIntegrityDecode(body, overrides)
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C), [integrityWire.header]: 'play-token' },
        body,
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason })
      expect(fetchCallIndex).toBe(2)
    } finally {
      warn.mockRestore()
    }
  })

  it('returns 403 hash-mismatch when the token was bound to a different body', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      await mockIntegrityDecode({ ...validBody(1), habitTitle: 'Something else' })
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C), [integrityWire.header]: 'play-token' },
        body: validBody(1),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'hash-mismatch' })
      expect(fetchCallIndex).toBe(2)
    } finally {
      warn.mockRestore()
    }
  })

  it('generates for a Play user whose device verdict is empty', async () => {
    const body = validBody(1)
    await mockIntegrityDecode(body, { deviceIntegrity: { deviceRecognitionVerdict: [] } })
    mockRequestySuccess([{ text: 'Stretch!', shape: 'TERSE' }])
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C), [integrityWire.header]: 'play-token' },
      body,
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
  })

  it('returns 403 invalid when Google rejects the token itself', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      enqueueResponse(200, JSON.stringify({ access_token: 'ya29.test' }))
      enqueueResponse(400, JSON.stringify({ error: { message: 'Integrity token cannot be decoded' } }))
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C), [integrityWire.header]: 'garbage' },
        body: validBody(1),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'invalid' })
      expect(fetchCallIndex).toBe(2)
    } finally {
      warn.mockRestore()
    }
  })

  it.each([[429], [503]])('returns 503 after one decode attempt when Google answers %s', async (status) => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      enqueueResponse(200, JSON.stringify({ access_token: 'ya29.test' }))
      enqueueResponse(status, 'quota or outage')
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C), [integrityWire.header]: 'play-token' },
        body: validBody(1),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(503)
      expect(await res.json()).toEqual({ error: 'Integrity check unavailable' })
      expect(fetchCallIndex).toBe(2)
    } finally {
      error.mockRestore()
    }
  })

  it('returns 503 without any outbound call when the service-account secret is unset', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C), [integrityWire.header]: 'play-token' },
        body: validBody(1),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, { ...testEnv(), UR_PLAY_INTEGRITY_SA_KEY: undefined }, ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(503)
      expect(await res.json()).toEqual({ error: 'Service misconfigured' })
      expect(fetchCallIndex).toBe(0)
    } finally {
      error.mockRestore()
    }
  })

  it('gates /v1/habit-fields the same way', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      const req = makeRequest('/v1/habit-fields', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_C) },
        body: { title: 'Meditate' },
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'missing' })
      expect(fetchCallIndex).toBe(0)
    } finally {
      warn.mockRestore()
    }
  })

  // ---- Validation tests ----

  it('returns 400 on invalid JSON body', async () => {
    const url = 'http://localhost/v1/generate/batch'
    const req = new Request(url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'CF-Connecting-IP': CLIENT_IP,
        ...bearer(TOKEN_A),
      },
      body: '{ not valid json',
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(400)
    expect(await res.json()).toEqual({ error: 'Invalid JSON body' })
  })

  it('returns 400 on missing habitTitle', async () => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: { habitTags: ['x'], locationName: 'Home', timeOfDay: 'morning', n: 3 },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(400)
  })

  it('returns 400 when n exceeds 50', async () => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: { ...validBody(), n: 51 },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(400)
  })

  it('returns 400 when n is less than 1', async () => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: { ...validBody(), n: 0 },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(400)
  })

  it('returns 400 when n is not an integer', async () => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: { ...validBody(), n: 1.5 },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(400)
  })

  // ---- Spend cap tests ----

  it('returns 402 when daily KV counter over cap', async () => {
    const e = testEnv()
    const dayKey = dailySpendKey()
    await e.UR_SPEND.put(dayKey, '999')

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, e, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(402)
    const body = (await res.json()) as { error: string }
    expect(body.error.toLowerCase()).toContain('daily')

    await e.UR_SPEND.delete(dayKey)
  })

  it('returns 402 when monthly KV counter over cap', async () => {
    const e = testEnv()
    const mKey = spendKeys().monthly
    await e.UR_SPEND.put(mKey, '999')

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, e, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(402)
    const body = (await res.json()) as { error: string }
    expect(body.error.toLowerCase()).toContain('monthly')

    await e.UR_SPEND.delete(mKey)
  })

  it('returns 402 for the user over their own daily cap while another user still generates', async () => {
    const e = testEnv()
    await e.UR_SPEND.put(dailySpendKey(TOKEN_A), '999')

    const resA = await postBatch(e, TOKEN_A)
    expect(resA.status).toBe(402)
    expect(await resA.json()).toEqual<SpendCapBody>({
      error: spendWire.errors.user.daily,
      capType: spendWire.capTypes.daily,
      capScope: spendWire.capScopes.user,
    })

    mockRequestySuccess([{ text: 'Go stretch!', shape: 'TERSE' }])
    const resB = await postBatch(e, TOKEN_B)
    expect(resB.status).toBe(200)
  })

  it('returns 402 for a user under their own cap when the service-wide daily cap is reached', async () => {
    const e = testEnv()
    await e.UR_SPEND.put(dailySpendKey(), '999')

    const res = await postBatch(e, TOKEN_A)
    expect(res.status).toBe(402)
    expect(await res.json()).toEqual<SpendCapBody>({
      error: spendWire.errors.global.daily,
      capType: spendWire.capTypes.daily,
      capScope: spendWire.capScopes.global,
    })
  })

  it('names the user\'s own cap when both it and the service-wide cap are reached', async () => {
    const e = testEnv()
    await e.UR_SPEND.put(dailySpendKey(TOKEN_A), '999')
    await e.UR_SPEND.put(dailySpendKey(), '999')

    const res = await postBatch(e, TOKEN_A)
    expect(res.status).toBe(402)
    expect(((await res.json()) as SpendCapBody).capScope).toBe(spendWire.capScopes.user)
  })

  it.each([
    ['user', 'daily'],
    ['user', 'monthly'],
    ['global', 'daily'],
    ['global', 'monthly'],
  ] as const)('returns 402 when the %s %s spend counter holds a non-numeric value', async (capScope, capType) => {
    const e = testEnv()
    await e.UR_SPEND.put(spendKeys(capScope === 'user' ? parseTokenId(TOKEN_A)! : undefined)[capType], 'NaN')

    const res = await postBatch(e, TOKEN_A)
    expect(res.status).toBe(402)
    expect(await res.json()).toMatchObject({ capType: spendWire.capTypes[capType], capScope: spendWire.capScopes[capScope] })
    expect(fetchCallIndex).toBe(0)
  })

  it.each([
    ['generate-batch', postBatch, [{ text: 'Go stretch!', shape: 'TERSE' }]],
    ['habit-fields', postHabitFields, { descriptionLadder: Array(6).fill('A description.') }],
  ] as const)('closes the caps once %s upstream reports non-numeric usage', async (component, post, content) => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {})
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const sentryCapture = vi.spyOn(Sentry, 'captureException').mockReturnValue({} as ReturnType<typeof Sentry.captureException>)
    try {
      const e = testEnv()
      enqueueResponse(
        200,
        JSON.stringify({
          choices: [{ message: { content: JSON.stringify(content) } }],
          usage: { prompt_tokens: { cached: 100 }, completion_tokens: 50 },
        }),
        { 'Content-Type': 'application/json' },
      )
      expect((await post(e, TOKEN_A)).status).toBe(200)
      expect(sentryCapture).toHaveBeenCalledWith(
        expect.any(Error),
        expect.objectContaining({ tags: { component, failure: 'non-finite-spend' } }),
      )

      const res = await post(e, TOKEN_B)
      expect(res.status).toBe(402)
      expect(await res.json()).toMatchObject({ capScope: spendWire.capScopes.global })
      expect(fetchCallIndex).toBe(1)
    } finally {
      error.mockRestore()
      warn.mockRestore()
      sentryCapture.mockRestore()
    }
  })

  it('lets a token with a raised cap override past the per-user default', async () => {
    const e = testEnv()
    await seedToken(TOKEN_A, 'alex', true, true, { dailyCapCents: 40 })
    // Over the 20-cent default, under A's 40-cent override and the 50-cent service cap
    await e.UR_SPEND.put(dailySpendKey(TOKEN_A), '0.30')
    await e.UR_SPEND.put(dailySpendKey(TOKEN_B), '0.30')

    mockRequestySuccess([{ text: 'Go stretch!', shape: 'TERSE' }])
    expect((await postBatch(e, TOKEN_A)).status).toBe(200)

    const resB = await postBatch(e, TOKEN_B)
    expect(resB.status).toBe(402)
    expect(await resB.json()).toMatchObject({ capType: spendWire.capTypes.daily, capScope: spendWire.capScopes.user })
  })

  it('attributes a batch\'s spend to the caller\'s counter and the service-wide one', async () => {
    const e = testEnv()
    mockRequestySuccess([{ text: 'Go stretch!', shape: 'TERSE' }])
    expect((await postBatch(e, TOKEN_A)).status).toBe(200)

    expect(Number(await e.UR_SPEND.get(dailySpendKey(TOKEN_A)))).toBeGreaterThan(0)
    expect(Number(await e.UR_SPEND.get(dailySpendKey()))).toBeGreaterThan(0)
    expect(await e.UR_SPEND.get(dailySpendKey(TOKEN_B))).toBeNull()
  })

  it('returns 503 without calling upstream when a per-user cap env var is malformed', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      const res = await postBatch({ ...testEnv(), UR_USER_DAILY_CAP_CENTS: 'abc' }, TOKEN_A)
      expect(res.status).toBe(503)
      expect(fetchCallIndex).toBe(0)
    } finally {
      error.mockRestore()
    }
  })

  it('lets the request through when the spend counters cannot be read', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {})
    const sentryCapture = vi.spyOn(Sentry, 'captureException').mockReturnValue({} as ReturnType<typeof Sentry.captureException>)
    try {
      const downKV = {
        get: async () => {
          throw new Error('kv down')
        },
        put: async () => {},
      } as unknown as KVNamespace
      mockRequestySuccess([{ text: 'Go stretch!', shape: 'TERSE' }])
      const res = await postBatch({ ...testEnv(), UR_SPEND: downKV }, TOKEN_A)
      expect(res.status).toBe(200)
      expect(error).toHaveBeenCalledWith('[spendGate] KV read failed, allowing request through:', expect.any(Error))
      expect(sentryCapture).toHaveBeenCalledWith(
        expect.objectContaining({ message: 'kv down' }),
        { tags: { component: 'spend-gate', failure: 'kv-read', token_id: parseTokenId(TOKEN_A) } },
      )
    } finally {
      error.mockRestore()
      sentryCapture.mockRestore()
    }
  })

  // ---- Success test ----

  it('returns 200 with N variants on success', async () => {
    const variants = [
      { text: 'Stretch time!', shape: 'TERSE' },
      { text: 'Your body needs a break', shape: 'OBSERVATION', actionUrl: 'https://www.youtube.com/results?search_query=stretching' },
      { text: "Let's move!", shape: 'CHALLENGE' },
    ]
    mockRequestySuccess(variants)

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(3),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { variants: Array<{ text: string; shape: string; actionUrl?: string }>; generationVersion: number }
    expect(body.variants).toEqual(variants.map((v) => ({ ...v, modes: [] })))
    // The toml value flows through ...env; an edit that breaks the >= 1 contract fails here.
    expect(Number.isInteger(body.generationVersion)).toBe(true)
    expect(body.generationVersion).toBeGreaterThanOrEqual(1)
  })

  // ---- generation version tests ----

  it('echoes the configured generation version on a batch', async () => {
    mockRequestySuccess([{ text: 'Stretch time!', shape: 'TERSE' }])

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: validBody(1),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, { ...testEnv(), UR_GENERATION_VERSION: '7' }, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { generationVersion: number }
    expect(body.generationVersion).toBe(7)
  })

  it('returns 503 on a batch without calling upstream when the generation version is malformed', async () => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: validBody(1),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, { ...testEnv(), UR_GENERATION_VERSION: 'abc' }, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(503)
    expect(fetchCallIndex).toBe(0)
  })

  // ---- supportedModes tests ----

  it('scopes generation to the supported modes and echoes each variant\'s modes', async () => {
    const variants = [
      { text: 'Count 20 steps', shape: 'TERSE', modes: ['WALKING'] },
      { text: 'Breathe for 60 seconds', shape: 'TIMEBOXED', modes: [] },
      { text: 'Both ways', shape: 'STATEMENT', modes: ['WALKING', 'TRANSPORT'] },
    ]
    mockRequestySuccess(variants)

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: { ...validBody(), supportedModes: ['WALKING', 'TRANSPORT'] },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { variants: unknown[] }
    expect(body.variants).toEqual(variants)

    const fetchMock = globalThis.fetch as unknown as { mock: { calls: unknown[][] } }
    const requestInit = fetchMock.mock.calls[0][1] as RequestInit
    const upstreamBody = JSON.parse(requestInit.body as string) as { messages: { content: string }[] }
    const prompt = upstreamBody.messages[0].content
    expect(prompt).toContain('- WALKING:')
    expect(prompt).toContain('- TRANSPORT:')
    expect(prompt).not.toContain('- SITTING:')
    expect(prompt).toContain('"modes": array of strings, each one of WALKING, TRANSPORT')
  })

  it('warns with counts when a partial batch drops variants tagged for unsupported modes', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      mockRequestySuccess([
        { text: 'Count 20 steps', shape: 'TERSE', modes: ['WALKING'] },
        { text: 'Sit up straight', shape: 'STATEMENT', modes: ['SITTING'] },
        { text: 'Breathe for 60 seconds', shape: 'TIMEBOXED', modes: [] },
      ])

      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          ...bearer(TOKEN_A),
        },
        body: { ...validBody(), supportedModes: ['SITTING'] },
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(200)
      const body = (await res.json()) as { variants: Array<{ text: string }> }
      expect(body.variants.map((v) => v.text)).toEqual(['Sit up straight', 'Breathe for 60 seconds'])

      expect(warn).toHaveBeenCalledWith('[generateBatch] dropped variants tagged for unsupported modes', {
        requested: 3,
        returned: 2,
        dropped: 1,
        modes: ['SITTING'],
      })
    } finally {
      warn.mockRestore()
    }
  })

  it('does not warn when every variant is within the supported modes', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      mockRequestySuccess([
        { text: 'Sit up straight', shape: 'STATEMENT', modes: ['SITTING'] },
        { text: 'Breathe for 60 seconds', shape: 'TIMEBOXED', modes: [] },
      ])

      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          ...bearer(TOKEN_A),
        },
        body: { ...validBody(2), supportedModes: ['SITTING'] },
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(200)
      expect(warn.mock.calls.map((call) => call[0])).not.toContain('[generateBatch] dropped variants tagged for unsupported modes')
    } finally {
      warn.mockRestore()
    }
  })

  it('generates across all three modes when the app sends none', async () => {
    mockRequestySuccess([{ text: 'Stretch!', shape: 'TERSE', modes: ['SITTING'] }])

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(1),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { variants: unknown[] }
    expect(body.variants).toEqual([{ text: 'Stretch!', shape: 'TERSE', modes: ['SITTING'] }])

    const fetchMock = globalThis.fetch as unknown as { mock: { calls: unknown[][] } }
    const requestInit = fetchMock.mock.calls[0][1] as RequestInit
    const upstreamBody = JSON.parse(requestInit.body as string) as { messages: { content: string }[] }
    expect(upstreamBody.messages[0].content).toContain('"modes": array of strings, each one of WALKING, SITTING, TRANSPORT')
  })

  it('reserves the thinking budget above the per-variant content estimate in max_tokens', async () => {
    for (const [n, expectedMaxTokens] of [[3, 3 * 120 + 1024], [50, 6144]] as const) {
      fetchCallIndex = 0
      fetchResponses.length = 0
      mockRequestySuccess([{ text: 'Stretch!', shape: 'TERSE' }])

      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          ...bearer(TOKEN_A),
        },
        body: validBody(n),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(200)

      const fetchMock = globalThis.fetch as unknown as { mock: { calls: unknown[][] } }
      const requestInit = fetchMock.mock.calls.at(-1)![1] as RequestInit
      const upstreamBody = JSON.parse(requestInit.body as string) as { max_tokens: number }
      expect(upstreamBody.max_tokens).toBe(expectedMaxTokens)
    }
  })

  // ---- personalContext tests ----

  it('injects personalContext into prompt as Style line', async () => {
    const variants = [{ text: 'Stretch!', shape: 'TERSE' }, { text: 'Move!', shape: 'TERSE' }, { text: 'Go!', shape: 'TERSE' }]
    mockRequestySuccess(variants)

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: { ...validBody(), personalContext: 'use words of encouragement' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)

    const fetchMock = globalThis.fetch as unknown as { mock: { calls: unknown[][] } }
    const requestInit = fetchMock.mock.calls[0][1] as RequestInit
    const upstreamBody = JSON.parse(requestInit.body as string) as {
      messages: { content: string }[]
    }
    expect(upstreamBody.messages[0].content).toContain('Style: "use words of encouragement"')
  })

  it('omits Style line when personalContext absent', async () => {
    const variants = [{ text: 'Stretch!', shape: 'TERSE' }, { text: 'Move!', shape: 'TERSE' }, { text: 'Go!', shape: 'TERSE' }]
    mockRequestySuccess(variants)

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)

    const fetchMock = globalThis.fetch as unknown as { mock: { calls: unknown[][] } }
    const requestInit = fetchMock.mock.calls[0][1] as RequestInit
    const upstreamBody = JSON.parse(requestInit.body as string) as {
      messages: { content: string }[]
    }
    expect(upstreamBody.messages[0].content).not.toContain('Style:')
  })

  // ---- Sprite vocabulary tests ----

  it('offers the sprite vocabulary to the model when sprites are supplied', async () => {
    const variants = [{ text: 'Stretch!', shape: 'TERSE' }, { text: 'Move!', shape: 'TERSE' }, { text: 'Go!', shape: 'TERSE' }]
    mockRequestySuccess(variants)

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: { ...validBody(), sprites: [{ tag: 'cape', description: 'mascot in a superhero cape' }] },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)

    const fetchMock = globalThis.fetch as unknown as { mock: { calls: unknown[][] } }
    const requestInit = fetchMock.mock.calls[0][1] as RequestInit
    const upstreamBody = JSON.parse(requestInit.body as string) as {
      messages: { content: string }[]
    }
    const prompt = upstreamBody.messages[0].content
    expect(prompt).toContain('- "spriteTag": string')
    expect(prompt).toContain('Available sprites')
    expect(prompt).toContain('cape')
    expect(prompt).toContain('mascot in a superhero cape')
    expect(prompt).toContain('9. Pair each message with a "spriteTag"')
  })

  it('leaves the prompt sprite-free when sprites are absent', async () => {
    const variants = [{ text: 'Stretch!', shape: 'TERSE' }, { text: 'Move!', shape: 'TERSE' }, { text: 'Go!', shape: 'TERSE' }]
    mockRequestySuccess(variants)

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)

    const fetchMock = globalThis.fetch as unknown as { mock: { calls: unknown[][] } }
    const requestInit = fetchMock.mock.calls[0][1] as RequestInit
    const upstreamBody = JSON.parse(requestInit.body as string) as {
      messages: { content: string }[]
    }
    const prompt = upstreamBody.messages[0].content
    expect(prompt).not.toContain('spriteTag')
    expect(prompt).not.toContain('Available sprites')
  })

  // ---- Retry + 502 test ----

  it('returns 502 after retries on malformed response', async () => {
    mockRequestyMalformed()
    mockRequestyMalformed()

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  // ---- Empty-string rejection test ----

  it('returns 502 when LLM returns empty strings in variants array', async () => {
    mockRequestySuccess([{ text: '', shape: 'TERSE' }, { text: '', shape: 'TERSE' }, { text: '', shape: 'TERSE' }])
    mockRequestySuccess([{ text: '', shape: 'TERSE' }, { text: '', shape: 'TERSE' }, { text: '', shape: 'TERSE' }])

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(3),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  // ---- Shape rejection test ----

  it('returns 502 when the upstream never declares a shape per variant', async () => {
    mockRequestySuccess([{ text: 'Stretch!' }, { text: 'Move!' }, { text: 'Go!' }])
    mockRequestySuccess([{ text: 'Stretch!' }, { text: 'Move!' }, { text: 'Go!' }])

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(3),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  // ---- Retry-then-succeed test ----

  it('returns 200 when first call is malformed but retry succeeds', async () => {
    const variants = [{ text: 'Stretch!', shape: 'TERSE' }, { text: 'Move it!', shape: 'TERSE' }, { text: 'Time to go!', shape: 'STATEMENT' }]
    mockRequestyMalformed()
    mockRequestySuccess(variants)

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { variants: Array<{ text: string; shape: string; actionUrl?: string }>; generationVersion: number }
    expect(body.variants).toEqual(variants.map((v) => ({ ...v, modes: [] })))
    // The toml value flows through ...env; an edit that breaks the >= 1 contract fails here.
    expect(Number.isInteger(body.generationVersion)).toBe(true)
    expect(body.generationVersion).toBeGreaterThanOrEqual(1)
  })

  // ---- generation version tests ----

  it('echoes the configured generation version on a batch', async () => {
    mockRequestySuccess([{ text: 'Stretch time!', shape: 'TERSE' }])

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: validBody(1),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, { ...testEnv(), UR_GENERATION_VERSION: '7' }, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { generationVersion: number }
    expect(body.generationVersion).toBe(7)
  })

  it('returns 503 on a batch without calling upstream when the generation version is malformed', async () => {
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: validBody(1),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, { ...testEnv(), UR_GENERATION_VERSION: 'abc' }, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(503)
    expect(fetchCallIndex).toBe(0)
  })

  // ---- Upstream error test ----

  it('returns 502 when upstream returns non-200', async () => {
    enqueueResponse(500, 'Internal Server Error')
    enqueueResponse(500, 'Internal Server Error')

    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  // ---- Spend counter increment test ----

  it('increments spend counter after successful call', async () => {
    const variants = [{ text: 'Go stretch!', shape: 'TERSE' }]
    mockRequestySuccess(variants)

    const e = testEnv()
    const req = makeRequest('/v1/generate/batch', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...bearer(TOKEN_A),
      },
      body: validBody(1),
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, e, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)

    const dayKey = dailySpendKey()
    const dailySpend = await e.UR_SPEND.get(dayKey)
    expect(Number(dailySpend)).toBeGreaterThan(0)
  })

  // ---- Health endpoint test ----

  it('GET /v1/health returns only status and generation version', async () => {
    const req = makeRequest('/v1/health')
    const ctx = createExecutionContext()
    const res = await app.fetch(req, { ...testEnv(), UR_GENERATION_VERSION: '7' }, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    expect(await res.json()).toEqual({ status: 'ok', generationVersion: 7 })
  })

  it('GET /v1/health returns 503 when the generation version is malformed', async () => {
    const req = makeRequest('/v1/health')
    const ctx = createExecutionContext()
    const res = await app.fetch(req, { ...testEnv(), UR_GENERATION_VERSION: 'abc' }, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(503)
  })

  it('GET /v1/health answers without reading spend', async () => {
    const get = vi.spyOn(env.UR_SPEND, 'get').mockRejectedValue(new Error('kv down'))
    try {
      const req = makeRequest('/v1/health')
      const ctx = createExecutionContext()
      const res = await app.fetch(req, { ...testEnv(), UR_DAILY_CAP_CENTS: 'lots' }, ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(200)
      expect(get).not.toHaveBeenCalled()
    } finally {
      get.mockRestore()
    }
  })

  // ---- Service status endpoint tests ----

  it('GET /v1/status returns 401 without a bearer token', async () => {
    const req = makeRequest('/v1/status')
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(401)
  })

  it('GET /v1/status reports service-wide spend against caps', async () => {
    const e = testEnv()
    await e.UR_SPEND.put(dailySpendKey(), '0.1')
    const req = makeRequest('/v1/status', { headers: bearer(TOKEN_A) })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, e, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    expect(await res.json()).toEqual({
      spendUsedToday: 0.1,
      spendUsedMonth: 0,
      capDaily: 0.5,
      capMonthly: 5,
      integrity: 'configured',
    })
  })

  it('GET /v1/status needs no Play Integrity token', async () => {
    const req = makeRequest('/v1/status', { headers: bearer(TOKEN_C) })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    expect(fetchCallIndex).toBe(0)
  })

  it('GET /v1/status reports a missing Play Integrity key as unconfigured', async () => {
    const req = makeRequest('/v1/status', { headers: bearer(TOKEN_A) })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, { ...testEnv(), UR_PLAY_INTEGRITY_SA_KEY: undefined }, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { integrity: string }
    expect(body.integrity).toBe('unconfigured')
  })

  it('GET /v1/status returns 503 KV unavailable when spend cannot be read', async () => {
    const get = vi.spyOn(env.UR_SPEND, 'get').mockRejectedValue(new Error('kv down'))
    const error = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      const req = makeRequest('/v1/status', { headers: bearer(TOKEN_A) })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(503)
      expect(await res.json()).toEqual({ error: 'KV unavailable' })
    } finally {
      get.mockRestore()
      error.mockRestore()
    }
  })

  it.each([
    ['UR_DAILY_CAP_CENTS', undefined],
    ['UR_DAILY_CAP_CENTS', 'lots'],
    ['UR_MONTHLY_CAP_CENTS', undefined],
    ['UR_MONTHLY_CAP_CENTS', 'lots'],
  ])('GET /v1/status returns 503 when %s is %s', async (name, value) => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {})
    const get = vi.spyOn(env.UR_SPEND, 'get')
    try {
      const req = makeRequest('/v1/status', { headers: bearer(TOKEN_A) })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, { ...testEnv(), [name]: value }, ctx)
      await waitOnExecutionContext(ctx)
      expect(res.status).toBe(503)
      expect(await res.json()).toEqual({ error: 'Service misconfigured' })
      expect(get).not.toHaveBeenCalled()
    } finally {
      get.mockRestore()
      error.mockRestore()
    }
  })

  // ---- /v1/habit-fields tests ----

  it('returns 401 without Authorization on /v1/habit-fields', async () => {
    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(401)
  })

  it('returns 402 on /v1/habit-fields when daily cap exceeded', async () => {
    const e = testEnv()
    const dayKey = dailySpendKey()
    await e.UR_SPEND.put(dayKey, '999')

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, e, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(402)
    const body = (await res.json()) as { error: string }
    expect(body.error.toLowerCase()).toContain('daily')

    await e.UR_SPEND.delete(dayKey)
  })

  it('returns 402 on /v1/habit-fields when monthly cap exceeded', async () => {
    const e = testEnv()
    const mKey = spendKeys().monthly
    await e.UR_SPEND.put(mKey, '999')

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, e, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(402)
    const body = (await res.json()) as { error: string }
    expect(body.error.toLowerCase()).toContain('monthly')

    await e.UR_SPEND.delete(mKey)
  })

  it('returns 200 with habit fields on success', async () => {
    const ladder = [
      'Just try sitting for one minute.',
      'Sit quietly for 3 minutes.',
      'A 10-minute daily sit.',
      'A focused 20-minute session.',
      'A structured 30-minute sit each morning.',
      'A dedicated meditation session that defines your relationship with stillness.',
    ]
    mockRequestySuccess({ descriptionLadder: ladder })

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { descriptionLadder: string[] }
    expect(body.descriptionLadder).toEqual(ladder)
  })

  it('returns 502 on /v1/habit-fields when response has fewer than 6 levels', async () => {
    const partial = { descriptionLadder: ['l0', 'l1', 'l2', 'l3', 'l4'] }
    mockRequestySuccess(partial)
    mockRequestySuccess(partial)

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  it('returns 502 on /v1/habit-fields when response is persistently malformed', async () => {
    mockRequestyMalformed()
    mockRequestyMalformed()

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  it('returns 502 on /v1/habit-fields when descriptionLadder has fewer than 6 entries', async () => {
    mockRequestySuccess({ descriptionLadder: ['a', 'b', 'c'] })
    mockRequestySuccess({ descriptionLadder: ['a', 'b', 'c'] })

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  it('returns 502 on /v1/habit-fields when descriptionLadder has more than 6 entries', async () => {
    mockRequestySuccess({ descriptionLadder: Array(7).fill('A description.') })
    mockRequestySuccess({ descriptionLadder: Array(7).fill('A description.') })

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  it('returns 502 on /v1/habit-fields when descriptionLadder contains non-string entries', async () => {
    mockRequestySuccess({ descriptionLadder: [1, 2, 3, 4, 5, 6] })
    mockRequestySuccess({ descriptionLadder: [1, 2, 3, 4, 5, 6] })

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  it('returns 400 on /v1/habit-fields with empty title', async () => {
    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: '' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(400)
  })

  it('increments spend counter after successful /v1/habit-fields call', async () => {
    mockRequestySuccess({ descriptionLadder: Array(6).fill('A description.') })

    const e = testEnv()
    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, e, ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)

    const dayKey = dailySpendKey()
    const dailySpend = await e.UR_SPEND.get(dayKey)
    expect(Number(dailySpend)).toBeGreaterThan(0)
  })

  it('attributes /v1/habit-fields spend to the caller\'s counter and the service-wide one', async () => {
    const e = testEnv()
    mockRequestySuccess({ descriptionLadder: Array(6).fill('A description.') })
    expect((await postHabitFields(e, TOKEN_A)).status).toBe(200)

    expect(Number(await e.UR_SPEND.get(dailySpendKey(TOKEN_A)))).toBeGreaterThan(0)
    expect(Number(await e.UR_SPEND.get(dailySpendKey()))).toBeGreaterThan(0)
    expect(await e.UR_SPEND.get(dailySpendKey(TOKEN_B))).toBeNull()
  })

  it('returns 402 on /v1/habit-fields for the user over their own daily cap', async () => {
    const e = testEnv()
    await e.UR_SPEND.put(dailySpendKey(TOKEN_A), '999')

    const res = await postHabitFields(e, TOKEN_A)
    expect(res.status).toBe(402)
    expect(await res.json()).toMatchObject({ capType: spendWire.capTypes.daily, capScope: spendWire.capScopes.user })
  })

  it('returns 502 on /v1/habit-fields when upstream throws on both attempts', async () => {
    enqueueResponse(500, 'Internal Server Error')
    enqueueResponse(500, 'Internal Server Error')

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(502)
  })

  it('returns 200 on /v1/habit-fields when first HTTP call fails but retry succeeds', async () => {
    enqueueResponse(500, 'Internal Server Error')
    mockRequestySuccess({ descriptionLadder: Array(6).fill('A description.') })

    const req = makeRequest('/v1/habit-fields', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...bearer(TOKEN_A) },
      body: { title: 'Meditate' },
    })
    const ctx = createExecutionContext()
    const res = await app.fetch(req, testEnv(), ctx)
    await waitOnExecutionContext(ctx)
    expect(res.status).toBe(200)
    const body = (await res.json()) as { descriptionLadder: string[] }
    expect(body.descriptionLadder).toHaveLength(6)
  })

  // ---- Self-registration ----

  describe('POST /v1/register', () => {
    let warn: ReturnType<typeof vi.spyOn>
    let log: ReturnType<typeof vi.spyOn>
    let error: ReturnType<typeof vi.spyOn>

    beforeEach(() => {
      warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
      log = vi.spyOn(console, 'log').mockImplementation(() => {})
      error = vi.spyOn(console, 'error').mockImplementation(() => {})
    })

    afterEach(() => {
      warn.mockRestore()
      log.mockRestore()
      error.mockRestore()
    })

    it('mints a token for a Play-verified install that then authenticates a generation call', async () => {
      const body = registerBody()
      await mockIntegrityDecode(body)
      const captureMessage = vi.spyOn(Sentry, 'captureMessage')
      let res: Response
      try {
        res = await postRegister(testEnv(), body, 'play-token')
        expect(captureMessage).toHaveBeenCalledWith('registration', {
          level: 'info',
          tags: { component: 'register' },
        })
      } finally {
        captureMessage.mockRestore()
      }
      expect(res.status).toBe(200)
      expect(res.headers.get('Cache-Control')).toBe('no-store, no-cache, must-revalidate')
      const { token, id } = (await res.json()) as { token: string; id: string }
      expect(parseTokenId(token)).toBe(id)

      const stored = JSON.parse((await env.UR_TOKENS.get(tokenKey(id)))!)
      expect(stored).toMatchObject({ label: 'self:Pixel 8', enabled: true })
      expect(stored).not.toHaveProperty('integrityExempt')
      expect(stored).not.toHaveProperty('dailyCapCents')
      expect(stored).not.toHaveProperty('monthlyCapCents')
      expect(JSON.stringify(stored)).not.toContain(token.slice(-64))
      expect(await env.UR_SPEND.get(registrationsKey())).toBe('1')

      const batch = validBody(1)
      await mockIntegrityDecode(batch)
      mockRequestySuccess([{ text: 'Stretch!', shape: 'TERSE' }])
      const req = makeRequest('/v1/generate/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...bearer(token), [integrityWire.header]: 'play-token-2' },
        body: batch,
      })
      const ctx = createExecutionContext()
      const generated = await app.fetch(req, testEnv(), ctx)
      await waitOnExecutionContext(ctx)
      expect(generated.status).toBe(200)
      expect(log).toHaveBeenCalledWith('[integrity] verified', { device: ['MEETS_DEVICE_INTEGRITY'] })
      expect(JSON.stringify(log.mock.calls)).not.toContain(id)
      expect(JSON.stringify(log.mock.calls)).not.toContain('Pixel 8')
      expect(JSON.stringify([log.mock.calls, warn.mock.calls])).not.toContain(token.slice(-64))
    })

    it('sanitises and caps the device label', async () => {
      const body = registerBody(`  Pixel\n​8 ${'x'.repeat(60)}`)
      await mockIntegrityDecode(body)
      const res = await postRegister(testEnv(), body, 'play-token')
      const { id } = (await res.json()) as { id: string }
      const stored = JSON.parse((await env.UR_TOKENS.get(tokenKey(id)))!)
      expect(stored.label).toBe(`self:Pixel 8 ${'x'.repeat(32)}`)
    })

    it('returns 403 missing without calling Google or minting', async () => {
      const before = await tokenCount()
      const res = await postRegister(testEnv(), registerBody())
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'missing' })
      expect(fetchCallIndex).toBe(0)
      expect(await tokenCount()).toBe(before)
    })

    it('returns 403 invalid when Google rejects the token itself', async () => {
      enqueueResponse(200, JSON.stringify({ access_token: 'ya29.test' }))
      enqueueResponse(400, JSON.stringify({ error: { message: 'Integrity token cannot be decoded' } }))
      const res = await postRegister(testEnv(), registerBody(), 'garbage')
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'invalid' })
    })

    it('returns 403 stale for a token issued more than ten minutes ago and mints nothing', async () => {
      const before = await tokenCount()
      const body = registerBody()
      const requestHash = await sha256Hex(JSON.stringify(body))
      await mockIntegrityDecode(body, { requestDetails: { requestHash, timestampMillis: String(Date.now() - 11 * 60 * 1000) } })
      const res = await postRegister(testEnv(), body, 'play-token')
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'stale' })
      expect(await tokenCount()).toBe(before)
    })

    it('returns 403 stale for a token dated in the future and mints nothing', async () => {
      const before = await tokenCount()
      const body = registerBody()
      const requestHash = await sha256Hex(JSON.stringify(body))
      await mockIntegrityDecode(body, { requestDetails: { requestHash, timestampMillis: String(Date.now() + 5 * 60 * 1000) } })
      const res = await postRegister(testEnv(), body, 'play-token')
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'stale' })
      expect(await tokenCount()).toBe(before)
    })

    it.each<[string, Partial<TokenPayload>, string]>([
      ['an unrecognised build', { appIntegrity: { appRecognitionVerdict: 'UNRECOGNIZED_VERSION' } }, 'unrecognized-app'],
      ['an unlicensed install', { accountDetails: { appLicensingVerdict: 'UNLICENSED' } }, 'unlicensed'],
    ])('returns 403 for %s and mints nothing', async (_name, overrides, reason) => {
      const before = await tokenCount()
      const body = registerBody()
      await mockIntegrityDecode(body, overrides)
      const res = await postRegister(testEnv(), body, 'play-token')
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason })
      expect(await tokenCount()).toBe(before)
      expect(await env.UR_SPEND.get(registrationsKey())).toBeNull()
    })

    it('returns 403 hash-mismatch for a token bound to another body', async () => {
      await mockIntegrityDecode(validBody(1))
      const res = await postRegister(testEnv(), registerBody(), 'play-token')
      expect(res.status).toBe(403)
      expect(await res.json()).toEqual({ error: integrityWire.rejectedError, reason: 'hash-mismatch' })
    })

    it.each([[429], [503]])('returns 503 and mints nothing when Google answers %s', async (status) => {
      const before = await tokenCount()
      enqueueResponse(200, JSON.stringify({ access_token: 'ya29.test' }))
      enqueueResponse(status, 'quota or outage')
      const res = await postRegister(testEnv(), registerBody(), 'play-token')
      expect(res.status).toBe(503)
      expect(await res.json()).toEqual({ error: 'Integrity check unavailable' })
      expect(await tokenCount()).toBe(before)
    })

    it('returns 503 without any outbound call when the service-account secret is unset', async () => {
      const res = await postRegister({ ...testEnv(), UR_PLAY_INTEGRITY_SA_KEY: undefined }, registerBody(), 'play-token')
      expect(res.status).toBe(503)
      expect(await res.json()).toEqual({ error: 'Service misconfigured' })
      expect(fetchCallIndex).toBe(0)
    })

    it('returns 429 with its own error once the day\'s registrations are used up, before any decode', async () => {
      await env.UR_SPEND.put(registrationsKey(), '20')
      const res = await postRegister(testEnv(), registerBody(), 'play-token')
      expect(res.status).toBe(429)
      expect(await res.json()).toEqual({ error: registerWire.capError })
      expect(REGISTRATION_CAP_ERROR).toBe(registerWire.capError)
      expect(fetchCallIndex).toBe(0)
    })

    it('counts registrations towards UR_MAX_REGISTRATIONS_PER_DAY', async () => {
      const e = { ...testEnv(), UR_MAX_REGISTRATIONS_PER_DAY: '1' }
      await mockIntegrityDecode(registerBody('first'))
      expect((await postRegister(e, registerBody('first'), 'play-token')).status).toBe(200)
      const res = await postRegister(e, registerBody('second'), 'play-token')
      expect(res.status).toBe(429)
      expect(fetchCallIndex).toBe(2)
    })

    it('concurrent registrations over a stale counter degrade softly instead of failing', async () => {
      const body = registerBody('same')
      const requestHash = await sha256Hex(JSON.stringify(body))
      const payload: TokenPayload = {
        requestDetails: { requestPackageName: 'net.interstellarai.unreminder', requestHash, timestampMillis: String(Date.now()) },
        appIntegrity: { appRecognitionVerdict: 'PLAY_RECOGNIZED', packageName: 'net.interstellarai.unreminder', versionCode: '42' },
        deviceIntegrity: { deviceRecognitionVerdict: ['MEETS_DEVICE_INTEGRITY'] },
        accountDetails: { appLicensingVerdict: 'LICENSED' },
      }
      globalThis.fetch = vi.fn(async (input: RequestInfo | URL) => {
        const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url
        if (url.includes('oauth2') || url.includes('token')) {
          return Response.json({ access_token: 'ya29.test' })
        }
        if (url.includes('decodeIntegrityToken')) {
          return Response.json({ tokenPayloadExternal: payload })
        }
        return new Response('No mock response queued', { status: 500 })
      }) as typeof fetch

      const e = { ...testEnv(), UR_MAX_REGISTRATIONS_PER_DAY: '1' }
      const before = await tokenCount()

      const [a, b] = await Promise.all([
        postRegister(e, body, 'play-token'),
        postRegister(e, body, 'play-token'),
      ])

      for (const res of [a, b]) {
        expect([200, 429]).toContain(res.status)
      }
      const successes = [a, b].filter((res) => res.status === 200).length
      expect(successes).toBeGreaterThanOrEqual(1)
      // Documents the accepted overshoot from the non-atomic read-modify-write (registrations.ts:18-21).
      expect((await tokenCount()) - before).toBe(successes)
    })

    it('fails closed when the registration counter cannot be read', async () => {
      const get = vi.spyOn(env.UR_SPEND, 'get').mockRejectedValue(new Error('kv down'))
      try {
        const res = await postRegister(testEnv(), registerBody(), 'play-token')
        expect(res.status).toBe(503)
        expect(fetchCallIndex).toBe(0)
      } finally {
        get.mockRestore()
      }
    })

    it('fails closed when the token record cannot be stored, still spending the day\'s slot', async () => {
      const put = vi.spyOn(env.UR_TOKENS, 'put').mockRejectedValue(new Error('kv down'))
      try {
        const body = registerBody()
        await mockIntegrityDecode(body)
        const res = await postRegister(testEnv(), body, 'play-token')
        expect(res.status).toBe(503)
        expect(await res.json()).not.toHaveProperty('token')
        expect(await env.UR_SPEND.get(registrationsKey())).toBe('1')
      } finally {
        put.mockRestore()
      }
    })

    it('fails closed and mints nothing when the registration counter cannot be written', async () => {
      const before = await tokenCount()
      const put = vi.spyOn(env.UR_SPEND, 'put').mockRejectedValue(new Error('kv down'))
      try {
        const body = registerBody()
        await mockIntegrityDecode(body)
        const res = await postRegister(testEnv(), body, 'play-token')
        expect(res.status).toBe(503)
        expect(await res.json()).toEqual({ error: 'Registration unavailable' })
      } finally {
        put.mockRestore()
      }
      expect(await tokenCount()).toBe(before)
    })

    it('returns 503 when UR_MAX_REGISTRATIONS_PER_DAY is not a number', async () => {
      const res = await postRegister({ ...testEnv(), UR_MAX_REGISTRATIONS_PER_DAY: 'lots' }, registerBody(), 'play-token')
      expect(res.status).toBe(503)
      expect(await res.json()).toEqual({ error: 'Service misconfigured' })
    })

    it.each<[string, unknown]>([
      ['no deviceLabel', {}],
      ['a non-string deviceLabel', { deviceLabel: 42 }],
      ['a deviceLabel of only whitespace and control characters', { deviceLabel: ' \n\u0000 ' }],
      ['a JSON array', ['Pixel 8']],
    ])('returns 400 for %s without calling Google', async (_name, body) => {
      const res = await postRegister(testEnv(), body, 'play-token')
      expect(res.status).toBe(400)
      expect(fetchCallIndex).toBe(0)
    })

    it('needs no bearer token but sits behind REQUEST_LIMITER', async () => {
      const res = await postRegister({ ...testEnv(), REQUEST_LIMITER: { limit: async () => ({ success: false }) } as RateLimit }, registerBody(), 'play-token')
      expect(res.status).toBe(429)
      expect(await res.json()).toEqual({ error: 'Rate limit exceeded' })
    })

    it('refuses a network past REGISTER_LIMITER before any decode or mint', async () => {
      const before = await tokenCount()
      const res = await postRegister({ ...testEnv(), REGISTER_LIMITER: { limit: async () => ({ success: false }) } as RateLimit }, registerBody(), 'play-token')
      expect(res.status).toBe(429)
      expect(await res.json()).toEqual({ error: 'Rate limit exceeded' })
      expect(fetchCallIndex).toBe(0)
      expect(await tokenCount()).toBe(before)
      expect(await env.UR_SPEND.get(registrationsKey())).toBeNull()
    })
  })

  describe('REQUEST_LIMITER keys', () => {
    /** A limiter that records each key it is asked about and refuses those in [refused]. */
    function recordingLimiter(...refused: string[]) {
      const keys: string[] = []
      const limiter = {
        limit: async ({ key }: { key: string }) => {
          keys.push(key)
          return { success: !refused.includes(key) }
        },
      } as RateLimit
      return { keys, limiter }
    }

    async function postFrom(e: ReturnType<typeof testEnv>, headers: Record<string, string>) {
      const req = new Request('http://localhost/v1/habit-fields', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...headers },
        body: JSON.stringify({ title: 'Meditate' }),
      })
      const ctx = createExecutionContext()
      const res = await app.fetch(req, e, ctx)
      await waitOnExecutionContext(ctx)
      return res
    }

    it('limits an authenticated caller by its network and by its token', async () => {
      const { keys, limiter } = recordingLimiter()
      mockRequestySuccess({ descriptionLadder: Array(6).fill('A description.') })
      const res = await postHabitFields({ ...testEnv(), REQUEST_LIMITER: limiter }, TOKEN_A)
      expect(res.status).toBe(200)
      expect(keys).toEqual([`ip:${CLIENT_IP}`, `token:${parseTokenId(TOKEN_A)}`])
    })

    it('limits registration by network on REGISTER_LIMITER, which no generation route consults', async () => {
      const register = recordingLimiter()
      const body = registerBody()
      await mockIntegrityDecode(body)
      const res = await postRegister({ ...testEnv(), REGISTER_LIMITER: register.limiter }, body, 'play-token')
      expect(res.status).toBe(200)
      expect(register.keys).toEqual([`ip:${CLIENT_IP}`])

      const untouched = recordingLimiter()
      mockRequestySuccess({ descriptionLadder: Array(6).fill('A description.') })
      expect((await postHabitFields({ ...testEnv(), REGISTER_LIMITER: untouched.limiter }, TOKEN_A)).status).toBe(200)
      expect(untouched.keys).toEqual([])
    })

    it('refuses a token past its own limit from any address, before integrity or spend', async () => {
      const { limiter } = recordingLimiter(`token:${parseTokenId(TOKEN_C)}`)
      const res = await postFrom({ ...testEnv(), REQUEST_LIMITER: limiter }, { 'CF-Connecting-IP': '198.51.100.9', ...bearer(TOKEN_C) })
      expect(res.status).toBe(429)
      expect(await res.json()).toEqual({ error: 'Rate limit exceeded' })
      expect(fetchCallIndex).toBe(0)
    })

    it('never consults the token limit for a request that fails auth', async () => {
      const { keys, limiter } = recordingLimiter()
      const res = await postFrom({ ...testEnv(), REQUEST_LIMITER: limiter }, { 'CF-Connecting-IP': CLIENT_IP, ...bearer('ur1_00000000000000ff_' + 'f'.repeat(64)) })
      expect(res.status).toBe(401)
      expect(keys).toEqual([`ip:${CLIENT_IP}`])
    })

    it('shares one bucket across an IPv6 /64', async () => {
      const { keys, limiter } = recordingLimiter('ip:2001:db8:0:1::/64')
      const e = { ...testEnv(), REQUEST_LIMITER: limiter }
      for (const ip of ['2001:db8:0:1::1', '2001:0DB8:0000:0001:ffff:ffff:ffff:ffff']) {
        expect((await postFrom(e, { 'CF-Connecting-IP': ip, ...bearer(TOKEN_A) })).status).toBe(429)
      }
      expect(keys).toEqual(['ip:2001:db8:0:1::/64', 'ip:2001:db8:0:1::/64'])
    })

    it.each([
      ['/v1/habit-fields', () => postFrom(testEnv(), bearer(TOKEN_A))],
      [registerWire.path, async () => {
        const req = new Request(`http://localhost${registerWire.path}`, { method: 'POST', body: JSON.stringify(registerBody()) })
        const ctx = createExecutionContext()
        const res = await app.fetch(req, testEnv(), ctx)
        await waitOnExecutionContext(ctx)
        return res
      }],
    ])('refuses %s without CF-Connecting-IP instead of pooling it with every such caller', async (_path, send) => {
      const res = await send()
      expect(res.status).toBe(400)
      expect(await res.json()).toEqual({ error: 'Missing client address' })
      expect(fetchCallIndex).toBe(0)
    })
  })
})
