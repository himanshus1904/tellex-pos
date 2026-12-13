// Order-ready display for the pickup counter: takeaway, delivery and online order numbers "being prepared" and "ready".

import { useEffect } from 'preact/hooks'
import { api } from '../../api'
import { useLive } from '../../live'
import type { KitchenQueue } from '../../types'
import { useLoad } from '../../ui/kit'
import { Copyright } from '../../ui/chrome'
import { DeviceGate, useDevice } from './device'

export function DisplayApp() {
  return <DeviceGate kinds={['DISPLAY']} needsStaff={false}><Display /></DeviceGate>
}

function Display() {
  const d = useDevice()
  const load = useLoad(() => api.get<KitchenQueue>('/v1/kitchen/queue'), [])
  const up = useLive('/v1/live', ['kitchen'], load.reload)
  useEffect(() => { const t = window.setInterval(load.reload, 60_000); return () => window.clearInterval(t) }, [load.reload])

  // one entry per order: ready only when every open KOT of the order is ready
  const orders = new Map<number, { ref: string; ready: boolean }>()
  for (const t of load.data?.tickets ?? []) {
    if (t.type === 'DINE_IN') continue
    const o = orders.get(t.orderNo) ?? { ref: t.platformRef, ready: true }
    o.ready = o.ready && t.kitchenStatus === 'READY'
    orders.set(t.orderNo, o)
  }
  const list = [...orders.entries()].sort((a, b) => a[0] - b[0])
  const show = (ready: boolean) => list.filter(([, o]) => o.ready === ready).map(([no, o]) => <span key={no} class="n" title={o.ref}>{no}</span>)

  return (
    <div class="kds">
      <div class="pos-bar"><h1>{d.hello.outletName}</h1><span class="grow" /><span class={'live-dot' + (up ? '' : ' off')} /></div>
      <div class="display-grid">
        <div class="display-col"><h2>Preparing · बन रहा है</h2><div class="nums">{show(false)}</div></div>
        <div class="display-col ready"><h2>Ready · तैयार है</h2><div class="nums">{show(true)}</div></div>
      </div>
      <Copyright class="pos-foot" />
    </div>
  )
}
