/* Counter billing in the browser. Every action runs on the main device (same rules, numbers and printers). */
(function () {
  'use strict';
  var t = TX.t, el = TX.el, main = TX.$('main'), bar = TX.$('bar');
  var S = { hello: null, menu: null, floor: null, view: 'tables', order: null, cat: 'all', billsDay: 'today', billsQ: '', skew: 0 };
  var live = false;

  // ---------- top bar ----------
  var userLbl = el('div', 'sub'); bar.appendChild(userLbl);
  var clock = el('div', 'sub'); clock.style.fontWeight = '700'; bar.appendChild(clock); TX.clock(clock);
  function barBtn(label, key, fn) { var b = el('button', 'btn-bar', label); if (key) b.appendChild(el('kbd', null, key)); b.onclick = fn; bar.appendChild(b); return b; }
  var bTables = barBtn(t('Tables', 'टेबल'), 'F1', function () { go('tables'); });
  var bTake = barBtn(t('Takeaway', 'पार्सल'), 'F2', function () { newOrder('TAKEAWAY'); });
  var bBills = barBtn(t('Bills', 'बिल'), 'F3', function () { go('bills'); });
  bar.appendChild(TX.langButton());
  var bLock = barBtn(t('Lock', 'लॉक'), null, function () { TX.api('POST', '/api/logout', {}).then(start, start); });
  var back = el('a', 'btn-bar', t('Screens', 'स्क्रीन')); back.href = '/?menu=1'; back.style.textDecoration = 'none'; bar.appendChild(back);
  function showBar(on) { [bTables, bTake, bBills, bLock].forEach(function (b) { b.classList.toggle('hidden', !on); }); }

  TX.onLoginLost = function () { start(); };

  // ---------- start / login ----------
  function start() {
    S.hello = null; showBar(false); userLbl.textContent = '';
    TX.hello().then(function (h) {
      if (h.restaurant) { TX.$('title').textContent = h.restaurant; document.title = h.restaurant + ' · ' + t('Billing', 'बिलिंग'); }
      if (h.user && h.perms.indexOf('TAKE_ORDER') >= 0) return h;
      main.className = 'bview';
      return TX.login(main, 'TAKE_ORDER');
    }).then(function (h) {
      S.hello = h; userLbl.textContent = h.user.name + ' (' + TX.m(h.user.roleLabel) + ')';
      showBar(true);
      bBills.classList.toggle('hidden', !can('BILL_AND_PAY'));
      if (!live) { live = true; TX.live(onTopics); TX.idleLock(h.idleMinutes, start); }
      return loadMenu();
    }).then(function () {
      if (S.order) go('order'); else go('tables');
    }, TX.fail);
  }
  function can(p) { return S.hello && S.hello.perms.indexOf(p) >= 0; }

  function onTopics(tp) {
    if (!S.hello) return;
    var any = function (x) { return tp.indexOf(x) >= 0 || tp.indexOf('hello') >= 0; };
    if (any('menu')) loadMenu().then(function () { if (S.view === 'order') renderMenu(); });
    if (any('floor')) {
      if (S.view === 'tables') loadFloor();
      if (S.view === 'order' && S.order && S.order.id) refreshOrder();
    }
    if (any('bills') && S.view === 'bills') renderBills();
    if (any('online')) TX.online(true);
  }

  function loadMenu() {
    return TX.api('GET', '/api/menu').then(function (m) {
      m.byId = {}; m.byCode = {};
      m.items.forEach(function (i) { m.byId[i.id] = i; m.byCode[i.code.toLowerCase()] = i; });
      // sizes and add-ons (empty for menus without them)
      m.varsByItem = {}; m.groupById = {}; m.variantById = {}; m.addonById = {};
      (m.variants || []).forEach(function (v) { (m.varsByItem[v.itemId] = m.varsByItem[v.itemId] || []).push(v); m.variantById[v.id] = v; });
      (m.groups || []).forEach(function (g) { m.groupById[g.id] = g; g.addons.forEach(function (a) { m.addonById[a.id] = a; }); });
      m.itemGroups = m.itemGroups || {};
      S.menu = m;
    });
  }

  function go(view) {
    if (!S.hello) return;
    if (view === 'bills' && !can('BILL_AND_PAY')) return;
    S.view = view;
    if (view === 'tables') { S.order = null; loadFloor(); }
    else if (view === 'order') renderOrder();
    else if (view === 'bills') renderBills();
  }

  // ---------- tables ----------
  function loadFloor() {
    return TX.api('GET', '/api/floor').then(function (f) { S.floor = f; S.skew = f.now - Date.now(); if (S.view === 'tables') renderTables(); }, TX.fail);
  }

  function renderTables() {
    var f = S.floor, now = Date.now() + S.skew;
    main.className = 'bview'; TX.clear(main);
    licenseBanner();
    if (!f.dayOpen) main.appendChild(el('div', 'banner warn', t('Day is not started. Start the day on the main device.', 'दिन शुरू नहीं हुआ। मुख्य डिवाइस पर दिन शुरू करें।')));
    var cols = el('div', 'cols'); cols.style.padding = '0';
    var left = el('div'), right = el('div');
    f.areas.forEach(function (a) {
      if (f.areas.length > 1) left.appendChild(el('div', 'area-title', a.name));
      var tiles = el('div', 'tiles');
      a.tables.forEach(function (tb) {
        var b = el('button', 'tile ' + tb.state + (tb.billRequested ? ' req' : '')); b.type = 'button';
        b.appendChild(el('div', 't', tb.name));
        if (tb.state === 'FREE') b.appendChild(el('div', 'muted', t('Free', 'खाली')));
        else {
          b.appendChild(el('div', 'amt', TX.rupees(tb.amount)));
          b.appendChild(el('div', 'mins', TX.mins(tb.since, now) + ' ' + t('min', 'मि') + (tb.unsent ? ' · ' + tb.unsent + ' ' + t('not sent', 'नहीं भेजे') : '')));
          if (tb.billRequested) b.appendChild(el('div', 'badge', t('BILL', 'बिल')));
        }
        b.onclick = function () { openTable(tb); };
        tiles.appendChild(b);
      });
      left.appendChild(tiles);
    });
    var act = el('div', 'row'); act.style.marginBottom = '12px';
    [['TAKEAWAY', t('New takeaway', 'नया पार्सल')], ['DELIVERY', t('New delivery', 'नई डिलीवरी')], ['SWIGGY', 'Swiggy'], ['ZOMATO', 'Zomato']].forEach(function (x) {
      var b = el('button', 'btn info', x[1]); b.onclick = function () { newOrder(x[0]); }; act.appendChild(b);
    });
    right.appendChild(act);
    right.appendChild(el('h2', null, t('Running orders', 'चालू ऑर्डर')));
    var list = el('div', 'olist');
    var others = f.orders.filter(function (o) { return o.type !== 'DINE_IN'; });
    if (!others.length) list.appendChild(el('div', 'muted', t('None', 'कोई नहीं')));
    others.forEach(function (o) {
      var r = el('button', 'orow'); r.type = 'button'; r.style.width = '100%'; r.style.textAlign = 'left';
      r.appendChild(el('b', null, o.label)); r.appendChild(el('span', 'num', TX.rupees(o.amount) + (o.status === 'BILLED' ? ' · ' + t('billed', 'बिल बना') : '')));
      r.onclick = function () { openOrder(o.id); };
      list.appendChild(r);
    });
    right.appendChild(list);
    cols.appendChild(left); cols.appendChild(right); main.appendChild(cols);
  }

  function licenseBanner() {
    var l = S.hello && S.hello.license;
    if (l && l.attention) main.appendChild(el('div', 'banner ' + (l.urgent ? 'bad' : 'warn'), TX.m(l.headline)));
  }

  function freshOrder(type, tableId, tableName) {
    return { id: null, type: type, tableId: tableId, label: tableName || TX.typeLabel(type), data: null, cart: [], requestId: TX.uuid(), customerName: '', customerPhone: '', platformRef: '' };
  }
  function newOrder(type) {
    if (!S.hello) return;
    S.order = freshOrder(type, null, null); go('order');
  }
  function openTable(tb) {
    S.order = freshOrder('DINE_IN', tb.id, tb.name);
    if (tb.orderId) { S.order.id = tb.orderId; refreshOrder(); }
    go('order');
  }
  function openOrder(id) {
    S.order = freshOrder('TAKEAWAY', null, null); S.order.id = id;
    refreshOrder().then(function () { go('order'); });
  }
  function refreshOrder() {
    var o = S.order; if (!o || !o.id) return Promise.resolve();
    return TX.api('GET', '/api/order?id=' + o.id).then(function (d) {
      if (S.order !== o) return;
      o.data = d; o.type = d.type; o.tableId = d.tableId; o.label = d.label;
      if (!o.customerName) o.customerName = d.customerName; if (!o.customerPhone) o.customerPhone = d.customerPhone; if (!o.platformRef) o.platformRef = d.platformRef || '';
      if (S.view === 'order') renderTicket();
    }, TX.fail);
  }

  // ---------- order: menu ----------
  var searchBox, itemsBox, catsBox, ticketBox;
  function renderOrder() {
    main.className = ''; TX.clear(main);
    var split = el('div', 'split'), menu = el('div', 'menu'); ticketBox = el('div', 'ticket');
    var sb = el('div', 'search');
    searchBox = el('input', 'in'); searchBox.placeholder = t('Item code or name, then Enter  (e.g. 12 or 12*3)', 'आइटम कोड या नाम, फिर Enter  (जैसे 12 या 12*3)');
    searchBox.autocomplete = 'off';
    searchBox.oninput = function () { renderItems(); };
    searchBox.onkeydown = function (e) {
      if (e.key === 'Enter') { e.preventDefault(); addFromSearch(); }
      else if ((e.key === '+' || e.key === '-') && !searchBox.value) { e.preventDefault(); bumpLast(e.key === '+' ? 1 : -1); }
    };
    sb.appendChild(searchBox); menu.appendChild(sb);
    catsBox = el('div', 'cats'); menu.appendChild(catsBox);
    itemsBox = el('div', 'items'); menu.appendChild(itemsBox);
    split.appendChild(menu); split.appendChild(ticketBox); main.appendChild(split);
    renderMenu(); renderTicket(); searchBox.focus();
  }

  function renderMenu() {
    if (!catsBox) return;
    TX.clear(catsBox);
    [{ id: 'all', name: t('All', 'सभी') }].concat(S.menu.categories).forEach(function (c) {
      var b = el('button', 'cat' + (String(S.cat) === String(c.id) ? ' on' : ''), (TX.lang === 'hi' && c.nameHi) ? c.nameHi : c.name);
      b.onclick = function () { S.cat = c.id; renderMenu(); searchBox.focus(); };
      catsBox.appendChild(b);
    });
    renderItems();
  }

  function matches() {
    var q = (searchBox && searchBox.value || '').trim().toLowerCase().split('*')[0].trim();
    return S.menu.items.filter(function (i) {
      if (q) return i.code.toLowerCase() === q || i.code.toLowerCase().indexOf(q) === 0 || i.name.toLowerCase().indexOf(q) >= 0 || (i.nameHi && i.nameHi.indexOf(q) >= 0);
      return S.cat === 'all' || String(i.categoryId) === String(S.cat);
    }).sort(function (a, b) { return q ? (a.code.toLowerCase() === q ? -1 : b.code.toLowerCase() === q ? 1 : 0) : 0; });
  }

  function price(i) { return i.prices[S.order.type] || i.prices.DINE_IN; }
  function hasOptions(i) { return !!((S.menu.varsByItem[i.id] || []).length || (S.menu.itemGroups[String(i.id)] || []).length); }
  /** Price of one unit of a cart line, shown only; the main device prices it again from its own menu. */
  function unitPrice(c) {
    var i = S.menu.byId[c.menuItemId], v = c.variantId ? S.menu.variantById[c.variantId] : null;
    var base = v ? (v.prices[S.order.type] || v.prices.DINE_IN) : price(i);
    return base + (c.addonIds || []).reduce(function (s, id) { var a = S.menu.addonById[id]; return s + (a ? a.price : 0); }, 0);
  }
  function lineName(c) {
    var i = S.menu.byId[c.menuItemId], v = c.variantId ? S.menu.variantById[c.variantId] : null;
    var n = (TX.lang === 'hi' && i.nameHi) ? i.nameHi : i.name;
    return v ? n + ' (' + ((TX.lang === 'hi' && v.nameHi) ? v.nameHi : v.name) + ')' : n;
  }
  function addonText(c) { return (c.addonIds || []).map(function (id) { var a = S.menu.addonById[id]; return a ? '+ ' + a.name : ''; }).filter(Boolean).join(', '); }

  /** Size / add-on chooser. Enforces each group's min and max; the server checks them again. */
  function chooseOptions(i, qty, done) {
    var sizes = S.menu.varsByItem[i.id] || [], groups = (S.menu.itemGroups[String(i.id)] || []).map(function (g) { return S.menu.groupById[g]; }).filter(Boolean);
    var pick = { variantId: sizes.length === 1 ? sizes[0].id : null, addonIds: [] };
    TX.dialog((TX.lang === 'hi' && i.nameHi) ? i.nameHi : i.name, function (d, close) {
      var body = el('div'); d.appendChild(body);
      var msg = el('div', 'muted'), ok = el('button', 'btn pay'), cancel = el('button', 'btn', t('Close', 'बंद करें'));
      function problem() {
        if (sizes.length && !pick.variantId) return t('Choose a size', 'साइज़ चुनें');
        for (var k = 0; k < groups.length; k++) {
          var g = groups[k], n = g.addons.filter(function (a) { return pick.addonIds.indexOf(a.id) >= 0; }).length;
          if (n < g.min) return t('Choose at least ' + g.min + ': ' + g.name, 'कम से कम ' + g.min + ' चुनें: ' + g.name);
        }
        return '';
      }
      function render() {
        TX.clear(body);
        if (sizes.length) {
          body.appendChild(el('div', 'sect', t('Size', 'साइज़')));
          var row = el('div', 'modes');
          sizes.forEach(function (v) {
            var b = el('button', 'mode' + (pick.variantId === v.id ? ' on' : ''), ((TX.lang === 'hi' && v.nameHi) ? v.nameHi : v.name) + ' · ' + TX.rupees(v.prices[S.order.type] || v.prices.DINE_IN));
            b.onclick = function () { pick.variantId = v.id; render(); }; row.appendChild(b);
          });
          body.appendChild(row);
        }
        groups.forEach(function (g) {
          body.appendChild(el('div', 'sect', g.name + ' (' + g.min + '–' + (g.max || '∞') + ')'));
          var row = el('div', 'modes');
          g.addons.forEach(function (a) {
            var on = pick.addonIds.indexOf(a.id) >= 0;
            var b = el('button', 'mode' + (on ? ' on' : ''), a.name + (a.price ? ' +' + TX.rupees(a.price) : ''));
            b.onclick = function () {
              var mine = g.addons.map(function (x) { return x.id; });
              var chosen = pick.addonIds.filter(function (x) { return mine.indexOf(x) >= 0; });
              if (on) pick.addonIds = pick.addonIds.filter(function (x) { return x !== a.id; });
              else if (g.max === 1) pick.addonIds = pick.addonIds.filter(function (x) { return mine.indexOf(x) < 0; }).concat([a.id]);
              else if (!g.max || chosen.length < g.max) pick.addonIds = pick.addonIds.concat([a.id]);
              render();
            };
            row.appendChild(b);
          });
          body.appendChild(row);
        });
        var p = problem(); msg.textContent = p; ok.disabled = !!p;
        ok.textContent = t('Add', 'जोड़ें') + ' · ' + TX.rupees(unitPrice({ menuItemId: i.id, variantId: pick.variantId, addonIds: pick.addonIds }) * qty);
      }
      ok.onclick = function () { if (problem()) return; close(); done({ menuItemId: i.id, qty: qty, note: '', variantId: pick.variantId, addonIds: pick.addonIds.slice() }); };
      cancel.onclick = close;
      var actions = el('div', 'row'); actions.style.marginTop = '14px'; actions.appendChild(ok); actions.appendChild(cancel);
      d.appendChild(msg); d.appendChild(actions); render();
    });
  }

  function renderItems() {
    TX.clear(itemsBox);
    var list = matches(), q = searchBox.value.trim();
    list.slice(0, 300).forEach(function (i, idx) {
      var b = el('button', 'item' + (i.out ? ' out' : '') + (q && idx === 0 ? ' first' : '')); b.type = 'button';
      var nm = el('div', 'nm'); nm.appendChild(el('span', i.veg ? 'veg' : 'nonveg')); nm.appendChild(document.createTextNode((TX.lang === 'hi' && i.nameHi) ? i.nameHi : i.name));
      b.appendChild(nm); b.appendChild(el('div', 'cd', '#' + i.code)); b.appendChild(el('div', 'pr', TX.rupees(price(i))));
      b.onclick = function () { addItem(i, 1); searchBox.focus(); };
      itemsBox.appendChild(b);
    });
    if (!list.length) itemsBox.appendChild(el('div', 'muted', t('No item found', 'कोई आइटम नहीं मिला')));
  }

  function addFromSearch() {
    var raw = searchBox.value.trim(); if (!raw) return;
    var parts = raw.split('*'), q = parts[0].trim().toLowerCase(), qty = parts.length > 1 ? parseInt(parts[1], 10) : 1;
    if (!(qty >= 1 && qty <= 999)) { TX.toast(t('Quantity must be 1–999', 'मात्रा 1–999 हो'), true); return; }
    var i = S.menu.byCode[q] || matches()[0];
    if (!i) { TX.toast(t('No item found', 'कोई आइटम नहीं मिला'), true); return; }
    addItem(i, qty); searchBox.value = ''; renderItems();
  }

  function addItem(i, qty) {
    if (i.out) { TX.toast(i.name + ': ' + t('out of stock', 'स्टॉक में नहीं'), true); return; }
    if (hasOptions(i)) { chooseOptions(i, qty, pushLine); return; }
    pushLine({ menuItemId: i.id, qty: qty, note: '', variantId: null, addonIds: [] });
  }
  function sameChoice(a, b) { return a.variantId === b.variantId && (a.addonIds || []).join(',') === (b.addonIds || []).join(','); }
  function pushLine(line) {
    var c = S.order.cart, last = c.length ? c[c.length - 1] : null;
    if (last && last.menuItemId === line.menuItemId && !last.note && sameChoice(last, line)) last.qty = Math.min(999, last.qty + line.qty);
    else c.push(line);
    renderTicket();
  }
  function bumpLast(d) { var c = S.order.cart; if (!c.length) return; var l = c[c.length - 1]; l.qty += d; if (l.qty <= 0) c.pop(); renderTicket(); }

  // ---------- order: ticket ----------
  function renderTicket() {
    if (!ticketBox || S.view !== 'order') return;
    var o = S.order, d = o.data;
    TX.clear(ticketBox);
    var head = el('div', 'tk-head');
    head.appendChild(el('div', 'lbl', o.label));
    head.appendChild(el('div', 'muted', TX.typeLabel(o.type) + (d ? ' · #' + d.no + ' · ' + TX.time(d.since) : ' · ' + t('new order', 'नया ऑर्डर'))));
    if (o.type === 'SWIGGY' || o.type === 'ZOMATO') {
      var pr = el('div', 'row'); pr.style.marginTop = '8px';
      var ref = el('input', 'in'); ref.placeholder = TX.typeLabel(o.type) + ' ' + t('order ID (required)', 'ऑर्डर ID (ज़रूरी)'); ref.value = o.platformRef || '';
      ref.maxLength = 40; ref.style.fontSize = '16px'; ref.style.flex = '1';
      ref.oninput = function () { o.platformRef = ref.value.trim(); };
      pr.appendChild(ref); head.appendChild(pr);
    } else if (o.type !== 'DINE_IN') {
      var r = el('div', 'row'); r.style.marginTop = '8px';
      var n = el('input', 'in'); n.placeholder = t('Customer name', 'ग्राहक का नाम'); n.value = o.customerName; n.maxLength = 40; n.style.fontSize = '16px'; n.style.flex = '1';
      var p = el('input', 'in'); p.placeholder = t('Mobile', 'मोबाइल'); p.value = o.customerPhone; p.maxLength = 10; p.inputMode = 'numeric'; p.style.fontSize = '16px'; p.style.width = '130px';
      n.oninput = function () { o.customerName = n.value; }; p.oninput = function () { o.customerPhone = p.value.replace(/\D/g, ''); };
      r.appendChild(n); r.appendChild(p); head.appendChild(r);
    }
    ticketBox.appendChild(head);

    var lines = el('div', 'tk-lines'), sentTotal = 0, newTotal = 0;
    if (d && d.lines.length) {
      lines.appendChild(el('div', 'sect', t('Sent to kitchen', 'किचन भेजे गए')));
      d.lines.forEach(function (l) {
        var row = el('div', 'ln sent' + (l.cancelled ? ' x' : ''));
        row.appendChild(el('div', 'nm', l.qty + ' × ' + ((TX.lang === 'hi' && l.nameHi) ? l.nameHi : l.name)));
        row.appendChild(el('div', 'amt', l.nc ? 'NC' : TX.money(l.price * l.qty, true)));
        var sub = el('div', 'sub');
        if (l.addons) sub.appendChild(el('span', null, l.addons));
        if (l.kotNo) sub.appendChild(el('span', null, 'KOT #' + l.kotNo));
        if (!l.sent) sub.appendChild(el('span', 'pill run', t('not sent (main device)', 'नहीं भेजा (मुख्य डिवाइस)')));
        if (l.note) sub.appendChild(el('span', null, '» ' + l.note));
        if (l.cancelled) sub.appendChild(el('span', 'pill bad', t('cancelled', 'रद्द')));
        else if (l.sent && d.status === 'OPEN') { var cx = el('button', 'link red', t('Cancel', 'रद्द करें')); cx.onclick = function () { cancelLine(l); }; sub.appendChild(cx); }
        row.appendChild(sub); lines.appendChild(row);
        if (!l.cancelled && !l.nc) sentTotal += l.price * l.qty;
      });
    }
    if (o.cart.length) {
      lines.appendChild(el('div', 'sect', t('New — not sent yet', 'नए — अभी नहीं भेजे')));
      o.cart.forEach(function (c, idx) {
        var i = S.menu.byId[c.menuItemId]; if (!i) return;
        var row = el('div', 'ln new');
        var nm = el('div', 'nm', lineName(c));
        if ((c.addonIds || []).length) nm.appendChild(el('div', 'muted', addonText(c)));
        row.appendChild(nm);
        row.appendChild(el('div', 'amt', TX.money(unitPrice(c) * c.qty, true)));
        var sub = el('div', 'sub'), q = el('span', 'qty');
        var minus = el('button', null, '−'), plus = el('button', null, '+');
        minus.onclick = function () { c.qty--; if (c.qty <= 0) o.cart.splice(idx, 1); renderTicket(); };
        plus.onclick = function () { if (c.qty < 999) c.qty++; renderTicket(); };
        q.appendChild(minus); q.appendChild(el('b', null, String(c.qty))); q.appendChild(plus); sub.appendChild(q);
        var note = el('button', 'link', c.note ? '» ' + c.note : t('+ Note', '+ नोट'));
        note.onclick = function () { var v = prompt(t('Note for kitchen (e.g. less spicy)', 'किचन के लिए नोट (जैसे कम तीखा)'), c.note); if (v !== null) { c.note = v.slice(0, 80); renderTicket(); } };
        sub.appendChild(note); row.appendChild(sub); lines.appendChild(row);
        newTotal += unitPrice(c) * c.qty;
      });
    }
    if ((!d || !d.lines.length) && !o.cart.length) lines.appendChild(el('p', 'muted', t('Type an item code, or tap items on the left.', 'आइटम कोड लिखें, या बाईं ओर आइटम दबाएँ।')));
    ticketBox.appendChild(lines);

    var tot = el('div', 'tk-tot');
    if (o.cart.length && sentTotal) { var r1 = el('div', 'r'); r1.appendChild(el('span', null, t('Already ordered', 'पहले से ऑर्डर'))); r1.appendChild(el('span', null, TX.money(sentTotal))); tot.appendChild(r1); }
    var r2 = el('div', 'r big'); r2.appendChild(el('span', null, t('Total (before tax)', 'कुल (टैक्स से पहले)'))); r2.appendChild(el('span', null, TX.money(sentTotal + newTotal))); tot.appendChild(r2);
    ticketBox.appendChild(tot);

    var act = el('div', 'tk-act'), billed = d && d.status === 'BILLED';
    var send = el('button', 'btn info big', t('Send KOT', 'KOT भेजें')); send.appendChild(el('kbd', null, 'F5'));
    send.disabled = !o.cart.length || billed; send.onclick = function () { sendKot(); };
    var pay = el('button', 'btn pay big', billed ? t('Take payment', 'भुगतान लें') : t('Bill & Pay', 'बिल और भुगतान')); pay.appendChild(el('kbd', null, 'F8'));
    pay.disabled = !can('BILL_AND_PAY') || (!o.cart.length && !(d && d.lines.some(function (l) { return !l.cancelled; })));
    pay.onclick = function () { openPay(); };
    act.appendChild(send); act.appendChild(pay); ticketBox.appendChild(act);
    if (billed) { var info = el('div', 'banner warn', t('Bill is printed. To add items, cancel the bill on the main device.', 'बिल बन चुका है। आइटम जोड़ने के लिए मुख्य डिवाइस पर बिल रद्द करें।')); ticketBox.insertBefore(info, act); }
  }

  var sending = false;
  /** Sends the cart. Safe to retry: the same requestId never creates a second KOT. */
  function sendKot() {
    var o = S.order;
    if (!o || !o.cart.length || sending) return Promise.resolve(o && o.id);
    sending = true;
    var body = { requestId: o.requestId, type: o.type, tableId: o.tableId, orderId: o.id, lines: o.cart, customerName: o.customerName || '', customerPhone: o.customerPhone || '', platformRef: o.platformRef || '' };
    return TX.api('POST', '/api/order/submit', body).then(function (r) {
      o.id = r.orderId; o.cart = []; o.requestId = TX.uuid();
      TX.toast(t('KOT sent to kitchen', 'KOT किचन भेजा गया'));
      return refreshOrder().then(function () { return o.id; });
    }, function (e) { TX.fail(e); throw e; }).then(function (v) { sending = false; return v; }, function (e) { sending = false; throw e; });
  }

  function cancelLine(l) {
    TX.dialog(t('Cancel ', 'रद्द: ') + l.name, function (d, close) {
      var qtyL = el('label', 'f', t('Quantity to cancel', 'कितने रद्द करें')), qty = el('input', 'in'); qty.type = 'number'; qty.min = 1; qty.max = l.qty; qty.value = l.qty;
      var rsL = el('label', 'f', t('Reason', 'कारण')); rsL.style.marginTop = '10px';
      var rs = el('input', 'in'); rs.maxLength = 80;
      var quick = el('div', 'row'); quick.style.margin = '8px 0';
      [t('Customer changed mind', 'ग्राहक ने बदला'), t('Wrong order', 'गलत ऑर्डर'), t('Late', 'देरी'), t('Quality issue', 'क्वालिटी')].forEach(function (q) { var b = el('button', 'btn ghost', q); b.onclick = function () { rs.value = q; }; quick.appendChild(b); });
      var ok = el('button', 'btn danger big', t('Cancel item', 'आइटम रद्द करें')); ok.style.width = '100%';
      [qtyL, qty, rsL, rs, quick, ok].forEach(function (x) { d.appendChild(x); });
      ok.onclick = function () {
        var n = parseInt(qty.value, 10);
        if (!(n >= 1 && n <= l.qty)) return TX.toast(t('Check the quantity', 'मात्रा जाँचें'), true);
        if (!rs.value.trim()) return TX.toast(t('Enter a reason', 'कारण लिखें'), true);
        var doIt = function (token) { return TX.api('POST', '/api/order/cancel-item', { orderItemId: l.id, qty: n, reason: rs.value.trim(), approval: token || null }); };
        var p = can('CANCEL_ITEM') ? doIt(null) : TX.approve('CANCEL_ITEM', t('Cancel item', 'आइटम रद्द')).then(doIt);
        p.then(function () { close(); TX.toast(t('Item cancelled', 'आइटम रद्द हुआ')); refreshOrder(); }, TX.fail);
      };
    });
  }

  // ---------- payment ----------
  var P = null;
  function openPay() {
    var o = S.order;
    if (!can('BILL_AND_PAY')) return;
    if ((o.type === 'SWIGGY' || o.type === 'ZOMATO') && !(o.platformRef || '').trim()) { TX.toast(t('Enter the ' + TX.typeLabel(o.type) + ' order ID first.', 'पहले ' + TX.typeLabel(o.type) + ' ऑर्डर ID लिखें।'), true); return; }
    var ready = o.cart.length ? sendKot() : Promise.resolve(o.id);
    ready.then(function (id) {
      if (!id) return;
      var d = o.data;
      var agg = o.type === 'SWIGGY' || o.type === 'ZOMATO';
      P = { orderIds: [id], billId: d && d.status === 'BILLED' ? d.billId : null, discKind: 'PCT', discText: '', reason: '', approval: null,
            pays: [{ mode: agg ? 'ONLINE' : 'CASH', amount: 0, tendered: '' }], requestId: TX.uuid(), preview: null };
      S.view = 'pay';
      return loadPreview();
    }).catch(function () {});
  }

  function discountObj() {
    if (!P.discText) return null;
    if (P.discKind === 'PCT') { var v = parseFloat(P.discText); return v > 0 ? { kind: 'PCT', value: Math.round(Math.min(v, 100) * 100) } : null; }
    var p = TX.parseMoney(P.discText); return p > 0 ? { kind: 'FLAT', value: p } : null;
  }

  function loadPreview() {
    var req = P.billId ? TX.api('GET', '/api/bill?id=' + P.billId).then(function (b) {
      return { lines: b.lines, charges: b.charges, itemsGross: b.itemsGross, discount: b.discount, cgst: b.cgst, sgst: b.sgst, igst: b.igst, roundOff: b.roundOff, total: b.total, label: b.label };
    }) : TX.api('POST', '/api/bill/preview', { orderIds: P.orderIds, discount: discountObj() });
    return req.then(function (pv) {
      P.preview = pv;
      if (P.pays.length === 1) P.pays[0].amount = pv.total;
      renderPay();
    }, TX.fail);
  }

  function renderPay() {
    var pv = P.preview; main.className = 'bview'; TX.clear(main);
    var grid = el('div', 'pay-grid'), left = el('div', 'card'), right = el('div', 'card');
    left.appendChild(el('h2', null, S.order.label + (pv.label ? ' · ' + pv.label : '')));
    var tbl = el('table', 'tbl');
    tbl.innerHTML = '<tr><th>' + TX.esc(t('Item', 'आइटम')) + '</th><th class="r">' + TX.esc(t('Qty', 'मात्रा')) + '</th><th class="r">' + TX.esc(t('Amount', 'राशि')) + '</th></tr>';
    pv.lines.forEach(function (l) {
      var tr = el('tr'); tr.appendChild(el('td', null, (TX.lang === 'hi' && l.nameHi) ? l.nameHi : l.name)); tr.appendChild(el('td', 'r', String(l.qty)));
      tr.appendChild(el('td', 'r', l.isNc ? 'NC' : TX.money(l.amount, true))); tbl.appendChild(tr);
    });
    left.appendChild(tbl);
    var tot = el('div', 'tk-tot');
    function line(a, b, big) { var r = el('div', 'r' + (big ? ' big' : '')); r.appendChild(el('span', null, a)); r.appendChild(el('span', null, b)); tot.appendChild(r); }
    line(t('Items', 'आइटम'), TX.money(pv.itemsGross));
    if (pv.discount) line(t('Discount', 'छूट'), '-' + TX.money(pv.discount));
    pv.charges.forEach(function (c) { line(c.label, TX.money(c.amount)); });
    if (pv.cgst) line('CGST', TX.money(pv.cgst)); if (pv.sgst) line('SGST', TX.money(pv.sgst)); if (pv.igst) line('IGST', TX.money(pv.igst));
    if (pv.roundOff) line(t('Round off', 'राउंड ऑफ'), TX.money(pv.roundOff));
    line(t('TOTAL', 'कुल'), TX.money(pv.total), true);
    left.appendChild(tot);
    if (pv.unsent) left.appendChild(el('div', 'banner warn', pv.unsent + ' ' + t('items on this table are not sent to the kitchen yet (added on another device).', 'इस टेबल के आइटम अभी किचन नहीं भेजे गए (दूसरे डिवाइस पर जोड़े)।')));

    // discount
    if (!P.billId) {
      right.appendChild(el('div', 'sect', t('Discount', 'छूट')));
      var dr = el('div', 'row');
      var kind = el('select', 'in'); kind.style.width = '90px';
      [['PCT', '%'], ['FLAT', '₹']].forEach(function (k) { var op = el('option', null, k[1]); op.value = k[0]; if (P.discKind === k[0]) op.selected = true; kind.appendChild(op); });
      var dv = el('input', 'in'); dv.value = P.discText; dv.inputMode = 'decimal'; dv.style.width = '120px'; dv.placeholder = '0';
      var reason = el('input', 'in'); reason.value = P.reason; reason.placeholder = t('Reason', 'कारण'); reason.maxLength = 60; reason.style.flex = '1';
      var apply = el('button', 'btn ghost', t('Apply', 'लगाएँ'));
      kind.onchange = function () { P.discKind = kind.value; };
      dv.oninput = function () { P.discText = dv.value.trim(); }; reason.oninput = function () { P.reason = reason.value; };
      apply.onclick = function () { P.approval = null; loadPreview(); };
      dv.onkeydown = function (e) { if (e.key === 'Enter') { e.preventDefault(); apply.onclick(); } };
      [kind, dv, reason, apply].forEach(function (x) { dr.appendChild(x); }); right.appendChild(dr);
    }

    // payment modes
    right.appendChild(el('div', 'sect', t('Payment', 'भुगतान')));
    var modes = [['CASH', t('Cash', 'नकद')], ['UPI', 'UPI'], ['CARD', t('Card', 'कार्ड')], ['ONLINE', t('Online', 'ऑनलाइन')]];
    P.pays.forEach(function (p, idx) {
      var m = el('div', 'modes'); if (idx) m.style.marginTop = '12px';
      modes.forEach(function (md) {
        var b = el('button', 'mode' + (p.mode === md[0] ? ' on' : ''), md[1]);
        b.onclick = function () { p.mode = md[0]; renderPay(); };
        m.appendChild(b);
      });
      right.appendChild(m);
      var ar = el('div', 'row'); ar.style.marginTop = '8px';
      if (P.pays.length > 1) {
        var amt = el('input', 'in'); amt.value = TX.money(p.amount, true); amt.style.width = '160px'; amt.inputMode = 'decimal';
        amt.onchange = function () { var v = TX.parseMoney(amt.value); if (v !== null) { p.amount = v; renderPay(); } };
        ar.appendChild(el('span', null, t('Amount', 'राशि'))); ar.appendChild(amt);
        var rm = el('button', 'link red', t('Remove', 'हटाएँ')); rm.onclick = function () { P.pays.splice(idx, 1); if (P.pays.length === 1) P.pays[0].amount = pv.total; renderPay(); }; ar.appendChild(rm);
      }
      if (p.mode === 'CASH') {
        var ten = el('input', 'in'); ten.placeholder = t('Cash received', 'मिला नकद'); ten.value = p.tendered; ten.inputMode = 'decimal'; ten.style.width = '170px'; ten.id = idx === 0 ? 'tendered' : '';
        var ch = el('span', 'change');
        var upd = function () { var v = TX.parseMoney(ten.value); ch.textContent = v !== null && v >= p.amount ? t('Change ', 'वापसी ') + TX.money(v - p.amount) : ''; };
        ten.oninput = function () { p.tendered = ten.value; upd(); }; upd();
        ten.onkeydown = function (e) { if (e.key === 'Enter') { e.preventDefault(); pay(); } };
        ar.appendChild(ten); ar.appendChild(ch);
      }
      if (p.mode === 'UPI' || p.mode === 'CARD') {
        var ref = el('input', 'in'); ref.placeholder = t('Reference (optional)', 'रेफ़रेंस (वैकल्पिक)'); ref.value = p.reference || ''; ref.maxLength = 40; ref.style.flex = '1';
        ref.oninput = function () { p.reference = ref.value; }; ar.appendChild(ref);
      }
      right.appendChild(ar);
      if (p.mode === 'UPI' && pv.upiSvg && P.pays.length === 1) { var q = el('div', 'qr'); q.innerHTML = pv.upiSvg; right.appendChild(q); right.appendChild(el('div', 'muted', t('Customer scans to pay ', 'ग्राहक स्कैन करके भुगतान करे ') + TX.money(pv.total))).style.textAlign = 'center'; }
    });
    var splitB = el('button', 'link', t('+ Split payment', '+ भुगतान बाँटें'));
    splitB.onclick = function () { var paid = P.pays.reduce(function (s, x) { return s + x.amount; }, 0); P.pays.push({ mode: 'UPI', amount: Math.max(0, pv.total - paid), tendered: '' }); if (P.pays.length === 2 && paid >= pv.total) { P.pays[0].amount = Math.round(pv.total / 2); P.pays[1].amount = pv.total - P.pays[0].amount; } renderPay(); };
    right.appendChild(splitB);
    var sum = P.pays.reduce(function (s, x) { return s + x.amount; }, 0);
    if (P.pays.length > 1 && sum !== pv.total) right.appendChild(el('div', 'banner bad', t('Payments add up to ', 'भुगतान का जोड़ ') + TX.money(sum) + t(' — must be ', ' — होना चाहिए ') + TX.money(pv.total)));

    var acts = el('div', 'row'); acts.style.marginTop = '16px';
    var cancel = el('button', 'btn ghost big', t('Back', 'वापस')); cancel.appendChild(el('kbd', null, 'Esc')); cancel.onclick = function () { S.view = 'order'; renderOrder(); };
    var payB = el('button', 'btn pay big', t('Save & print bill', 'सेव और बिल प्रिंट')); payB.appendChild(el('kbd', null, 'F10')); payB.style.flex = '1';
    payB.disabled = P.pays.length > 1 && sum !== pv.total; payB.id = 'payBtn'; payB.onclick = pay;
    acts.appendChild(cancel); acts.appendChild(payB); right.appendChild(acts);
    grid.appendChild(left); grid.appendChild(right); main.appendChild(grid);
    var tnd = TX.$('tendered'); if (tnd) tnd.focus();
  }

  var paying = false;
  function pay() {
    if (!P || paying) return;
    var pv = P.preview, sum = P.pays.reduce(function (s, x) { return s + x.amount; }, 0);
    if (sum !== pv.total) return TX.toast(t('Payments must add up to the total.', 'भुगतान कुल राशि के बराबर हो।'), true);
    var c = P.pays[0];
    if (P.pays.length === 1 && c.mode === 'CASH' && c.tendered) { var v = TX.parseMoney(c.tendered); if (v === null || v < pv.total) return TX.toast(t('Cash received is less than the total.', 'मिला नकद कुल से कम है।'), true); }
    var disc = P.billId ? null : discountObj();
    var needOk = disc && !can('HIGH_DISCOUNT') && pv.itemsGross > 0 && (pv.discount * 10000 / pv.itemsGross) > S.hello.maxDiscountBps;
    if (disc && !P.reason.trim()) return TX.toast(t('Enter a reason for the discount.', 'छूट का कारण लिखें।'), true);
    var pays = P.pays.filter(function (x) { return x.amount > 0; }).map(function (x) { return { mode: x.mode, amount: x.amount, reference: x.reference || '' }; });
    var run = function (token) {
      paying = true;
      var call = P.billId
        ? TX.api('POST', '/api/bill/settle', { billId: P.billId, requestId: P.requestId, payments: pays }).then(function () { return { label: pv.label, total: pv.total }; })
        : TX.api('POST', '/api/bill/pay', { requestId: P.requestId, orderIds: P.orderIds, discount: disc, reason: P.reason.trim(), payments: pays, discountApproval: token || null });
      return call.then(function (r) {
        TX.toast(t('Bill ', 'बिल ') + (r.label || '') + ' · ' + TX.money(r.total) + ' — ' + t('saved, printing', 'सेव, प्रिंट हो रहा है'));
        P = null; S.order = null; go('tables');
      });
    };
    var p = needOk ? TX.approve('HIGH_DISCOUNT', t('Discount above limit', 'सीमा से ज़्यादा छूट')).then(run) : run(null);
    p.then(function () { paying = false; }, function (e) { paying = false; TX.fail(e); });
  }

  // ---------- bills ----------
  function renderBills() {
    main.className = 'bview'; TX.clear(main);
    var tabs = el('div', 'tabs');
    [['today', t('Today', 'आज')], ['yesterday', t('Yesterday', 'कल')]].forEach(function (x) {
      var b = el('button', 'cat' + (S.billsDay === x[0] ? ' on' : ''), x[1]); b.onclick = function () { S.billsDay = x[0]; renderBills(); }; tabs.appendChild(b);
    });
    var q = el('input', 'in'); q.placeholder = t('Search bill no / table / customer', 'बिल नं / टेबल / ग्राहक खोजें'); q.value = S.billsQ; q.style.maxWidth = '360px'; q.style.marginLeft = 'auto';
    var timer; q.oninput = function () { clearTimeout(timer); timer = setTimeout(function () { S.billsQ = q.value.trim(); load(); }, 300); };
    tabs.appendChild(q); main.appendChild(tabs);
    var box = el('div'); main.appendChild(box);
    function load() {
      TX.api('GET', '/api/bills?day=' + S.billsDay + '&q=' + encodeURIComponent(S.billsQ)).then(function (rows) {
        TX.clear(box);
        if (!rows.length) { box.appendChild(el('p', 'muted', t('No bills', 'कोई बिल नहीं'))); return; }
        var tbl = el('table', 'tbl');
        tbl.innerHTML = '<tr><th>' + [t('Bill', 'बिल'), t('Time', 'समय'), t('Table / type', 'टेबल / प्रकार'), t('Status', 'स्थिति')].map(TX.esc).join('</th><th>') + '</th><th class="r">' + TX.esc(t('Total', 'कुल')) + '</th></tr>';
        rows.forEach(function (b) {
          var tr = el('tr', 'click');
          tr.appendChild(el('td', null, b.label)); tr.appendChild(el('td', null, TX.time(b.at))); tr.appendChild(el('td', null, b.table || TX.typeLabel(b.type)));
          var st = el('td'); st.appendChild(el('span', 'pill ' + (b.status === 'PAID' ? 'ok' : b.status === 'VOID' ? 'bad' : 'run'),
            b.status === 'PAID' ? t('Paid', 'भुगतान हुआ') : b.status === 'VOID' ? t('Cancelled', 'रद्द') : t('Unpaid', 'बकाया'))); tr.appendChild(st);
          tr.appendChild(el('td', 'r', TX.money(b.total))); tr.onclick = function () { billDetail(b.id); }; tbl.appendChild(tr);
        });
        box.appendChild(tbl);
      }, TX.fail);
    }
    load(); q.focus();
  }

  function billDetail(id) {
    TX.api('GET', '/api/bill?id=' + id).then(function (b) {
      TX.dialog(t('Bill ', 'बिल ') + b.label, function (d, close) {
        d.appendChild(el('div', 'muted', TX.time(b.at) + ' · ' + (b.table || TX.typeLabel(b.type)) + (b.customerName ? ' · ' + b.customerName : '')));
        var tbl = el('table', 'tbl'); tbl.style.margin = '10px 0';
        b.lines.forEach(function (l) { var tr = el('tr'); tr.appendChild(el('td', null, l.qty + ' × ' + l.name)); tr.appendChild(el('td', 'r', l.isNc ? 'NC' : TX.money(l.amount, true))); tbl.appendChild(tr); });
        d.appendChild(tbl);
        var tt = el('div', 'tk-tot'); var r = el('div', 'r big'); r.appendChild(el('span', null, t('Total', 'कुल'))); r.appendChild(el('span', null, TX.money(b.total))); tt.appendChild(r); d.appendChild(tt);
        b.payments.forEach(function (p) { d.appendChild(el('div', 'muted', p.mode + ' ' + TX.money(p.amount) + (p.reference ? ' · ' + p.reference : ''))); });
        if (b.status === 'VOID') d.appendChild(el('div', 'banner bad', t('Cancelled: ', 'रद्द: ') + b.voidReason));
        var row = el('div', 'row'); row.style.marginTop = '14px';
        var rp = el('button', 'btn info', t('Reprint', 'दोबारा प्रिंट'));
        rp.onclick = function () { TX.api('POST', '/api/bill/reprint', { id: b.id }).then(function () { TX.toast(t('Sent to printer', 'प्रिंटर को भेजा')); close(); }, TX.fail); };
        row.appendChild(rp);
        if (b.status === 'UNPAID') {
          var pb = el('button', 'btn pay', t('Take payment', 'भुगतान लें'));
          pb.onclick = function () {
            close();
            S.order = freshOrder('DINE_IN', null, b.table || TX.typeLabel(b.type));
            P = { orderIds: [], billId: b.id, discKind: 'PCT', discText: '', reason: '', approval: null, pays: [{ mode: 'CASH', amount: 0, tendered: '' }], requestId: TX.uuid(), preview: null };
            S.view = 'pay'; loadPreview();
          };
          row.appendChild(pb);
        }
        var cl = el('button', 'btn ghost', t('Close', 'बंद करें')); cl.onclick = close; row.appendChild(cl);
        d.appendChild(row);
      });
    }, TX.fail);
  }

  // ---------- keyboard ----------
  document.addEventListener('keydown', function (e) {
    if (!S.hello || document.querySelector('.scrim')) return;
    var k = e.key;
    if (['F1', 'F2', 'F3', 'F5', 'F8', 'F10'].indexOf(k) >= 0) e.preventDefault();
    if (k === 'F1') go('tables');
    else if (k === 'F2') newOrder('TAKEAWAY');
    else if (k === 'F3') go('bills');
    else if (k === 'F5' && S.view === 'order') sendKot().catch(function () {});
    else if (k === 'F8' && S.view === 'order') openPay();
    else if (k === 'F10' && S.view === 'pay') pay();
    else if (k === 'Escape') {
      if (S.view === 'pay') { S.view = 'order'; renderOrder(); }
      else if (S.view === 'order') { if (S.order && S.order.cart.length && !confirm(t('Items are not sent to the kitchen. Leave anyway?', 'आइटम किचन नहीं भेजे गए। फिर भी जाएँ?'))) return; go('tables'); }
      else if (S.view === 'bills') go('tables');
    }
    else if (S.view === 'order' && searchBox && document.activeElement !== searchBox && /^[a-zA-Z0-9]$/.test(k) && !(document.activeElement && /INPUT|TEXTAREA|SELECT/.test(document.activeElement.tagName))) { searchBox.focus(); }
  });
  window.addEventListener('beforeunload', function (e) { if (S.order && S.order.cart.length) { e.preventDefault(); e.returnValue = ''; } });

  start();
})();
