/* Kitchen display: today's KOTs, oldest first. No staff login needed (paired screen only). */
(function () {
  'use strict';
  var t = TX.t, el = TX.el, main = TX.$('main'), bar = TX.$('bar');
  var filter = (function () { try { return localStorage.getItem('tx.kds.kitchen') || 'all'; } catch (e) { return 'all'; } })();
  var data = null, known = {}, first = true, soundOn = false, audio = null, skew = 0;
  main.className = 'kds';

  var chips = el('div', 'chips'); bar.appendChild(chips);
  var clock = el('div', 'sub'); clock.style.fontSize = '20px'; clock.style.fontWeight = '700'; bar.appendChild(clock); TX.clock(clock);
  var sound = el('button', 'btn-bar', t('🔔 Turn on sound', '🔔 आवाज़ चालू करें'));
  sound.onclick = function () {
    soundOn = !soundOn; sound.textContent = soundOn ? t('🔔 Sound on', '🔔 आवाज़ चालू') : t('🔕 Sound off', '🔕 आवाज़ बंद');
    if (soundOn) { try { audio = audio || new (window.AudioContext || window.webkitAudioContext)(); chime(); } catch (e) {} }
  };
  bar.appendChild(sound);
  var full = el('button', 'btn-bar', t('Full screen', 'पूरी स्क्रीन'));
  full.onclick = function () { if (document.documentElement.requestFullscreen) document.documentElement.requestFullscreen(); };
  bar.appendChild(full); bar.appendChild(TX.langButton());
  var back = el('a', 'btn-bar', t('Screens', 'स्क्रीन')); back.href = '/?menu=1'; back.style.textDecoration = 'none'; bar.appendChild(back);

  function chime() {
    if (!soundOn || !audio) return;
    [0, 0.18].forEach(function (d, i) {
      var o = audio.createOscillator(), g = audio.createGain();
      o.frequency.value = i ? 1320 : 880; o.type = 'sine';
      g.gain.setValueAtTime(0.0001, audio.currentTime + d); g.gain.exponentialRampToValueAtTime(0.35, audio.currentTime + d + 0.02);
      g.gain.exponentialRampToValueAtTime(0.0001, audio.currentTime + d + 0.35);
      o.connect(g); g.connect(audio.destination); o.start(audio.currentTime + d); o.stop(audio.currentTime + d + 0.4);
    });
  }

  TX.hello().then(function (h) { if (h.restaurant) TX.$('title').textContent = t('Kitchen', 'किचन') + ' · ' + h.restaurant; });

  var loading = false, again = false;
  function load() {
    if (loading) { again = true; return; }
    loading = true;
    TX.api('GET', '/api/kitchen').then(function (d) {
      var fresh = d.tickets.filter(function (k) { return !known[k.kotId]; });
      d.tickets.forEach(function (k) { known[k.kotId] = true; });
      if (!first && fresh.some(function (k) { return k.status === 'NEW'; })) chime();
      skew = d.now - Date.now(); // use the main device's clock, not this screen's
      first = false; data = d; render();
    }, function (e) { if (!e.network) TX.fail(e); }).then(function () { loading = false; if (again) { again = false; load(); } });
  }

  function renderChips() {
    TX.clear(chips);
    var opts = [{ id: 'all', name: t('All', 'सभी') }].concat(data.kitchens.map(function (k) { return { id: String(k.id), name: k.name }; }));
    if (opts.length <= 2) return;
    opts.forEach(function (o) {
      var b = el('button', 'chip' + (filter === o.id ? ' on' : ''), o.name);
      b.onclick = function () { filter = o.id; try { localStorage.setItem('tx.kds.kitchen', o.id); } catch (e) {} render(); };
      chips.appendChild(b);
    });
  }

  function render() {
    if (!data) return;
    renderChips();
    var now = Date.now() + skew;
    var list = data.tickets.filter(function (k) { return filter === 'all' || String(k.kitchenId) === filter; });
    TX.clear(main);
    if (!list.length) { main.appendChild(el('div', 'kds-empty', t('No orders right now', 'अभी कोई ऑर्डर नहीं'))); return; }
    list.forEach(function (k) {
      var m = TX.mins(k.createdAt, now);
      var card = el('div', 'kot ' + k.status + ' ' + (k.status === 'READY' ? '' : m < 10 ? 'age1' : m < 20 ? 'age2' : 'age3'));
      var hd = el('div', 'hd');
      var tbl = el('span', 'ktbl', k.table || TX.typeLabel(k.type)); hd.appendChild(tbl);
      if (k.nc) hd.appendChild(el('span', 'nc', 'NC'));
      hd.appendChild(el('span', 'age', m + ' ' + t('min', 'मि')));
      card.appendChild(hd);
      card.appendChild(el('div', 'meta', 'KOT #' + k.kotNo + (k.kitchen ? ' · ' + k.kitchen : '') + ' · ' + TX.time(k.createdAt) + (k.type !== 'DINE_IN' ? ' · ' + TX.typeLabel(k.type) : '')));
      var ul = el('ul');
      k.items.forEach(function (i) {
        var li = el('li', i.cancelled ? 'x' : '');
        li.appendChild(el('span', 'q', i.qty + '×'));
        li.appendChild(document.createTextNode((TX.lang === 'hi' && i.nameHi) ? i.nameHi : i.name));
        if (i.cancelled) li.appendChild(el('span', 'note', t('CANCELLED', 'रद्द')));
        else if (i.note) li.appendChild(el('span', 'note', '» ' + i.note));
        ul.appendChild(li);
      });
      card.appendChild(ul);
      var ft = el('div', 'ft');
      function act(label, cls, status) {
        var b = el('button', cls, label);
        b.onclick = function () {
          b.disabled = true;
          TX.api('POST', '/api/kitchen/status', { kotId: k.kotId, status: status }).then(load, function (e) { b.disabled = false; TX.fail(e); });
        };
        ft.appendChild(b);
      }
      if (k.status === 'NEW') act(t('Start', 'शुरू'), 'go', 'PREPARING');
      if (k.status === 'NEW' || k.status === 'PREPARING') act(t('Ready', 'तैयार'), 'rd', 'READY');
      if (k.status === 'READY') { act(t('Served', 'परोस दिया'), 'sv', 'SERVED'); }
      card.appendChild(ft);
      main.appendChild(card);
    });
  }

  TX.live(function (topics) { if (topics.indexOf('kitchen') >= 0 || topics.indexOf('hello') >= 0) load(); });
  setInterval(render, 20000);   // timers
  setInterval(load, 60000);     // safety net
})();
