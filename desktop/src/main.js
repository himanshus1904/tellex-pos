'use strict';
// Tellex POS for Windows: a thin window onto the restaurant's main tablet. All data, printing and rules stay on the
// tablet; this app finds it on the WiFi, shows its billing / kitchen / counter screens, and makes sure a Zomato or
// Swiggy order is never missed on the counter PC (sound even when minimised, desktop notification, taskbar flash).

const { app, BrowserWindow, Menu, Notification, Tray, ipcMain, nativeImage, session, shell } = require('electron');
const fs = require('fs');
const path = require('path');
const { pathToFileURL } = require('url');
const disc = require('./discovery');

const APP_ID = 'in.tellex.pos.desktop';
const PARTITION = 'persist:tellex';
const WATCH_MS = 15000;

// Sound must play without a click: an order alarm cannot wait for someone to touch the screen first.
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');
app.setAppUserModelId(APP_ID);

if (!app.requestSingleInstanceLock()) { app.quit(); }

let win = null;
let tray = null;
let quitting = false;
let cfg = { server: '', box: '', restaurant: '', startWithWindows: true, trayHintShown: false };
let pending = 0;
let notified = new Set();
let failures = 0;
let watchTimer = null;
let relocating = false;

// ---------------- settings (atomic write: a power cut never leaves a half-written file) ----------------
const cfgPath = () => path.join(app.getPath('userData'), 'config.json');
function loadCfg() {
  try { cfg = Object.assign(cfg, JSON.parse(fs.readFileSync(cfgPath(), 'utf8'))); } catch (e) { /* first run */ }
  if (cfg.server && !disc.normalizeAddress(cfg.server)) cfg.server = '';
}
function saveCfg() {
  const tmp = cfgPath() + '.tmp';
  fs.mkdirSync(path.dirname(tmp), { recursive: true });
  fs.writeFileSync(tmp, JSON.stringify(cfg, null, 2));
  fs.renameSync(tmp, cfgPath());
}

function serverOrigin() { try { return new URL(cfg.server).origin; } catch (e) { return ''; } }
const connectPage = () => path.join(__dirname, 'connect.html');

function isConnectUrl(u) { try { const a = new URL(u), b = pathToFileURL(connectPage()); return a.protocol === 'file:' && a.pathname === b.pathname; } catch (e) { return false; } }

/** Pages may only be the tablet's own (same origin) or our local connect page. */
function allowedUrl(u) {
  try {
    const url = new URL(u);
    if (url.protocol === 'file:') return isConnectUrl(u);
    return url.protocol === 'http:' && url.origin === serverOrigin() && disc.isPrivateIPv4(url.hostname);
  } catch (e) { return false; }
}

// ---------------- window ----------------
function createWindow() {
  win = new BrowserWindow({
    width: 1280, height: 800, minWidth: 900, minHeight: 600, show: false, title: 'Tellex POS',
    icon: path.join(__dirname, '..', 'assets', 'icon.png'), autoHideMenuBar: true, backgroundColor: '#F4F6FB',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'), partition: PARTITION,
      contextIsolation: true, sandbox: true, nodeIntegration: false, webviewTag: false, spellcheck: false,
      backgroundThrottling: false,   // timers and the alarm keep running while minimised
    },
  });
  win.once('ready-to-show', () => { if (!process.argv.includes('--hidden')) win.show(); });
  win.on('close', (e) => {
    if (quitting) return;
    // closing would silence the order alarm, so the app keeps running in the tray
    e.preventDefault(); win.hide();
    if (!cfg.trayHintShown && Notification.isSupported()) {
      new Notification({ title: 'Tellex POS is still running', body: 'It stays in the tray so Zomato / Swiggy orders still ring. Right-click the tray icon to quit.' }).show();
      cfg.trayHintShown = true; saveCfg();
    }
  });
  win.on('focus', () => win.flashFrame(false));
  win.webContents.on('did-fail-load', (_e, code, _desc, url, isMain) => {
    if (!isMain || code === -3 /* aborted by a newer navigation */) return;
    if (url && url.startsWith('http')) showConnect('lost');
  });
  win.webContents.on('render-process-gone', () => setTimeout(() => openServer(), 2000));
  if (cfg.server) openServer(); else showConnect('first');
}

function showConnect(mode) {
  stopWatch();
  win.loadFile(connectPage(), { query: { mode, box: cfg.box, restaurant: cfg.restaurant, last: cfg.server } });
}

function openServer() {
  if (!cfg.server) return showConnect('first');
  failures = 0;
  win.loadURL(cfg.server + '/').catch(() => {});
  startWatch();
}

// ---------------- the tablet's address can change (DHCP): find the same tablet again by its box id ----------------
function startWatch() {
  stopWatch();
  watchTimer = setInterval(async () => {
    if (relocating || !cfg.server) return;
    const h = await disc.probe(cfg.server, 3000);
    if (h && (!cfg.box || !h.box || h.box === cfg.box)) { failures = 0; return; }
    if (++failures < 3) return;
    relocating = true;
    try {
      const found = (await disc.discover({ box: cfg.box })).find((r) => cfg.box && r.box === cfg.box);
      if (found && found.url !== cfg.server) await moveTo(found);
    } finally { relocating = false; failures = 0; }
  }, WATCH_MS);
}
function stopWatch() { if (watchTimer) clearInterval(watchTimer); watchTimer = null; }

/** Same tablet, new address: carry this computer's pairing over so staff do not have to pair again. */
async function moveTo(found) {
  const ses = session.fromPartition(PARTITION);
  const old = cfg.server;
  if (old) {
    const cookies = await ses.cookies.get({ url: old });
    for (const c of cookies) {
      if (c.name !== 'tlx_dev') continue;   // the device pairing; staff log in again with their PIN
      await ses.cookies.set({ url: found.url, name: c.name, value: c.value, path: '/', httpOnly: true, sameSite: 'strict', expirationDate: c.expirationDate });
    }
  }
  cfg.server = found.url; cfg.box = found.box || cfg.box; cfg.restaurant = found.restaurant || cfg.restaurant; saveCfg();
  openServer();
}

// ---------------- tray ----------------
function buildTray() {
  const icon = nativeImage.createFromPath(path.join(__dirname, '..', 'assets', 'icon.png')).resize({ width: 16, height: 16 });
  tray = new Tray(icon);
  tray.on('click', showWindow);
  refreshTray();
}
function refreshTray() {
  if (!tray) return;
  tray.setToolTip(pending > 0 ? `Tellex POS — ${pending} new online order${pending > 1 ? 's' : ''}` : 'Tellex POS' + (cfg.restaurant ? ' — ' + cfg.restaurant : ''));
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: 'Open Tellex POS', click: showWindow },
    { label: 'Change main device…', click: () => { showWindow(); showConnect('change'); } },
    { type: 'separator' },
    { label: 'Start with Windows', type: 'checkbox', checked: !!cfg.startWithWindows, click: (m) => { cfg.startWithWindows = m.checked; saveCfg(); applyLogin(); } },
    { type: 'separator' },
    { label: 'Quit (online orders will not ring here)', click: () => { quitting = true; app.quit(); } },
  ]));
}
function showWindow() { if (!win) return; if (win.isMinimized()) win.restore(); win.show(); win.focus(); }
function applyLogin() {
  if (process.platform !== 'win32' || !app.isPackaged) return;   // only a real Windows install starts at login
  app.setLoginItemSettings({ openAtLogin: !!cfg.startWithWindows, args: ['--hidden'] });
}

// ---------------- messages from pages ----------------
function fromOurPage(e) { return !!(e.senderFrame && allowedUrl(e.senderFrame.url) && win && e.sender === win.webContents); }
function fromConnectPage(e) { return !!(e.senderFrame && isConnectUrl(e.senderFrame.url) && win && e.sender === win.webContents); }

ipcMain.on('tellex:attention', (e, count, orders) => {
  if (!fromOurPage(e)) return;
  const n = Number.isInteger(count) && count >= 0 && count < 1000 ? count : 0;
  pending = n; refreshTray();
  if (n === 0) { notified = new Set(); win.flashFrame(false); return; }
  const list = Array.isArray(orders) ? orders.slice(0, 20) : [];
  const fresh = list.filter((o) => o && typeof o.id !== 'undefined' && !notified.has(String(o.id)));
  if (!fresh.length) return;
  fresh.forEach((o) => notified.add(String(o.id)));
  // a new order: bring the window up without stealing typing focus, flash the taskbar, and notify
  if (!win.isVisible() || win.isMinimized()) { if (win.isMinimized()) win.restore(); win.showInactive(); }
  if (!win.isFocused()) win.flashFrame(true);
  if (Notification.isSupported()) {
    const o = fresh[0];
    const title = String(o.platform || 'Online').slice(0, 20) + ' order' + (fresh.length > 1 ? ` (+${fresh.length - 1} more)` : '');
    const body = (String(o.summary || '').slice(0, 120) || 'New order waiting to be accepted.');
    const nn = new Notification({ title, body, urgency: 'critical', timeoutType: 'never' });
    nn.on('click', showWindow); nn.show();
  }
});

ipcMain.handle('tellex:discover', async (e) => {
  if (!fromConnectPage(e)) return [];
  return disc.discover({ box: '', onFound: (r) => { if (!e.sender.isDestroyed()) e.sender.send('tellex:found', r); } });
});
ipcMain.handle('tellex:check', async (e, address) => {
  if (!fromConnectPage(e)) return null;
  const base = disc.normalizeAddress(address);
  return base ? disc.probe(base, 3000) : null;
});
ipcMain.handle('tellex:use', async (e, address) => {
  if (!fromConnectPage(e)) return false;
  const base = disc.normalizeAddress(address);
  const h = base && await disc.probe(base, 3000);
  if (!h) return false;
  if (cfg.box && h.box && h.box === cfg.box && cfg.server && cfg.server !== h.url) { await moveTo(h); return true; }
  cfg.server = h.url; cfg.box = h.box; cfg.restaurant = h.restaurant; saveCfg();
  openServer();
  return true;
});
ipcMain.handle('tellex:retry', async (e) => {
  if (!fromConnectPage(e) || !cfg.server) return false;
  const h = await disc.probe(cfg.server, 3000);
  if (h && (!cfg.box || h.box === cfg.box || !h.box)) { openServer(); return true; }
  if (cfg.box) {
    const found = (await disc.discover({ box: cfg.box })).find((r) => r.box === cfg.box);
    if (found) { await moveTo(found); return true; }
  }
  return false;
});

// ---------------- hardening ----------------
app.on('web-contents-created', (_e, contents) => {
  contents.on('will-attach-webview', (ev) => ev.preventDefault());
  contents.setWindowOpenHandler(({ url }) => {
    // links out of the POS (e.g. a help page) open in the normal browser, never inside the app
    if (/^https:\/\//i.test(url)) shell.openExternal(url);
    return { action: 'deny' };
  });
  contents.on('will-navigate', (ev, url) => { if (!allowedUrl(url)) ev.preventDefault(); });
  contents.on('will-redirect', (ev, url) => { if (!allowedUrl(url)) ev.preventDefault(); });
});

app.on('second-instance', showWindow);
app.on('before-quit', () => { quitting = true; });
app.on('window-all-closed', () => { /* stay in the tray */ });

app.whenReady().then(() => {
  loadCfg();
  const ses = session.fromPartition(PARTITION);
  ses.setPermissionRequestHandler((_wc, permission, cb) => cb(permission === 'notifications'));
  ses.setPermissionCheckHandler((_wc, permission) => permission === 'notifications');
  Menu.setApplicationMenu(null);
  applyLogin();
  createWindow();
  buildTray();
});
