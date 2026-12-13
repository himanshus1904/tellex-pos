// One command for the browser tests: `npm run e2e` (all flows), `npm run e2e -- online-test` (one flow),
// `npm run e2e:shots -- <label>` (screenshots of every page into e2e/shots/<label>/).
// It starts a throwaway test server (DINEX_ENV=staging, fresh database tellex_e2e on the local Postgres) and the website, runs, and stops them.
// Set E2E_EXTERNAL=1 (with E2E_BASE / E2E_API) to test servers that are already running instead.
import { spawn, spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { ADMINS, PHONES } from './lib.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const web = path.resolve(here, '..')
const root = path.resolve(web, '..')
const [mode = 'flows', ...rest] = process.argv.slice(2)
const external = process.env.E2E_EXTERNAL === '1'
const sh = (cmd, opts = {}) => spawnSync('bash', ['-c', `cd "${root}" && [ -f env.sh ] && source ./env.sh >/dev/null 2>&1; ${cmd}`], { stdio: 'inherit', ...opts })
const children = []
const stop = () => { for (const c of children) { try { c.kill('SIGTERM') } catch { /* gone */ } } }
process.on('SIGINT', () => { stop(); process.exit(130) })

async function waitUp(url, ms, what) {
  const end = Date.now() + ms
  while (Date.now() < end) { try { if ((await fetch(url)).status < 500) return } catch { /* not yet */ } await new Promise((r) => setTimeout(r, 500)) }
  stop(); throw new Error(`${what} did not start (${url})`)
}

if (!external) {
  const psql = process.env.PSQL || ['/opt/homebrew/opt/postgresql@16/bin/psql', 'psql'].find((p) => p === 'psql' || fs.existsSync(p))
  const r = spawnSync(psql, ['-h', 'localhost', '-p', process.env.E2E_PGPORT || '55432', '-U', 'postgres', '-d', 'postgres', '-v', 'ON_ERROR_STOP=1',
    '-c', 'DROP DATABASE IF EXISTS tellex_e2e WITH (FORCE)', '-c', 'CREATE DATABASE tellex_e2e OWNER tellex'], { stdio: 'inherit' })
  if (r.status !== 0) { console.error('Could not reset the test database. Is the local Postgres running on port 55432? (see cloud/README.md)'); process.exit(2) }
  console.log('building the test server...')
  if (sh('DINEX_CLOUD_ONLY=1 ./gradlew -q :cloud:installDist').status !== 0) process.exit(2)
  const env = {
    ...process.env, DINEX_DB_URL: 'jdbc:postgresql://localhost:' + (process.env.E2E_PGPORT || '55432') + '/tellex_e2e', DINEX_DB_USER: 'tellex', DINEX_DB_PASSWORD: 'tellex',
    DINEX_ENV: 'staging', DINEX_PEPPER: crypto.randomBytes(24).toString('hex'), DINEX_SECRET_KEY: crypto.randomBytes(32).toString('base64'),
    DINEX_PUBLIC_URL: 'http://localhost:8080', DINEX_WEB_URL: 'http://localhost:5173', PORT: '8080',
    DINEX_ADMIN_PHONES: Object.values(ADMINS).join(','), DINEX_TEST_PHONES: Object.values(PHONES).join(','),
  }
  const javaHome = spawnSync('bash', ['-c', `cd "${root}" && source ./env.sh >/dev/null 2>&1; echo $JAVA_HOME`]).stdout.toString().trim()
  if (javaHome) { env.JAVA_HOME = javaHome; env.PATH = `${javaHome}/bin:${env.PATH}` }
  const log = fs.openSync(path.join(here, 'server.log'), 'w')
  children.push(spawn(path.join(root, 'cloud/build/install/dinex-cloud/bin/dinex-cloud'), [], { env, stdio: ['ignore', log, log] }))
  await waitUp('http://localhost:8080/healthz', 90000, 'the test server (see e2e/server.log)')
  const vlog = fs.openSync(path.join(here, 'web.log'), 'w')
  // like the no-domain test server: API calls go through the website's own address, live updates straight to the API with a one-use pass
  children.push(spawn('npx', ['vite', '--port', '5173', '--strictPort', '--bypass-lock'], { cwd: web, stdio: ['ignore', vlog, vlog], env: { ...process.env, VITE_LIVE_URL: 'http://localhost:8080' } }))
  await waitUp('http://localhost:5173/', 60000, 'the website (see e2e/web.log)')
}

let failed = 0
const node = (file, args = []) => spawnSync('node', [path.join(here, file), ...args], { stdio: 'inherit', env: process.env }).status
if (mode === 'shots') {
  failed += node('shots.mjs', rest) ? 1 : 0
} else {
  const all = fs.readdirSync(path.join(here, 'flows')).filter((f) => f.endsWith('.mjs')).map((f) => f.replace('.mjs', '')).sort()
  const chosen = mode === 'flows' ? all : [mode, ...rest].filter((f) => all.includes(f))
  if (!chosen.length) { console.error('Unknown flow. Available: ' + all.join(', ')); stop(); process.exit(2) }
  for (const f of chosen) failed += node(`flows/${f}.mjs`) ? 1 : 0
  console.log(failed ? `\n${failed} flow(s) FAILED` : `\nall ${chosen.length} flows passed`)
}
stop()
process.exit(failed ? 1 : 0)
