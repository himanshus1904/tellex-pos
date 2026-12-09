/*
 * Tellex charts: small dependency-free SVG charts for the LAN dashboard and the owner portal (the cloud build copies
 * this file). Plain ES2017 for older PC/TV browsers. Never uses innerHTML: every label is set as text, so names from
 * the menu or staff list can't inject markup.
 *
 * Colour rules (validated palette, see style.css --s1..--s6): categorical colours follow the entity (a payment mode
 * keeps its colour whatever its rank); text is always in text colours, never the series colour.
 */
(function (w) {
  'use strict';
  var NS = 'http://www.w3.org/2000/svg';
  var C = {};
  w.TXC = C;

  /** Fixed colour per payment mode / channel, by entity. */
  C.MODE_COLORS = { CASH: 'var(--s1)', CARD: 'var(--s2)', UPI: 'var(--s3)', ONLINE: 'var(--s4)', CREDIT: 'var(--s5)', WALLET: 'var(--s6)' };
  C.CHANNEL_COLORS = { DINE_IN: 'var(--s1)', TAKEAWAY: 'var(--s3)', DELIVERY: 'var(--s6)', EXPRESS: 'var(--s5)', SWIGGY: 'var(--s2)', ZOMATO: 'var(--s4)' };
  var FALLBACK = ['var(--s1)', 'var(--s2)', 'var(--s3)', 'var(--s4)', 'var(--s5)', 'var(--s6)'];

  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined && text !== null) e.textContent = text; return e; }
  function sv(tag, attrs) { var e = document.createElementNS(NS, tag); for (var k in attrs) if (Object.prototype.hasOwnProperty.call(attrs, k)) e.setAttribute(k, attrs[k]); return e; }
  C.colorFor = function (map, key, i) { return map[key] || FALLBACK[i % FALLBACK.length]; };

  // ---------- one shared tooltip ----------
  var tip;
  function showTip(evt, lines) {
    if (!tip) { tip = el('div', 'txc-tip'); tip.setAttribute('role', 'tooltip'); document.body.appendChild(tip); }
    while (tip.firstChild) tip.removeChild(tip.firstChild);
    lines.forEach(function (l, i) { tip.appendChild(el(i === 0 ? 'b' : 'div', null, l)); });
    tip.style.display = 'block';
    var x = (evt.touches ? evt.touches[0].clientX : evt.clientX), y = (evt.touches ? evt.touches[0].clientY : evt.clientY);
    var r = tip.getBoundingClientRect();
    var left = Math.min(window.innerWidth - r.width - 8, Math.max(8, x + 14)), top = y - r.height - 12;
    if (top < 8) top = y + 18;
    tip.style.left = left + 'px'; tip.style.top = top + 'px';
  }
  function hideTip() { if (tip) tip.style.display = 'none'; }
  function hover(node, lines) {
    node.addEventListener('mousemove', function (e) { showTip(e, lines); });
    node.addEventListener('mouseleave', hideTip);
    node.addEventListener('touchstart', function (e) { showTip(e, lines); }, { passive: true });
    node.addEventListener('focus', function () { var b = node.getBoundingClientRect(); showTip({ clientX: b.left + b.width / 2, clientY: b.top }, lines); });
    node.addEventListener('blur', hideTip);
  }
  document.addEventListener('scroll', hideTip, true);

  /**
   * Donut. slices: [{key, label, amount}]; opts: {fmt, colors, center, centerLabel, size}.
   * Returns a wrapper element; segments have a 2px surface gap and a hover tooltip.
   */
  C.donut = function (slices, opts) {
    opts = opts || {};
    var size = opts.size || 200, r = size / 2, stroke = Math.round(size * 0.16), rr = r - stroke / 2 - 2;
    var total = slices.reduce(function (s, x) { return s + Math.max(0, x.amount); }, 0);
    var wrap = el('div', 'txc-donut');
    var svg = sv('svg', { viewBox: '0 0 ' + size + ' ' + size, width: size, height: size, role: 'img' });
    var title = sv('title', {}); title.textContent = opts.title || 'Breakdown'; svg.appendChild(title);
    svg.appendChild(sv('circle', { cx: r, cy: r, r: rr, fill: 'none', stroke: 'var(--line)', 'stroke-width': stroke }));
    if (total > 0) {
      var circ = 2 * Math.PI * rr, gap = slices.filter(function (s) { return s.amount > 0; }).length > 1 ? 2 : 0, acc = 0;
      slices.forEach(function (s, i) {
        if (s.amount <= 0) return;
        var len = circ * s.amount / total;
        var seg = sv('circle', {
          cx: r, cy: r, r: rr, fill: 'none', stroke: C.colorFor(opts.colors || C.MODE_COLORS, s.key, i), 'stroke-width': stroke,
          'stroke-dasharray': Math.max(0.01, len - gap) + ' ' + (circ - Math.max(0.01, len - gap)),
          'stroke-dashoffset': -acc, transform: 'rotate(-90 ' + r + ' ' + r + ')', tabindex: '0', class: 'txc-seg',
        });
        var pct = Math.round(s.amount * 1000 / total) / 10;
        var segTitle = sv('title', {}); segTitle.textContent = s.label + ': ' + (opts.fmt ? opts.fmt(s.amount) : s.amount) + ' (' + pct + '%)'; seg.appendChild(segTitle);
        hover(seg, [s.label, (opts.fmt ? opts.fmt(s.amount) : s.amount) + ' · ' + pct + '%']);
        svg.appendChild(seg); acc += len;
      });
    }
    wrap.appendChild(svg);
    var mid = el('div', 'txc-mid');
    if (opts.centerLabel) mid.appendChild(el('div', 'txc-mid-l', opts.centerLabel));
    mid.appendChild(el('div', 'txc-mid-v', opts.center !== undefined ? opts.center : (opts.fmt ? opts.fmt(total) : total)));
    wrap.appendChild(mid);
    return wrap;
  };

  /**
   * Vertical columns with a recessive grid. points: [{label, value, strong, tip:[lines]}]; opts: {fmt, axisFmt, height}.
   * Strong (peak) columns use the brand colour, the rest a lighter step of the same hue.
   */
  C.columns = function (points, opts) {
    opts = opts || {};
    var H = opts.height || 240, W = Math.max(320, points.length * 46), padL = 52, padB = 26, padT = 10, plotH = H - padB - padT, plotW = W - padL - 6;
    var max = points.reduce(function (m, p) { return Math.max(m, p.value); }, 0);
    var nice = niceMax(max), ticks = 4;
    var svg = sv('svg', { viewBox: '0 0 ' + W + ' ' + H, preserveAspectRatio: 'none', class: 'txc-cols', role: 'img' });
    var t = sv('title', {}); t.textContent = opts.title || 'Columns'; svg.appendChild(t);
    for (var i = 0; i <= ticks; i++) {
      var v = nice * i / ticks, y = padT + plotH - plotH * i / ticks;
      svg.appendChild(sv('line', { x1: padL, x2: W - 4, y1: y, y2: y, stroke: 'var(--line)', 'stroke-width': 1 }));
      var lab = sv('text', { x: padL - 8, y: y + 4, 'text-anchor': 'end', class: 'txc-axis' }); lab.textContent = opts.axisFmt ? opts.axisFmt(v) : String(Math.round(v)); svg.appendChild(lab);
    }
    var slot = plotW / Math.max(1, points.length), bw = Math.min(34, slot * 0.62);
    points.forEach(function (p, i) {
      var x = padL + slot * i + (slot - bw) / 2, h = nice > 0 ? plotH * p.value / nice : 0, y = padT + plotH - h;
      var g = sv('g', { tabindex: '0', class: 'txc-col' + (p.strong ? ' strong' : '') });
      g.appendChild(sv('rect', { x: padL + slot * i, y: padT, width: slot, height: plotH, fill: 'transparent' })); // big hit target
      if (h > 0) g.appendChild(sv('path', { d: roundTop(x, y, bw, h, Math.min(4, h)), fill: p.strong ? 'var(--brand)' : 'var(--brand-col, #9DB8F2)' }));
      var gt = sv('title', {}); gt.textContent = (p.tip || [p.label, String(p.value)]).join(' · '); g.appendChild(gt);
      hover(g, p.tip || [p.label, opts.fmt ? opts.fmt(p.value) : String(p.value)]);
      svg.appendChild(g);
      var xl = sv('text', { x: padL + slot * i + slot / 2, y: H - 8, 'text-anchor': 'middle', class: 'txc-axis' + (p.strong ? ' strong' : '') }); xl.textContent = p.label; svg.appendChild(xl);
    });
    svg.appendChild(sv('line', { x1: padL, x2: W - 4, y1: padT + plotH, y2: padT + plotH, stroke: 'var(--line-strong, #C5CEDB)', 'stroke-width': 1 }));
    var wrap = el('div', 'txc-cols-wrap'); wrap.appendChild(svg); return wrap;
  };

  function roundTop(x, y, w, h, r) {
    return 'M' + x + ',' + (y + h) + 'V' + (y + r) + 'Q' + x + ',' + y + ' ' + (x + r) + ',' + y + 'H' + (x + w - r) + 'Q' + (x + w) + ',' + y + ' ' + (x + w) + ',' + (y + r) + 'V' + (y + h) + 'Z';
  }
  function niceMax(v) {
    if (v <= 0) return 1;
    var p = Math.pow(10, Math.floor(Math.log(v) / Math.LN10)), n = v / p;
    var m = n <= 1 ? 1 : n <= 2 ? 2 : n <= 2.5 ? 2.5 : n <= 5 ? 5 : 10;
    return m * p;
  }

  /** Ranked horizontal bars. rows: [{label, value, right, rank}]; the top row is emphasised. */
  C.hbars = function (rows, opts) {
    opts = opts || {};
    var max = rows.reduce(function (m, r) { return Math.max(m, r.value); }, 0) || 1;
    var list = el('div', 'txc-hbars');
    rows.forEach(function (r, i) {
      var row = el('div', 'txc-hrow' + (i === 0 ? ' first' : ''));
      var head = el('div', 'txc-hhead');
      if (opts.ranked) head.appendChild(el('span', 'txc-rank' + (i < 2 ? ' top' : ''), String(i + 1)));
      head.appendChild(el('span', 'txc-hlabel', r.label));
      var right = el('span', 'txc-hright'); if (r.rightNode) right.appendChild(r.rightNode); else right.textContent = r.right || ''; head.appendChild(right);
      row.appendChild(head);
      var track = el('div', 'txc-track'), fill = el('div', 'txc-fill');
      fill.style.width = Math.max(2, Math.round(r.value * 100 / max)) + '%';
      track.appendChild(fill); row.appendChild(track);
      list.appendChild(row);
    });
    return list;
  };

  /** One stacked bar (e.g. Direct vs Aggregators) with a legend. slices: [{key, label, amount}]. */
  C.stack = function (slices, opts) {
    opts = opts || {};
    var total = slices.reduce(function (s, x) { return s + Math.max(0, x.amount); }, 0);
    var wrap = el('div', 'txc-stack-wrap'), bar = el('div', 'txc-stack'), legend = el('div', 'txc-legend');
    slices.forEach(function (s, i) {
      if (s.amount <= 0 || total <= 0) return;
      var pct = s.amount * 100 / total, color = C.colorFor(opts.colors || C.CHANNEL_COLORS, s.key, i);
      var seg = el('div', 'txc-sseg'); seg.style.width = pct + '%'; seg.style.background = color; seg.tabIndex = 0;
      seg.setAttribute('aria-label', s.label + ' ' + Math.round(pct) + '%');
      hover(seg, [s.label, (opts.fmt ? opts.fmt(s.amount) : s.amount) + ' · ' + Math.round(pct) + '%' + (s.count ? ' · ' + s.count + ' ' + (opts.countWord || 'bills') : '')]);
      bar.appendChild(seg);
      var li = el('span', 'txc-li'); var sw = el('i'); sw.style.background = color; li.appendChild(sw);
      li.appendChild(document.createTextNode(s.label + ' ' + Math.round(pct) + '%')); legend.appendChild(li);
    });
    if (total <= 0) bar.appendChild(el('div', 'txc-empty-bar'));
    wrap.appendChild(bar); wrap.appendChild(legend); return wrap;
  };

  /** Legend rows for a donut: swatch, label, amount, share. */
  C.legend = function (slices, opts) {
    opts = opts || {};
    var total = slices.reduce(function (s, x) { return s + Math.max(0, x.amount); }, 0) || 1;
    var list = el('div', 'txc-rows');
    slices.forEach(function (s, i) {
      var row = el('div', 'txc-row'), sw = el('i'); sw.style.background = C.colorFor(opts.colors || C.MODE_COLORS, s.key, i);
      row.appendChild(sw); row.appendChild(el('span', 'txc-rl', s.label));
      row.appendChild(el('b', 'txc-rv', opts.fmt ? opts.fmt(s.amount) : String(s.amount)));
      row.appendChild(el('span', 'txc-rp', Math.round(s.amount * 100 / total) + '%'));
      list.appendChild(row);
    });
    return list;
  };
})(window);
