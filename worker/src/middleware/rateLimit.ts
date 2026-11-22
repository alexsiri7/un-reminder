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

/**
 * [ip] itself when IPv4, else the /64 prefix of the IPv6 address as four expanded groups.
 * An IPv4-mapped address (::ffff:a.b.c.d) is an IPv4 client and keys as that IPv4 address,
 * since its /64 is the same for every mapped address.
 */
export function clientNetwork(ip: string): string {
  if (!ip.includes(':')) return ip
  const groups = ipv6Groups(ip)
  if (groups.slice(0, 5).every((g) => g === 0) && groups[5] === 0xffff) {
    return [groups[6] >> 8, groups[6] & 0xff, groups[7] >> 8, groups[7] & 0xff].join('.')
  }
  return groups.slice(0, 4).map((g) => g.toString(16)).join(':') + '::/64'
}

/** The eight 16-bit groups of an IPv6 address, with `::` expanded and an IPv4 tail split in two. */
function ipv6Groups(ip: string): number[] {
  const [head, tail] = ip.split('::')
  const parse = (part: string | undefined) =>
    (part ? part.split(':') : []).flatMap((g) => {
      if (!g.includes('.')) return [parseInt(g, 16)]
      const [a, b, c, d] = g.split('.').map(Number)
      return [(a << 8) | b, (c << 8) | d]
    })
  const headGroups = parse(head)
  const tailGroups = parse(tail)
  const fill = tail === undefined ? [] : Array<number>(8 - headGroups.length - tailGroups.length).fill(0)
  return [...headGroups, ...fill, ...tailGroups]
}
