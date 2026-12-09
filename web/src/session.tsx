// The signed-in website user (owner, manager, accountant, or Tellex staff) and their businesses and outlets.

import { createContext } from 'preact'
import type { ComponentChildren } from 'preact'
import { useCallback, useContext, useEffect, useState } from 'preact/hooks'
import { useLocation } from 'preact-iso'
import { api, ApiError, SIGNED_OUT } from './api'
import type { Account, Business, MeRes, OutletSummary } from './types'
import { ErrorBox } from './ui/kit'
import { stopLive } from './live'

export interface Session {
  account: Account
  businesses: Business[]
  reload: () => Promise<void>
  signOut: () => Promise<void>
}

const Ctx = createContext<Session | null>(null)

export function useSession(): Session {
  const s = useContext(Ctx)
  if (!s) throw new Error('no session')
  return s
}

/** The outlet with its business, for an outlet id from the address. */
export function findOutlet(s: Session, outletId: string): { business: Business; outlet: OutletSummary } | null {
  for (const b of s.businesses) for (const o of b.outlets) if (o.id === outletId) return { business: b, outlet: o }
  return null
}

export function SessionProvider({ children }: { children: ComponentChildren }) {
  const { route, url } = useLocation()
  const [state, setState] = useState<{ account: Account; businesses: Business[] } | null>(null)
  const [error, setError] = useState<unknown>(null)

  const load = useCallback(async () => {
    try {
      const [me, businesses] = await Promise.all([api.get<MeRes>('/v1/me', { quietAuth: true }), api.get<Business[]>('/v1/businesses', { quietAuth: true })])
      setState({ account: me.account, businesses })
      setError(null)
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) route('/login?next=' + encodeURIComponent(url), true)
      else setError(e)
    }
  }, [route, url])

  useEffect(() => { void load() }, []) // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    const out = () => { stopLive(); setState(null); route('/login', true) }
    window.addEventListener(SIGNED_OUT, out)
    return () => window.removeEventListener(SIGNED_OUT, out)
  }, [route])

  if (error && !state) return <div class="center"><div class="card stack"><ErrorBox error={error} /><button class="btn" onClick={() => void load()}>Try again</button></div></div>
  if (!state) return <div class="loading" style={{ minHeight: '100vh' }}><div class="spinner" /></div>
  const s: Session = {
    ...state,
    reload: load,
    signOut: async () => {
      try { await api.post('/v1/auth/logout') } catch { /* signing out anyway */ }
      stopLive(); setState(null); route('/login', true)
    },
  }
  return <Ctx.Provider value={s}>{children}</Ctx.Provider>
}
