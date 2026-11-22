import { describe, it, expect } from 'vitest'
import { clientNetwork } from './rateLimit'

describe('clientNetwork', () => {
  it.each([
    ['203.0.113.7', '203.0.113.7'],
    ['2001:db8:0:1:2:3:4:5', '2001:db8:0:1::/64'],
    ['2001:0DB8:0000:0001:0002:0003:0004:0005', '2001:db8:0:1::/64'],
    ['2001:db8::1', '2001:db8:0:0::/64'],
    ['2001:db8:1:2::', '2001:db8:1:2::/64'],
    ['::1', '0:0:0:0::/64'],
    ['::', '0:0:0:0::/64'],
    ['::ffff:192.0.2.1', '0:0:0:0::/64'],
    ['2001:db8:a:b:c::ffff:192.0.2.1', '2001:db8:a:b::/64'],
  ])('maps %s to %s', (ip, network) => {
    expect(clientNetwork(ip)).toBe(network)
  })
})
