/**
 * Each token's uploaded trigger history, in the UR_HISTORY namespace:
 *
 * - `<tokenId>:triggers:<YYYY-MM>` → `{ "<trigger id>": <trigger as uploaded> }`, one bucket per
 *   UTC month of the trigger's `scheduledAt`. That instant never changes for a trigger, while the
 *   app writes timestamps in the device's current zone, so bucketing by the instant rather than the
 *   uploaded string keeps a re-sent trigger in the same bucket, where its id overwrites it.
 * - `<tokenId>:latest` → `{ habits, windows }` of the most recent upload.
 *
 * Every `tokenId` here must be the verified caller's (`tokenIdentity.id`), never one taken from a
 * request: the key prefix is the only thing keeping one token's history from another.
 */

export interface UploadedTrigger {
  id: number
  scheduledAt: string
  firedAt?: string | null
  habit?: string | null
  [field: string]: unknown
}

export interface History {
  triggers: UploadedTrigger[]
  habits: unknown[]
  windows: unknown[]
}

export interface HistoryQuery {
  /** First and last local calendar day, `YYYY-MM-DD`, inclusive. */
  from: string
  to: string
  habit?: string
}

type Bucket = Record<string, UploadedTrigger>
type Latest = Pick<History, 'habits' | 'windows'>

const isInstant = (value: unknown) => typeof value === 'string' && !Number.isNaN(Date.parse(value))

/** The upload body, or null when any part of it is malformed — in which case nothing is stored. */
export function parseUpload(body: unknown): History | null {
  if (typeof body !== 'object' || body === null) return null
  const { triggers, habits, windows } = body as Record<string, unknown>
  if (!Array.isArray(triggers) || !Array.isArray(habits) || !Array.isArray(windows)) return null
  for (const trigger of triggers) {
    if (typeof trigger !== 'object' || trigger === null) return null
    const { id, scheduledAt, firedAt, habit } = trigger as Record<string, unknown>
    if (!Number.isSafeInteger(id) || !isInstant(scheduledAt)) return null
    if (firedAt != null && !isInstant(firedAt)) return null
    if (habit != null && typeof habit !== 'string') return null
  }
  return { triggers: triggers as UploadedTrigger[], habits, windows }
}

const bucketPrefix = (tokenId: string) => `${tokenId}:triggers:`
const bucketKey = (tokenId: string, month: string) => bucketPrefix(tokenId) + month
const latestKey = (tokenId: string) => `${tokenId}:latest`

const utcMonth = (instant: string) => new Date(Date.parse(instant)).toISOString().slice(0, 7)

function shiftMonth(month: string, by: number): string {
  const date = new Date(`${month}-01T00:00:00Z`)
  date.setUTCMonth(date.getUTCMonth() + by)
  return date.toISOString().slice(0, 7)
}

/** Upserts the upload's triggers by id and replaces the token's latest habits and windows. */
export async function storeUpload(kv: KVNamespace, tokenId: string, upload: History): Promise<void> {
  const byMonth = Map.groupBy(upload.triggers, (trigger) => utcMonth(trigger.scheduledAt))
  for (const [month, triggers] of byMonth) {
    const key = bucketKey(tokenId, month)
    const bucket = (await kv.get<Bucket>(key, 'json')) ?? {}
    for (const trigger of triggers) bucket[trigger.id] = trigger
    await kv.put(key, JSON.stringify(bucket))
  }
  const latest: Latest = { habits: upload.habits, windows: upload.windows }
  await kv.put(latestKey(tokenId), JSON.stringify(latest))
}

/**
 * The token's triggers whose local day of firing (of scheduling, if it never fired) falls in the
 * query's range, oldest first, with the habits and windows of its latest upload.
 */
export async function readHistory(kv: KVNamespace, tokenId: string, query: HistoryQuery): Promise<History> {
  // A trigger's local day can sit in the UTC month either side of its bucket's.
  const first = shiftMonth(query.from.slice(0, 7), -1)
  const last = shiftMonth(query.to.slice(0, 7), 1)
  const listed = await kv.list({ prefix: bucketPrefix(tokenId) })
  const months = listed.keys
    .map((key) => key.name.slice(bucketPrefix(tokenId).length))
    .filter((month) => month >= first && month <= last)

  const triggers: UploadedTrigger[] = []
  for (const month of months) {
    const bucket = (await kv.get<Bucket>(bucketKey(tokenId, month), 'json')) ?? {}
    for (const trigger of Object.values(bucket)) {
      const day = (trigger.firedAt ?? trigger.scheduledAt).slice(0, 10)
      if (day < query.from || day > query.to) continue
      if (query.habit !== undefined && trigger.habit !== query.habit) continue
      triggers.push(trigger)
    }
  }
  triggers.sort((a, b) => Date.parse(a.scheduledAt) - Date.parse(b.scheduledAt))

  const latest = (await kv.get<Latest>(latestKey(tokenId), 'json')) ?? { habits: [], windows: [] }
  return { triggers, ...latest }
}
