import { options, type VNode } from 'preact'
import { describe, expect, it } from 'vitest'
import './px'

const run = (style: Record<string, unknown>) => { const v = { props: { style } } as unknown as VNode; options.vnode?.(v); return style }

describe('numbers in style objects', () => {
  it('get px back, since Preact 11 stopped adding it', () => {
    expect(run({ padding: 12, marginBottom: 14, gap: 6 })).toEqual({ padding: '12px', marginBottom: '14px', gap: '6px' })
  })
  it('leave zero, unitless and custom properties alone', () => {
    expect(run({ margin: 0, flex: 1, opacity: 0.5, lineHeight: 1.4, '--cols': 3, width: '50%' })).toEqual({ margin: 0, flex: 1, opacity: 0.5, lineHeight: 1.4, '--cols': 3, width: '50%' })
  })
})
