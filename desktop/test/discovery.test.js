'use strict';
const test = require('node:test');
const assert = require('node:assert');
const http = require('http');
const d = require('../src/discovery');

function fakeTablet(handler) {
  return new Promise((resolve) => {
    const s = http.createServer(handler);
    s.listen(0, '127.0.0.1', () => resolve(s));
  });
}

test('only restaurant-network addresses are accepted', () => {
  for (const ip of ['192.168.1.20', '10.0.0.5', '172.16.4.1', '172.31.255.1', '127.0.0.1']) assert.ok(d.isPrivateIPv4(ip), ip);
  for (const ip of ['8.8.8.8', '172.32.0.1', '192.169.1.1', 'example.com', '1.2.3', '::1', '']) assert.ok(!d.isPrivateIPv4(ip), ip);
});

test('typed addresses are cleaned up', () => {
  assert.strictEqual(d.normalizeAddress('192.168.1.20'), 'http://192.168.1.20:8686');
  assert.strictEqual(d.normalizeAddress(' http://192.168.1.20:8686/billing.html '), 'http://192.168.1.20:8686');
  assert.strictEqual(d.normalizeAddress('192.168.1.20:9000'), 'http://192.168.1.20:9000');
  assert.strictEqual(d.normalizeAddress('evil.com'), null);
  assert.strictEqual(d.normalizeAddress('8.8.8.8'), null);
  assert.strictEqual(d.normalizeAddress('192.168.1.20:99999'), null);
  assert.strictEqual(d.normalizeAddress(''), null);
});

test('probe recognises a Tellex tablet and nothing else', async () => {
  const good = await fakeTablet((req, res) => {
    assert.strictEqual(req.url, '/api/hello');
    res.setHeader('Content-Type', 'application/json');
    res.end(JSON.stringify({ app: 'Tellex POS', restaurant: 'Test Dhaba', box: 'abc123', version: '2.2.0', paired: false }));
  });
  const other = await fakeTablet((req, res) => { res.end('{"app":"Something else"}'); });
  const broken = await fakeTablet((req, res) => { res.end('not json'); });
  const slow = await fakeTablet(() => { /* never answers */ });
  try {
    const h = await d.probe(`http://127.0.0.1:${good.address().port}`);
    assert.deepStrictEqual(h, { url: `http://127.0.0.1:${good.address().port}`, restaurant: 'Test Dhaba', box: 'abc123', version: '2.2.0', paired: false });
    assert.strictEqual(await d.probe(`http://127.0.0.1:${other.address().port}`), null);
    assert.strictEqual(await d.probe(`http://127.0.0.1:${broken.address().port}`), null);
    const t = Date.now();
    assert.strictEqual(await d.probe(`http://127.0.0.1:${slow.address().port}`, 300), null);
    assert.ok(Date.now() - t < 2000, 'times out');
    assert.strictEqual(await d.probe('http://8.8.8.8:8686'), null, 'never leaves the local network');
    assert.strictEqual(await d.probe('not a url'), null);
  } finally { [good, other, broken, slow].forEach((s) => s.close()); slow.closeAllConnections && slow.closeAllConnections(); }
});

test('scan finds tablets and reports them as they answer', async () => {
  const s = await fakeTablet((req, res) => res.end(JSON.stringify({ app: 'Tellex POS', restaurant: 'R', box: 'b' })));
  try {
    const seen = [];
    const found = await d.scan(['127.0.0'], { port: s.address().port, concurrency: 64, timeoutMs: 300, onFound: (r) => seen.push(r.url) });
    assert.ok(found.some((r) => r.url === `http://127.0.0.1:${s.address().port}`));
    assert.deepStrictEqual(seen, found.map((r) => r.url));
  } finally { s.close(); }
});

test('local networks: private, non-internal IPv4 only', () => {
  const ifaces = {
    lo: [{ family: 'IPv4', address: '127.0.0.1', internal: true }],
    wifi: [{ family: 'IPv4', address: '192.168.1.34', internal: false }, { family: 'IPv6', address: 'fe80::1', internal: false }],
    vpn: [{ family: 'IPv4', address: '100.64.0.2', internal: false }],
    eth: [{ family: 4, address: '10.0.5.9', internal: false }, { family: 'IPv4', address: '169.254.3.3', internal: false }],
  };
  assert.deepStrictEqual(d.localPrefixes(ifaces), ['192.168.1', '10.0.5']);
});
