import { env } from 'cloudflare:test'
import { describe, it, expect, beforeEach } from 'vitest'
import { parseUpload, readHistory, storeUpload, type UploadedTrigger } from './history'

// Storage persists across tests in this file, so each test reads and writes under its own token id.
let ID: string
let nextId = 0
beforeEach(() => {
  ID = (++nextId).toString(16).padStart(16, '0')
})

const trigger = (fields: Partial<UploadedTrigger> & { id: number }): UploadedTrigger => ({
  scheduledAt: '2026-12-10T08:59:00Z',
  firedAt: '2026-12-10T09:00:00+00:00',
  habit: 'stretch',
  outcome: 'COMPLETED',
  ...fields,
})

describe('storeUpload', () => {
  it('replaces a re-sent trigger even when its timestamps now carry another zone', async () => {
    const first = trigger({ id: 1, scheduledAt: '2026-12-31T23:30:00Z', firedAt: '2026-12-31T23:30:00Z', outcome: 'LATER' })
    const resent = trigger({
      id: 1,
      scheduledAt: '2027-01-01T00:30:00+01:00',
      firedAt: '2027-01-01T00:30:00+01:00',
      outcome: 'COMPLETED',
    })
    await storeUpload(env.UR_HISTORY, ID, { triggers: [first], habits: [], windows: [] })
    await storeUpload(env.UR_HISTORY, ID, { triggers: [resent], habits: [], windows: [] })

    const history = await readHistory(env.UR_HISTORY, ID, { from: '2026-12-01', to: '2027-01-31' })
    expect(history.triggers).toEqual([resent])
  })

  it('finds a trigger by its local day when that day falls in the next UTC month', async () => {
    const newYear = trigger({ id: 2, scheduledAt: '2027-01-01T00:30:00+01:00', firedAt: '2027-01-01T00:30:00+01:00' })
    await storeUpload(env.UR_HISTORY, ID, { triggers: [newYear], habits: [], windows: [] })

    expect((await readHistory(env.UR_HISTORY, ID, { from: '2027-01-01', to: '2027-01-01' })).triggers).toEqual([newYear])
    expect((await readHistory(env.UR_HISTORY, ID, { from: '2026-12-31', to: '2026-12-31' })).triggers).toEqual([])
  })
})

describe('readHistory', () => {
  it('reads empty history for a token that never uploaded', async () => {
    expect(await readHistory(env.UR_HISTORY, ID, { from: '2026-01-01', to: '2026-12-31' })).toEqual({
      triggers: [],
      habits: [],
      windows: [],
    })
  })

  it('places a trigger that never fired on the day it was scheduled', async () => {
    const pending = { id: 3, scheduledAt: '2026-12-10T08:59:00-05:00' }
    await storeUpload(env.UR_HISTORY, ID, { triggers: [pending], habits: [], windows: [] })

    expect((await readHistory(env.UR_HISTORY, ID, { from: '2026-12-10', to: '2026-12-10' })).triggers).toEqual([pending])
  })

  it('places a trigger that fired after midnight on the day it fired, not the day it was scheduled', async () => {
    const late = trigger({ id: 4, scheduledAt: '2026-12-10T23:58:00Z', firedAt: '2026-12-11T00:05:00Z' })
    await storeUpload(env.UR_HISTORY, ID, { triggers: [late], habits: [], windows: [] })

    expect((await readHistory(env.UR_HISTORY, ID, { from: '2026-12-11', to: '2026-12-11' })).triggers).toEqual([late])
    expect((await readHistory(env.UR_HISTORY, ID, { from: '2026-12-10', to: '2026-12-10' })).triggers).toEqual([])
  })
})

describe('parseUpload', () => {
  const upload = (triggers: unknown[], rest: object = { habits: [], windows: [] }) => ({ triggers, ...rest })

  it('accepts a trigger whose optional fields are omitted', () => {
    expect(parseUpload(upload([{ id: 1, scheduledAt: '2026-12-10T09:00:00Z' }]))).not.toBeNull()
  })

  it.each([
    ['an id that is not an integer', upload([{ id: '1', scheduledAt: '2026-12-10T09:00:00Z' }])],
    ['an unparseable scheduledAt', upload([{ id: 1, scheduledAt: 'yesterday' }])],
    ['an unparseable firedAt', upload([{ id: 1, scheduledAt: '2026-12-10T09:00:00Z', firedAt: 'soon' }])],
    ['a habit that is not a string', upload([{ id: 1, scheduledAt: '2026-12-10T09:00:00Z', habit: 7 }])],
    ['no windows', upload([], { habits: [] })],
    ['a body that is not an object', 'history'],
  ])('rejects %s', (_, body) => {
    expect(parseUpload(body)).toBeNull()
  })
})
