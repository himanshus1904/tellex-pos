// What kind of server this website talks to. A test server (TELLEX_ENV=staging or dev) shows a "Test server" label,
// shows the sign-in code on screen instead of sending an SMS, and offers the Test integrator for pretend online orders.

import { useEffect, useState } from 'preact/hooks'
import { api } from './api'

export interface ServerInfo { testServer: boolean; codeOnScreen: boolean }

const PRODUCTION: ServerInfo = { testServer: false, codeOnScreen: false }
let cached: Promise<ServerInfo> | null = null

/** Asked once per page load; if the server cannot be reached, it is treated as production (no test tools). */
export function serverInfo(): Promise<ServerInfo> {
  // anything that is not the expected answer counts as production (no test tools), never an error
  cached ??= api.get<Partial<ServerInfo> | null>('/v1/server', { quietAuth: true })
    .then((i) => (i && typeof i.testServer === 'boolean' ? { testServer: i.testServer, codeOnScreen: i.codeOnScreen === true } : PRODUCTION))
    .catch(() => { cached = null; return PRODUCTION })
  return cached
}

export function useServerInfo(): ServerInfo {
  const [info, setInfo] = useState<ServerInfo>(PRODUCTION)
  useEffect(() => {
    let live = true
    void serverInfo().then((i) => { if (live) setInfo(i) })
    return () => { live = false }
  }, [])
  return info
}
