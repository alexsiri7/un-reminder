// Lists, mints, revokes and re-caps per-user Worker tokens in the remote UR_TOKENS namespace through wrangler.
//
//   npm run tokens -- list                  every token, minted or self-registered: id, state, createdAt,
//                                           expiry, caps, Play Integrity exemption and label
//   npm run tokens -- mint --label <name>   prints a new token once; only its salted hash is stored
//     --integrity-exempt                     the token skips the Play Integrity gate (debug builds) and
//                                            expires after 90 days
//     --days <n>                             ... or after n days; only with --integrity-exempt
//     --daily-cap-cents <n>                  spend caps for this token instead of UR_USER_*_CAP_CENTS
//     --monthly-cap-cents <n>
//   npm run tokens -- disable <id>          revokes the token whose prefix is ur1_<id>
//   npm run tokens -- enable <id>
//   npm run tokens -- caps <id> [--daily-cap-cents <n>] [--monthly-cap-cents <n>]
//                                           replaces the token's cap overrides with exactly these;
//                                           an omitted cap goes back to the Worker default
//   npm run tokens -- backfill-expiry       gives every exempt token minted without an expiry one: 90 days
//                                           after its creation, but at least 30 days from now
//
// Needs the same Cloudflare credentials as `wrangler deploy` (login or CLOUDFLARE_API_TOKEN).
import { execFileSync } from 'node:child_process'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import {
  EXEMPT_TOKEN_DAYS,
  applyCaps,
  backfilledExpiry,
  createTokenRecord,
  daysAfter,
  describeToken,
  mintToken,
  tokenKey,
} from './tokenRecord.mjs'

const workerDir = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const wranglerBin = resolve(workerDir, 'node_modules/.bin/wrangler')

function kv(args, { capture = false } = {}) {
  return execFileSync(wranglerBin, ['kv', 'key', ...args, '--binding', 'UR_TOKENS', '--remote'], {
    cwd: workerDir,
    encoding: 'utf8',
    stdio: capture ? ['inherit', 'pipe', 'inherit'] : 'inherit',
  })
}

const putRecord = (id, record) => kv(['put', tokenKey(id), JSON.stringify(record)])
const getRecord = (id) => JSON.parse(kv(['get', tokenKey(id), '--text'], { capture: true }))
const listIds = () =>
  JSON.parse(kv(['list', '--prefix', tokenKey('')], { capture: true })).map(({ name }) => name.slice(tokenKey('').length))

function usage() {
  console.error(
    'usage: npm run tokens -- list | mint --label <name> [--integrity-exempt [--days <n>]] [caps] | disable <id> | enable <id> |\n' +
      '  caps <id> [caps] | backfill-expiry\n' +
      '  caps: [--daily-cap-cents <n>] [--monthly-cap-cents <n>]',
  )
  process.exit(2)
}

const CAP_FLAGS = { '--daily-cap-cents': 'dailyCapCents', '--monthly-cap-cents': 'monthlyCapCents' }

/**
 * Cap overrides named in [args], each a positive integer of cents. [otherFlags] maps the command's
 * remaining flags to how many values each takes; anything else is a typo, not a request to clear.
 */
function capsFromArgs(args, otherFlags = {}) {
  const caps = {}
  for (let i = 0; i < args.length; i++) {
    const field = CAP_FLAGS[args[i]]
    if (field === undefined) {
      const valueCount = otherFlags[args[i]]
      if (valueCount === undefined) usage()
      i += valueCount
      continue
    }
    const cents = Number(args[i + 1])
    if (!Number.isInteger(cents) || cents <= 0) usage()
    caps[field] = cents
    i++
  }
  return caps
}

const describeCaps = ({ dailyCapCents, monthlyCapCents }) =>
  `daily ${dailyCapCents ?? 'default'}, monthly ${monthlyCapCents ?? 'default'} (cents; default = UR_USER_*_CAP_CENTS)`

const [command, ...rest] = process.argv.slice(2)
switch (command) {
  case 'list': {
    if (rest.length > 0) usage()
    const ids = listIds()
    console.log(`${ids.length} token(s); caps are daily/monthly cents, default = UR_USER_*_CAP_CENTS`)
    for (const id of ids) console.log(describeToken(id, getRecord(id)))
    break
  }
  case 'mint': {
    const label = rest[rest.indexOf('--label') + 1]
    if (!rest.includes('--label') || !label) usage()
    const integrityExempt = rest.includes('--integrity-exempt')
    const daysIndex = rest.indexOf('--days')
    if (daysIndex !== -1 && !integrityExempt) usage()
    const days = daysIndex === -1 ? EXEMPT_TOKEN_DAYS : Number(rest[daysIndex + 1])
    if (!Number.isInteger(days) || days <= 0) usage()
    const caps = capsFromArgs(rest, { '--label': 1, '--integrity-exempt': 0, '--days': 1 })
    const now = new Date()
    const expiresAt = integrityExempt ? daysAfter(now, days) : undefined
    const { id, token } = mintToken()
    putRecord(id, await createTokenRecord(token, label, now, { integrityExempt, expiresAt, ...caps }))
    const kind = integrityExempt ? `Integrity-exempt token, expiring ${expiresAt.toISOString()},` : 'Token'
    console.log(`\n${kind} for "${label}" (id ${id}), caps ${describeCaps(caps)}.`)
    console.log(`Shown once — it is not stored anywhere:\n\n  ${token}\n`)
    break
  }
  case 'disable':
  case 'enable': {
    const [id] = rest
    if (!id) usage()
    const record = getRecord(id)
    putRecord(id, { ...record, enabled: command === 'enable' })
    console.log(`Token ${id} ("${record.label}") ${command}d.`)
    break
  }
  case 'caps': {
    const [id, ...flags] = rest
    if (!id || id.startsWith('--')) usage()
    const caps = capsFromArgs(flags)
    const record = getRecord(id)
    putRecord(id, applyCaps(record, caps))
    console.log(`Token ${id} ("${record.label}") caps ${describeCaps(caps)}.`)
    break
  }
  case 'backfill-expiry': {
    if (rest.length > 0) usage()
    const now = new Date()
    for (const id of listIds()) {
      const record = getRecord(id)
      const expiresAt = backfilledExpiry(record, now)
      if (expiresAt === null) continue
      putRecord(id, { ...record, expiresAt: expiresAt.toISOString() })
      console.log(`Token ${id} ("${record.label}") now expires ${expiresAt.toISOString()}.`)
    }
    break
  }
  default:
    usage()
}
