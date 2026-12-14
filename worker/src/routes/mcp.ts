import type { Context } from 'hono'
import type { AppEnv } from '../types'
import { readHistory } from '../lib/history'

/**
 * A stateless MCP server over streamable HTTP: every POST carries one JSON-RPC message and gets one
 * JSON response, and no `Mcp-Session-Id` is ever issued, so nothing has to survive between requests.
 */

const PROTOCOL_VERSIONS = ['2025-11-25', '2025-06-18', '2025-03-26']

const TOOL_NAME = 'read_trigger_history'

/** A real calendar day written `YYYY-MM-DD`; `2026-13-01` and `2026-02-30` are not. */
const isDay = (value: unknown): value is string => {
  if (typeof value !== 'string') return false
  const midnight = Date.parse(`${value}T00:00:00Z`)
  return !Number.isNaN(midnight) && new Date(midnight).toISOString().slice(0, 10) === value
}

const TOOL = {
  name: TOOL_NAME,
  description:
    "Reads the un-reminder app's trigger history uploaded under this connector's token: every " +
    'reminder whose local day of firing falls between `from` and `to`, with its habit, outcome and ' +
    'context, plus the habits and time windows as of the latest upload.',
  inputSchema: {
    type: 'object',
    properties: {
      from: { type: 'string', description: 'First day, YYYY-MM-DD, inclusive' },
      to: { type: 'string', description: 'Last day, YYYY-MM-DD, inclusive' },
      habit: { type: 'string', description: "Only this habit's triggers; omit for all" },
    },
    required: ['from', 'to'],
    additionalProperties: false,
  },
}

type JsonRpcRequest = { id?: string | number | null; method?: unknown; params?: Record<string, unknown> }

export async function mcpHandler(c: Context<AppEnv>) {
  const message: unknown = await c.req.json().catch(() => undefined)
  if (message === undefined) {
    return c.json({ jsonrpc: '2.0', id: null, error: { code: -32700, message: 'Parse error' } }, 400)
  }
  // JSON-RPC batches left the protocol in 2025-06-18.
  if (typeof message !== 'object' || message === null || Array.isArray(message)) {
    return c.json({ jsonrpc: '2.0', id: null, error: { code: -32600, message: 'Invalid Request' } }, 400)
  }
  const { id, method, params = {} } = message as JsonRpcRequest
  // Notifications and client responses carry no id and expect no answer.
  if (id === undefined) return c.body(null, 202)

  const result = (value: unknown) => c.json({ jsonrpc: '2.0', id, result: value })
  const error = (code: number, text: string) => c.json({ jsonrpc: '2.0', id, error: { code, message: text } })
  const toolError = (text: string) => result({ isError: true, content: [{ type: 'text', text }] })

  switch (method) {
    case 'initialize': {
      const asked = params.protocolVersion
      return result({
        protocolVersion: typeof asked === 'string' && PROTOCOL_VERSIONS.includes(asked) ? asked : PROTOCOL_VERSIONS[0],
        capabilities: { tools: {} },
        serverInfo: { name: 'un-reminder', version: '1' },
        instructions: "Reads the trigger history the un-reminder app uploaded under this connector's token.",
      })
    }
    case 'ping':
      return result({})
    case 'tools/list':
      return result({ tools: [TOOL] })
    case 'tools/call': {
      if (params.name !== TOOL_NAME) return error(-32602, `Unknown tool: ${String(params.name)}`)
      const { from, to, habit } = (params.arguments ?? {}) as Record<string, unknown>
      if (!isDay(from) || !isDay(to)) {
        return toolError('`from` and `to` must be days written YYYY-MM-DD')
      }
      if (from > to) return toolError('`from` must not be after `to`')
      if (habit !== undefined && typeof habit !== 'string') return toolError('`habit` must be a habit name')
      const history = await readHistory(c.env.UR_HISTORY, c.get('tokenIdentity').id, { from, to, habit })
      return result({ structuredContent: history, content: [{ type: 'text', text: JSON.stringify(history) }] })
    }
    default:
      return error(-32601, `Method not found: ${String(method)}`)
  }
}

/** No SSE stream and no sessions to end, so only POST is served. */
export function mcpMethodNotAllowed(c: Context<AppEnv>) {
  return c.body(null, 405, { Allow: 'POST' })
}
