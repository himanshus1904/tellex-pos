// Puts the demo restaurant back to its clean, polished state (seeded history, spread times, printers) in about half a minute.
//   node brochure/rebuild.mjs
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
const here = path.dirname(fileURLToPath(import.meta.url))
const run = (cmd, args, opts = {}) => { const r = spawnSync(cmd, args, { cwd: here, encoding: 'utf8', env: { ...process.env, PGPASSWORD: 'postgres' }, ...opts }); if (r.status !== 0) { console.log(r.stdout, r.stderr); throw new Error(`${cmd} ${args.join(' ')} failed`) } return r.stdout }
const dump = path.join(here, '.run', 'demo-before-polish.dump')
if (!fs.existsSync(dump)) throw new Error('no backup of the seeded demo: run seed-demo.mjs, then take a pg_dump to .run/demo-before-polish.dump')
run('node', ['stack.mjs', 'stop'])
run('/opt/homebrew/opt/postgresql@16/bin/pg_restore', ['-h', 'localhost', '-p', '55432', '-U', 'postgres', '-d', 'tellex_demo', '--clean', '--if-exists', '--exit-on-error', dump])
for (const f of ['polish.json', 'cookies-counter.json', 'cookies-kitchen.json', 'cookies-display.json']) fs.rmSync(path.join(here, '.run', f), { force: true })
run('node', ['stack.mjs', 'start', '--nobuild'])
console.log(run('node', ['polish-demo.mjs', 'history']).trim())
console.log(run('node', ['polish-demo.mjs', 'printers']).trim())
console.log('demo rebuilt')
