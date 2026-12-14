import type { Context } from 'hono'
import type { AppEnv } from '../types'
import { parseUpload, storeUpload } from '../lib/history'

export async function historyUploadHandler(c: Context<AppEnv>) {
  const upload = parseUpload(await c.req.json().catch(() => null))
  if (upload === null) return c.json({ error: 'Invalid history' }, 400)
  await storeUpload(c.env.UR_HISTORY, c.get('tokenIdentity').id, upload)
  return c.json({ stored: upload.triggers.length })
}
