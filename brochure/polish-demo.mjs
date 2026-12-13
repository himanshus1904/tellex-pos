// Makes the demo restaurant look like a real one in screenshots. DEMO database only; nothing here touches the live server.
//   node brochure/polish-demo.mjs history   once, right after seed-demo.mjs: bills spread over lunch and dinner instead of 02:3x am.
//     Past days move one day further back; the day still open is yesterday's, so nothing sits in the future.
//   node brochure/polish-demo.mjs printers  two printers set up, so jobs are not "no printer"
//   node brochure/polish-demo.mjs settle    mark queued print jobs as printed (no printer is attached to the demo)
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { lib, login, must, seed } from './demo.mjs'
const here = path.dirname(fileURLToPath(import.meta.url))
const PSQL = '/opt/homebrew/opt/postgresql@16/bin/psql'
const sql = (q) => { const r = spawnSync(PSQL, ['-h', 'localhost', '-p', '55432', '-U', 'postgres', '-d', 'tellex_demo', '-At', '-v', 'ON_ERROR_STOP=1', '-c', q], { encoding: 'utf8' }); if (r.status !== 0) throw new Error('sql: ' + r.stderr); return r.stdout.trim() }
const stateFile = path.join(here, '.run', 'polish.json')
const state = fs.existsSync(stateFile) ? JSON.parse(fs.readFileSync(stateFile, 'utf8')) : {}
const save = () => fs.writeFileSync(stateFile, JSON.stringify(state))
const SKIP = "'accounts','sessions','staff_sessions','devices','device_codes','otp_requests','invites','businesses','outlets','customers','staff','menu_items','msg_blocked','msg_inbound','msg_outbox','live_tickets'"

// Every timestamp column of every table the seed wrote, mapped from the real seconds it was made in to a clock time in the restaurant's day.
const FN = `CREATE OR REPLACE FUNCTION pg_temp.spread(ts timestamptz, o timestamptz, c timestamptz, base_date date, kind int) RETURNS timestamptz AS $f$
DECLARE u double precision; h double precision;
BEGIN
  IF ts IS NULL THEN RETURN NULL; END IF;
  u := GREATEST(0, LEAST(1, extract(epoch FROM (ts - o)) / GREATEST(1, extract(epoch FROM (c - o)))));
  IF kind = 0 THEN
    h := CASE WHEN u < 0.05 THEN 10.75 + (u / 0.05) * 1.25
              WHEN u < 0.45 THEN 12.0 + ((u - 0.05) / 0.40) * 3.0
              WHEN u < 0.52 THEN 15.0 + ((u - 0.45) / 0.07) * 4.0
              WHEN u < 0.95 THEN 19.0 + ((u - 0.52) / 0.43) * 3.5
              ELSE 22.5 + ((u - 0.95) / 0.05) * 0.7 END;
  ELSIF kind = 1 THEN h := 10.7 + u * 3.0;
  ELSE h := 13.75 + u * 0.9;
  END IF;
  RETURN (base_date + make_interval(secs => h * 3600)) AT TIME ZONE 'Asia/Kolkata';
END $f$ LANGUAGE plpgsql IMMUTABLE;`

const APPLY = `DO $$ DECLARE w record; r record; sets text; keycol text; BEGIN
  FOR w IN SELECT * FROM win ORDER BY o LOOP
    FOR r IN SELECT table_name, (array_agg(column_name ORDER BY ordinal_position))[1] AS first_col FROM information_schema.columns
             WHERE table_schema='public' AND data_type LIKE 'timestamp%' AND table_name NOT IN (${SKIP}) GROUP BY table_name LOOP
      SELECT string_agg(format('%I = pg_temp.spread(%I, %L, %L, %L, %s)', column_name, column_name, w.o, w.c, w.d, w.kind), ', ') INTO sets
        FROM information_schema.columns WHERE table_schema='public' AND table_name=r.table_name AND data_type LIKE 'timestamp%';
      keycol := CASE WHEN EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name=r.table_name AND column_name='created_at') THEN 'created_at' ELSE r.first_col END;
      EXECUTE format('UPDATE %I SET %s WHERE %I >= %L AND %I <= %L', r.table_name, sets, keycol, w.o - interval '2 seconds', keycol, w.c + interval '5 seconds');
    END LOOP;
  END LOOP; END $$;`

const cmd = process.argv[2]
if (cmd === 'history') {
  if (state.history) { console.log('history already spread'); process.exit(0) }
  sql(`SET session_replication_role = replica; ${FN}
    CREATE TEMP TABLE win AS SELECT opened_at AS o,
        COALESCE(closed_at, GREATEST((SELECT max(created_at) FROM bills), (SELECT max(received_at) FROM agg_orders), (SELECT max(created_at) FROM customer_receipts))) AS c,
        ((opened_at AT TIME ZONE 'Asia/Kolkata')::date - 1) AS d, 0 AS kind
      FROM work_periods WHERE extract(hour FROM opened_at AT TIME ZONE 'Asia/Kolkata') < 5;
    ${APPLY}
    -- expenses: spent on their own earlier days, in the morning before the shop opens, so no cash leaves today's drawer
    WITH m(no, back) AS (VALUES (1,1),(2,3),(3,4),(4,6),(5,8),(6,12),(7,15),(8,18),(9,20),(10,24))
      UPDATE expense_vouchers v SET spent_at = (((now() AT TIME ZONE 'Asia/Kolkata')::date - m.back) + time '08:30') AT TIME ZONE 'Asia/Kolkata', work_period_id = NULL FROM m WHERE v.voucher_no = m.no;
    UPDATE ledger_entries l SET at = v.spent_at FROM expense_vouchers v WHERE l.ref_type = 'EXPENSE' AND l.ref_id = v.id::text;`)
  // the one table still eating started a quarter of an hour ago, not at the end of the spread-out day
  const run = seed().running
  if (run) sql(`SET session_replication_role = replica;
    UPDATE orders SET created_at = now() - interval '14 minutes', updated_at = now() - interval '9 minutes' WHERE id = '${run}';
    UPDATE order_items SET created_at = now() - interval '14 minutes' WHERE order_id = '${run}';
    UPDATE kots SET created_at = now() - interval '14 minutes' WHERE order_id = '${run}';`)
  state.watermark = sql('SELECT now()')
  state.history = true; save(); console.log('history spread; watermark', state.watermark)
} else if (cmd === 'printers') {
  const W = await login(lib.PHONES.shots, 'Asha Verma')
  const { outlet: o } = seed()
  const devs = await must('GET', `/v1/outlets/${o}/registered-devices`, null, W)
  const front = devs.find((d) => d.label === 'C1') ?? devs.find((d) => d.kind === 'COUNTER')
  const have = await must('GET', `/v1/outlets/${o}/printers`, null, W)
  if (have.length) { console.log('printers exist:', have.map((p) => p.name).join(', ')) } else {
    const kp = await must('POST', `/v1/outlets/${o}/printers`, { id: null, name: 'Kitchen printer', connection: 'NETWORK', address: '192.168.1.60', port: 9100, paperMm: 80, stationDeviceId: front.id, isBillPrinter: false, active: true }, W)
    const bp = await must('POST', `/v1/outlets/${o}/printers`, { id: null, name: 'Bill printer (counter)', connection: 'NETWORK', address: '192.168.1.61', port: 9100, paperMm: 80, stationDeviceId: front.id, isBillPrinter: true, active: true }, W)
    const menu = await must('GET', `/v1/outlets/${o}/menu`, null, W)
    for (const k of menu.kitchens) await must('POST', `/v1/outlets/${o}/outlet-kitchens`, { kitchenId: k.id, printerId: kp.id, printKot: true, showOnScreen: true }, W)
    console.log('printers added', kp.id, bp.id)
  }
  sql(`UPDATE print_jobs SET status = 'PRINTED', error = '', printed_at = created_at WHERE status IN ('NO_PRINTER','WAITING','FAILED','PRINTING')`)
} else if (cmd === 'settle') {
  console.log('settled', sql(`WITH u AS (UPDATE print_jobs SET status = 'PRINTED', error = '', printed_at = created_at, lease_until = NULL WHERE status IN ('NO_PRINTER','WAITING','FAILED','PRINTING') RETURNING 1) SELECT count(*) FROM u`))
} else { console.log('usage: polish-demo.mjs history|printers|settle'); process.exit(1) }
