import { describe, it, expect, vi } from 'vitest'
import * as Sentry from '@sentry/cloudflare'
import { getSpend, addSpend, recordSpend, chargeUsage, spendKeys } from './spend'
import { COST_PER_INPUT_TOKEN, COST_PER_OUTPUT_TOKEN } from './requesty'

const ID = '0123456789abcdef'
const OTHER_ID = 'fedcba9876543210'

function mockKV(store: Map<string, string> = new Map()): KVNamespace {
  return {
    get: vi.fn((key: string) => Promise.resolve(store.get(key) ?? null)),
    put: vi.fn((key: string, value: string) => {
      store.set(key, value)
      return Promise.resolve()
    }),
    delete: vi.fn(),
    list: vi.fn(),
    getWithMetadata: vi.fn(),
  } as unknown as KVNamespace
}

describe('getSpend', () => {
  it('returns zeros when KV is empty', async () => {
    const kv = mockKV()
    expect(await getSpend(kv)).toEqual({ daily: 0, monthly: 0 })
  })

  it('returns parsed values when KV has data', async () => {
    // Pins the literal `day:`/`month:` key format that operators list by prefix (worker/README.md).
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-09-15T12:00:00Z'))
    try {
      const store = new Map([
        ['day:2026-09-15', '0.123456'],
        ['month:2026-09', '1.234567'],
      ])
      const kv = mockKV(store)
      const result = await getSpend(kv)
      expect(result.daily).toBeCloseTo(0.123456, 5)
      expect(result.monthly).toBeCloseTo(1.234567, 5)
    } finally {
      vi.useRealTimers()
    }
  })

  it('reads one token\'s counters, not the Worker-wide ones', async () => {
    const user = spendKeys(ID)
    const global = spendKeys()
    const kv = mockKV(new Map([
      [user.daily, '0.1'],
      [user.monthly, '0.2'],
      [global.daily, '5'],
      [global.monthly, '6'],
    ]))
    expect(await getSpend(kv, ID)).toEqual({ daily: 0.1, monthly: 0.2 })
    expect(await getSpend(kv)).toEqual({ daily: 5, monthly: 6 })
  })
})

describe('addSpend', () => {
  it('accumulates spend correctly across sequential calls', async () => {
    const store = new Map<string, string>()
    const kv = mockKV(store)
    await addSpend(kv, 0.05, ID)
    await addSpend(kv, 0.10, ID)
    const { daily } = await getSpend(kv)
    expect(daily).toBeCloseTo(0.15, 5)
  })

  it('writes both daily and monthly keys', async () => {
    const store = new Map<string, string>()
    const kv = mockKV(store)
    await addSpend(kv, 0.01, ID)
    const user = spendKeys(ID)
    const global = spendKeys()
    expect([...store.keys()].sort()).toEqual([user.daily, user.monthly, global.daily, global.monthly].sort())
  })

  it('counts each token apart while the Worker-wide counter sums them', async () => {
    const kv = mockKV()
    await addSpend(kv, 0.05, ID)
    await addSpend(kv, 0.10, OTHER_ID)
    expect((await getSpend(kv, ID)).daily).toBeCloseTo(0.05, 5)
    expect((await getSpend(kv, OTHER_ID)).daily).toBeCloseTo(0.10, 5)
    expect((await getSpend(kv)).daily).toBeCloseTo(0.15, 5)
  })

  it.each([NaN, Infinity])('leaves every counter reading non-finite after a %s amount', async (dollars) => {
    const kv = mockKV()
    await addSpend(kv, 0.05, ID)
    await addSpend(kv, dollars, ID)
    for (const spend of [await getSpend(kv, ID), await getSpend(kv)]) {
      expect(Number.isFinite(spend.daily)).toBe(false)
      expect(Number.isFinite(spend.monthly)).toBe(false)
    }
  })

  // NOTE: KV lacks atomic CAS — concurrent calls can under-count spend.
  // This is intentional (soft cap per PRD). Test documents the known behavior:
  it('KNOWN LIMITATION: concurrent writes may under-count spend', async () => {
    const kv = mockKV()
    await Promise.all([addSpend(kv, 0.10, ID), addSpend(kv, 0.10, ID)])
    const { daily } = await getSpend(kv)
    // In real CF KV, result is likely 0.10 not 0.20 due to race.
    // In mock (synchronous Map), either value is acceptable.
    expect(daily).toBeGreaterThan(0)
  })
})

describe('recordSpend', () => {
  it('reports a failed write to Sentry instead of rejecting', async () => {
    const sentryCapture = vi.spyOn(Sentry, 'captureException').mockReturnValue({} as ReturnType<typeof Sentry.captureException>)
    vi.spyOn(console, 'error').mockImplementation(() => {})
    const kv = mockKV()
    vi.mocked(kv.put).mockRejectedValue(new Error('KV write failed'))
    try {
      await expect(recordSpend(kv, 0.05, ID, 'generate-batch')).resolves.toBeUndefined()
      expect(sentryCapture).toHaveBeenCalledWith(
        expect.objectContaining({ message: 'KV write failed' }),
        expect.objectContaining({ tags: { component: 'generate-batch', failure: 'add-spend' } }),
      )
    } finally {
      vi.restoreAllMocks()
    }
  })
})

describe('chargeUsage', () => {
  it('prices usage at the Requesty per-token rates before recording it', async () => {
    // Asymmetric counts so a swapped COST_PER_INPUT_TOKEN/COST_PER_OUTPUT_TOKEN assignment fails this test.
    const kv = mockKV()
    await chargeUsage(kv, { inputTokens: 100, outputTokens: 1 }, ID, 'habit-fields')
    const { daily } = await getSpend(kv, ID)
    expect(daily).toBeCloseTo(COST_PER_INPUT_TOKEN * 100 + COST_PER_OUTPUT_TOKEN * 1, 6)
  })

  it.each(['generate-batch', 'habit-fields'] as const)(
    'reports an addSpend rejection to Sentry tagged with component %s',
    async (component) => {
      const sentryCapture = vi.spyOn(Sentry, 'captureException').mockReturnValue({} as ReturnType<typeof Sentry.captureException>)
      vi.spyOn(console, 'error').mockImplementation(() => {})
      const kv = mockKV()
      vi.mocked(kv.put).mockRejectedValue(new Error('KV write failed'))
      try {
        await expect(
          chargeUsage(kv, { inputTokens: 10, outputTokens: 10 }, ID, component),
        ).resolves.toBeUndefined()
        expect(sentryCapture).toHaveBeenCalledWith(
          expect.objectContaining({ message: 'KV write failed' }),
          expect.objectContaining({ tags: { component, failure: 'add-spend' } }),
        )
      } finally {
        vi.restoreAllMocks()
      }
    },
  )
})
