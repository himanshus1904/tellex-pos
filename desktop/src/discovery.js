'use strict';
// Finding the restaurant's main tablet on the local network. Two ways, used together:
//  1. mDNS / Bonjour: the tablet advertises "_tellexpos._tcp" with its box id (fast, but some routers and Windows
//     firewalls block it).
//  2. A scan of this computer's own /24 network(s) for port 8686 answering /api/hello (always works on a flat LAN).
// Only private addresses are ever contacted, and only over the restaurant's own network.

const http = require('http');
const os = require('os');
const net = require('net');

const PORT = 8686;

/** True for addresses on a restaurant network: 10/8, 172.16/12, 192.168/16, 169.254/16, 127/8. */
function isPrivateIPv4(ip) {
  if (!net.isIPv4(ip)) return false;
  const [a, b] = ip.split('.').map(Number);
  return a === 10 || a === 127 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 169 && b === 254);
}

/** "http://192.168.1.20:8686" from what a person typed ("192.168.1.20", "192.168.1.20:8686", "http://…/"), or null. */
function normalizeAddress(input) {
  let s = String(input || '').trim().replace(/^https?:\/\//i, '').replace(/\/.*$/, '');
  if (!s) return null;
  let [host, port] = s.split(':');
  port = port === undefined || port === '' ? PORT : Number(port);
  if (!Number.isInteger(port) || port < 1 || port > 65535) return null;
  if (!isPrivateIPv4(host)) return null;
  return `http://${host}:${port}`;
}

/** GET /api/hello on [base]; resolves the tablet's identity or null. Never rejects. */
function probe(base, timeoutMs = 1500) {
  return new Promise((resolve) => {
    let url;
    try { url = new URL('/api/hello', base); } catch (e) { return resolve(null); }
    if (url.protocol !== 'http:' || !isPrivateIPv4(url.hostname)) return resolve(null);
    const req = http.get({ host: url.hostname, port: url.port || 80, path: '/api/hello', timeout: timeoutMs, headers: { Accept: 'application/json', Host: url.host } }, (res) => {
      if (res.statusCode !== 200) { res.resume(); return resolve(null); }
      let body = '';
      res.setEncoding('utf8');
      res.on('data', (c) => { body += c; if (body.length > 64 * 1024) req.destroy(); });
      res.on('end', () => {
        try {
          const h = JSON.parse(body);
          if (!h || h.app !== 'Tellex POS') return resolve(null);
          resolve({ url: `http://${url.host}`, restaurant: String(h.restaurant || ''), box: String(h.box || ''), version: String(h.version || ''), paired: !!h.paired });
        } catch (e) { resolve(null); }
      });
    });
    req.on('timeout', () => req.destroy());
    req.on('error', () => resolve(null));
  });
}

/** This computer's private IPv4 networks as /24 prefixes ("192.168.1"), at most [max]. */
function localPrefixes(ifaces = os.networkInterfaces(), max = 3) {
  const out = [];
  for (const list of Object.values(ifaces)) {
    for (const a of list || []) {
      if (a.family !== 'IPv4' && a.family !== 4) continue;
      if (a.internal || !isPrivateIPv4(a.address) || a.address.startsWith('169.254.')) continue;
      const p = a.address.split('.').slice(0, 3).join('.');
      if (!out.includes(p)) out.push(p);
    }
  }
  return out.slice(0, max);
}

/** Probes every host of each /24 with limited concurrency. [onFound] is called as tablets answer. */
async function scan(prefixes, { port = PORT, concurrency = 48, timeoutMs = 900, onFound = () => {}, signal } = {}) {
  const targets = [];
  for (const p of prefixes) for (let i = 1; i <= 254; i++) targets.push(`http://${p}.${i}:${port}`);
  const found = [];
  let next = 0;
  async function worker() {
    while (next < targets.length && !(signal && signal.aborted)) {
      const t = targets[next++];
      const r = await probe(t, timeoutMs);
      if (r) { found.push(r); onFound(r); }
    }
  }
  await Promise.all(Array.from({ length: Math.min(concurrency, targets.length) }, worker));
  return found;
}

/** mDNS browse for [ms]; resolves [{url, restaurant, box}]. Missing module or blocked network → empty list. */
function mdns(ms = 2500, onFound = () => {}) {
  return new Promise((resolve) => {
    let Bonjour;
    try { ({ Bonjour } = require('bonjour-service')); } catch (e) { return resolve([]); }
    const found = new Map();
    let b;
    try { b = new Bonjour(); } catch (e) { return resolve([]); }
    const browser = b.find({ type: 'tellexpos', protocol: 'tcp' }, (s) => {
      const ip = (s.addresses || []).find(isPrivateIPv4);
      if (!ip) return;
      const r = { url: `http://${ip}:${s.port || PORT}`, restaurant: String(s.name || '').replace(/^Tellex POS\s*/, ''), box: String((s.txt && s.txt.box) || '') };
      if (!found.has(r.url)) { found.set(r.url, r); onFound(r); }
    });
    setTimeout(() => { try { browser.stop(); b.destroy(); } catch (e) {} resolve([...found.values()]); }, ms);
  });
}

/**
 * Everything on the network, confirmed by /api/hello (mDNS answers are verified too, so a spoofed advert alone
 * cannot redirect the app). [box]: stop early once that tablet is found.
 */
async function discover({ box = '', onFound = () => {}, mdnsMs = 2500 } = {}) {
  const seen = new Map();
  const ctl = new AbortController();
  const add = (r) => {
    if (!r || seen.has(r.url)) return;
    seen.set(r.url, r); onFound(r);
    if (box && r.box === box) ctl.abort();
  };
  const checks = [];
  const viaMdns = mdns(mdnsMs, (r) => { checks.push(probe(r.url).then(add)); });
  const viaScan = scan(localPrefixes(), { onFound: add, signal: ctl.signal });
  await Promise.all([viaMdns, viaScan]);
  await Promise.all(checks);
  return [...seen.values()];
}

module.exports = { PORT, isPrivateIPv4, normalizeAddress, probe, localPrefixes, scan, mdns, discover };
