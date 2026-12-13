// A new restaurant signs itself up: a trial outlet that Tellex reviews.

import { useState } from 'preact/hooks'
import { useLocation } from 'preact-iso'
import { api } from '../api'
import { useSession } from '../session'
import type { Business } from '../types'
import { BRAND } from '../brand'
import { AuthLayout } from '../ui/chrome'
import { Button, ErrorBox, Field, Input, useAction } from '../ui/kit'

export function Signup() {
  const s = useSession()
  const { route } = useLocation()
  const [businessName, setBusinessName] = useState('')
  const [outletName, setOutletName] = useState('')
  const [city, setCity] = useState('')
  const [ownerName, setOwnerName] = useState(s.account.name)
  const a = useAction()

  const save = () => a.run(async () => {
    const b = await api.post<Business>('/v1/signup', { businessName: businessName.trim(), outletName: outletName.trim(), city: city.trim(), ownerName: ownerName.trim() })
    await s.reload()
    const o = b.outlets[0]
    route(o ? `/o/${o.id}/start` : '/', true)
  })

  return (
    <AuthLayout>
      <form class="auth-card" onSubmit={(e) => { e.preventDefault(); void save() }}>
        <img class="m-logo" src="/logo.svg" alt={BRAND.product} />
        <div><h1>Set up your restaurant</h1><p class="muted mb0">Signed in as {s.account.phone}. You can add more outlets later.</p></div>
        <Field label="Restaurant / brand name"><Input value={businessName} onValue={setBusinessName} maxLength={80} autoFocus required /></Field>
        <Field label="This outlet" hint="For example the area: MG Road. Leave empty if you have one outlet."><Input value={outletName} onValue={setOutletName} maxLength={60} /></Field>
        <Field label="City"><Input value={city} onValue={setCity} maxLength={40} /></Field>
        <Field label="Your name"><Input value={ownerName} onValue={setOwnerName} maxLength={60} /></Field>
        <ErrorBox error={a.error} />
        <Button big block busy={a.busy} disabled={!businessName.trim()}>Start</Button>
        <div class="row"><span class="grow" /><button type="button" class="link" onClick={() => void s.signOut()}>Sign out</button></div>
      </form>
    </AuthLayout>
  )
}
