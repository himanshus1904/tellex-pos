'use strict';
// The only bridge between pages and the desktop. Pages get a few plain functions; no Node, no Electron objects.
const { contextBridge, ipcRenderer } = require('electron');

function cleanOrders(list) {
  if (!Array.isArray(list)) return [];
  return list.slice(0, 20).map((o) => ({
    id: String(o && o.id != null ? o.id : '').slice(0, 40),
    platform: String((o && o.platform) || '').slice(0, 20),
    summary: String((o && o.summary) || '').slice(0, 160),
  }));
}

contextBridge.exposeInMainWorld('tellexDesktop', {
  /** Tablet pages: how many online orders are waiting, and which (for one notification per new order). */
  attention: (count, orders) => ipcRenderer.send('tellex:attention', Number(count) | 0, cleanOrders(orders)),
  // connect page only (refused by the app for any other page)
  discover: () => ipcRenderer.invoke('tellex:discover'),
  onFound: (cb) => { ipcRenderer.removeAllListeners('tellex:found'); ipcRenderer.on('tellex:found', (_e, r) => cb(r)); },
  check: (address) => ipcRenderer.invoke('tellex:check', String(address).slice(0, 80)),
  use: (address) => ipcRenderer.invoke('tellex:use', String(address).slice(0, 80)),
  retry: () => ipcRenderer.invoke('tellex:retry'),
});
