import { describe, expect, it } from 'vitest'
import { safeNext } from './nav'

const o = 'https://app.example.in'
describe('safeNext', () => {
  it('keeps pages of this site', () => {
    expect(safeNext('/admin/menu?tab=items', o)).toBe('/admin/menu?tab=items')
    expect(safeNext('/pos', o)).toBe('/pos')
  })
  it('never leaves the site', () => {
    for (const bad of ['//evil.example', '/\\evil.example', '/\t/evil.example', '/%5Cevil.example', 'https://evil.example', 'javascript:alert(1)', '', undefined])
      expect(safeNext(bad as string | undefined, o)).toBe('/')
  })
})
