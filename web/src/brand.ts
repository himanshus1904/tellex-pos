// The product's name and the company behind it, in one place (the server and the apps have the same strings in core/Brand.kt).
export const BRAND = {
  product: 'DineX',
  legal: 'Tellex Communications Private Limited',
  tagline: 'Billing, kitchen and online orders in one place.',
} as const

/** "© 2026 Tellex Communications Private Limited. All rights reserved." (the year is read from the clock). */
export const copyright = (year: number = new Date().getFullYear()) => `© ${year} ${BRAND.legal}. All rights reserved.`
