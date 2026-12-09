/* Tellex POS browser screens — shared helpers. Plain ES2017 so older PC/TV browsers work. */
(function (w) {
  'use strict';
  var TX = {};
  w.TX = TX;

  // ---------- language ----------
  TX.lang = (function () { try { return localStorage.getItem('tx.lang') || 'en'; } catch (e) { return 'en'; } })();
  TX.t = function (en, hi) { return TX.lang === 'hi' && hi ? hi : en; };
  TX.m = function (msg) { return msg ? (TX.lang === 'hi' && msg.hi ? msg.hi : msg.en) : ''; };
  TX.setLang = function (l) { TX.lang = l; try { localStorage.setItem('tx.lang', l); } catch (e) {} location.reload(); };
  TX.langButton = function () {
    var b = el('button', 'btn-bar', TX.lang === 'hi' ? 'English' : 'हिंदी');
    b.onclick = function () { TX.setLang(TX.lang === 'hi' ? 'en' : 'hi'); };
    return b;
  };

  // ---------- DOM ----------
  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined && text !== null) e.textContent = text; return e; }
  TX.el = el;
  TX.$ = function (id) { return document.getElementById(id); };
  TX.esc = function (s) { return String(s === undefined || s === null ? '' : s).replace(/[&<>"']/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]; }); };
  TX.clear = function (e) { while (e.firstChild) e.removeChild(e.firstChild); return e; };

  // ---------- formatting ----------
  TX.money = function (p, noSym) {
    var neg = p < 0; p = Math.abs(Math.round(p || 0));
    var r = Math.floor(p / 100), ps = p % 100, s = String(r);
    if (s.length > 3) { var last = s.slice(-3), rest = s.slice(0, -3); s = rest.replace(/\B(?=(\d{2})+(?!\d))/g, ',') + ',' + last; }
    return (neg ? '-' : '') + (noSym ? '' : '₹') + s + '.' + (ps < 10 ? '0' : '') + ps;
  };
  TX.rupees = function (p) { var s = TX.money(p); return s.slice(-3) === '.00' ? s.slice(0, -3) : s; };
  TX.parseMoney = function (txt) {
    var t = String(txt || '').replace(/[₹,\s]/g, '');
    if (!/^\d{1,9}(\.\d{0,2})?$/.test(t)) return null;
    var parts = t.split('.'); return parseInt(parts[0], 10) * 100 + (parts[1] ? parseInt((parts[1] + '0').slice(0, 2), 10) : 0);
  };
  TX.mins = function (since, now) { return Math.max(0, Math.floor(((now || Date.now()) - since) / 60000)); };
  TX.time = function (ms) { var d = new Date(ms); var h = d.getHours(), m = d.getMinutes(); return (h % 12 || 12) + ':' + (m < 10 ? '0' : '') + m + (h < 12 ? ' AM' : ' PM'); };
  TX.uuid = function () {
    var b = new Uint8Array(16); (w.crypto || w.msCrypto).getRandomValues(b);
    b[6] = (b[6] & 15) | 64; b[8] = (b[8] & 63) | 128;
    var h = Array.prototype.map.call(b, function (x) { return (x + 256).toString(16).slice(1); }).join('');
    return h.slice(0, 8) + '-' + h.slice(8, 12) + '-' + h.slice(12, 16) + '-' + h.slice(16, 20) + '-' + h.slice(20);
  };
  TX.typeLabel = function (t) {
    return ({ DINE_IN: TX.t('Dine-in', 'डाइन-इन'), TAKEAWAY: TX.t('Takeaway', 'पार्सल'), DELIVERY: TX.t('Delivery', 'होम डिलीवरी'),
      SWIGGY: 'Swiggy', ZOMATO: 'Zomato', EXPRESS: TX.t('Quick bill', 'क्विक बिल') })[t] || t;
  };

  // ---------- toast ----------
  var toastTimer;
  TX.toast = function (msg, isErr) {
    var t = TX.$('toast'); if (!t) { t = el('div'); t.id = 'toast'; document.body.appendChild(t); }
    t.textContent = msg; t.className = isErr ? 'err' : ''; t.classList.remove('hidden');
    clearTimeout(toastTimer); toastTimer = setTimeout(function () { t.classList.add('hidden'); }, isErr ? 6000 : 3000);
  };

  // ---------- API ----------
  TX.api = function (method, path, body) {
    var opt = { method: method, credentials: 'same-origin', headers: { 'X-Tellex': '1' } };
    if (body !== undefined) { opt.headers['Content-Type'] = 'application/json'; opt.body = JSON.stringify(body); }
    return fetch(path, opt).then(function (r) {
      return r.text().then(function (txt) {
        var data = null; try { data = txt ? JSON.parse(txt) : null; } catch (e) {}
        if (r.ok) return data;
        var err = new Error(data && data.error ? TX.m(data.error) : TX.t('Request failed', 'अनुरोध विफल'));
        err.status = r.status; err.code = data && data.code; err.data = data;
        if (err.code === 'LOGIN' && TX.onLoginLost) TX.onLoginLost();
        if (err.code === 'PAIR') { location.href = '/'; }
        throw err;
      });
    }, function () {
      var e = new Error(TX.t('Cannot reach the main device. Check WiFi.', 'मुख्य डिवाइस से संपर्क नहीं। WiFi जाँचें।')); e.network = true; throw e;
    });
  };
  TX.fail = function (e) { TX.toast(e && e.message ? e.message : String(e), true); };

  // ---------- live updates ----------
  TX.live = function (onTopics) {
    var delay = 1000, ws, banner;
    function setOnline(on) {
      if (on) { if (banner) { banner.remove(); banner = null; } return; }
      if (!banner) { banner = el('div', 'offline', TX.t('Reconnecting to the main device…', 'मुख्य डिवाइस से दोबारा जुड़ रहे हैं…')); document.body.appendChild(banner); }
    }
    function open() {
      try { ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws'); } catch (e) { return retry(); }
      ws.onopen = function () { delay = 1000; setOnline(true); onTopics(['hello']); };
      ws.onmessage = function (ev) { try { var m = JSON.parse(ev.data); if (m.t) onTopics(m.t); } catch (e) {} };
      ws.onclose = function (ev) { setOnline(false); if (ev.code === 4401) { location.href = '/'; return; } retry(); };
      ws.onerror = function () { try { ws.close(); } catch (e) {} };
    }
    function retry() { setTimeout(open, delay); delay = Math.min(delay * 2, 15000); }
    open();
  };

  // ---------- hello / pairing ----------
  TX.hello = function () { return TX.api('GET', '/api/hello'); };

  // ---------- Zomato / Swiggy orders: banner + repeating alarm on every screen ----------
  var OL = { list: [], bar: null, timer: null, audio: null, actor: false };
  function beep() {
    try {
      if (!OL.audio) OL.audio = new (window.AudioContext || window.webkitAudioContext)();
      if (OL.audio.state === 'suspended') return false;
      var t = OL.audio.currentTime;
      [0, 0.25, 0.5].forEach(function (d, i) {
        var o = OL.audio.createOscillator(), g = OL.audio.createGain();
        o.frequency.value = i === 1 ? 1320 : 880; g.gain.setValueAtTime(0.0001, t + d); g.gain.exponentialRampToValueAtTime(0.4, t + d + 0.02); g.gain.exponentialRampToValueAtTime(0.0001, t + d + 0.2);
        o.connect(g); g.connect(OL.audio.destination); o.start(t + d); o.stop(t + d + 0.22);
      });
      return true;
    } catch (e) { return false; }
  }
  /** Shows unanswered online orders and rings until every one is accepted or rejected. [actor]: this page may act (staff logged in). */
  TX.online = function (actor) {
    OL.actor = actor;
    return TX.api('GET', '/api/online').then(function (list) { OL.list = list || []; renderOnline(); }, function () {});
  };
  function renderOnline() {
    var waiting = OL.list.filter(function (o) { return o.state === 'NEW'; });
    if (!OL.bar) { OL.bar = el('div', 'online-bar'); document.body.appendChild(OL.bar); }
    TX.clear(OL.bar);
    OL.bar.style.display = waiting.length ? 'flex' : 'none';
    if (waiting.length) {
      OL.bar.appendChild(el('b', null, waiting.length + ' ' + TX.t('new online order' + (waiting.length > 1 ? 's' : ''), 'नए ऑनलाइन ऑर्डर')));
      if (!beep()) { var s = el('button', 'btn', TX.t('Tap to turn on sound', 'आवाज़ चालू करें')); s.onclick = function () { if (OL.audio) OL.audio.resume(); beep(); }; OL.bar.appendChild(s); }
      var open = el('button', 'btn pay', TX.t('Open', 'खोलें')); open.onclick = TX.onlineDialog; OL.bar.appendChild(open);
      if (!OL.timer) OL.timer = setInterval(function () { if (OL.list.some(function (o) { return o.state === 'NEW'; })) beep(); }, 4000);
    } else if (OL.timer) { clearInterval(OL.timer); OL.timer = null; }
    // Tellex POS for Windows: desktop notification, taskbar flash and window pop-up for new orders
    if (window.tellexDesktop) {
      try {
        window.tellexDesktop.attention(waiting.length, waiting.map(function (o) {
          return { id: o.id, platform: o.platform, summary: o.externalId + ' · ' + TX.rupees(o.total) + (o.lines.length ? ' · ' + o.lines.slice(0, 3).join(', ') : '') };
        }));
      } catch (e) { /* the page works the same without the desktop app */ }
    }
  }
  TX.onlineDialog = function () {
    TX.dialog(TX.t('Online orders', 'ऑनलाइन ऑर्डर'), function (d, close) {
      var box = el('div', 'online-list'); d.appendChild(box);
      function act(path, body) { return TX.api('POST', path, body).then(function () { return TX.online(OL.actor); }).then(draw, TX.fail); }
      function draw() {
        TX.clear(box);
        var show = OL.list.filter(function (o) { return o.state === 'NEW' || o.state === 'ACCEPTED'; });
        if (!show.length) box.appendChild(el('p', 'muted', TX.t('No orders waiting.', 'कोई ऑर्डर बाकी नहीं।')));
        show.forEach(function (o) {
          var c = el('div', 'online-card' + (o.state === 'NEW' ? ' new' : ''));
          c.appendChild(el('b', null, o.platform + ' · ' + o.externalId + ' · ' + TX.rupees(o.total)));
          var left = o.acceptBy ? Math.max(0, Math.round((o.acceptBy - Date.now()) / 1000)) : null;
          c.appendChild(el('div', 'muted', TX.time(o.receivedAt) + (o.state === 'NEW' && left !== null ? ' · ' + TX.t(left + ' s left to accept', left + ' सेकंड बाकी') : o.actedBy ? ' · ' + o.actedBy : '')));
          o.lines.forEach(function (l) { c.appendChild(el('div', null, l)); });
          if (o.note) c.appendChild(el('div', 'muted', '» ' + o.note));
          if (o.issue) c.appendChild(el('div', 'err', o.issue));
          var row = el('div', 'row'); row.style.marginTop = '8px';
          if (OL.actor && o.state === 'NEW') {
            [10, 15, 20, 30, 45].forEach(function (m) { var b = el('button', 'btn pay', TX.t('Accept · ' + m + ' min', 'स्वीकार · ' + m + ' मिनट')); b.onclick = function () { act('/api/online/accept', { id: o.id, prepMinutes: m }); }; row.appendChild(b); });
            var rj = el('button', 'btn', TX.t('Reject', 'अस्वीकार'));
            rj.onclick = function () { var why = prompt(TX.t('Reason to reject (e.g. Item out of stock)', 'अस्वीकार का कारण (जैसे आइटम खत्म)')); if (why) act('/api/online/reject', { id: o.id, reason: why }); };
            row.appendChild(rj);
          }
          if (OL.actor && o.state === 'ACCEPTED') { var rd = el('button', 'btn info', TX.t('Food ready', 'खाना तैयार')); rd.onclick = function () { act('/api/online/ready', { id: o.id }); }; row.appendChild(rd); }
          c.appendChild(row); box.appendChild(c);
        });
        var cl = el('button', 'btn', TX.t('Close', 'बंद करें')); cl.onclick = close; box.appendChild(cl);
      }
      draw();
    });
  };

  // ---------- dialogs ----------
  TX.dialog = function (title, build) {
    var scrim = el('div', 'scrim'), d = el('div', 'dialog');
    d.appendChild(el('h3', null, title)); scrim.appendChild(d);
    var close = function () { scrim.remove(); document.removeEventListener('keydown', onKey, true); };
    function onKey(e) { if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); close(); } }
    document.addEventListener('keydown', onKey, true);
    build(d, close); document.body.appendChild(scrim);
    return close;
  };

  /** PIN pad bound to keyboard digits too. resolve(pin) on full length. */
  TX.pinPad = function (box, len, onDone) {
    var pin = '', dots = el('div', 'pin-dots'), pad = el('div', 'pad');
    for (var i = 0; i < len; i++) dots.appendChild(el('span'));
    function render() { Array.prototype.forEach.call(dots.children, function (s, i) { s.className = i < pin.length ? 'on' : ''; }); }
    function press(k) {
      if (k === 'del') pin = pin.slice(0, -1); else if (pin.length < len) pin += k;
      render(); if (pin.length === len) { var p = pin; pin = ''; setTimeout(render, 150); onDone(p); }
    }
    ['1', '2', '3', '4', '5', '6', '7', '8', '9', 'del', '0', 'ok'].forEach(function (k) {
      var b = el('button', null, k === 'del' ? '⌫' : k === 'ok' ? '' : k); b.type = 'button';
      if (k === 'ok') b.style.visibility = 'hidden'; else b.onclick = function () { press(k); };
      pad.appendChild(b);
    });
    box.appendChild(dots); box.appendChild(pad);
    var onKey = function (e) { if (/^[0-9]$/.test(e.key)) { e.preventDefault(); press(e.key); } else if (e.key === 'Backspace') { e.preventDefault(); press('del'); } };
    document.addEventListener('keydown', onKey);
    return function () { document.removeEventListener('keydown', onKey); };
  };

  TX.pinLen = function (role) { return role === 'OWNER' ? 6 : 4; };

  /** Staff picks their name and types their PIN. Resolves with hello (incl. user). */
  TX.login = function (mount, needPerm) {
    return new Promise(function (resolve) {
      TX.clear(mount);
      var card = el('div', 'card'); card.style.maxWidth = '760px'; card.style.margin = '30px auto';
      card.appendChild(el('h2', null, TX.t('Who is using this screen?', 'यह स्क्रीन कौन इस्तेमाल कर रहा है?')));
      var people = el('div', 'people'); card.appendChild(people); mount.appendChild(card);
      TX.api('GET', '/api/staff').then(function (list) {
        list.forEach(function (u) {
          var b = el('button', 'person'); b.type = 'button';
          b.appendChild(el('div', 'av', u.name.charAt(0).toUpperCase()));
          b.appendChild(el('div', null, u.name)).style.fontWeight = '700';
          b.appendChild(el('div', 'muted', TX.m(u.roleLabel)));
          b.onclick = function () { ask(u); };
          people.appendChild(b);
        });
      }, TX.fail);
      function ask(u) {
        var stop;
        var close = TX.dialog(TX.t('PIN for ', 'PIN: ') + u.name, function (d, closeFn) {
          var msg = el('div', 'muted', TX.t('Type your PIN', 'अपना PIN डालें')); msg.style.textAlign = 'center'; d.appendChild(msg);
          stop = TX.pinPad(d, TX.pinLen(u.role), function (pin) {
            TX.api('POST', '/api/login', { userId: u.id, pin: pin }).then(function (h) {
              if (needPerm && h.perms.indexOf(needPerm) < 0) { msg.textContent = TX.t('You are not allowed to open this screen.', 'आपको यह स्क्रीन खोलने की अनुमति नहीं है।'); msg.style.color = 'var(--danger)'; TX.api('POST', '/api/logout', {}); return; }
              stop(); closeFn(); resolve(h);
            }, function (e) { msg.textContent = e.message; msg.style.color = 'var(--danger)'; });
          });
        });
        void close;
      }
    });
  };

  /** Manager approval: pick an approver and type their PIN. Resolves with a one-time token. */
  TX.approve = function (perm, label) {
    return TX.api('GET', '/api/approvers?perm=' + encodeURIComponent(perm)).then(function (list) {
      return new Promise(function (resolve, reject) {
        if (!list.length) { reject(new Error(TX.t('No manager is set up to approve this.', 'इसे मंज़ूर करने के लिए कोई मैनेजर नहीं है।'))); return; }
        TX.dialog(TX.t('Manager approval: ', 'मैनेजर की मंज़ूरी: ') + label, function (d, close) {
          var people = el('div', 'people'); d.appendChild(people);
          list.forEach(function (u) {
            var b = el('button', 'person', u.name); b.type = 'button';
            b.onclick = function () {
              TX.clear(d); d.appendChild(el('h3', null, TX.t('PIN for ', 'PIN: ') + u.name));
              var msg = el('div', 'muted', ''); msg.style.textAlign = 'center'; d.appendChild(msg);
              var stop = TX.pinPad(d, TX.pinLen(u.role), function (pin) {
                TX.api('POST', '/api/approve', { userId: u.id, pin: pin, perm: perm }).then(function (r) { stop(); close(); resolve(r.token); },
                  function (e) { msg.textContent = e.message; msg.style.color = 'var(--danger)'; });
              });
            };
            people.appendChild(b);
          });
        });
      });
    });
  };

  /** Logs out after the restaurant's idle-lock time with no keyboard/mouse/touch. */
  TX.idleLock = function (minutes, onLock) {
    var last = Date.now();
    ['keydown', 'mousedown', 'touchstart', 'wheel'].forEach(function (ev) { document.addEventListener(ev, function () { last = Date.now(); }, true); });
    setInterval(function () { if (Date.now() - last > minutes * 60000) { last = Date.now(); TX.api('POST', '/api/logout', {}).then(onLock, onLock); } }, 15000);
  };

  TX.clock = function (node) { function tick() { node.textContent = TX.time(Date.now()); } tick(); setInterval(tick, 15000); };

  TX.licenseBanner = function (hello, mount) {
    var l = hello.license; if (!l || !l.attention) return;
    var b = el('div', 'banner ' + (l.urgent ? 'bad' : 'warn'), TX.m(l.headline));
    mount.parentNode.insertBefore(b, mount);
  };
})(window);
