import { render } from 'preact'
import './ui/px'
import { ErrorBoundary, lazy, LocationProvider, Route, Router, useLocation } from 'preact-iso'
import { useEffect } from 'preact/hooks'
import './styles/index.css'
import { Overlays } from './ui/kit'
import { SessionProvider, useSession } from './session'
import { Login } from './pages/Login'
import { Signup } from './pages/Signup'
import { Console } from './pages/Console'
import { useServerInfo } from './server'
import { responsiveTables } from './ui/rtable'

// the design gallery exists only in builds made with VITE_GALLERY=1 (preview builds)
const Gallery = import.meta.env.VITE_GALLERY === '1' ? lazy(() => import('./pages/Gallery').then((m) => m.Gallery)) : null
const SuperAdmin = lazy(() => import('./pages/super/SuperAdmin').then((m) => m.SuperAdmin))
const RegisterDevice = lazy(() => import('./pages/pos/Register').then((m) => m.RegisterDevice))
const PosApp = lazy(() => import('./pages/pos/Pos').then((m) => m.PosApp))
const KitchenApp = lazy(() => import('./pages/pos/Kitchen').then((m) => m.KitchenApp))
const DisplayApp = lazy(() => import('./pages/pos/Display').then((m) => m.DisplayApp))

/** "/" → the first outlet's console, the sign-up form, or the DineX admin console. */
function Home() {
  const s = useSession()
  const { route } = useLocation()
  useEffect(() => {
    const first = s.businesses.flatMap((b) => b.outlets)[0]
    if (first) route(`/o/${first.id}/${first.setupDone ? 'overview' : 'start'}`, true)
    else if (s.account.admin) route('/admin/businesses', true)
    else route('/signup', true)
  }, [s.businesses, s.account.admin, route])
  return null
}

function Website() {
  return (
    <SessionProvider>
      <Router>
        <Route path="/" component={Home} />
        <Route path="/signup" component={Signup} />
        <Route path="/o/:oid/:rest*" component={Console} />
        <Route path="/admin/:rest*" component={SuperAdmin} />
        <Route default component={Home} />
      </Router>
    </SessionProvider>
  )
}

/** A small label on every screen of a test server, so nobody mistakes it for the real thing. */
function TestServerLabel() {
  const { testServer } = useServerInfo()
  // lets the footer leave room for the tag on phones
  useEffect(() => { document.body.classList.toggle('has-test-tag', !!testServer) }, [testServer])
  return testServer ? <div class="test-server" role="note">Test server · not for real bills</div> : null
}

function App() {
  return (
    <LocationProvider>
      <ErrorBoundary>
        <Router>
          <Route path="/login" component={Login} />
          <Route path="/_gallery" component={Gallery ?? Website} />
          <Route path="/pos/register" component={RegisterDevice} />
          <Route path="/pos" component={PosApp} />
          <Route path="/kitchen" component={KitchenApp} />
          <Route path="/display" component={DisplayApp} />
          <Route path="/" component={Website} />
          <Route path="/*" component={Website} />
        </Router>
      </ErrorBoundary>
      <Overlays />
      <TestServerLabel />
    </LocationProvider>
  )
}

responsiveTables()
render(<App />, document.getElementById('app')!)
