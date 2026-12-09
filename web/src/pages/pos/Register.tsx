// Opened from the link the website shows when adding a browser screen: /pos/register?code=XXXX-XXXX.
// The cashier confirms once (a code works only once, so a page reload never registers twice).

import { CodeForm, KIND_HOME } from './device'

export function RegisterDevice() {
  return <CodeForm onDone={(r) => window.location.assign(KIND_HOME[r.kind] ?? '/pos')} />
}
