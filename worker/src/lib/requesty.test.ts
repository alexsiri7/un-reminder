import { describe, it, expect, vi, afterEach } from 'vitest'
import * as Sentry from '@sentry/cloudflare'
import { callRequesty, callRequestyWithSchemaRetry } from './requesty'

const originalFetch = globalThis.fetch
const originalSetTimeout = globalThis.setTimeout

afterEach(() => {
  globalThis.fetch = originalFetch
  globalThis.setTimeout = originalSetTimeout
})

function mockFetchResponses(
  ...responses: Array<{ status: number; body: unknown; headers?: Record<string, string> }>
) {
  let i = 0
  globalThis.fetch = vi.fn(async () => {
    const r = responses[i++]
    if (!r) return new Response('No mock response queued', { status: 500 })
    return new Response(JSON.stringify(r.body), {
      status: r.status,
      headers: r.headers ?? { 'Content-Type': 'application/json' },
    })
  }) as typeof fetch
}

describe('callRequesty', () => {
  it('returns parsed text and token counts on success', async () => {
    mockFetchResponses({
      status: 200,
      body: {
        choices: [{ message: { content: 'hello world' }, finish_reason: 'stop' }],
        usage: { prompt_tokens: 10, completion_tokens: 5 },
      },
    })

    const result = await callRequesty('key', 'model', 'prompt')
    expect(result.text).toBe('hello world')
    expect(result.inputTokens).toBe(10)
    expect(result.outputTokens).toBe(5)
    expect(result.finishReason).toBe('stop')
  })

  it('returns undefined finishReason when finish_reason is absent', async () => {
    mockFetchResponses({
      status: 200,
      body: {
        choices: [{ message: { content: 'hi' } }],
        usage: { prompt_tokens: 1, completion_tokens: 1 },
      },
    })

    const result = await callRequesty('key', 'model', 'prompt')
    expect(result.finishReason).toBeUndefined()
  })

  it('throws on non-200 response', async () => {
    mockFetchResponses({ status: 500, body: 'Internal Server Error' })

    await expect(callRequesty('key', 'model', 'prompt')).rejects.toThrow('Requesty 500')
  })

  it('forwards custom temperature to the request body', async () => {
    let sentBody: { temperature: number } | undefined
    globalThis.fetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      sentBody = JSON.parse(init?.body as string)
      return new Response(
        JSON.stringify({
          choices: [{ message: { content: 'hi' } }],
          usage: { prompt_tokens: 1, completion_tokens: 1 },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    await callRequesty('key', 'model', 'prompt', 200, 0.9)
    expect(sentBody?.temperature).toBe(0.9)
  })

  it('bounds thinking with reasoning_effort low on every request', async () => {
    let sentBody: { reasoning_effort: string } | undefined
    globalThis.fetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      sentBody = JSON.parse(init?.body as string)
      return new Response(
        JSON.stringify({
          choices: [{ message: { content: 'hi' } }],
          usage: { prompt_tokens: 1, completion_tokens: 1 },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    await callRequesty('key', 'model', 'prompt')
    expect(sentBody?.reasoning_effort).toBe('low')
  })

  it('defaults tokens to 0 when usage is missing', async () => {
    mockFetchResponses({
      status: 200,
      body: { choices: [{ message: { content: 'hi' } }] },
    })

    const result = await callRequesty('key', 'model', 'prompt')
    expect(result.inputTokens).toBe(0)
    expect(result.outputTokens).toBe(0)
  })
})

describe('callRequestyWithSchemaRetry', () => {
  it('returns validated data on first attempt when valid', async () => {
    mockFetchResponses({
      status: 200,
      body: {
        choices: [{ message: { content: '{"ok":true}' } }],
        usage: { prompt_tokens: 10, completion_tokens: 5 },
      },
    })

    const result = await callRequestyWithSchemaRetry(
      'key', 'model', 'prompt', 'strict',
      (p) => (p as { ok: boolean }).ok ? p : null,
    )
    expect(result).not.toBeNull()
    expect(result!.data).toEqual({ ok: true })
    expect(result!.inputTokens).toBe(10)
    expect(result!.outputTokens).toBe(5)
    expect(globalThis.fetch).toHaveBeenCalledTimes(1)
  })

  it('accumulates tokens across retry when first attempt has malformed JSON', async () => {
    mockFetchResponses(
      {
        status: 200,
        body: {
          choices: [{ message: { content: 'not json {' } }],
          usage: { prompt_tokens: 10, completion_tokens: 5 },
        },
      },
      {
        status: 200,
        body: {
          choices: [{ message: { content: '{"ok":true}' } }],
          usage: { prompt_tokens: 12, completion_tokens: 8 },
        },
      },
    )

    const result = await callRequestyWithSchemaRetry(
      'key', 'model', 'prompt', 'strict',
      (p) => (p as { ok: boolean }).ok ? p : null,
    )
    expect(result).not.toBeNull()
    expect(result!.inputTokens).toBe(22) // 10 + 12
    expect(result!.outputTokens).toBe(13) // 5 + 8
  })

  it('uses stricterPrompt on retry attempt', async () => {
    const prompts: string[] = []
    globalThis.fetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      const body = JSON.parse(init?.body as string)
      prompts.push(body.messages[0].content)
      return new Response(
        JSON.stringify({
          choices: [{ message: { content: 'not valid json' } }],
          usage: { prompt_tokens: 1, completion_tokens: 1 },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    await callRequestyWithSchemaRetry('key', 'model', 'normal', 'strict', () => null)
    expect(prompts).toEqual(['normal', 'strict'])
  })

  it('returns null when validate rejects valid JSON on both attempts', async () => {
    mockFetchResponses(
      {
        status: 200,
        body: {
          choices: [{ message: { content: '{"x":1}' } }],
          usage: { prompt_tokens: 1, completion_tokens: 1 },
        },
      },
      {
        status: 200,
        body: {
          choices: [{ message: { content: '{"x":2}' } }],
          usage: { prompt_tokens: 1, completion_tokens: 1 },
        },
      },
    )

    const result = await callRequestyWithSchemaRetry(
      'key', 'model', 'prompt', 'strict',
      () => null, // always rejects
    )
    expect(result).toBeNull()
    expect(globalThis.fetch).toHaveBeenCalledTimes(2)
  })

  it('returns null on HTTP error after retrying both attempts', async () => {
    // Mock setTimeout to skip the real 1 s delay
    globalThis.setTimeout = ((fn: () => void) => originalSetTimeout(fn, 0)) as typeof setTimeout
    const sentryCapture = vi.spyOn(Sentry, 'captureException').mockReturnValue({} as ReturnType<typeof Sentry.captureException>)

    mockFetchResponses(
      { status: 500, body: 'Internal Server Error' },
      { status: 500, body: 'Internal Server Error' },
    )

    const result = await callRequestyWithSchemaRetry(
      'key', 'model', 'prompt', 'strict',
      (p) => p,
    )
    expect(result).toBeNull()
    expect(globalThis.fetch).toHaveBeenCalledTimes(2)
    // Sentry must only fire on the final failure, not the first attempt
    expect(sentryCapture).toHaveBeenCalledTimes(1)
    sentryCapture.mockRestore()
  })

  it('adds a delay before retry when first attempt fails with HTTP error', async () => {
    const delays: number[] = []
    globalThis.setTimeout = ((fn: () => void, ms: number) => { delays.push(ms); return originalSetTimeout(fn, 0) }) as typeof setTimeout

    mockFetchResponses(
      { status: 502, body: 'Bad Gateway' },
      {
        status: 200,
        body: {
          choices: [{ message: { content: '{"ok":true}' } }],
          usage: { prompt_tokens: 5, completion_tokens: 3 },
        },
      },
    )

    const result = await callRequestyWithSchemaRetry(
      'key', 'model', 'prompt', 'strict',
      (p) => (p as { ok: boolean }).ok ? p : null,
    )

    expect(result).not.toBeNull()
    expect(result!.data).toEqual({ ok: true })
    // Exactly one delay must have been scheduled for HTTP error retry
    expect(delays).toEqual([1000])
  })

  it('uses original prompt (not stricterPrompt) on HTTP error retry', async () => {
    globalThis.setTimeout = ((fn: () => void) => originalSetTimeout(fn, 0)) as typeof setTimeout
    const prompts: string[] = []
    globalThis.fetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      const body = JSON.parse(init?.body as string)
      prompts.push(body.messages[0].content)
      if (prompts.length === 1) {
        return new Response(JSON.stringify('Bad Gateway'), { status: 502 })
      }
      return new Response(
        JSON.stringify({
          choices: [{ message: { content: '{"ok":true}' } }],
          usage: { prompt_tokens: 1, completion_tokens: 1 },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    await callRequestyWithSchemaRetry(
      'key', 'model', 'normal', 'strict',
      (p) => (p as { ok: boolean }).ok ? p : null,
    )

    // HTTP error retry should use 'normal' prompt, not 'strict'
    expect(prompts).toEqual(['normal', 'normal'])
  })

  it('uses stricterPrompt on retry when attempt 1 had malformed JSON and attempt 2 has HTTP error', async () => {
    globalThis.setTimeout = ((fn: () => void) => originalSetTimeout(fn, 0)) as typeof setTimeout
    const prompts: string[] = []
    globalThis.fetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      const body = JSON.parse(init?.body as string)
      prompts.push(body.messages[0].content)
      if (prompts.length === 1) {
        // Attempt 1: 200 but unparseable JSON
        return new Response(
          JSON.stringify({ choices: [{ message: { content: 'not valid json {' } }], usage: { prompt_tokens: 1, completion_tokens: 1 } }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      // Attempt 2 (retry): HTTP error
      return new Response('Bad Gateway', { status: 502 })
    }) as typeof fetch

    const sentryCapture = vi.spyOn(Sentry, 'captureException').mockReturnValue({} as ReturnType<typeof Sentry.captureException>)

    const result = await callRequestyWithSchemaRetry(
      'key', 'model', 'normal', 'strict',
      (p) => (p as { ok: boolean }).ok ? p : null,
    )

    // JSON error on attempt 1 → stricterPrompt used on retry, even though retry fails with HTTP error
    expect(prompts).toEqual(['normal', 'strict'])
    expect(result).toBeNull()
    expect(sentryCapture).toHaveBeenCalledTimes(1)
    sentryCapture.mockRestore()
  })

  it('accumulates tokens when first attempt has valid JSON but fails validation then retry succeeds', async () => {
    mockFetchResponses(
      {
        status: 200,
        body: {
          choices: [{ message: { content: '{"wrong":"shape"}' } }],
          usage: { prompt_tokens: 15, completion_tokens: 10 },
        },
      },
      {
        status: 200,
        body: {
          choices: [{ message: { content: '{"right":"shape"}' } }],
          usage: { prompt_tokens: 15, completion_tokens: 10 },
        },
      },
    )

    const result = await callRequestyWithSchemaRetry(
      'key', 'model', 'prompt', 'strict',
      (p) => (p as { right?: string }).right ? p : null,
    )
    expect(result).not.toBeNull()
    expect(result!.data).toEqual({ right: 'shape' })
    expect(result!.inputTokens).toBe(30) // 15 + 15
    expect(result!.outputTokens).toBe(20) // 10 + 10
  })

  it('retries with stricterPrompt when first attempt returns empty text', async () => {
    const prompts: string[] = []
    globalThis.fetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      const body = JSON.parse(init?.body as string)
      prompts.push(body.messages[0].content)
      if (prompts.length === 1) {
        // First attempt: empty content
        return new Response(
          JSON.stringify({ choices: [{ message: { content: '' } }], usage: { prompt_tokens: 5, completion_tokens: 0 } }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      // Retry: valid JSON
      return new Response(
        JSON.stringify({
          choices: [{ message: { content: '{"ok":true}' } }],
          usage: { prompt_tokens: 5, completion_tokens: 3 },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    const result = await callRequestyWithSchemaRetry(
      'key', 'model', 'normal', 'strict',
      (p) => (p as { ok: boolean }).ok ? p : null,
    )
    expect(result).not.toBeNull()
    expect(result!.data).toEqual({ ok: true })
    // Must use stricterPrompt on retry (empty text is a JSON/schema failure, not HTTP)
    expect(prompts).toEqual(['normal', 'strict'])
  })

  it('returns null and reports warning (not exception) when both attempts return empty text', async () => {
    const sentryCapture = vi.spyOn(Sentry, 'captureException').mockReturnValue({} as ReturnType<typeof Sentry.captureException>)
    const sentryMessage = vi.spyOn(Sentry, 'captureMessage').mockReturnValue({} as ReturnType<typeof Sentry.captureMessage>)

    mockFetchResponses(
      {
        status: 200,
        body: { choices: [{ message: { content: '' }, finish_reason: 'length' }], usage: { prompt_tokens: 5, completion_tokens: 0 } },
      },
      {
        status: 200,
        body: { choices: [{ message: { content: '' }, finish_reason: 'length' }], usage: { prompt_tokens: 5, completion_tokens: 0 } },
      },
    )

    const result = await callRequestyWithSchemaRetry('key', 'model', 'prompt', 'strict', () => null)
    expect(result).toBeNull()
    // Should NOT throw SyntaxError or call captureException
    expect(sentryCapture).not.toHaveBeenCalled()
    // Should report as a warning message on final retry, with finishReason in context
    expect(sentryMessage).toHaveBeenCalledWith(
      'Requesty returned empty response text',
      expect.objectContaining({
        level: 'warning',
        contexts: expect.objectContaining({
          requesty: expect.objectContaining({ isRetry: true, finishReason: 'length' }),
        }),
      }),
    )
    sentryCapture.mockRestore()
    sentryMessage.mockRestore()
  })

  it.each([
    ['malformed JSON', 'Drink water at Jane\'s flat on Elm Street {', () => null],
    ['schema-invalid JSON', '{"message":"Drink water at Jane\'s flat on Elm Street"}', () => null],
  ])('never sends the reply text to logs or Sentry on %s', async (_case, reply, validate) => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const sentryCapture = vi.spyOn(Sentry, 'captureException').mockReturnValue({} as ReturnType<typeof Sentry.captureException>)
    const sentryMessage = vi.spyOn(Sentry, 'captureMessage').mockReturnValue({} as ReturnType<typeof Sentry.captureMessage>)
    const response = {
      status: 200,
      body: { choices: [{ message: { content: reply }, finish_reason: 'stop' }], usage: { prompt_tokens: 5, completion_tokens: 5 } },
    }
    mockFetchResponses(response, response)

    const result = await callRequestyWithSchemaRetry('key', 'model', 'prompt', 'strict', validate)

    expect(result).toBeNull()
    expect(sentryCapture.mock.calls.length + sentryMessage.mock.calls.length).toBe(1)
    const reported = JSON.stringify([warn.mock.calls, sentryMessage.mock.calls, sentryCapture.mock.calls], (_k, v) =>
      v instanceof Error ? { message: v.message, stack: v.stack } : v)
    expect(reported).not.toMatch(/Drink|Jane|Elm/)
    warn.mockRestore()
    sentryCapture.mockRestore()
    sentryMessage.mockRestore()
  })
})
