# Tellex POS for Windows (v1.4)

A thin desktop window onto the restaurant's main Tellex POS tablet. It holds no restaurant data: billing, printing and every rule stay on the tablet, and this app shows the tablet's own screens (`app/src/main/assets/web`) served on port 8686.

What it adds over a browser tab:
- **Finds the tablet by itself.** It uses mDNS (`_tellexpos._tcp`) and a scan of the PC's own /24 network for `/api/hello`. Only private addresses are contacted.
- **Follows the tablet when its IP changes.** It finds the same tablet again by its `box` id and carries the pairing cookie over, so staff do not pair again.
- **Online orders are never missed.** The alarm plays while minimised (no background throttling, autoplay allowed). A new order also raises a desktop notification, flashes the taskbar and brings the window up without stealing focus. Closing the window keeps the app in the tray.
- **Starts with Windows** (tray menu toggle).

## Security
- Pages run sandboxed with context isolation and no Node. The only bridge is `src/preload.js`.
- Navigation is limited to the tablet's own origin and the local connect page. New windows are denied; https links open in the normal browser.
- Discovery and connect calls are accepted only from the local connect page. Only notification permission is granted.
- Electron fuses: no run-as-Node, no `NODE_OPTIONS` or inspect flags, asar integrity checked. Cookies are encrypted at rest, which protects the pairing token.

## Build

```
npm install
npm test             # discovery unit tests (node:test)
npm start            # run on this machine
npm run dist:win     # dist/TellexPOS-Setup-<version>.exe (x64, NSIS); builds on macOS too
```

**Before giving it to restaurants**, sign the installer with Tellex's Windows code-signing certificate (`CSC_LINK` / `CSC_KEY_PASSWORD` for electron-builder). Unsigned, Windows SmartScreen shows "Unknown publisher".

**Windows support:** Windows 10 and 11, 64-bit only. Current Electron does not run on Windows 7 or 8.

**First start on a PC:** Windows Firewall may ask to allow Tellex POS on private networks. Allow it so the tablet can be found automatically. If it is blocked, typing the tablet's address still works.

**Manual test checklist** (needs a Windows PC and the tablet on the same WiFi):
1. Install, then find and pair the tablet.
2. Bill from the PC.
3. With the window minimised, send an online order: you should hear sound, see a notification and see the taskbar flash.
4. Change the tablet's IP (reconnect its WiFi). The app should reconnect without pairing again.
5. Reboot the PC. The app should start in the tray.
