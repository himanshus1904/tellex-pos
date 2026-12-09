/* Sales dashboard (v2.3). Needs a login with "View all reports"; locks itself when idle. Live while the day is open. */
(function () {
  'use strict';
  var t = TX.t, el = TX.el, main = TX.$('main'), bar = TX.$('bar');
  main.className = 'wrap dv-wrap';

  // ---------- header ----------
  var updated = el('span', 'bar-chip'), period = el('select', 'bar-select'), who = el('span', 'bar-chip ghost');
  var print = el('button', 'btn-bar', t('Print', 'प्रिंट')), lock = el('button', 'btn-bar', t('Lock', 'लॉक'));
  var back = el('a', 'btn-bar', t('Screens', 'स्क्रीन')); back.href = '/?menu=1'; back.style.textDecoration = 'none';
  period.setAttribute('aria-label', t('Choose day', 'दिन चुनें')); print.title = t('Print the X report on the main printer', 'मुख्य प्रिंटर पर X रिपोर्ट प्रिंट करें');
  [updated, period, el('div', 'grow'), who, TX.langButton(), print, lock, back].forEach(function (n) { bar.appendChild(n); });

  var hello = null, live = false, chosen = '', data = null, hourMode = 'sales', listTab = 'top', busy = false, again = false;

  lock.onclick = function () { TX.api('POST', '/api/logout', {}).then(start, start); };
  print.onclick = function () {
    print.disabled = true;
    TX.api('POST', '/api/dashboard/print', {}).then(function () { TX.toast(t('Sent to the printer', 'प्रिंटर को भेजा')); }, TX.fail).then(function () { print.disabled = false; });
  };
  period.onchange = function () { chosen = period.value; load(); };
  TX.onLoginLost = function () { start(); };

  function start() {
    hello = null; who.textContent = ''; showControls(false);
    TX.hello().then(function (h) {
      setTitle(h.restaurant);
      if (h.user && h.perms.indexOf('VIEW_REPORTS') >= 0) return h;
      return TX.login(main, 'VIEW_REPORTS');
    }).then(function (h) {
      hello = h; who.textContent = t('Cashier: ', 'कैशियर: ') + h.user.name; showControls(true);
      TX.idleLock(Math.min(h.idleMinutes, 5), start);
      if (!live) {
        live = true;
        TX.live(function (tp) { if (hello && isLive() && (tp.indexOf('bills') >= 0 || tp.indexOf('floor') >= 0 || tp.indexOf('hello') >= 0)) load(); });
      }
      if (window.TXAI) TXAI.mount({ enabled: !!h.ai, endpoint: '/api/ai/chat', feedbackEndpoint: '/api/ai/feedback', headers: { 'X-Tellex': '1' }, context: aiContext });
      load();
    }, TX.fail);
  }
  function setTitle(name) { TX.$('title').textContent = t('Sales', 'बिक्री') + (name ? ' · ' + name : ''); }
  function showControls(on) { [updated, period, who, print, lock].forEach(function (n) { n.classList.toggle('hidden', !on); }); }
  function isLive() { return !data || data.dayOpen && (!chosen || chosen === data.periodId); }
  function aiContext() { return data ? { screen: 'dashboard', period: data.periodLabel, from: data.from, to: data.to } : { screen: 'dashboard' }; }

  // ---------- formatting ----------
  function pct(bps) { var v = bps / 100; return (Math.round(v * 10) / 10) + '%'; }
  function short(p) {
    var r = p / 100;
    if (r >= 1e7) return '₹' + trim(r / 1e7) + 'Cr';
    if (r >= 1e5) return '₹' + trim(r / 1e5) + 'L';
    if (r >= 1e3) return '₹' + trim(r / 1e3) + 'k';
    return '₹' + Math.round(r);
  }
  function trim(x) { return (Math.round(x * 10) / 10).toString(); }
  function hourLabel(h) { return (h % 12 || 12) + (h < 12 ? ' AM' : ' PM'); }

  // ---------- pieces ----------
  function kpi(o) {
    var k = el('div', 'dv-kpi' + (o.cls ? ' ' + o.cls : ''));
    var hd = el('div', 'hd'), lab = el('div', 'l', o.label); lab.title = o.label; hd.appendChild(lab); if (o.chip) hd.appendChild(o.chip); k.appendChild(hd);
    var v = el('div', 'v', o.value); v.title = o.value; k.appendChild(v);
    if (o.foot || o.footRight) {
      var s = el('div', 's'), f = el('span', null, o.foot || ''); if (o.footTitle) f.title = o.footTitle; s.appendChild(f);
      if (o.footRight) s.appendChild(typeof o.footRight === 'string' ? el('span', 'r', o.footRight) : o.footRight);
      k.appendChild(s);
    }
    return k;
  }
  function chip(text, cls) { return el('span', 'chip ' + cls, text); }
  function card(title, sub, right, cls) {
    var c = el('section', 'dv-card' + (cls ? ' ' + cls : '')), h = el('div', 'dv-head'), l = el('div');
    l.appendChild(el('h2', null, title)); if (sub) l.appendChild(sub); h.appendChild(l); if (right) h.appendChild(right); c.appendChild(h); return c;
  }
  function seg(options, value, onPick) {
    var s = el('div', 'seg'); s.setAttribute('role', 'tablist');
    options.forEach(function (o) {
      var b = el('button', o[0] === value ? 'on' : '', o[1]); b.setAttribute('role', 'tab'); b.setAttribute('aria-selected', o[0] === value ? 'true' : 'false');
      b.onclick = function () { onPick(o[0]); }; s.appendChild(b);
    });
    return s;
  }

  // ---------- render ----------
  function render(d) {
    data = d;
    TX.clear(main);
    setTitle(d.outlet);
    updated.textContent = (d.dayOpen ? '● ' : '') + t('Updated ', 'अपडेट ') + TX.time(d.updatedAt);
    updated.classList.toggle('live', !!d.dayOpen);
    // period picker
    TX.clear(period);
    (d.periods || []).forEach(function (p) { var o = el('option', null, p.label); o.value = p.id; if (p.id === d.periodId) o.selected = true; period.appendChild(o); });
    period.disabled = !(d.periods || []).length;
    print.disabled = !d.dayOpen;

    if (!d.periodId) { main.appendChild(el('div', 'dv-card dv-empty', t('No sales yet. Start the day on the main device to see the dashboard.', 'अभी कोई बिक्री नहीं। डैशबोर्ड देखने के लिए मुख्य डिवाइस पर दिन शुरू करें।'))); return; }
    if (!d.dayOpen && !chosen) main.appendChild(el('div', 'banner warn dv-banner', t('Day is not started yet. Showing ', 'दिन अभी शुरू नहीं हुआ। दिखा रहे हैं: ') + d.periodLabel + '.'));

    // KPI row
    var k = el('div', 'dv-kpis');
    var delta = null;
    if (d.compareNet !== null && d.compareNet !== undefined && d.compareNet > 0) {
      var ch = (d.net - d.compareNet) * 100 / d.compareNet, sign = ch > 0.05 ? 'up' : ch < -0.05 ? 'down' : 'flat';
      delta = chip((ch > 0 ? '+' : '') + (Math.round(ch * 10) / 10) + '%', sign); delta.title = d.compareLabel + ': ' + TX.rupees(d.compareNet);
    }
    k.appendChild(kpi({ label: t('Net sales', 'कुल बिक्री'), value: TX.rupees(d.net), chip: delta, foot: d.compareLabel ? d.compareLabel.replace(/, same time$/, '').replace('vs ', t('vs ', 'तुलना: ')) : '', footTitle: d.compareLabel || '', footRight: d.bills + ' ' + t('bills', 'बिल') }));
    var tgt = null;
    if (d.avgTarget > 0) tgt = chip(d.avg >= d.avgTarget ? t('On target', 'लक्ष्य पूरा') : t('Below target', 'लक्ष्य से कम'), d.avg >= d.avgTarget ? 'ok' : 'warn');
    k.appendChild(kpi({ label: t('Average bill', 'औसत बिल'), value: TX.money(d.avg), chip: tgt, foot: d.avgTarget > 0 ? t('Target ', 'लक्ष्य ') + TX.rupees(d.avgTarget) : t('Per paid bill', 'हर बिल का औसत') }));
    if (d.dayOpen) {
      k.appendChild(kpi({ label: t('Running now', 'अभी चालू'), value: TX.rupees(d.runningValue), chip: d.tablesTotal ? chip(d.tablesBusy + '/' + d.tablesTotal + ' ' + t('tables', 'टेबल'), 'info') : null,
        foot: d.runningOrders + ' ' + t(d.runningOrders === 1 ? 'order' : 'orders', 'ऑर्डर') }));
    } else {
      k.appendChild(kpi({ label: t('Day', 'दिन'), value: d.periodLabel, foot: t('Opened ', 'शुरू ') + TX.time(d.openedAt) + (d.openedBy ? ' · ' + d.openedBy : '') }));
    }
    var over = d.discountCapBps > 0 && d.discountPctBps > d.discountCapBps;
    k.appendChild(kpi({ label: t('Discounts', 'छूट'), value: TX.money(d.discount), cls: over ? 'warn' : '',
      chip: d.discountCapBps > 0 ? chip(t('Cap ', 'सीमा ') + '<' + pct(d.discountCapBps), over ? 'warn' : 'note') : null,
      foot: pct(d.discountPctBps) + ' ' + t('of sales', 'बिक्री का') }));
    var bad = d.cancelledItems > 0 || d.voids > 0;
    var view = el('button', 'lnk', t('View log →', 'लॉग देखें →')); view.onclick = function () { listTab = 'cancel'; draw(); var c = TX.$('dv-list'); if (c) c.scrollIntoView({ behavior: 'smooth', block: 'start' }); };
    k.appendChild(kpi({ label: '⚠ ' + t('Cancelled', 'रद्द'), cls: bad ? 'alert' : '', chip: bad ? view : null,
      value: TX.rupees(d.cancelledValue),
      foot: d.cancelledItems + ' ' + t(d.cancelledItems === 1 ? 'item' : 'items', 'आइटम'),
      footRight: d.voids + ' ' + t('voided', 'बिल रद्द') + (d.voidValue ? ' · ' + TX.rupees(d.voidValue) : '') }));
    k.appendChild(kpi({ label: t('GST & net', 'GST और नेट'), value: TX.money(d.tax), chip: d.gstSlabLabel ? chip(d.gstSlabLabel, 'note') : null,
      foot: t('Net ', 'नेट ') + TX.money(d.netAfterTax) }));
    main.appendChild(k);

    var grid = el('div', 'dv-grid'); grid.id = 'dv-grid'; main.appendChild(grid);
    draw();
  }

  /** The three cards (redrawn on toggles without refetching). */
  function draw() {
    var d = data, grid = TX.$('dv-grid'); if (!d || !grid) return;
    TX.clear(grid);

    // payments & cash drawer
    var total = d.byMode.reduce(function (s, m) { return s + m.amount; }, 0);
    var cash = d.byMode.filter(function (m) { return m.key === 'CASH'; })[0];
    var payCard = card(t('Payments & cash drawer', 'भुगतान और कैश'), el('div', 'sub', t('Mode split and drawer check', 'मोड अनुसार और गल्ले की जाँच')),
      total > 0 && cash ? chip(Math.round(cash.amount * 100 / total) + '% ' + t('cash', 'कैश'), 'warn') : null);
    if (total > 0) {
      var pay = el('div', 'dv-pay');
      pay.appendChild(TXC.donut(d.byMode.map(function (m) { return { key: m.key, label: modeLabel(m), amount: m.amount }; }),
        { fmt: TX.rupees, centerLabel: t('Collected', 'प्राप्त'), center: TX.rupees(total), title: t('Payments by mode', 'मोड अनुसार भुगतान') }));
      pay.appendChild(TXC.legend(d.byMode.map(function (m) { return { key: m.key, label: modeLabel(m), amount: m.amount }; }), { fmt: TX.rupees }));
      payCard.appendChild(pay);
    } else payCard.appendChild(el('div', 'dv-empty', t('No payments yet', 'अभी कोई भुगतान नहीं')));
    if (d.cashKnown) {
      var box = el('div', 'dv-cash'), l = el('div');
      l.appendChild(el('div', 't', d.dayOpen ? t('Expected cash in drawer', 'गल्ले में होना चाहिए') : t('Expected cash at close', 'बंद के समय अपेक्षित कैश')));
      var parts = [TX.rupees(d.openingCash) + ' ' + t('opening float', 'शुरुआती कैश'), '+ ' + TX.rupees(d.cashSales) + ' ' + t('cash sales', 'कैश बिक्री')];
      if (d.cashOut) parts.push('− ' + TX.rupees(d.cashOut) + ' ' + t('cash expenses', 'कैश खर्च'));
      if (d.otherCash) parts.push((d.otherCash > 0 ? '+ ' : '− ') + TX.rupees(Math.abs(d.otherCash)) + ' ' + t('other', 'अन्य'));
      l.appendChild(el('div', 'd', parts.join(' ')));
      box.appendChild(l); box.appendChild(el('div', 'v', TX.money(d.expectedCash)));
      payCard.appendChild(box);
    }
    if (d.channelMix.length) {
      var mixTotal = d.channelMix.reduce(function (s, m) { return s + m.amount; }, 0);
      var agg = d.channelMix.filter(function (m) { return m.key === 'SWIGGY' || m.key === 'ZOMATO'; }).reduce(function (s, m) { return s + m.amount; }, 0);
      var mix = el('div', 'dv-mix'), hd = el('div', 'hd');
      hd.appendChild(el('b', null, t('Order channel mix', 'ऑर्डर चैनल')));
      var ap = mixTotal > 0 ? Math.round(agg * 100 / mixTotal) : 0;
      hd.appendChild(el('span', 'muted', t('Direct ', 'सीधे ') + (100 - ap) + '% · ' + t('Aggregators ', 'एग्रीगेटर ') + ap + '%'));
      mix.appendChild(hd);
      mix.appendChild(TXC.stack(d.channelMix.map(function (m) { return { key: m.key, label: TX.typeLabel(m.key), amount: m.amount, count: m.count }; }), { fmt: TX.rupees, countWord: t('bills', 'बिल') }));
      payCard.appendChild(mix);
    }
    grid.appendChild(payCard);

    // hourly
    var peaks = d.hourly.filter(function (h) { return h.peak; });
    var sub = el('div', 'sub');
    if (peaks.length) {
      sub.appendChild(document.createTextNode(t('Peaks: ', 'सबसे व्यस्त: ')));
      peaks.sort(function (a, b) { return a.hour - b.hour; }).forEach(function (p, i) {
        if (i) sub.appendChild(document.createTextNode(' & '));
        sub.appendChild(el('b', i === peaks.length - 1 ? 'peak' : '', hourLabel(p.hour) + ' (' + TX.rupees(p.sales) + ')'));
      });
    } else sub.textContent = t('Bills by the hour they were paid', 'जिस घंटे बिल चुकाया गया');
    var hourCard = card(t('Hourly sales rush', 'घंटे अनुसार बिक्री'), sub, seg([['sales', '₹ ' + t('Sales', 'बिक्री')], ['bills', t('Bills', 'बिल')]], hourMode, function (m) { hourMode = m; draw(); }), 'dv-wide');
    if (d.hourly.length) {
      hourCard.appendChild(TXC.columns(d.hourly.map(function (h) {
        var v = hourMode === 'sales' ? h.sales : h.bills;
        return { label: hourLabel(h.hour).replace(' ', ''), value: v, strong: h.peak, tip: [hourLabel(h.hour) + ' – ' + hourLabel((h.hour + 1) % 24), TX.rupees(h.sales) + ' · ' + h.bills + ' ' + t('bills', 'बिल')] };
      }), { axisFmt: hourMode === 'sales' ? short : function (v) { return String(Math.round(v)); }, title: t('Sales by hour', 'घंटे अनुसार बिक्री') }));
    } else hourCard.appendChild(el('div', 'dv-empty', t('No bills yet', 'अभी कोई बिल नहीं')));
    grid.appendChild(hourCard);

    // top items / cancelled log
    var listCard = card('', null, null); listCard.id = 'dv-list';
    TX.clear(listCard);
    var tabs = seg([['top', t('Top items', 'टॉप आइटम') + ' (' + d.topItems.length + ')'], ['cancel', t('Cancelled log', 'रद्द लॉग') + ' (' + d.cancelLog.length + ')']], listTab, function (m) { listTab = m; draw(); });
    tabs.classList.add('dv-tabs'); listCard.appendChild(tabs);
    if (listTab === 'top') {
      if (d.topItems.length) listCard.appendChild(TXC.hbars(d.topItems.map(function (it) {
        var right = el('span'); right.appendChild(document.createTextNode(it.qty + ' ' + t('qty', 'नग') + ' · ')); right.appendChild(el('b', null, TX.rupees(it.amount)));
        return { label: it.name, value: it.qty, rightNode: right };
      }), { ranked: true }));
      else listCard.appendChild(el('div', 'dv-empty', t('No items sold yet', 'अभी कोई आइटम नहीं बिका')));
    } else {
      if (d.cancelLog.length) {
        var log = el('div', 'dv-log');
        d.cancelLog.forEach(function (c) {
          var r = el('div', 'r');
          r.appendChild(el('span', 'n', c.qty + ' × ' + c.item)); r.appendChild(el('span', 'a', TX.rupees(c.value)));
          r.appendChild(el('span', 'm', [TX.time(c.at), c.table, c.by ? t('by ', 'द्वारा ') + c.by : '', c.reason ? '“' + c.reason + '”' : ''].filter(Boolean).join(' · ')));
          log.appendChild(r);
        });
        listCard.appendChild(log);
      } else listCard.appendChild(el('div', 'dv-empty', t('Nothing cancelled. Good going!', 'कुछ रद्द नहीं हुआ। बढ़िया!')));
    }
    grid.appendChild(listCard);
  }
  function modeLabel(m) {
    return ({ CASH: t('Cash', 'नकद'), CARD: t('Card', 'कार्ड'), UPI: 'UPI', ONLINE: t('Online', 'ऑनलाइन'), CREDIT: t('Credit', 'उधार'), WALLET: t('Wallet', 'वॉलेट') })[m.key] || m.label || m.key;
  }

  function load() {
    if (!hello) return;
    if (busy) { again = true; return; }
    busy = true;
    TX.api('GET', '/api/dashboard' + (chosen ? '?period=' + encodeURIComponent(chosen) : '')).then(render, function (e) { if (!e.network && e.code !== 'LOGIN') TX.fail(e); })
      .then(function () { busy = false; if (again) { again = false; load(); } });
  }

  setInterval(function () { if (isLive()) load(); }, 60000);
  start();
})();
