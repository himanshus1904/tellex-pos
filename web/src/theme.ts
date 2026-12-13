// The restaurant's colour on the website. The server derives the shades (cloud Theme.kt); this file only applies the
// finished set as CSS variables on the page. No colour maths exists here, so the website, the app and the bill page
// cannot disagree. The default colour lives in styles/tokens.css and is what shows when no set is applied.

import type { ThemeTokens } from './types'

/** Server field -> CSS variable. A test keeps this equal to the eight brand variables in styles/tokens.css. */
export const THEME_VARS: Record<keyof ThemeTokens, string> = {
  primary: '--brand', onPrimary: '--on-brand', primaryText: '--brand-text', primaryDark: '--brand-dark',
  onPrimaryDark: '--on-brand-dark', primarySoft: '--brand-soft', primaryMid: '--brand-mid', primaryBright: '--brand-bright',
}

const HEX = /^#[0-9A-Fa-f]{6}$/

/** A whole set, every value a plain #RRGGBB (anything else is ignored, so a bad value can never reach a stylesheet). */
export function validTheme(t: ThemeTokens | null | undefined): t is ThemeTokens {
  return !!t && (Object.keys(THEME_VARS) as (keyof ThemeTokens)[]).every((k) => typeof t[k] === 'string' && HEX.test(t[k]))
}

/** Styles for a box that shows a colour set (a preview), without touching the page: CSS variables as an inline style object. */
export function themeStyle(t: ThemeTokens): Record<string, string> {
  return Object.fromEntries((Object.keys(THEME_VARS) as (keyof ThemeTokens)[]).map((k) => [THEME_VARS[k], t[k]]))
}

/**
 * Puts [t] on the page, or removes every override when it is null/invalid (back to the DineX default). Also sets the
 * browser bar colour. Returns whether a custom set is now applied.
 */
export function applyTheme(t: ThemeTokens | null | undefined): boolean {
  const root = document.documentElement
  const ok = validTheme(t)
  for (const k of Object.keys(THEME_VARS) as (keyof ThemeTokens)[]) {
    if (ok) root.style.setProperty(THEME_VARS[k], t[k])
    else root.style.removeProperty(THEME_VARS[k])
  }
  const meta = document.querySelector('meta[name="theme-color"]')
  if (meta) {
    if (!meta.hasAttribute('data-default')) meta.setAttribute('data-default', meta.getAttribute('content') ?? '')
    meta.setAttribute('content', ok ? t.primary : meta.getAttribute('data-default') ?? '')
  }
  return ok
}

// A counter, kitchen or display screen belongs to one restaurant, so its last colour set is kept and shown before the
// first paint of the next visit. Sign-in, sign-up and the DineX admin pages never use it (they have no restaurant, and
// a shared computer must not show the previous restaurant's colour).
const KEY = 'dx.theme'

export function rememberTheme(t: ThemeTokens | null | undefined) {
  try { if (validTheme(t)) localStorage.setItem(KEY, JSON.stringify(t)); else localStorage.removeItem(KEY) } catch { /* private mode: not kept */ }
}

export function rememberedTheme(): ThemeTokens | null {
  try {
    const t = JSON.parse(localStorage.getItem(KEY) ?? 'null') as ThemeTokens | null
    return validTheme(t) ? t : null
  } catch { return null }
}
