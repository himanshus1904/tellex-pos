import { describe, expect, it } from 'vitest'
import { cleanPhone, money, parsePct, parseRupees, pct, rupees } from './format'

describe('money', () => {
  it('parses exactly, without floating point', () => {
    expect(parseRupees('0.29')).toBe(29)
    expect(parseRupees('1,250')).toBe(125000)
    expect(parseRupees('₹ 99.5')).toBe(9950)
    expect(parseRupees('12.05')).toBe(1205)
    expect(parseRupees('1.')).toBe(100)
    expect(parseRupees('')).toBeNull()
    expect(parseRupees('1.234')).toBeNull()
    expect(parseRupees('-5')).toBeNull()
    expect(parseRupees('abc')).toBeNull()
    expect(parseRupees('2000', 1000_00)).toBeNull()
  })
  it('round-trips for editing', () => {
    for (const p of [0, 1, 99, 100, 12345, 1000000]) expect(parseRupees(rupees(p))).toBe(p)
    expect(rupees(-150)).toBe('-1.50')
  })
  it('formats Indian style', () => {
    expect(money(12345678)).toBe('₹1,23,456.78')
  })
  it('percent in basis points', () => {
    expect(parsePct('2.5')).toBe(250)
    expect(parsePct('18%')).toBe(1800)
    expect(parsePct('101')).toBeNull()
    expect(pct(250)).toBe('2.5%')
  })
  it('phone numbers', () => {
    expect(cleanPhone('+91 98765 43210')).toBe('9876543210')
    expect(cleanPhone('09876543210')).toBe('9876543210')
    expect(cleanPhone('12345')).toBeNull()
    expect(cleanPhone('5876543210')).toBeNull()
  })
})
