// Guards that keep the redesign from drifting back: one place for colours, one name for the product.
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

// read with fs: the bundler would hand back empty text for stylesheets
const root = new URL('./', import.meta.url).pathname
const walk = (dir: string): string[] => readdirSync(dir).flatMap((n) => (statSync(dir + n).isDirectory() ? walk(dir + n + '/') : [dir + n]))
const files: Record<string, string> = Object.fromEntries(
  walk(root).filter((f) => /\.(tsx?|css)$/.test(f)).map((f) => ['./' + f.slice(root.length), readFileSync(f, 'utf8')]),
)

/** Source without comments, so a note like "was #1D4ED8" does not count. */
const code = (s: string) => s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/.*$/gm, '$1')

describe('colours', () => {
  it('are written only in styles/tokens.css', () => {
    const colour = /#[0-9a-fA-F]{3,8}\b|\b(?:rgba?|hsla?|oklch|oklab|lab|lch)\(/
    const bad = Object.entries(files)
      // tokens.css is the one home of colours; theme-swatches.ts lists colours a person can choose (data for the server, not styling)
      .filter(([f]) => f !== './styles/tokens.css' && f !== './theme-swatches.ts' && !f.endsWith('.test.ts'))
      .filter(([, s]) => colour.test(code(s)))
      .map(([f]) => f)
    expect(bad).toEqual([])
  })
  it('the brand family is defined by the eight server fields', () => {
    const tokens = files['./styles/tokens.css']!
    for (const v of ['brand', 'on-brand', 'brand-text', 'brand-dark', 'on-brand-dark', 'brand-soft', 'brand-mid', 'brand-bright'])
      expect(tokens).toContain(`--${v}:`)
  })
})

describe('the product name', () => {
  it('is DineX on every screen (Tellex stays only in the legal line and in protocol names)', () => {
    const allowed = /Tellex Communications Private Limited|X-Tellex[\w-]*|tellex:[\w-]+|tellex-csp/g
    const bad = Object.entries(files)
      .filter(([f]) => !f.endsWith('.test.ts'))
      .flatMap(([f, s]) => code(s).replace(allowed, '').split('\n').filter((l) => /tellex/i.test(l)).map((l) => `${f}: ${l.trim().slice(0, 100)}`))
    expect(bad).toEqual([])
  })
})
