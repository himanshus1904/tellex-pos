/* Counter display: live tables, running orders, bill requests and food ready to serve. Read-only. */
(function () {
  'use strict';
  var t = TX.t, el = TX.el, main = TX.$('main'), bar = TX.$('bar');
  var floor = null, kitchen = null, skew = 0;
  var clock = el('div', 'sub'); clock.style.fontSize = '20px'; clock.style.fontWeight = '700'; bar.appendChild(clock); TX.clock(clock);
  bar.appendChild(TX.langButton());
  var back = el('a', 'btn-bar', t('Screens', 'स्क्रीन')); back.href = '/?menu=1'; back.style.textDecoration = 'none'; bar.appendChild(back);
  main.className = 'cols';
  TX.hello().then(function (h) { if (h.restaurant) TX.$('title').textContent = h.restaurant; });

  function load(what) {
    if (what.floor) TX.api('GET', '/api/floor').then(function (d) { floor = d; skew = d.now - Date.now(); render(); }, function (e) { if (!e.network) TX.fail(e); });
    if (what.kitchen) TX.api('GET', '/api/kitchen').then(function (d) { kitchen = d; render(); }, function () {});
  }

  function render() {
    if (!floor) return;
    var now = Date.now() + skew;
    TX.clear(main);
    var left = el('div'), right = el('div');
    if (!floor.dayOpen) left.appendChild(el('div', 'banner warn', t('Day is not started on the main device.', 'मुख्य डिवाइस पर दिन शुरू नहीं हुआ।')));
    var lg = el('div', 'legend');
    lg.innerHTML = '<span><i></i>' + TX.esc(t('Free', 'खाली')) + '</span><span><i class="r"></i>' + TX.esc(t('Running', 'चालू')) + '</span><span><i class="b"></i>' + TX.esc(t('Bill printed', 'बिल बना')) + '</span>';
    left.appendChild(lg);
    floor.areas.forEach(function (a) {
      if (floor.areas.length > 1) left.appendChild(el('div', 'area-title', a.name));
      var tiles = el('div', 'tiles');
      a.tables.forEach(function (tb) {
        var d = el('div', 'tile ' + tb.state + (tb.billRequested ? ' req' : ''));
        d.appendChild(el('div', 't', tb.name));
        if (tb.state === 'FREE') d.appendChild(el('div', 'muted', t('Free', 'खाली')));
        else {
          d.appendChild(el('div', 'amt', TX.rupees(tb.amount)));
          d.appendChild(el('div', 'mins', TX.mins(tb.since, now) + ' ' + t('min', 'मि')));
          if (tb.billRequested) d.appendChild(el('div', 'badge', t('BILL', 'बिल')));
        }
        tiles.appendChild(d);
      });
      left.appendChild(tiles);
    });

    var req = floor.orders.filter(function (o) { return o.billRequested; });
    if (req.length) {
      right.appendChild(el('h2', null, t('Bill requested', 'बिल माँगा')));
      var rl = el('div', 'olist'); req.forEach(function (o) { rl.appendChild(row(o.label, TX.rupees(o.amount), 'req')); }); right.appendChild(rl);
    }
    var ready = kitchen ? kitchen.tickets.filter(function (k) { return k.status === 'READY'; }) : [];
    right.appendChild(el('h2', null, t('Ready to serve', 'परोसने को तैयार')));
    var rd = el('div', 'olist');
    if (!ready.length) rd.appendChild(el('div', 'muted', t('Nothing waiting', 'कुछ इंतज़ार में नहीं')));
    ready.forEach(function (k) { rd.appendChild(row((k.table || TX.typeLabel(k.type)) + ' · KOT #' + k.kotNo, k.items.filter(function (i) { return !i.cancelled; }).length + ' ' + t('items', 'आइटम'), 'ready')); });
    right.appendChild(rd);

    var others = floor.orders.filter(function (o) { return o.type !== 'DINE_IN'; });
    right.appendChild(el('h2', null, t('Takeaway & delivery', 'पार्सल और डिलीवरी')));
    var ol = el('div', 'olist');
    if (!others.length) ol.appendChild(el('div', 'muted', t('None running', 'कोई चालू नहीं')));
    others.forEach(function (o) { ol.appendChild(row(o.label, TX.rupees(o.amount) + ' · ' + TX.mins(o.since, now) + ' ' + t('min', 'मि'), o.status === 'BILLED' ? 'billed' : '')); });
    right.appendChild(ol);
    right.querySelectorAll('h2').forEach(function (h) { h.style.margin = '14px 0 8px'; });
    main.appendChild(left); main.appendChild(right);
  }

  function row(a, b, cls) {
    var r = el('div', 'orow' + (cls === 'ready' ? ' ready' : ''));
    r.appendChild(el('b', null, a)); r.appendChild(el('span', 'num', b));
    if (cls === 'req') r.style.borderColor = 'var(--danger)';
    return r;
  }

  TX.live(function (topics) {
    if (topics.indexOf('online') >= 0 || topics.indexOf('hello') >= 0) TX.online(false);
    var hello = topics.indexOf('hello') >= 0;
    load({ floor: hello || topics.indexOf('floor') >= 0, kitchen: hello || topics.indexOf('kitchen') >= 0 });
  });
  setInterval(render, 30000);
  setInterval(function () { load({ floor: true, kitchen: true }); }, 120000);
})();
