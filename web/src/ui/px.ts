// Preact 11 no longer adds "px" to a number in a style object, so style={{ padding: 12 }} was dropped by the browser and
// every such margin, padding, gap and width in the app was missing. This puts the unit back (custom properties and
// unitless ones such as flex, opacity and lineHeight are left alone).
import { options, type VNode } from 'preact'

const UNITLESS = /^(opacity|zIndex|flex|flexGrow|flexShrink|order|lineHeight|fontWeight|zoom|aspectRatio|gridRow|gridColumn|gridRowStart|gridRowEnd|gridColumnStart|gridColumnEnd|columns|columnCount|tabSize|scale|lineClamp|WebkitLineClamp|orphans|widows)$/

const previous = options.vnode
options.vnode = (vnode: VNode) => {
  const style = (vnode.props as { style?: unknown } | null)?.style
  if (style && typeof style === 'object') {
    const s = style as Record<string, unknown>
    for (const key in s) {
      const v = s[key]
      if (typeof v === 'number' && v !== 0 && key[0] !== '-' && !UNITLESS.test(key)) s[key] = v + 'px'
    }
  }
  previous?.(vnode)
}
