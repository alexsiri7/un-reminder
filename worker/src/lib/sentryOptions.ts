import type { CloudflareOptions } from '@sentry/cloudflare'
import type { Env } from '../types'

// Substrings of header / query-param names that must never reach Sentry. The first five are
// Sentry's own v10 denylist; the rest cover the bearer token, Play Integrity token and the
// client IP Cloudflare forwards.
const SENSITIVE_KEYS = ['forwarded', '-ip', 'remote-', 'via', '-user', 'authorization', 'cookie', 'integrity', 'token']

// @sentry/cloudflare v11 collects request/response bodies, cookies, unscrubbed headers and the
// client IP unless `dataCollection` is set. Request bodies here carry users' habit text, so pin
// the restrictive v10 baseline explicitly.
export function sentryOptions(env: Pick<Env, 'SENTRY_DSN'>): CloudflareOptions {
  return {
    dsn: env.SENTRY_DSN ?? '',
    dataCollection: {
      userInfo: false,
      cookies: false,
      httpHeaders: {
        request: { deny: SENSITIVE_KEYS },
        response: { deny: SENSITIVE_KEYS },
      },
      httpBodies: [],
      urlQueryParams: { deny: SENSITIVE_KEYS },
      genAI: { inputs: false, outputs: false },
      databaseQueryData: false,
      queues: false,
      graphQL: { document: false, variables: false },
    },
  }
}
