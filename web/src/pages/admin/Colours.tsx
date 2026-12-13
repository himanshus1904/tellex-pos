// Settings, Colours: the owner picks one colour; the server derives every shade and keeps text readable, and this
// screen only shows what it returns. The preview asks the server (debounced), so it is exactly what devices will get.

import { useEffect, useRef, useState } from 'preact/hooks'
import { api } from '../../api'
import { BRAND } from '../../brand'
import { themeStyle } from '../../theme'
import { DEFAULT_PICK, normaliseHex, SWATCHES } from '../../theme-swatches'
import type { ThemeDto, ThemeTokens } from '../../types'
import { Banner, Button, confirmDialog, ErrorBox, Field, Input, Loaded, useAction, useLoad } from '../../ui/kit'
import { Icon } from '../../ui/icons'
import { useSession } from '../../session'
import { useOutlet } from '../Console'
import '../../styles/colours.css'

export function ColoursPanel() {
  const ctx = useOutlet()
  const biz = ctx.business.id
  const load = useLoad(() => api.get<ThemeDto>(`/v1/businesses/${biz}/theme`), [biz])
  return <Loaded load={load}>{(d) => <Editor key={biz} initial={d} onSaved={load.set} />}</Loaded>
}

const WARN: Record<string, string> = {
  ERROR_LOOKALIKE: 'This looks like the red used for errors, so people may take buttons for warnings.',
  VERY_LIGHT: 'A very light colour makes buttons look faded. It still works, but a stronger colour reads better.',
  VERY_DARK: 'A very dark colour makes highlights hard to tell from text.',
}

function Editor({ initial, onSaved }: { initial: ThemeDto; onSaved: (d: ThemeDto) => void }) {
  const ctx = useOutlet()
  const session = useSession()
  const biz = ctx.business.id
  const saved = initial.pick ?? DEFAULT_PICK
  const [colour, setColour] = useState(saved)
  const [text, setText] = useState(saved)
  const [preview, setPreview] = useState<ThemeDto>(initial)
  const [previewError, setPreviewError] = useState<unknown>(null)
  const a = useAction()
  const seq = useRef(0)
  const asked = useRef(saved)   // the colour the preview already shows

  const choose = (hex: string) => { setColour(hex); setText(hex) }
  // ask the server what this colour becomes (a quarter of a second after the last change; stale answers are dropped)
  useEffect(() => {
    if (colour === asked.current) return
    const mine = ++seq.current
    const t = window.setTimeout(async () => {
      try {
        const r = await api.post<ThemeDto>(`/v1/businesses/${biz}/theme/preview`, { primary: colour })
        if (mine === seq.current) { asked.current = colour; setPreview(r); setPreviewError(null) }
      } catch (e) { if (mine === seq.current) setPreviewError(e) }
    }, 250)
    return () => window.clearTimeout(t)
  }, [colour, biz]) // eslint-disable-line react-hooks/exhaustive-deps

  const dirty = colour !== saved
  const typed = normaliseHex(text)

  const save = () => a.run(async () => {
    const r = await api.put<ThemeDto>(`/v1/businesses/${biz}/theme`, { primary: colour })
    onSaved(r); setPreview(r); asked.current = colour
    await session.reload()   // the business list carries the colour set; the page changes at once
  }, 'Colour saved')
  const reset = async () => {
    if (!(await confirmDialog(`Go back to the ${BRAND.product} purple?`, 'Every screen of this restaurant changes back.', 'Go back', false))) return
    await a.run(async () => {
      const r = await api.del<ThemeDto>(`/v1/businesses/${biz}/theme`)
      onSaved(r); setPreview(r); asked.current = DEFAULT_PICK; choose(DEFAULT_PICK)
      await session.reload()
    }, `Back to the ${BRAND.product} purple`)
  }

  return (
    <div class="colours">
      <div class="card stack">
        <h2>Your colour</h2>
        <p class="muted">One colour for your restaurant. Buttons, the active menu item, the kitchen screen and your bill page use it. {BRAND.product} picks the matching shades and keeps the text readable.</p>
        <div class="swatches" role="group" aria-label="Ready-made colours">
          {SWATCHES.map((s) => (
            <button key={s.hex} type="button" class="swatch" style={{ background: s.hex }} aria-label={s.name} title={s.name} aria-pressed={colour === s.hex} onClick={() => choose(s.hex)}>
              {colour === s.hex && <Icon name="check" size={18} />}
            </button>
          ))}
        </div>
        <Field label="Or pick any colour">
          <div class="picker-row">
            <input type="color" value={colour.toLowerCase()} aria-label="Colour picker" onInput={(e) => choose(e.currentTarget.value.toUpperCase())} />
            <Input value={text} onValue={(v) => { setText(v); const h = normaliseHex(v); if (h) setColour(h) }} maxLength={7} aria-label="Colour code" placeholder={DEFAULT_PICK} data-testid="colour-hex" />
          </div>
        </Field>
        {!typed && <p class="muted">Type 6 digits, like {DEFAULT_PICK}.</p>}
        {preview.adjust === 'DARKENED' && <Banner kind="info">We made it slightly darker so white text stays easy to read.</Banner>}
        {preview.adjust === 'DARK_TEXT' && <Banner kind="info">This is a light colour, so text on buttons will be dark.</Banner>}
        {preview.warnings.map((w) => <Banner key={w} kind="warn">{WARN[w] ?? w}</Banner>)}
        <ErrorBox error={previewError ?? a.error} />
        <div class="row">
          <Button onClick={() => void save()} busy={a.busy} disabled={!dirty || !typed} data-testid="colour-save">Save colour</Button>
          {!initial.isDefault && <Button kind="ghost" onClick={() => void reset()} disabled={a.busy}>Reset to {BRAND.product} purple</Button>}
        </div>
        {initial.updatedAt && <p class="tp-state">Last changed {new Date(initial.updatedAt).toLocaleString()}</p>}
      </div>
      <Preview tokens={preview.tokens} name={ctx.business.name} />
    </div>
  )
}

/** A small mock of the real screens with the colour set applied to this box only (so the page itself is unchanged until saved). */
function Preview({ tokens, name }: { tokens: ThemeTokens; name: string }) {
  return (
    <div class="tp" style={themeStyle(tokens)} aria-hidden="true" data-testid="colour-preview">
      <div class="tp-bar"><img src="/mark.svg" alt="" /><span class="grow">{name}</span><span class="badge dot">Live</span></div>
      <div class="tp-body">
        <div class="tp-row"><span class="btn">Pay ₹525.00</span><span class="btn ghost">Print bill</span><span class="tp-link">View bill</span></div>
        <div class="tp-row"><span class="chip on">Dine-in</span><span class="chip">Takeaway</span><span class="badge">New</span><span class="badge ok">Paid</span><span class="badge run">Running</span></div>
        <div class="tp-nav"><span class="on">Overview</span><span>Bills</span><span>Menu</span></div>
        <div class="tp-card"><div class="head"><span>Item</span><span>Amount</span></div><div class="line"><span>Paneer Tikka</span><span>₹200.00</span></div><div class="line"><span>Butter Naan</span><span>₹50.00</span></div></div>
        <div class="tp-bill"><b>{name}</b><span class="tp-state">Bill preview</span></div>
      </div>
    </div>
  )
}
