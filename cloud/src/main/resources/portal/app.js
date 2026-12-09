// Tellex POS owner portal. Plain ES2017, no inline code (strict CSP). All data is written with textContent.
(function () {
  'use strict';
  var S = { me: null, outlets: [], outlet: 'all', range: 'today', view: 'dash', phone: '' };
  var main = document.getElementById('main'), who = document.getElementById('who');

  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined && text !== null) e.textContent = String(text); return e; }
  function clear(n) { while (n.firstChild) n.removeChild(n.firstChild); }
  function rupees(p) { var neg = p < 0; p = Math.abs(p || 0); var r = Math.floor(p / 100), s = String(r), last = s.slice(-3), rest = s.slice(0, -3);
    if (rest) last = rest.replace(/\B(?=(\d{2})+(?!\d))/g, ',') + ',' + last; var paise = p % 100;
    return (neg ? '−' : '') + '₹' + last + (paise ? '.' + String(paise).padStart(2, '0') : ''); }
  function when(ms) { if (!ms) return '—'; return new Date(ms).toLocaleString('en-IN', { day: '2-digit', month: 'short', hour: '2-digit', minute: '2-digit' }); }
  var toastT;
  function toast(msg, err) { var t = document.getElementById('toast'); t.textContent = msg; t.className = err ? 'err' : ''; t.style.display = 'block'; clearTimeout(toastT); toastT = setTimeout(function () { t.style.display = 'none'; }, 4000); }

  function api(method, path, body) {
    var h = { 'Accept': 'application/json' };
    if (method !== 'GET') { h['Content-Type'] = 'application/json'; h['X-Tellex'] = '1'; }
    if (path === '/v1/auth/verify') h['X-Tellex-Portal'] = '1';
    return fetch(path, { method: method, headers: h, credentials: 'same-origin', body: body ? JSON.stringify(body) : undefined }).then(function (r) {
      return r.text().then(function (t) {
        var j = null; try { j = t ? JSON.parse(t) : null; } catch (e) { j = null; }
        if (r.status === 401 && path !== '/v1/auth/verify') { S.me = null; render(); throw new Error('Please sign in again.'); }
        if (!r.ok) throw new Error((j && j.error) || ('Error ' + r.status));
        return j;
      });
    });
  }
  function fail(e) { toast(e.message || String(e), true); }

  // ---------- dates (India time; the browser normally is) ----------
  function dayStart(d) { var x = new Date(d); x.setHours(0, 0, 0, 0); return x.getTime(); }
  function period() {
    var now = new Date(), t = dayStart(now), day = 86400000;
    switch (S.range) {
      case 'yesterday': return [t - day, t - 1];
      case '7': return [t - 6 * day, now.getTime()];
      case '30': return [t - 29 * day, now.getTime()];
      case 'month': return [new Date(now.getFullYear(), now.getMonth(), 1).getTime(), now.getTime()];
      default: return [t, now.getTime()];
    }
  }

  // ---------- sign in ----------
  function loginView() {
    clear(who);
    var c = el('div', 'card narrow');
    c.appendChild(el('h1', null, 'Sign in'));
    c.appendChild(el('p', 'muted', 'Use the mobile number registered as owner, manager or accountant.'));
    c.appendChild(el('label', null, 'Mobile number'));
    var phone = el('input'); phone.inputMode = 'numeric'; phone.maxLength = 10; phone.autocomplete = 'tel'; phone.value = S.phone; c.appendChild(phone);
    var codeBox = el('div'); codeBox.style.display = 'none';
    codeBox.appendChild(el('label', null, '6-digit code'));
    var code = el('input'); code.inputMode = 'numeric'; code.maxLength = 6; code.autocomplete = 'one-time-code'; codeBox.appendChild(code);
    c.appendChild(codeBox);
    var go = el('button', 'btn', 'Send code'); go.style.marginTop = '14px'; go.style.width = '100%'; c.appendChild(go);
    var sent = false;
    go.onclick = function () {
      go.disabled = true;
      if (!sent) {
        S.phone = phone.value.replace(/\D/g, '');
        api('POST', '/v1/auth/otp', { phone: S.phone }).then(function (r) {
          sent = true; codeBox.style.display = 'block'; go.textContent = 'Sign in'; code.focus();
          toast(r && r.testCode ? 'Test code: ' + r.testCode : 'Code sent by SMS.');
        }, fail).then(function () { go.disabled = false; });
      } else {
        api('POST', '/v1/auth/verify', { phone: S.phone, code: code.value.replace(/\D/g, '') }).then(function () { return load(); }, fail).then(function () { go.disabled = false; });
      }
    };
    main.appendChild(c);
  }

  // ---------- shell ----------
  function load() {
    return api('GET', '/v1/me').then(function (r) { S.me = r.account; S.outlets = r.outlets; render(); }, function () { S.me = null; render(); });
  }

  function render() {
    clear(main);
    if (!S.me) { if (window.TXAI) TXAI.unmount(); return loginView(); }
    mountAi();
    clear(who);
    who.appendChild(el('span', null, S.me.name || S.me.phone));
    var out = el('button', null, 'Sign out');
    out.onclick = function () { api('POST', '/v1/auth/logout').then(function () { S.me = null; render(); }, fail); };
    who.appendChild(out);
    var tabs = el('div', 'tabs');
    [['dash', 'Sales'], ['bills', 'Bills'], ['online', 'Zomato / Swiggy'], ['recon', 'Payout check'], ['team', 'Team & devices']].concat(S.me.admin ? [['admin', 'Tellex admin']] : []).forEach(function (t) {
      var b = el('button', S.view === t[0] ? 'on' : '', t[1]); b.onclick = function () { S.view = t[0]; render(); }; tabs.appendChild(b);
    });
    main.appendChild(tabs);
    if (S.view === 'admin') return adminView();
    if (!S.outlets.length) { var c = el('div', 'card'); c.appendChild(el('h2', null, 'No outlets yet')); c.appendChild(el('p', 'muted', 'Turn the cloud on from the Tellex POS app (More → Cloud & owner app). Your outlet appears here after that.')); main.appendChild(c); return; }
    if (S.view === 'team') return teamView();
    if (S.view === 'online') return onlineView();
    if (S.view === 'recon') return reconView();
    main.appendChild(filters());
    if (S.view === 'bills') return billsView();
    dashView();
  }

  /** The AI Assistant button, shown when Tellex has switched the add-on on for at least one of the owner's outlets. */
  function mountAi() {
    if (!window.TXAI) return;
    var any = (S.outlets || []).some(function (o) { return o.ai; });
    TXAI.mount({
      enabled: any, endpoint: '/v1/ai/chat', feedbackEndpoint: '/v1/ai/feedback', headers: { 'X-Tellex': '1' },
      context: function () { return { screen: 'owner portal: ' + (S.view || 'dash'), period: S.range || 'today' }; },
      extra: function () { return { outlet: S.outlet || '' }; }
    });
  }

  function filters() {
    var r = el('div', 'row'); r.style.marginBottom = '14px';
    var sel = el('select'); sel.style.maxWidth = '260px';
    if (S.outlets.length > 1) sel.appendChild(new Option('All outlets', 'all'));
    S.outlets.forEach(function (o) { sel.appendChild(new Option(o.name, o.id)); });
    if (S.outlets.length === 1) S.outlet = S.outlets[0].id;
    sel.value = S.outlet; sel.onchange = function () { S.outlet = sel.value; render(); };
    r.appendChild(sel);
    var tabs = el('div', 'tabs'); tabs.style.margin = '0';
    [['today', 'Today'], ['yesterday', 'Yesterday'], ['7', '7 days'], ['30', '30 days'], ['month', 'This month']].forEach(function (t) {
      var b = el('button', S.range === t[0] ? 'on' : '', t[1]); b.onclick = function () { S.range = t[0]; render(); }; tabs.appendChild(b);
    });
    r.appendChild(tabs);
    return r;
  }

  function bars(title, rows, label) {
    var c = el('div', 'card bars'); c.appendChild(el('h2', null, title));
    if (!rows.length) { c.appendChild(el('p', 'muted', 'Nothing in this period.')); return c; }
    var max = Math.max.apply(null, rows.map(function (r) { return r.amount; })) || 1;
    rows.forEach(function (r) {
      var b = el('div', 'bar'); b.appendChild(el('span', null, label ? label(r) : r.key));
      var tr = el('div', 'track'), f = el('div', 'fill'); f.style.width = Math.max(2, Math.round(r.amount * 100 / max)) + '%'; tr.appendChild(f); b.appendChild(tr);
      b.appendChild(el('span', 'v', rupees(r.amount))); c.appendChild(b);
    });
    return c;
  }

  var typeName = { DINE_IN: 'Dine-in', TAKEAWAY: 'Takeaway', DELIVERY: 'Delivery', SWIGGY: 'Swiggy', ZOMATO: 'Zomato', EXPRESS: 'Quick bill' };

  // ---------- sales dashboard (same tiles and charts as the tablet; charts.js is shared) ----------
  var dash = { hour: 'sales', list: 'top' };
  function chip(text, cls) { return el('span', 'chip ' + cls, text); }
  function pct(bps) { return (bps % 100 === 0 ? bps / 100 : (bps / 100).toFixed(1)) + '%'; }
  function hourLabel(h) { return (h % 12 || 12) + (h < 12 ? ' AM' : ' PM'); }
  function shortRs(p) { var r = p / 100; return r >= 1e7 ? '₹' + +(r / 1e7).toFixed(1) + 'Cr' : r >= 1e5 ? '₹' + +(r / 1e5).toFixed(1) + 'L' : r >= 1000 ? '₹' + +(r / 1000).toFixed(1) + 'k' : '₹' + Math.round(r); }
  function kpi(o) {
    var k = el('div', 'dv-kpi' + (o.cls ? ' ' + o.cls : '')), hd = el('div', 'hd'), lab = el('div', 'l', o.label); lab.title = o.label;
    hd.appendChild(lab); if (o.chip) hd.appendChild(o.chip); k.appendChild(hd);
    var v = el('div', 'v', o.value); v.title = o.value; k.appendChild(v);
    if (o.foot || o.footRight) { var s = el('div', 's'), f = el('span', null, o.foot || ''); if (o.footTitle) f.title = o.footTitle; s.appendChild(f); if (o.footRight) s.appendChild(el('span', 'r', o.footRight)); k.appendChild(s); }
    return k;
  }
  function dcard(title, sub, right, cls) {
    var c = el('section', 'dv-card' + (cls ? ' ' + cls : '')), h = el('div', 'dv-head'), l = el('div');
    l.appendChild(el('h2', null, title)); if (sub) l.appendChild(typeof sub === 'string' ? el('div', 'sub', sub) : sub); h.appendChild(l); if (right) h.appendChild(right); c.appendChild(h); return c;
  }
  function seg(options, value, onPick) {
    var s = el('div', 'seg'); s.setAttribute('role', 'tablist');
    options.forEach(function (o) { var b = el('button', o[0] === value ? 'on' : '', o[1]); b.setAttribute('role', 'tab'); b.setAttribute('aria-selected', String(o[0] === value)); b.onclick = function () { onPick(o[0]); }; s.appendChild(b); });
    return s;
  }
  var modeName = { CASH: 'Cash', CARD: 'Card', UPI: 'UPI', ONLINE: 'Online', CREDIT: 'Credit', WALLET: 'Wallet' };

  function dashView() {
    var box = el('div'); box.appendChild(el('p', 'muted', 'Loading…')); main.appendChild(box);
    var p = period();
    api('GET', '/v1/reports/dashboard?outlet=' + encodeURIComponent(S.outlet) + '&from=' + p[0] + '&to=' + p[1]).then(function (d) {
      clear(box);
      if (d.v2) { var host = el('div'); box.appendChild(host); drawV2(host, d.v2, d); }
      var g = el('div', 'grid2');
      if (d.byDay.length > 1) g.appendChild(bars('By day', d.byDay, function (r) { return r.key.slice(8, 10) + '/' + r.key.slice(5, 7); }));
      var gst = el('div', 'card'); gst.appendChild(el('h2', null, 'GST summary'));
      var gt = el('table'), gh = el('tr'); ['Rate', 'Taxable', 'CGST', 'SGST', 'IGST'].forEach(function (h, i) { gh.appendChild(el('th', i ? 'n' : '', h)); }); gt.appendChild(gh);
      d.gst.forEach(function (x) { var r = el('tr'); r.appendChild(el('td', null, (x.rateBps / 100) + '%')); [x.taxable, x.cgst, x.sgst, x.igst].forEach(function (v) { r.appendChild(el('td', 'n', rupees(v))); }); gt.appendChild(r); });
      if (!d.gst.length) gst.appendChild(el('p', 'muted', 'Nothing in this period.')); else gst.appendChild(gt);
      g.appendChild(gst);
      box.appendChild(g);
      var h = el('div', 'card'); h.appendChild(el('h2', null, 'Data from your outlets'));
      d.outlets.forEach(function (o) {
        var r = el('div', 'row'); r.style.margin = '6px 0';
        var age = o.lastPush ? (Date.now() - o.lastPush) : null;
        var pill = el('span', 'pill ' + (age === null ? 'bad' : age < 3600000 ? 'ok' : age < 86400000 ? 'warn' : 'bad'), age === null ? 'Never' : 'Updated ' + when(o.lastPush));
        r.appendChild(el('b', null, o.name)); r.appendChild(pill); r.appendChild(el('span', 'muted', (o.device || 'No main device') + (o.plan ? ' · ' + o.plan + (o.planExpires ? ' till ' + o.planExpires : '') : '')));
        h.appendChild(r);
      });
      h.appendChild(el('p', 'muted', 'Figures include bills uploaded so far. If an outlet has no internet, its newest bills appear when it reconnects.'));
      box.appendChild(h);
    }, function (e) { clear(box); fail(e); });
  }

  /** Draws into [host], replacing what was there; toggles redraw the same host without refetching. */
  function drawV2(host, d, raw) {
    var redraw = function () { drawV2(host, d, raw); };
    clear(host);
    var wrap = el('div', 'dv-wrap'); host.appendChild(wrap);
    var k = el('div', 'dv-kpis');
    var delta = null;
    if (d.compareNet !== null && d.compareNet !== undefined && d.compareNet > 0) {
      var ch = (d.net - d.compareNet) * 100 / d.compareNet;
      delta = chip((ch > 0 ? '+' : '') + (Math.round(ch * 10) / 10) + '%', ch > 0.05 ? 'up' : ch < -0.05 ? 'down' : 'flat'); delta.title = d.compareLabel + ': ' + rupees(d.compareNet);
    }
    k.appendChild(kpi({ label: 'Net sales', value: rupees(d.net), chip: delta, foot: (d.compareLabel || '').replace(/, same time$/, ''), footTitle: d.compareLabel, footRight: d.bills + ' bills' }));
    k.appendChild(kpi({ label: 'Average bill', value: rupees(d.avg), chip: d.avgTarget > 0 ? chip(d.avg >= d.avgTarget ? 'On target' : 'Below target', d.avg >= d.avgTarget ? 'ok' : 'warn') : null,
      foot: d.avgTarget > 0 ? 'Target ' + rupees(d.avgTarget) : 'Per paid bill' }));
    if (d.dayOpen) k.appendChild(kpi({ label: 'Running now', value: rupees(d.runningValue), chip: d.tablesTotal ? chip(d.tablesBusy + '/' + d.tablesTotal + ' tables', 'info') : null, foot: d.runningOrders + (d.runningOrders === 1 ? ' order' : ' orders') }));
    else k.appendChild(kpi({ label: 'Unpaid bills', value: String(raw.unpaid), foot: 'Billed, not settled' }));
    var over = d.discountCapBps > 0 && d.discountPctBps > d.discountCapBps;
    k.appendChild(kpi({ label: 'Discounts', value: rupees(d.discount), cls: over ? 'warn' : '', chip: d.discountCapBps > 0 ? chip('Cap <' + pct(d.discountCapBps), over ? 'warn' : 'note') : null, foot: pct(d.discountPctBps) + ' of sales' }));
    var bad = d.cancelledItems > 0 || d.voids > 0, view = null;
    if (bad) { view = el('button', 'lnk', 'View log →'); view.onclick = function () { dash.list = 'cancel'; redraw(); var c = document.getElementById('dv-list'); if (c) c.scrollIntoView({ behavior: 'smooth', block: 'start' }); }; }
    k.appendChild(kpi({ label: '⚠ Cancelled', cls: bad ? 'alert' : '', chip: view, value: rupees(d.cancelledValue), foot: d.cancelledItems + (d.cancelledItems === 1 ? ' item' : ' items'), footRight: d.voids + ' voided' + (d.voidValue ? ' · ' + rupees(d.voidValue) : '') }));
    k.appendChild(kpi({ label: 'GST & net', value: rupees(d.tax), chip: d.gstSlabLabel ? chip(d.gstSlabLabel, 'note') : null, foot: 'Net ' + rupees(d.netAfterTax) }));
    wrap.appendChild(k);

    var grid = el('div', 'dv-grid'); wrap.appendChild(grid);
    var total = d.byMode.reduce(function (s, m) { return s + m.amount; }, 0);
    var cash = d.byMode.filter(function (m) { return m.key === 'CASH'; })[0];
    var payCard = dcard('Payments & cash drawer', 'Mode split' + (d.cashKnown ? ' and drawer check' : ''), total > 0 && cash ? chip(Math.round(cash.amount * 100 / total) + '% cash', 'warn') : null);
    var slices = d.byMode.map(function (m) { return { key: m.key, label: modeName[m.key] || m.label || m.key, amount: m.amount }; });
    if (total > 0) {
      var pay = el('div', 'dv-pay');
      pay.appendChild(TXC.donut(slices, { fmt: rupees, centerLabel: 'Collected', center: rupees(total), title: 'Payments by mode' }));
      pay.appendChild(TXC.legend(slices, { fmt: rupees }));
      payCard.appendChild(pay);
    } else payCard.appendChild(el('div', 'dv-empty', 'No payments in this period'));
    if (d.cashKnown) {
      var cb = el('div', 'dv-cash'), l = el('div');
      l.appendChild(el('div', 't', 'Expected cash in drawer'));
      var parts = [rupees(d.openingCash) + ' opening float', '+ ' + rupees(d.cashSales) + ' cash sales'];
      if (d.cashOut) parts.push('− ' + rupees(d.cashOut) + ' cash expenses');
      if (d.otherCash) parts.push((d.otherCash > 0 ? '+ ' : '− ') + rupees(Math.abs(d.otherCash)) + ' other');
      l.appendChild(el('div', 'd', parts.join(' '))); cb.appendChild(l); cb.appendChild(el('div', 'v', rupees(d.expectedCash)));
      payCard.appendChild(cb);
    }
    if (d.channelMix.length) {
      var mt = d.channelMix.reduce(function (s, m) { return s + m.amount; }, 0);
      var agg = d.channelMix.filter(function (m) { return m.key === 'SWIGGY' || m.key === 'ZOMATO'; }).reduce(function (s, m) { return s + m.amount; }, 0);
      var ap = mt > 0 ? Math.round(agg * 100 / mt) : 0;
      var mix = el('div', 'dv-mix'), mh = el('div', 'hd');
      mh.appendChild(el('b', null, 'Order channel mix')); mh.appendChild(el('span', 'muted', 'Direct ' + (100 - ap) + '% · Aggregators ' + ap + '%')); mix.appendChild(mh);
      mix.appendChild(TXC.stack(d.channelMix.map(function (m) { return { key: m.key, label: typeName[m.key] || m.label || m.key, amount: m.amount, count: m.count }; }), { fmt: rupees, countWord: 'bills' }));
      payCard.appendChild(mix);
    }
    grid.appendChild(payCard);

    var peaks = d.hourly.filter(function (h) { return h.peak; }).sort(function (a, b) { return a.hour - b.hour; });
    var sub = el('div', 'sub');
    if (peaks.length) {
      sub.appendChild(document.createTextNode('Peaks: '));
      peaks.forEach(function (pk, i) { if (i) sub.appendChild(document.createTextNode(' & ')); sub.appendChild(el('b', i === peaks.length - 1 ? 'peak' : '', hourLabel(pk.hour) + ' (' + rupees(pk.sales) + ')')); });
    } else sub.textContent = 'Bills by the hour they were paid (IST)';
    var hourCard = dcard('Hourly sales rush', sub, seg([['sales', '₹ Sales'], ['bills', 'Bills']], dash.hour, function (m) { dash.hour = m; redraw(); }), 'dv-wide');
    if (d.hourly.length) hourCard.appendChild(TXC.columns(d.hourly.map(function (h) {
      return { label: hourLabel(h.hour).replace(' ', ''), value: dash.hour === 'sales' ? h.sales : h.bills, strong: h.peak, tip: [hourLabel(h.hour) + ' – ' + hourLabel((h.hour + 1) % 24), rupees(h.sales) + ' · ' + h.bills + ' bills'] };
    }), { axisFmt: dash.hour === 'sales' ? shortRs : function (v) { return String(Math.round(v)); }, title: 'Sales by hour' }));
    else hourCard.appendChild(el('div', 'dv-empty', 'No bills in this period'));
    grid.appendChild(hourCard);

    var listCard = el('section', 'dv-card'); listCard.id = 'dv-list';
    var tabs = seg([['top', 'Top items (' + d.topItems.length + ')'], ['cancel', 'Cancelled log (' + d.cancelLog.length + ')']], dash.list, function (m) { dash.list = m; redraw(); });
    tabs.classList.add('dv-tabs'); listCard.appendChild(tabs);
    if (dash.list === 'top') {
      if (d.topItems.length) listCard.appendChild(TXC.hbars(d.topItems.map(function (it) {
        var right = el('span'); right.appendChild(document.createTextNode(it.qty + ' qty · ')); right.appendChild(el('b', null, rupees(it.amount)));
        return { label: it.name, value: it.qty, rightNode: right };
      }), { ranked: true }));
      else listCard.appendChild(el('div', 'dv-empty', 'No items sold in this period'));
    } else if (d.cancelLog.length) {
      var log = el('div', 'dv-log');
      d.cancelLog.forEach(function (c) {
        var r = el('div', 'r'); r.appendChild(el('span', 'n', c.qty + ' × ' + c.item)); r.appendChild(el('span', 'a', rupees(c.value)));
        r.appendChild(el('span', 'm', [when(c.at), c.table, c.by ? 'by ' + c.by : '', c.reason ? '“' + c.reason + '”' : ''].filter(Boolean).join(' · ')));
        log.appendChild(r);
      });
      listCard.appendChild(log);
    } else listCard.appendChild(el('div', 'dv-empty', 'Nothing cancelled in this period.'));
    grid.appendChild(listCard);
  }

  function billsView() {
    var bar = el('div', 'row'); bar.style.marginBottom = '10px';
    var q = el('input'); q.placeholder = 'Bill no., customer, phone or Swiggy/Zomato ID'; q.style.maxWidth = '360px';
    var st = el('select'); st.style.maxWidth = '160px'; [['', 'All'], ['PAID', 'Paid'], ['UNPAID', 'Unpaid'], ['VOID', 'Cancelled']].forEach(function (o) { st.appendChild(new Option(o[1], o[0])); });
    var go = el('button', 'btn ghost', 'Search'); bar.appendChild(q); bar.appendChild(st); bar.appendChild(go); main.appendChild(bar);
    var box = el('div', 'card'); main.appendChild(box);
    function run() {
      clear(box); box.appendChild(el('p', 'muted', 'Loading…'));
      var p = period();
      api('GET', '/v1/reports/bills?outlet=' + encodeURIComponent(S.outlet) + '&from=' + p[0] + '&to=' + p[1] + '&q=' + encodeURIComponent(q.value) + '&status=' + st.value).then(function (rows) {
        clear(box);
        if (!rows.length) { box.appendChild(el('p', 'muted', 'No bills.')); return; }
        var t = el('table'), hr = el('tr');
        ['Time', 'Bill', 'Outlet', 'Type', 'Table / ID', 'Customer', 'Status', 'Total'].forEach(function (h, i) { hr.appendChild(el('th', i === 7 ? 'n' : '', h)); }); t.appendChild(hr);
        rows.forEach(function (b) {
          var r = el('tr');
          [when(b.at), b.label, b.outlet, typeName[b.type] || b.type, b.platformRef || b.table, b.customer].forEach(function (v) { r.appendChild(el('td', null, v)); });
          var s = el('td'); s.appendChild(el('span', 'pill ' + (b.status === 'PAID' ? 'ok' : b.status === 'VOID' ? 'bad' : 'warn'), b.status === 'VOID' ? 'Cancelled' : b.status === 'PAID' ? 'Paid' : 'Unpaid')); r.appendChild(s);
          r.appendChild(el('td', 'n', rupees(b.total))); t.appendChild(r);
        });
        box.appendChild(t);
        if (rows.length === 500) box.appendChild(el('p', 'muted', 'Showing the latest 500. Narrow the period or search to see others.'));
      }, function (e) { clear(box); fail(e); });
    }
    go.onclick = run; q.onkeydown = function (e) { if (e.key === 'Enter') run(); };
    run();
  }

  function teamView() {
    S.outlets.forEach(function (o) {
      var c = el('div', 'card'); c.appendChild(el('h2', null, o.name)); main.appendChild(c);
      var people = el('div'); c.appendChild(people);
      var devs = el('div'); c.appendChild(devs);
      function reload() {
        api('GET', '/v1/outlets/' + o.id + '/members').then(function (ms) {
          clear(people); people.appendChild(el('b', null, 'People'));
          ms.forEach(function (m) {
            var r = el('div', 'row'); r.style.margin = '6px 0';
            r.appendChild(el('span', null, (m.name || 'Not signed in yet') + ' · ' + m.phone)); r.appendChild(el('span', 'pill ' + (m.role === 'OWNER' ? 'ok' : 'warn'), m.role.charAt(0) + m.role.slice(1).toLowerCase()));
            if (o.role === 'OWNER' && m.role !== 'OWNER') { var x = el('button', 'btn danger', 'Remove'); x.onclick = function () { if (confirm('Remove ' + m.phone + '?')) api('DELETE', '/v1/outlets/' + o.id + '/members/' + m.phone).then(reload, fail); }; r.appendChild(x); }
            people.appendChild(r);
          });
          if (o.role === 'OWNER') {
            var add = el('div', 'row'); add.style.marginTop = '10px';
            var ph = el('input'); ph.placeholder = 'Mobile number'; ph.inputMode = 'numeric'; ph.maxLength = 10; ph.style.maxWidth = '200px';
            var role = el('select'); role.style.maxWidth = '200px'; role.appendChild(new Option('Manager (reports)', 'MANAGER')); role.appendChild(new Option('Accountant (reports)', 'ACCOUNTANT'));
            var b = el('button', 'btn', 'Add person'); b.onclick = function () { api('POST', '/v1/outlets/' + o.id + '/members', { phone: ph.value, role: role.value }).then(function () { toast('Added. They can sign in with their mobile number.'); reload(); }, fail); };
            add.appendChild(ph); add.appendChild(role); add.appendChild(b); people.appendChild(add);
          }
        }, fail);
        api('GET', '/v1/outlets/' + o.id + '/devices').then(function (ds) {
          clear(devs); var h = el('b', null, 'Main device'); h.style.display = 'block'; h.style.marginTop = '14px'; devs.appendChild(h);
          var any = false;
          ds.filter(function (d) { return d.active; }).forEach(function (d) {
            any = true;
            var r = el('div', 'row'); r.style.margin = '6px 0';
            r.appendChild(el('span', null, d.name + ' · app ' + d.appVersion + ' · last seen ' + when(d.lastSeen)));
            if (o.role === 'OWNER') { var x = el('button', 'btn danger', 'Disconnect'); x.onclick = function () { if (confirm('Disconnect ' + d.name + '? It will stop uploading until connected again.')) api('DELETE', '/v1/outlets/' + o.id + '/devices/' + d.id).then(reload, fail); }; r.appendChild(x); }
            devs.appendChild(r);
          });
          if (!any) devs.appendChild(el('p', 'muted', 'No device connected.'));
        }, fail);
      }
      reload();
    });
  }

  // ---------- Zomato / Swiggy ----------
  function onlineView() {
    S.outlets.forEach(function (o) {
      var c = el('div', 'card'); c.appendChild(el('h2', null, o.name)); main.appendChild(c);
      var orders = el('div'); c.appendChild(orders);
      var setup = el('div'); setup.style.marginTop = '14px'; c.appendChild(setup);
      function loadOrders() {
        api('GET', '/v1/outlets/' + o.id + '/online-orders').then(function (list) {
          clear(orders); orders.appendChild(el('b', null, 'Orders (last 2 days)'));
          if (!list.length) orders.appendChild(el('p', 'muted', 'No online orders yet.'));
          list.forEach(function (x) {
            var r = el('div', 'card'); r.style.margin = '8px 0';
            var st = { NEW: ['New — waiting', 'bad'], ACCEPTED: ['Accepted', 'warn'], READY: ['Ready', 'ok'], COMPLETED: ['Completed', 'ok'], DISPATCHED: ['Picked up', 'ok'] }[x.state] || [x.state.replace('_', ' ').toLowerCase(), 'warn'];
            var h = el('div', 'row'); h.appendChild(el('b', null, x.platform + ' · ' + x.externalId + ' · ' + rupees(x.total))); h.appendChild(el('span', 'pill ' + st[1], st[0]));
            h.appendChild(el('span', 'muted', when(x.receivedAt) + (x.actedBy ? ' · ' + x.actedBy : ''))); r.appendChild(h);
            x.items.forEach(function (i) { r.appendChild(el('div', null, i.qty + ' × ' + i.name + (i.options.length ? ' (' + i.options.map(function (p) { return p.name; }).join(', ') + ')' : ''))); });
            if (x.state === 'NEW' && o.role !== 'ACCOUNTANT') {
              var a = el('div', 'row'); a.style.marginTop = '8px';
              [15, 20, 30].forEach(function (m) { var b = el('button', 'btn', 'Accept · ' + m + ' min'); b.onclick = function () { api('POST', '/v1/outlets/' + o.id + '/online-orders/' + x.id + '/action', { action: 'ACCEPT', prepMinutes: m }).then(function () { toast('Accepted. The tablet prints the KOT when it is online.'); loadOrders(); }, fail); }; a.appendChild(b); });
              var rj = el('button', 'btn danger', 'Reject'); rj.onclick = function () { var why = prompt('Reason to reject'); if (why) api('POST', '/v1/outlets/' + o.id + '/online-orders/' + x.id + '/action', { action: 'REJECT', reason: why }).then(loadOrders, fail); };
              a.appendChild(rj); r.appendChild(a);
            }
            orders.appendChild(r);
          });
        }, fail);
      }
      function loadSetup() {
        if (o.role !== 'OWNER') return;
        api('GET', '/v1/outlets/' + o.id + '/channel').then(function (ch) {
          clear(setup); setup.appendChild(el('b', null, 'Connection'));
          setup.appendChild(el('p', 'muted', 'Use your own account with your integration company. Enter its details, then give them the webhook address and token shown after saving.'));
          function f(label, value, ph, type) { setup.appendChild(el('label', null, label)); var i = el('input'); i.value = value == null ? '' : value; if (ph) i.placeholder = ph; if (type) i.type = type; setup.appendChild(i); return i; }
          var prov = el('select'); prov.appendChild(new Option('UrbanPiper', 'URBANPIPER')); prov.appendChild(new Option('Other (Tellex format)', 'GENERIC')); prov.value = ch ? ch.provider : 'URBANPIPER';
          setup.appendChild(el('label', null, 'Integration company')); setup.appendChild(prov);
          var base = f('API address', ch && ch.apiBase, 'https://…'), user = f('Username / API user', ch && ch.username), secret = f('API key' + (ch && ch.hasSecret ? ' (saved — type to replace)' : ''), '', '', 'password');
          var store = f('Your store id at the integrator', ch && ch.storeRef), prep = f('Default preparation time (minutes)', ch ? ch.prepMinutes : 20);
          var esc = f('Alert me if the tablet has not received an order after (seconds)', ch ? ch.escalateSecs : 45);
          var auto = el('select'); auto.appendChild(new Option('Never accept automatically', 'off')); auto.appendChild(new Option('Accept automatically if nobody answers', 'on')); auto.value = ch && ch.autoAccept ? 'on' : 'off';
          setup.appendChild(el('label', null, 'Automatic accept')); setup.appendChild(auto);
          var autoSecs = f('…after (seconds)', ch ? ch.autoAcceptSecs : 90);
          var row = el('div', 'row'); row.style.marginTop = '12px';
          var save = el('button', 'btn', 'Save connection'), push = el('button', 'btn ghost', 'Send menu to Zomato / Swiggy');
          save.onclick = function () {
            api('POST', '/v1/outlets/' + o.id + '/channel', { provider: prov.value, apiBase: base.value, username: user.value, secret: secret.value || null, storeRef: store.value,
              autoAccept: auto.value === 'on', autoAcceptSecs: +autoSecs.value || 90, escalateSecs: +esc.value || 45, prepMinutes: +prep.value || 20, enabled: true })
              .then(function (r) {
                toast('Saved');
                if (r.webhookToken) { var w = el('div', 'card'); w.appendChild(el('b', null, 'Give these to your integration company (shown only once):')); w.appendChild(el('p', null, 'Webhook: ' + r.webhookUrl)); w.appendChild(el('p', null, 'Header X-Tellex-Token: ' + r.webhookToken)); setup.appendChild(w); }
              }, fail);
          };
          push.onclick = function () { api('POST', '/v1/outlets/' + o.id + '/menu-push').then(function (r) { toast('Sending ' + r.items + ' items. It can take a few minutes to show on the apps.'); }, fail); };
          row.appendChild(save); if (ch) row.appendChild(push); setup.appendChild(row);
          if (ch) setup.appendChild(el('p', 'muted', 'Status: ' + (ch.status === 'OK' ? 'working' : ch.status === 'FAILED' ? 'not working — ' + ch.statusMsg : 'not checked yet') + ' · Webhook: ' + ch.webhookUrl));
        }, fail);
      }
      loadOrders(); loadSetup();
    });
  }

  // ---------- payout reconciliation (add-on) ----------
  var issueName = {
    MISSING_IN_PAYOUT: 'Billed, not in payout', MISSING_IN_POS: 'In payout, no bill here', SUGGESTED_MATCH: 'Possible match — please check',
    STATUS_MISMATCH: 'Cancelled / delivered mismatch', AMOUNT_MISMATCH: 'Order value differs', COMMISSION_WRONG: 'Commission differs',
    PAYMENT_FEE_WRONG: 'Payment fee differs', TAX_ON_FEES_WRONG: 'GST on fees differs', TDS_WRONG: 'TDS differs', TCS_WRONG: 'TCS charged',
    CANCELLATION_DEDUCTION: 'Deduction on cancelled order', OTHER_DEDUCTION: 'Other deduction', UNEXPLAINED_DEDUCTION: 'Unexplained deduction',
    PAYOUT_SHORT: 'Bank credit short', PAYOUT_EXCESS: 'Bank credit more', NO_RATE_CARD: 'Rate card missing'
  };
  var platformName = { ZOMATO: 'Zomato', SWIGGY: 'Swiggy' };

  function reconOutlet() {
    if (!S.reconOutlet || !S.outlets.some(function (o) { return o.id === S.reconOutlet; })) S.reconOutlet = S.outlets[0].id;
    return S.outlets.filter(function (o) { return o.id === S.reconOutlet; })[0];
  }

  function reconView() {
    var o = reconOutlet();
    if (S.outlets.length > 1) {
      var sel = el('select'); sel.style.maxWidth = '260px'; sel.style.marginBottom = '14px';
      S.outlets.forEach(function (x) { sel.appendChild(new Option(x.name, x.id)); });
      sel.value = o.id; sel.onchange = function () { S.reconOutlet = sel.value; S.reconFile = null; render(); };
      main.appendChild(sel);
    }
    if (S.reconFile) return reconDetail(o, S.reconFile);
    var up = el('div', 'card'); main.appendChild(up);
    var list = el('div', 'card'); main.appendChild(list);
    up.appendChild(el('h2', null, 'Check a payout'));
    up.appendChild(el('p', 'muted', 'Download the payout file from the Zomato or Swiggy partner app (Excel .xlsx or .csv) and upload it here. Each order is matched with your bills and checked against the rate card you set on the POS (Payouts → Rate card).'));
    var r = el('div', 'row');
    var plat = el('select'); plat.style.maxWidth = '160px'; plat.appendChild(new Option('Zomato', 'ZOMATO')); plat.appendChild(new Option('Swiggy', 'SWIGGY'));
    var file = el('input'); file.type = 'file'; file.accept = '.xlsx,.csv'; file.style.maxWidth = '340px';
    var go = el('button', 'btn', 'Upload and check');
    r.appendChild(plat); r.appendChild(file); r.appendChild(go); up.appendChild(r);
    go.onclick = function () {
      var f = file.files && file.files[0];
      if (!f) return toast('Choose the payout file first.', true);
      if (f.size > 20 * 1024 * 1024) return toast('The file is larger than 20 MB. Upload one payout period at a time.', true);
      go.disabled = true; go.textContent = 'Checking…';
      fetch('/v1/outlets/' + o.id + '/payout-files?platform=' + plat.value + '&name=' + encodeURIComponent(f.name), {
        method: 'POST', credentials: 'same-origin', headers: { 'X-Tellex': '1', 'Content-Type': 'application/octet-stream', 'Accept': 'application/json' }, body: f
      }).then(function (res) {
        return res.json().catch(function () { return {}; }).then(function (j) { if (!res.ok) throw new Error(j.error || ('Error ' + res.status)); return j; });
      }).then(function (j) {
        toast(j.duplicate ? 'This file was uploaded before — showing that check.' : 'Checked ' + j.lineCount + ' orders.');
        S.reconFile = j.id; render();
      }, fail).then(function () { go.disabled = false; go.textContent = 'Upload and check'; });
    };
    list.appendChild(el('p', 'muted', 'Loading…'));
    api('GET', '/v1/outlets/' + o.id + '/payout-files').then(function (files) {
      clear(list); list.appendChild(el('h2', null, 'Checked payouts'));
      if (!files.length) { list.appendChild(el('p', 'muted', 'None yet.')); return; }
      var t = el('table'), hr = el('tr');
      ['Period', 'Platform', 'File', 'Orders', 'Matched', 'Net in file', 'Bank difference', 'Open issues'].forEach(function (h, i) { hr.appendChild(el('th', i > 2 ? 'n' : '', h)); }); t.appendChild(hr);
      files.forEach(function (f) {
        var s = f.summary || {}, tr = el('tr'); tr.style.cursor = 'pointer';
        tr.onclick = function () { S.reconFile = f.id; render(); };
        var issues = 0; Object.keys(s.issues || {}).forEach(function (k) { issues += s.issues[k]; });
        [(f.from || '?') + ' – ' + (f.to || '?'), platformName[f.platform] || f.platform, f.fileName].forEach(function (v) { tr.appendChild(el('td', null, v)); });
        [f.lineCount, s.matched, rupees(s.net), s.difference == null ? '—' : rupees(s.difference), issues].forEach(function (v) { tr.appendChild(el('td', 'n', v)); });
        t.appendChild(tr);
      });
      list.appendChild(t);
    }, function (e) { clear(list); list.appendChild(el('h2', null, 'Payout check')); list.appendChild(el('p', null, e.message)); up.style.display = 'none'; });
  }

  function reconDetail(o, id) {
    var box = el('div'); main.appendChild(box); box.appendChild(el('p', 'muted', 'Loading…'));
    api('GET', '/v1/outlets/' + o.id + '/payout-files/' + id).then(function (d) {
      clear(box);
      var f = d.file, s = f.summary || {};
      var head = el('div', 'row'); head.style.marginBottom = '12px';
      var back = el('button', 'btn ghost', '← All payouts'); back.onclick = function () { S.reconFile = null; render(); }; head.appendChild(back);
      head.appendChild(el('b', null, (platformName[f.platform] || f.platform) + ' · ' + (f.from || '?') + ' – ' + (f.to || '?') + ' · ' + f.fileName));
      var exp = el('button', 'btn ghost', 'Download CSV'); exp.onclick = function () {
        fetch('/v1/outlets/' + o.id + '/payout-files/' + id + '/export', { credentials: 'same-origin' }).then(function (r) { if (!r.ok) throw new Error('Download failed.'); return r.blob(); }).then(function (b) {
          var a = document.createElement('a'); a.href = URL.createObjectURL(b); a.download = 'reconciliation-' + f.platform.toLowerCase() + '-' + (f.from || f.id) + '.csv';
          document.body.appendChild(a); a.click(); setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 1000);
        }, fail);
      };
      var rerun = el('button', 'btn ghost', 'Check again'); rerun.title = 'After new bills reach the cloud or the rate card changes';
      rerun.onclick = function () { rerun.disabled = true; api('POST', '/v1/outlets/' + o.id + '/payout-files/' + id + '/rerun').then(function () { toast('Checked again.'); render(); }, function (e) { rerun.disabled = false; fail(e); }); };
      head.appendChild(exp); head.appendChild(rerun);
      if (o.role === 'OWNER') { var del = el('button', 'btn danger', 'Delete'); del.onclick = function () { if (confirm('Delete this payout file and its check?')) api('DELETE', '/v1/outlets/' + o.id + '/payout-files/' + id).then(function () { S.reconFile = null; render(); }, fail); }; head.appendChild(del); }
      box.appendChild(head);

      var tiles = el('div', 'tiles');
      [[s.lines, 'Orders in file'], [s.delivered + ' / ' + s.cancelled, 'Delivered / cancelled'], [s.matched + (s.partialIds ? ' (' + s.partialIds + ' by partial id)' : ''), 'Matched with bills'],
       [rupees(s.orderTotal), 'Order value'], [rupees(s.commission + s.paymentFee + s.gstOnFees), 'Commission + fees + GST'], [rupees(s.tds + s.tcs), 'TDS + TCS'],
       [rupees(s.net), 'Net payout in file'], [s.received == null ? 'Not recorded' : rupees(s.received), 'Received (on POS)'],
       [s.difference == null ? '—' : rupees(s.difference), 'Difference']].forEach(function (t) {
        var x = el('div', 'tile'); x.appendChild(el('b', null, t[0])); x.appendChild(el('span', null, t[1])); tiles.appendChild(x);
      });
      box.appendChild(tiles);
      if ((s.warnings || []).length) { var w = el('div', 'card'); w.appendChild(el('h2', null, 'Please note')); s.warnings.forEach(function (x) { w.appendChild(el('p', 'muted', x)); }); box.appendChild(w); }
      var cols = el('details', 'card'); cols.appendChild(el('summary', null, 'Columns read from the file (sheet “' + s.sheet + '”)'));
      Object.keys(s.columns || {}).forEach(function (k) { cols.appendChild(el('div', 'muted', k.toLowerCase().replace(/_/g, ' ') + ': ' + s.columns[k].join(', '))); });
      box.appendChild(cols);

      var c = el('div', 'card'); box.appendChild(c);
      c.appendChild(el('h2', null, 'Issues (' + d.issues.length + ')'));
      if (!d.issues.length) { c.appendChild(el('p', 'muted', 'Everything matched within your tolerance.')); return; }
      var fr = el('div', 'row'); fr.style.marginBottom = '8px';
      var catSel = el('select'); catSel.style.maxWidth = '300px'; catSel.appendChild(new Option('All kinds', ''));
      Object.keys(s.issues || {}).forEach(function (k) { catSel.appendChild(new Option((issueName[k] || k) + ' (' + s.issues[k] + ')', k)); });
      var stSel = el('select'); stSel.style.maxWidth = '180px'; [['', 'Any status'], ['OPEN', 'Open'], ['RAISED', 'Raised with platform'], ['RESOLVED', 'Resolved']].forEach(function (x) { stSel.appendChild(new Option(x[1], x[0])); });
      fr.appendChild(catSel); fr.appendChild(stSel); c.appendChild(fr);
      var table = el('div'); c.appendChild(table);
      function draw() {
        clear(table);
        var t = el('table'), hr = el('tr');
        ['Kind', 'Order ID', 'Bill', 'Expected', 'Actual', 'Details', 'Status'].forEach(function (h, i) { hr.appendChild(el('th', i === 3 || i === 4 ? 'n' : '', h)); }); t.appendChild(hr);
        var shown = 0;
        d.issues.forEach(function (i) {
          if (catSel.value && i.category !== catSel.value) return;
          if (stSel.value && i.status !== stSel.value) return;
          if (++shown > 1000) return;
          var tr = el('tr');
          tr.appendChild(el('td', null, issueName[i.category] || i.category));
          [i.orderRef, i.billLabel].forEach(function (v) { tr.appendChild(el('td', 'nw', v)); });
          [i.expected, i.actual].forEach(function (v) { tr.appendChild(el('td', 'n', v ? rupees(v) : '—')); });
          tr.appendChild(el('td', null, i.details));
          var td = el('td'), ss = el('select'); ss.style.minWidth = '130px';
          [['OPEN', 'Open'], ['RAISED', 'Raised'], ['RESOLVED', 'Resolved']].forEach(function (x) { ss.appendChild(new Option(x[1], x[0])); }); ss.value = i.status;
          var note = el('input'); note.placeholder = 'Note / ticket no.'; note.value = i.note; note.maxLength = 500; note.style.marginTop = '4px';
          function save() { api('POST', '/v1/outlets/' + o.id + '/recon-issues/' + i.id, { status: ss.value, note: note.value }).then(function () { i.status = ss.value; i.note = note.value; toast('Saved'); }, fail); }
          ss.onchange = save; note.onchange = save;
          td.appendChild(ss); td.appendChild(note); tr.appendChild(td); t.appendChild(tr);
        });
        table.appendChild(t);
        if (shown > 1000) table.appendChild(el('p', 'muted', 'Showing 1,000 of ' + shown + '. Narrow by kind, or download the CSV for all.'));
      }
      catSel.onchange = draw; stSel.onchange = draw; draw();
    }, function (e) { S.reconFile = null; fail(e); render(); });
  }

  function adminView() {
    var box = el('div', 'card'); main.appendChild(box); box.appendChild(el('p', 'muted', 'Loading…'));
    api('GET', '/v1/admin/outlets').then(function (rows) {
      clear(box); box.appendChild(el('h2', null, 'All outlets (' + rows.length + ')'));
      var t = el('table'), hr = el('tr'); ['Outlet', 'Owner', 'Device code', 'Last upload', 'Plan', 'AI this month', ''].forEach(function (h) { hr.appendChild(el('th', null, h)); }); t.appendChild(hr);
      rows.forEach(function (o) {
        var r = el('tr'), ai = (o.addons || '').toUpperCase().split(',').map(function (a) { return a.trim(); }).indexOf('AI') >= 0;
        [o.name, o.ownerPhone, o.deviceCode || '—', when(o.lastPush), (o.plan || '—') + (o.planExpires ? ' till ' + o.planExpires : '') + (o.hasKey ? ' · key set' : ''),
          ai ? (o.aiUsed || 0) + ' / ' + (o.aiCap == null ? 300 : o.aiCap) : 'Off'].forEach(function (v) { r.appendChild(el('td', null, v)); });
        var c = el('td'), b = el('button', 'btn ghost', 'Plan & key'); b.onclick = function () { licence(o); }; c.appendChild(b); r.appendChild(c); t.appendChild(r);
      });
      box.appendChild(t);
    }, function (e) { clear(box); fail(e); });
  }

  function licence(o) {
    clear(main);
    var c = el('div', 'card narrow'); c.appendChild(el('h1', null, o.name));
    c.appendChild(el('p', 'muted', 'Device code: ' + (o.deviceCode || 'not connected') + '. Make the key in the License Manager for this device code and paste it here; the device picks it up by itself.'));
    function field(label, value, ph) { c.appendChild(el('label', null, label)); var i = el('input'); i.value = value || ''; if (ph) i.placeholder = ph; c.appendChild(i); return i; }
    var plan = field('Plan name', o.plan, 'Yearly'), exp = field('Valid till (YYYY-MM-DD)', o.planExpires), key = field('Activation key', '', o.hasKey ? 'A key is set — paste to replace' : 'TLX1-…');
    var addons = field('Add-ons (comma separated, e.g. RECON, AI)', o.addons);
    c.appendChild(el('p', 'muted', 'Add AI to switch on the AI Assistant for this outlet. It stays off until you do.'));
    var cap = field('AI questions per month', String(o.aiCap == null ? 300 : o.aiCap)); cap.type = 'number'; cap.min = '0'; cap.max = '100000';
    var note = field('Note', o.note);
    var row = el('div', 'row'); row.style.marginTop = '14px';
    var save = el('button', 'btn', 'Save'), back = el('button', 'btn ghost', 'Back');
    save.onclick = function () {
      var n = Number(cap.value);
      if (!/^\d+$/.test(cap.value.trim()) || n > 100000) { fail(new Error('AI questions per month must be a whole number from 0 to 100000.')); return; }
      api('POST', '/v1/admin/outlets/' + o.id + '/license', { plan: plan.value, planExpires: exp.value, licenseKey: key.value.trim() || null, addons: addons.value, note: note.value, aiMonthlyCap: n })
        .then(function () { toast('Saved'); S.view = 'admin'; render(); }, fail);
    };
    back.onclick = function () { S.view = 'admin'; render(); };
    row.appendChild(save); row.appendChild(back); c.appendChild(row); main.appendChild(c);
  }

  load();
})();
