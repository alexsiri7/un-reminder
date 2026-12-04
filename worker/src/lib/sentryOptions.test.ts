import { describe, it, expect } from 'vitest'
import { sentryOptions } from './sentryOptions'

describe('sentryOptions', () => {
  const opts = sentryOptions({ SENTRY_DSN: 'https://k@o.ingest.sentry.io/1' })
  const dc = opts.dataCollection!

  it('passes the DSN through, empty when unset', () => {
    expect(opts.dsn).toBe('https://k@o.ingest.sentry.io/1')
    expect(sentryOptions({}).dsn).toBe('')
  })

  it('never collects bodies, cookies, user info or GenAI payloads', () => {
    expect(dc.userInfo).toBe(false)
    expect(dc.cookies).toBe(false)
    expect(dc.httpBodies).toEqual([])
    expect(dc.genAI).toEqual({ inputs: false, outputs: false })
  })

  it('denies auth, integrity and client-IP headers', () => {
    const deny = (dc.httpHeaders as { request: { deny: string[] } }).request.deny
    for (const header of ['authorization', 'x-integrity-token', 'cf-connecting-ip', 'cookie']) {
      expect(deny.some((k) => header.includes(k))).toBe(true)
    }
  })
})
