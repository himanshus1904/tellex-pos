// Page furniture shared by the sign-in, sign-up and console screens.

import type { ComponentChildren } from 'preact'
import { useRef, useState } from 'preact/hooks'
import { BRAND, copyright } from '../brand'
import { useServerInfo } from '../server'
import { Icon } from './icons'
import { Avatar, useDismiss } from './kit'

/** One quiet line at the bottom of a page. */
export function Copyright({ class: c = 'copyright' }: { class?: string }) {
  return <div class={c + ' no-print'}>{copyright()}</div>
}

/** Sign-in and sign-up: a calm brand panel next to the form. Always the default colours (no business is known yet). */
export function AuthLayout({ children }: { children: ComponentChildren }) {
  const { testServer } = useServerInfo()
  return (
    <div class="auth">
      <aside class="auth-panel">
        <img src="/logo-white.svg" alt={BRAND.product} />
        <div><h2>{BRAND.tagline}</h2>{testServer && <span class="badge" style={{ background: 'color-mix(in srgb, var(--on-brand-dark) 16%, transparent)', color: 'var(--on-brand-dark)' }}>Test server</span>}</div>
      </aside>
      <main class="auth-main">
        {children}
        <Copyright class="auth-foot" />
      </main>
    </div>
  )
}

/** The signed-in person at the top right: name, role and sign out. */
export function UserMenu({ name, phone, role, onSignOut }: { name: string; phone: string; role: string; onSignOut: () => void }) {
  const [open, setOpen] = useState(false)
  const box = useRef<HTMLDivElement>(null)
  useDismiss(open, box, () => setOpen(false))
  return (
    <div class="usermenu" ref={box}>
      <button type="button" aria-haspopup="menu" aria-expanded={open} aria-label="Account" onClick={() => setOpen(!open)}>
        <Avatar name={name} /><span class="hide-sm">{name}</span><Icon name="down" size={14} />
      </button>
      {open && (
        <div class="pop" role="menu" style={{ right: 0 }}>
          <div class="head"><b style={{ color: 'var(--ink)' }}>{name}</b><br />{phone} · {role}</div>
          <hr />
          <button type="button" role="menuitem" onClick={onSignOut}><Icon name="signout" />Sign out</button>
        </div>
      )}
    </div>
  )
}
