// The AI assistant chat: streams one answer at a time (steps, plan, text), with Stop, New chat and a thumbs up/down
// with a note. Answers are drawn from a small Markdown subset straight into elements (never as HTML), so nothing the
// model writes, or a menu item name it quotes, can become markup.

import type { ComponentChildren } from 'preact'
import { useEffect, useRef, useState } from 'preact/hooks'
import { ApiError, api, streamPost } from '../api'
import '../styles/ai.css'

type Step = { id: string; label: string; state: 'run' | 'done' | 'error' }
type Todo = { text: string; done: boolean }
type Turn = {
  id: number; question: string; text: string; steps: Step[]; plan: Todo[]
  state: 'asking' | 'done' | 'error' | 'stopped'; error?: string; messageId?: string; rated?: number
}

export interface AiChatProps {
  chatPath: string
  feedbackPath: string
  /** More request fields (the outlets to read, the outlet in focus, what the screen shows). */
  extra?: () => Record<string, unknown>
  suggestions?: string[]
}

const SUGGEST = [
  'How are sales today compared with last week?',
  'Which items sold the most this week?',
  'Why is the cash in the drawer different?',
  'Kal ki sale kitni thi?',
]

export function AiChat({ chatPath, feedbackPath, extra, suggestions = SUGGEST }: AiChatProps) {
  const [turns, setTurns] = useState<Turn[]>([])
  const [conv, setConv] = useState<string | null>(null)
  const [support, setSupport] = useState<string | null>(null)
  const [input, setInput] = useState('')
  const ctrl = useRef<AbortController | null>(null)
  const log = useRef<HTMLDivElement>(null)
  const busy = turns.some((t) => t.state === 'asking')

  useEffect(() => { const el = log.current; if (el) el.scrollTop = el.scrollHeight }, [turns])
  useEffect(() => () => ctrl.current?.abort(), [])

  const update = (id: number, f: (t: Turn) => Turn) => setTurns((ts) => ts.map((t) => (t.id === id ? f(t) : t)))

  async function ask(q: string) {
    const question = q.trim()
    if (!question || busy) return
    if (question.length > 2000) return
    setInput('')
    const id = Date.now()
    setTurns((ts) => [...ts, { id, question, text: '', steps: [], plan: [], state: 'asking' }])
    const c = new AbortController(); ctrl.current = c
    let ended = false
    try {
      await streamPost(chatPath, { conversationId: conv, message: question, lang: 'en', ...(extra?.() ?? {}) }, (ev, d) => {
        if (ev === 'start') {
          if (typeof d.conversationId === 'string') setConv(d.conversationId)
          const s = d.support as { whatsapp?: string } | undefined
          if (s?.whatsapp) setSupport(s.whatsapp.replace(/\D/g, ''))
        } else if (ev === 'delta') update(id, (t) => ({ ...t, text: t.text + String(d.text ?? '') }))
        else if (ev === 'tool') update(id, (t) => {
          const step: Step = { id: String(d.id ?? d.label), label: String(d.label ?? ''), state: d.state === 'done' ? 'done' : d.state === 'error' ? 'error' : 'run' }
          const has = t.steps.some((s) => s.id === step.id)
          return { ...t, steps: has ? t.steps.map((s) => (s.id === step.id ? step : s)) : [...t.steps, step] }
        })
        else if (ev === 'plan') update(id, (t) => ({ ...t, plan: ((d.todos as Todo[] | undefined) ?? []).slice(0, 8) }))
        else if (ev === 'done') { ended = true; update(id, (t) => ({ ...t, state: 'done', messageId: typeof d.messageId === 'string' ? d.messageId : undefined })) }
        else if (ev === 'error') {
          ended = true
          const stopped = d.code === 'STOPPED'
          update(id, (t) => ({ ...t, state: stopped ? 'stopped' : 'error', error: stopped ? undefined : String(d.message ?? 'Something went wrong. Please try again.') }))
        }
      }, c.signal)
      if (!ended) update(id, (t) => (t.text ? { ...t, state: 'done' } : { ...t, state: 'error', error: 'No answer came back. Please try again.' }))
    } catch (e) {
      if ((e as Error).name === 'AbortError') update(id, (t) => ({ ...t, state: 'stopped' }))
      else update(id, (t) => ({ ...t, state: 'error', error: e instanceof ApiError ? e.message : 'Could not reach the assistant. Check the internet connection.' }))
    } finally {
      if (ctrl.current === c) ctrl.current = null
    }
  }

  function newChat() { ctrl.current?.abort(); setTurns([]); setConv(null) }

  return (
    <div class="ai-chat">
      <div class="ai-log" ref={log} aria-live="polite">
        {turns.length === 0 && (
          <div class="ai-welcome">
            <p>Namaste! Ask about your sales, bills, items, cash, kitchen, customers or stock, or how to do something in DineX. Hindi, English or Hinglish are all fine.</p>
            <div class="ai-sugg">{suggestions.map((s) => <button key={s} type="button" class="chip" onClick={() => void ask(s)}>{s}</button>)}</div>
          </div>
        )}
        {turns.map((t) => (
          <div key={t.id}>
            <div class="ai-msg me">{t.question}</div>
            <div class="ai-msg bot">
              {t.plan.length > 0 && <ol class="ai-plan">{t.plan.map((p, i) => <li key={i} class={p.done ? 'done' : ''}>{String(p.text).slice(0, 160)}</li>)}</ol>}
              {t.steps.length > 0 && <div class="ai-steps">{t.steps.map((s) => <div key={s.id} class={'ai-step ' + s.state}>{s.state === 'done' ? '✓ ' : s.state === 'error' ? '! ' : '… '}{s.label}</div>)}</div>}
              {t.text ? <Markdown text={t.text} /> : t.state === 'asking' ? <div class="ai-typing" aria-label="Thinking"><i /><i /><i /></div> : null}
              {t.state === 'stopped' && <div class="muted small">Stopped.</div>}
              {t.state === 'error' && <div class="ai-err">{t.error}{support && <> <a href={`https://wa.me/${support}`} target="_blank" rel="noopener noreferrer">Talk to your Account Manager</a></>}</div>}
              {t.state === 'done' && t.messageId && <Feedback path={feedbackPath} id={t.messageId} />}
            </div>
          </div>
        ))}
      </div>
      <form class="ai-foot" onSubmit={(e) => { e.preventDefault(); if (busy) ctrl.current?.abort(); else void ask(input) }}>
        <textarea class="input" rows={2} maxLength={2000} value={input} placeholder="Ask about sales, cash, items…"
          onInput={(e) => setInput(e.currentTarget.value)}
          onKeyDown={(e) => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); if (!busy) void ask(input) } }} />
        <div class="ai-actions">
          <button class={'btn ' + (busy ? '' : 'primary')} type="submit" disabled={!busy && !input.trim()}>{busy ? 'Stop' : 'Send'}</button>
          {turns.length > 0 && <button class="btn" type="button" onClick={newChat}>New chat</button>}
        </div>
      </form>
    </div>
  )
}

function Feedback({ path, id }: { path: string; id: string }) {
  const [rated, setRated] = useState(0)
  const [note, setNote] = useState('')
  const [sent, setSent] = useState(false)
  const send = (rating: number, comment = '') => { void api.post(path, { messageId: id, rating, comment }).then(() => setSent(true)).catch(() => undefined) }
  if (sent && (rated === 1 || note)) return <div class="muted small">Thanks for the feedback.</div>
  return (
    <div class="ai-fb">
      <button type="button" class={'chip' + (rated === 1 ? ' on' : '')} aria-label="Helpful" onClick={() => { setRated(1); send(1) }} disabled={rated !== 0}>👍</button>
      <button type="button" class={'chip' + (rated === -1 ? ' on' : '')} aria-label="Not helpful" onClick={() => { setRated(-1); send(-1) }} disabled={rated !== 0}>👎</button>
      {rated === -1 && !note && (
        <form class="row" onSubmit={(e) => { e.preventDefault(); const v = (e.currentTarget.elements.namedItem('n') as HTMLInputElement).value.trim(); if (v) { setNote(v); send(-1, v) } }}>
          <input class="input" name="n" maxLength={500} placeholder="What was wrong? (optional)" />
          <button class="btn" type="submit">Send</button>
        </form>
      )}
    </div>
  )
}

// ---------------------------------------------------------------- safe Markdown subset → elements

function inline(text: string): ComponentChildren[] {
  const out: ComponentChildren[] = []
  const re = /(\*\*[^*]+\*\*|`[^`]+`)/g
  let last = 0, m: RegExpExecArray | null, k = 0
  while ((m = re.exec(text)) !== null) {
    if (m.index > last) out.push(text.slice(last, m.index))
    const tok = m[0]
    out.push(tok.startsWith('**') ? <strong key={k++}>{tok.slice(2, -2)}</strong> : <code key={k++}>{tok.slice(1, -1)}</code>)
    last = m.index + tok.length
  }
  if (last < text.length) out.push(text.slice(last))
  return out
}
const cells = (line: string) => line.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim())
const isRow = (l: string) => /^\s*\|.*\|\s*$/.test(l)
const isRule = (l: string) => /^\s*\|[\s:|-]+\|\s*$/.test(l)

export function Markdown({ text }: { text: string }) {
  const lines = text.replace(/\r/g, '').split('\n')
  const blocks: ComponentChildren[] = []
  let list: { type: 'ul' | 'ol'; items: string[] } | null = null
  const flush = () => { if (list) { const L = list; blocks.push(L.type === 'ul' ? <ul key={blocks.length}>{L.items.map((x, i) => <li key={i}>{inline(x)}</li>)}</ul> : <ol key={blocks.length}>{L.items.map((x, i) => <li key={i}>{inline(x)}</li>)}</ol>); list = null } }
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]!
    if (isRow(line) && i + 1 < lines.length && isRule(lines[i + 1]!)) {
      flush()
      const head = cells(line); const rows: string[][] = []
      i += 2
      while (i < lines.length && isRow(lines[i]!)) { rows.push(cells(lines[i]!)); i++ }
      i--
      const num = (c: string) => /^[-+]?[₹\d,.\s%]+$/.test(c) && c.trim() !== ''
      blocks.push(<div key={blocks.length} class="scroll"><table class="table ai-table">
        <thead><tr>{head.map((c, j) => <th key={j}>{inline(c)}</th>)}</tr></thead>
        <tbody>{rows.map((r, n) => <tr key={n}>{r.map((c, j) => <td key={j} class={num(c) ? 'num' : ''}>{inline(c)}</td>)}</tr>)}</tbody>
      </table></div>)
      continue
    }
    const b = /^\s*[-*•]\s+(.*)$/.exec(line), n = /^\s*\d+[.)]\s+(.*)$/.exec(line), h = /^\s*#{1,4}\s+(.*)$/.exec(line)
    if (b || n) {
      const type = b ? 'ul' : 'ol'
      if (!list || list.type !== type) { flush(); list = { type, items: [] } }
      list.items.push((b ?? n)![1]!)
    } else if (h) { flush(); blocks.push(<p key={blocks.length} class="ai-h">{inline(h[1]!)}</p>) }
    else if (!line.trim()) flush()
    else { flush(); blocks.push(<p key={blocks.length}>{inline(line)}</p>) }
  }
  flush()
  return <div class="ai-md">{blocks}</div>
}
