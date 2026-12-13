// Sign-in for owners, managers, accountants and Tellex staff: phone number + 6-digit code by SMS.

import { useEffect, useState } from 'preact/hooks'
import { useLocation } from 'preact-iso'
import { api } from '../api'
import { cleanPhone } from '../format'
import type { OtpRes, SessionRes } from '../types'
import { BRAND } from '../brand'
import { useServerInfo } from '../server'
import { AuthLayout } from '../ui/chrome'
import { Banner, Button, ErrorBox, Field, Input, Invalid, useAction } from '../ui/kit'
import { safeNext } from '../nav'

export function Login() {
  const { query } = useLocation()
  const [phone, setPhone] = useState('')
  const [sent, setSent] = useState<OtpRes | null>(null)
  const [code, setCode] = useState('')
  const [name, setName] = useState('')
  const [wait, setWait] = useState(0)
  const a = useAction()
  const { testServer } = useServerInfo()

  useEffect(() => {
    if (wait <= 0) return
    const t = window.setTimeout(() => setWait(wait - 1), 1000)
    return () => window.clearTimeout(t)
  }, [wait])

  const p = cleanPhone(phone)
  const next = safeNext(query.next)

  const send = () => a.run(async () => {
    if (!p) throw new Invalid('Enter a 10-digit mobile number.', '10 अंकों का मोबाइल नंबर लिखें।')
    const r = await api.post<OtpRes>('/v1/auth/otp', { phone: p })
    setSent(r); setWait(r.resendAfter || 30); setCode(r.testCode ?? '')
  })
  const verify = () => a.run(async () => {
    await api.post<SessionRes>('/v1/auth/verify', { phone: p, code: code.trim(), name: name.trim() }, { portal: true })
    window.location.assign(next) // fresh start with the new session
  })

  return (
    <AuthLayout>
      <form class="auth-card" onSubmit={(e) => { e.preventDefault(); if (sent) void verify(); else void send() }}>
        <img class="m-logo" src="/logo.svg" alt={BRAND.product} />
        {!sent ? (
          <>
            <div><h1>Sign in</h1><p class="muted mb0">For restaurant owners and managers. Staff sign in with their PIN on the counter or phone.</p></div>
            {testServer && <Banner kind="info"><b>Test server.</b> No SMS is sent: the sign-in code appears on the next screen.</Banner>}
            <Field label="Mobile number">
              <Input value={phone} onValue={setPhone} prefix="+91" type="tel" inputMode="numeric" autoComplete="tel" placeholder="98765 43210" autoFocus />
            </Field>
            <ErrorBox error={a.error} />
            <Button big block busy={a.busy} disabled={!p}>Send code</Button>
          </>
        ) : (
          <>
            <div><h1>Enter the code</h1>
              <p class="muted mb0">{sent.testCode ? <>Test server: no SMS is sent. The code for {p} is filled in below.</> : <>We sent a 6-digit code by SMS to {p}.</>} <button type="button" class="link" onClick={() => { setSent(null); setCode('') }}>Change number</button></p></div>
            <Field label="Code">
              <Input class="code" data-testid="otp-code" value={code} onValue={(v) => setCode(v.replace(/\D/g, '').slice(0, 6))} inputMode="numeric" autoComplete="one-time-code" autoFocus />
            </Field>
            <Field label="Your name" hint="Only needed the first time.">
              <Input value={name} onValue={setName} autoComplete="name" maxLength={60} />
            </Field>
            <ErrorBox error={a.error} />
            <Button big block busy={a.busy} disabled={code.length !== 6}>Sign in</Button>
            <button type="button" class="link" disabled={wait > 0 || a.busy} onClick={() => void send()}>
              {wait > 0 ? `Send again in ${wait} s` : 'Send the code again'}
            </button>
          </>
        )}
        <p class="small muted mb0">Setting up a counter, waiter phone or kitchen screen? Open the link shown in the website under Devices.</p>
      </form>
    </AuthLayout>
  )
}
