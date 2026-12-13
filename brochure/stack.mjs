// Demo stack for the brochure: its own database (tellex_demo), server on :8090 and website on :5180, kept running in the
// background so screenshots and the phone can use it. It never touches the e2e stack (:8080 / :5173 / tellex_e2e).
//   node brochure/stack.mjs reset    drop and recreate the demo database (stop first)
//   node brochure/stack.mjs start    build the server, start server + website in the background
//   node brochure/stack.mjs stop | status
// The Gemini key (Tellex/gemini.env) is read here and handed to the server process only; it is never printed or stored.
import { spawn, spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { ADMINS, PHONES } from '../web/e2e/lib.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const root = path.resolve(here, '..')
const web = path.join(root, 'web')
const run = path.join(here, '.run')
const PORT = 8090, WEB = 5180, PG = process.env.E2E_PGPORT || '55432'
const psql = process.env.PSQL || ['/opt/homebrew/opt/postgresql@16/bin/psql', 'psql'].find((p) => p === 'psql' || fs.existsSync(p))
const pidsFile = path.join(run, 'pids.json'), secretsFile = path.join(run, 'secrets.json')
fs.mkdirSync(run, { recursive: true })
const cmd = process.argv[2] || 'status'

const alive = (pid) => { try { process.kill(pid, 0); return true } catch { return false } }
const pids = () => { try { return JSON.parse(fs.readFileSync(pidsFile, 'utf8')) } catch { return {} } }
async function up(url) { try { return (await fetch(url)).status < 500 } catch { return false } }
async function waitUp(url, ms) { const end = Date.now() + ms; while (Date.now() < end) { if (await up(url)) return true; await new Promise((r) => setTimeout(r, 500)) } return false }
const sh = (c) => spawnSync('bash', ['-c', `cd "${root}" && [ -f env.sh ] && source ./env.sh >/dev/null 2>&1; ${c}`], { stdio: 'inherit' })

function geminiKey() {
  try { const m = fs.readFileSync(path.resolve(root, '..', 'gemini.env'), 'utf8').match(/^DINEX_AI_API_KEY=(.*)$/m); return (m?.[1] ?? '').trim().replace(/^["']|["']$/g, '') } catch { return '' }
}

function stop() {
  const p = pids()
  for (const k of Object.keys(p)) { try { process.kill(-p[k], 'SIGTERM') } catch { try { process.kill(p[k], 'SIGTERM') } catch { /* gone */ } } }
  fs.writeFileSync(pidsFile, '{}')
}

if (cmd === 'stop') { stop(); console.log('stopped') }
else if (cmd === 'status') {
  const p = pids()
  console.log(`server :${PORT}`, (await up(`http://localhost:${PORT}/healthz`)) ? 'up' : 'down', '| website', `:${WEB}`, (await up(`http://localhost:${WEB}/`)) ? 'up' : 'down', '| pids', JSON.stringify(p))
} else if (cmd === 'reset') {
  stop()
  const r = spawnSync(psql, ['-h', 'localhost', '-p', PG, '-U', 'postgres', '-d', 'postgres', '-v', 'ON_ERROR_STOP=1',
    '-c', 'DROP DATABASE IF EXISTS tellex_demo WITH (FORCE)', '-c', 'CREATE DATABASE tellex_demo OWNER tellex'], { stdio: 'inherit' })
  if (r.status !== 0) { console.error('Could not reset the demo database. Is Postgres running on port ' + PG + '?'); process.exit(2) }
  console.log('demo database is empty')
} else if (cmd === 'start') {
  stop()
  if (!process.argv.includes('--nobuild')) { if (sh('DINEX_CLOUD_ONLY=1 ./gradlew -q :cloud:installDist').status !== 0) process.exit(2) }
  // the pepper and secret key must stay the same between restarts, or stored hashes stop matching
  let sec; try { sec = JSON.parse(fs.readFileSync(secretsFile, 'utf8')) } catch { sec = { pepper: crypto.randomBytes(24).toString('hex'), secret: crypto.randomBytes(32).toString('base64') }; fs.writeFileSync(secretsFile, JSON.stringify(sec), { mode: 0o600 }) }
  const env = {
    ...process.env, DINEX_DB_URL: `jdbc:postgresql://localhost:${PG}/tellex_demo`, DINEX_DB_USER: 'tellex', DINEX_DB_PASSWORD: 'tellex',
    DINEX_ENV: 'staging', DINEX_PEPPER: sec.pepper, DINEX_SECRET_KEY: sec.secret,
    DINEX_PUBLIC_URL: `http://localhost:${PORT}`, DINEX_WEB_URL: `http://localhost:${WEB}`, PORT: String(PORT),
    DINEX_ADMIN_PHONES: Object.values(ADMINS).join(','), DINEX_TEST_PHONES: Object.values(PHONES).join(','),
  }
  const key = geminiKey(); if (key) env.DINEX_AI_API_KEY = key
  const javaHome = spawnSync('bash', ['-c', `cd "${root}" && source ./env.sh >/dev/null 2>&1; echo $JAVA_HOME`]).stdout.toString().trim()
  if (javaHome) { env.JAVA_HOME = javaHome; env.PATH = `${javaHome}/bin:${env.PATH}` }
  const slog = fs.openSync(path.join(run, 'server.log'), 'w'), wlog = fs.openSync(path.join(run, 'web.log'), 'w')
  const s = spawn(path.join(root, 'cloud/build/install/dinex-cloud/bin/dinex-cloud'), [], { env, stdio: ['ignore', slog, slog], detached: true })
  s.unref()
  if (!(await waitUp(`http://localhost:${PORT}/healthz`, 90000))) { console.error('server did not start, see brochure/.run/server.log'); process.exit(2) }
  const w = spawn('npx', ['vite', '--port', String(WEB), '--strictPort', '--bypass-lock'], { cwd: web, stdio: ['ignore', wlog, wlog], detached: true, env: { ...process.env, DINEX_DEV_API: `http://localhost:${PORT}`, VITE_LIVE_URL: `http://localhost:${PORT}` } })
  w.unref()
  fs.writeFileSync(pidsFile, JSON.stringify({ server: s.pid, web: w.pid }))
  if (!(await waitUp(`http://localhost:${WEB}/`, 60000))) { console.error('website did not start, see brochure/.run/web.log'); process.exit(2) }
  console.log(`demo stack is up: website http://localhost:${WEB}  server http://localhost:${PORT}  AI ${key ? 'on (Gemini)' : 'off (no key)'}`)
} else { console.error('usage: node brochure/stack.mjs reset|start|stop|status'); process.exit(2) }
process.exit(0)
