import type { Context, MiddlewareHandler } from 'hono'
import type { AppEnv } from '../types'

/**
 * Enforce the Cloudflare rate-limit binding configured in wrangler.toml per client network:
 * an IPv4 address, or an IPv6 /64, since one subscriber is routinely handed a whole /64.
 * Runs before auth, so it sheds traffic without a token lookup. Cloudflare's edge sets
 * CF-Connecting-IP on every request; one without it is refused rather than pooled into a
 * bucket every such caller would share.
 */
export const rateLimitMiddleware: MiddlewareHandler<AppEnv> = async (c, next) => {
  const ip = c.req.header('CF-Connecting-IP')
  if (ip === undefined) {
    return c.json({ error: 'Missing client address' }, 400)
  }
  if (!(await withinLimit(c, `ip:${clientNetwork(ip)}`))) {
    return c.json({ error: 'Rate limit exceeded' }, 429)
  }
  await next()
}

/**
 * The same limit per verified caller token, so a token cannot outrun it by spreading its
 * requests across addresses. Must run after authMiddleware, which publishes the identity.
 */
export const tokenRateLimitMiddleware: MiddlewareHandler<AppEnv> = async (c, next) => {
  if (!(await withinLimit(c, `token:${c.get('tokenIdentity').id}`))) {
    return c.json({ error: 'Rate limit exceeded' }, 429)
  }
  await next()
}

async function withinLimit(c: Context<AppEnv>, key: string): Promise<boolean> {
  const { success } = await c.env.REQUEST_LIMITER.limit({ key })
  return success
}

/** [ip] itself when IPv4, else the /64 prefix of the IPv6 address as four expanded groups. */
export function clientNetwork(ip: string): string {
  if (!ip.includes(':')) return ip
  const [head, tail] = ip.toLowerCase().split('::')
  const groups = (part: string | undefined) => (part ? part.split(':') : [])
  const headGroups = groups(head)
  // An embedded IPv4 tail (::ffff:192.0.2.1) fills two groups.
  const tailGroups = groups(tail).flatMap((g) => (g.includes('.') ? ['0', '0'] : [g]))
  const fill = tail === undefined ? [] : Array<string>(8 - headGroups.length - tailGroups.length).fill('0')
  return [...headGroups, ...fill, ...tailGroups]
    .slice(0, 4)
    .map((g) => g.replace(/^0+(?=.)/, ''))
    .join(':') + '::/64'
}
