// Lists, mints, revokes and re-caps per-user Worker tokens in the remote UR_TOKENS namespace through wrangler.
//
//   npm run tokens -- list                  every token, minted or self-registered: id, state, createdAt,
//                                           expiry, record deletion, caps, Play Integrity exemption and label
//   npm run tokens -- mint --label <name>   prints a new token once; only its salted hash is stored
//     --integrity-exempt                     the token skips the Play Integrity gate (debug builds) and
//                                            expires after 90 days
//     --days <n>                             ... or after n days; only with --integrity-exempt
//     --daily-cap-cents <n>                  spend caps for this token instead of UR_USER_*_CAP_CENTS
//     --monthly-cap-cents <n>
//   npm run tokens -- revoke <id>           revokes the token whose prefix is ur1_<id>; its record is deleted
//                                           30 days later (`disable` is an alias)
//     --purge                                deletes the record now instead
//   npm run tokens -- enable <id>           undoes revoke within those 30 days
//   npm run tokens -- caps <id> [--daily-cap-cents <n>] [--monthly-cap-cents <n>]
//                                           replaces the token's cap overrides with exactly these;
//                                           an omitted cap goes back to the Worker default
//   npm run tokens -- backfill-expiry       gives every exempt token minted without an expiry one: 90 days
//                                           after its creation, but at least 30 days from now
//   npm run tokens -- backfill-retention    schedules the deletion of every record revoked or expired before
//                                           records were deleted: 30 days after its expiry, or from now
//
// Every write sets the record's KV expiration to 30 days after it is revoked or expires (see
// retentionDeadline), so KV deletes it with nothing running on a schedule.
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
  kvExpiration,
  mintToken,
  retentionDeadline,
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

const getRecord = (id) => JSON.parse(kv(['get', tokenKey(id), '--text'], { capture: true }))
const deleteRecord = (id) => kv(['delete', tokenKey(id)])

/** Every `token:` key with the deletion KV holds for it, if any. */
function listKeys(prefix = tokenKey('')) {
  return JSON.parse(kv(['list', '--prefix', prefix], { capture: true })).map(({ name, expiration }) => ({
    id: name.slice(tokenKey('').length),
    scheduled: expiration === undefined ? undefined : new Date(expiration * 1000),
  }))
}

const scheduledDeletion = (id) => listKeys(tokenKey(id)).find((key) => key.id === id)?.scheduled

/**
 * Stores [next] in place of [stored] with the KV expiration its retention calls for, or deletes it
 * when that retention is already over. Returns when the record is deleted: a Date, 'now', or null.
 */
function writeRecord(id, stored, next, scheduled) {
  const now = new Date()
  const deadline = retentionDeadline(stored, next, now, scheduled)
  const expiration = kvExpiration(deadline, now)
  if (expiration === 'delete') {
    deleteRecord(id)
    return 'now'
  }
  kv(['put', tokenKey(id), JSON.stringify(next), ...(expiration === null ? [] : ['--expiration', String(expiration)])])
  return deadline
}

const describeDeletion = (deletion) =>
  deletion === null ? 'its record is kept' : deletion === 'now' ? 'its record is deleted now' : `its record is deleted after ${deletion.toISOString()}`

function usage() {
  console.error(
    'usage: npm run tokens -- list | mint --label <name> [--integrity-exempt [--days <n>]] [caps] |\n' +
      '  revoke <id> [--purge] (alias: disable) | enable <id> | caps <id> [caps] | backfill-expiry | backfill-retention\n' +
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
    const keys = listKeys()
    console.log(`${keys.length} token(s); caps are daily/monthly cents, default = UR_USER_*_CAP_CENTS`)
    for (const { id, scheduled } of keys) console.log(describeToken(id, getRecord(id), scheduled))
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
    const record = await createTokenRecord(token, label, now, { integrityExempt, expiresAt, ...caps })
    const deletion = writeRecord(id, record, record, undefined)
    const kind = integrityExempt
      ? `Integrity-exempt token, expiring ${expiresAt.toISOString()} (${describeDeletion(deletion)}),`
      : 'Token'
    console.log(`\n${kind} for "${label}" (id ${id}), caps ${describeCaps(caps)}.`)
    console.log(`Shown once — it is not stored anywhere:\n\n  ${token}\n`)
    break
  }
  case 'revoke':
  case 'disable': {
    const [id, ...flags] = rest
    if (!id || id.startsWith('--')) usage()
    const purge = flags.length === 1 && flags[0] === '--purge'
    if (flags.length > 0 && !purge) usage()
    const record = getRecord(id)
    if (purge) {
      deleteRecord(id)
      console.log(`Token ${id} ("${record.label}") purged: its record is deleted.`)
      break
    }
    const deletion = writeRecord(id, record, { ...record, enabled: false }, scheduledDeletion(id))
    console.log(`Token ${id} ("${record.label}") revoked; ${describeDeletion(deletion)}.`)
    break
  }
  case 'enable': {
    const [id] = rest
    if (!id) usage()
    const record = getRecord(id)
    const deletion = writeRecord(id, record, { ...record, enabled: true }, scheduledDeletion(id))
    console.log(`Token ${id} ("${record.label}") enabled; ${describeDeletion(deletion)}.`)
    break
  }
  case 'caps': {
    const [id, ...flags] = rest
    if (!id || id.startsWith('--')) usage()
    const caps = capsFromArgs(flags)
    const record = getRecord(id)
    const deletion = writeRecord(id, record, applyCaps(record, caps), scheduledDeletion(id))
    console.log(`Token ${id} ("${record.label}") caps ${describeCaps(caps)}; ${describeDeletion(deletion)}.`)
    break
  }
  case 'backfill-expiry': {
    if (rest.length > 0) usage()
    const now = new Date()
    for (const { id, scheduled } of listKeys()) {
      const record = getRecord(id)
      const expiresAt = backfilledExpiry(record, now)
      if (expiresAt === null) continue
      const deletion = writeRecord(id, record, { ...record, expiresAt: expiresAt.toISOString() }, scheduled)
      console.log(`Token ${id} ("${record.label}") now expires ${expiresAt.toISOString()}; ${describeDeletion(deletion)}.`)
    }
    break
  }
  case 'backfill-retention': {
    if (rest.length > 0) usage()
    const now = new Date()
    for (const { id, scheduled } of listKeys()) {
      const record = getRecord(id)
      const expiration = kvExpiration(retentionDeadline(record, record, now, scheduled), now)
      if (expiration === null || expiration === scheduled?.getTime() / 1000) continue
      const deletion = writeRecord(id, record, record, scheduled)
      console.log(`Token ${id} ("${record.label}"): ${describeDeletion(deletion)}.`)
    }
    break
  }
  default:
    usage()
}
