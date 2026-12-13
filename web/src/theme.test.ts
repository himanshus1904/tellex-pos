import { readFileSync } from 'node:fs'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { applyTheme, THEME_VARS, themeStyle, validTheme } from './theme'
import { normaliseHex, SWATCHES } from './theme-swatches'
import type { ThemeTokens } from './types'

const set: ThemeTokens = {
  primary: '#1E40AF', onPrimary: '#FFFFFF', primaryText: '#1E40AF', primaryDark: '#0E246E',
  onPrimaryDark: '#FFFFFF', primarySoft: '#EAF0FF', primaryMid: '#112C9B', primaryBright: '#2F56C7',
}

/** A page with just enough of the DOM for applyTheme. */
function fakePage() {
  const vars = new Map<string, string>()
  const meta = { attrs: new Map<string, string>([['content', '#DEFAULT']]), hasAttribute(k: string) { return this.attrs.has(k) }, getAttribute(k: string) { return this.attrs.get(k) ?? null }, setAttribute(k: string, v: string) { this.attrs.set(k, v) } }
  vi.stubGlobal('document', {
    documentElement: { style: { setProperty: (k: string, v: string) => vars.set(k, v), removeProperty: (k: string) => vars.delete(k) } },
    querySelector: () => meta,
  })
  return { vars, meta }
}

afterEach(() => { vi.unstubAllGlobals() })

describe('theme', () => {
  it('uses exactly the brand variables of the token file, one per server field', () => {
    const css = readFileSync(new URL('./styles/tokens.css', import.meta.url), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '')
    const plain = [...css.matchAll(/(--[a-z-]+)\s*:\s*(#[0-9A-Fa-f]{6})\s*;/g)].map((m) => m[1]!).filter((v) => v.startsWith('--brand') || v.startsWith('--on-brand'))
    expect(Object.values(THEME_VARS).sort()).toEqual(plain.sort())
    expect(Object.keys(THEME_VARS).sort()).toEqual(Object.keys(set).sort())
  })

  it('applies a finished set as CSS variables and the browser bar colour, and removes it again', () => {
    const { vars, meta } = fakePage()
    expect(applyTheme(set)).toBe(true)
    expect(vars.get('--brand')).toBe('#1E40AF'); expect(vars.get('--brand-dark')).toBe('#0E246E'); expect(vars.size).toBe(8)
    expect(meta.getAttribute('content')).toBe('#1E40AF')
    expect(applyTheme(null)).toBe(false)
    expect(vars.size).toBe(0); expect(meta.getAttribute('content')).toBe('#DEFAULT')
  })

  it('never lets anything but a plain hex colour reach the page', () => {
    const { vars } = fakePage()
    const bad = { ...set, primary: 'red;} body{display:none' }
    expect(validTheme(bad)).toBe(false)
    expect(applyTheme(bad)).toBe(false); expect(vars.size).toBe(0)
    for (const v of ['#FFF', 'url(x)', '#12345G', '', 'rgb(0,0,0)']) expect(validTheme({ ...set, onPrimary: v })).toBe(false)
    expect(validTheme({ ...set, primaryMid: undefined } as unknown as ThemeTokens)).toBe(false)
    expect(validTheme(null)).toBe(false)
  })

  it('a preview box gets the same variables without touching the page', () => {
    const style = themeStyle(set)
    expect(Object.keys(style).sort()).toEqual(Object.values(THEME_VARS).sort())
    expect(style['--brand-soft']).toBe('#EAF0FF')
  })

  it('accepts a typed colour only as six hex digits', () => {
    expect(normaliseHex('8b55ff')).toBe('#8B55FF'); expect(normaliseHex(' #8b55ff ')).toBe('#8B55FF')
    for (const bad of ['', '#FFF', 'red', '#8B55F', '#8B55FFF', '#8B55FG']) expect(normaliseHex(bad)).toBeNull()
    for (const s of SWATCHES) expect(normaliseHex(s.hex)).toBe(s.hex)
  })
})
