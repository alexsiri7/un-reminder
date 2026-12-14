import { withSentry } from '@sentry/cloudflare'
import { Hono } from 'hono'
import type { Env } from './types'
import { authMiddleware } from './middleware/auth'
import { integrityMiddleware } from './middleware/integrity'
import { rateLimitMiddleware, registerRateLimitMiddleware, tokenRateLimitMiddleware } from './middleware/rateLimit'
import { spendGate } from './middleware/spendGate'
import { healthHandler } from './routes/health'
import { generateBatchHandler } from './routes/generateBatch'
import { habitFieldsHandler } from './routes/habitFields'
import { registerHandler } from './routes/register'
import { historyUploadHandler } from './routes/history'
import { mcpHandler, mcpMethodNotAllowed } from './routes/mcp'
import { sentryOptions } from './lib/sentryOptions'

const app = new Hono<{ Bindings: Env }>()

// Public — no auth
app.get('/v1/health', healthHandler)

// The auth bootstrap — no bearer token; the route runs its own integrity check (routes/register.ts)
// behind the network rate-limit, then the tighter register limit
app.use('/v1/register', rateLimitMiddleware, registerRateLimitMiddleware)
app.post('/v1/register', registerHandler)

// Shared protection for all AI generation routes — applied in order: network rate-limit → auth → token rate-limit → integrity → spend gate
for (const path of ['/v1/generate/*', '/v1/habit-fields']) {
  app.use(path, rateLimitMiddleware, authMiddleware, tokenRateLimitMiddleware, integrityMiddleware, spendGate)
}

app.post('/v1/generate/batch', generateBatchHandler)
app.post('/v1/habit-fields', habitFieldsHandler)

// Trigger history: the app uploads it, a Claude session reads it back over MCP. Neither spends on
// an LLM nor can a Claude session attest with Play Integrity, so no integrity check or spend gate.
for (const path of ['/v1/history', '/mcp']) {
  app.use(path, rateLimitMiddleware, authMiddleware, tokenRateLimitMiddleware)
}

app.post('/v1/history', historyUploadHandler)
app.post('/mcp', mcpHandler)
app.on(['GET', 'DELETE'], '/mcp', mcpMethodNotAllowed)

export default withSentry(
  (env: Env) => {
    if (!env.SENTRY_DSN) console.warn('[un-reminder-worker] SENTRY_DSN not set — errors will not be reported to Sentry')
    return sentryOptions(env)
  },
  { fetch: app.fetch }
)
