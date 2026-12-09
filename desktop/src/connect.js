'use strict';
(function () {
  var D = window.tellexDesktop;
  var q = new URLSearchParams(location.search);
  var mode = q.get('mode') || 'first', box = q.get('box') || '', restaurant = q.get('restaurant') || '';
  var $ = function (id) { return document.getElementById(id); };
  var list = $('list'), status = $('status'), searching = false, auto = null;

  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = String(text); return e; }

  if (mode === 'lost') {
    $('title').textContent = 'Cannot reach ' + (restaurant || 'the main device');
    $('lead').textContent = 'Check that the tablet is on, has Tellex POS open, and is on the same WiFi as this computer. This screen keeps trying by itself.';
    $('retry').hidden = false;
    // keep trying: the tablet may just be restarting or have a new address
    auto = setInterval(function () { if (!searching) retry(true); }, 20000);
  } else if (mode === 'change') {
    $('title').textContent = 'Choose the main device';
  }
  if (q.get('last')) $('addr').value = q.get('last').replace(/^http:\/\//, '').replace(/:8686$/, '');

  function row(r) {
    if (list.querySelector('[data-url="' + CSS.escape(r.url) + '"]')) return;
    var b = el('button', 'found'); b.type = 'button'; b.setAttribute('data-url', r.url);
    b.appendChild(el('b', null, r.restaurant || 'Tellex POS'));
    b.appendChild(el('span', 'muted', r.url.replace('http://', '') + (box && r.box === box ? ' · this restaurant' : '')));
    b.onclick = function () { use(r.url); };
    list.appendChild(b);
  }

  function search() {
    if (searching) return;
    searching = true; $('search').disabled = true;
    status.textContent = 'Searching the network…';
    D.onFound(row);
    D.discover().then(function (all) {
      all.forEach(row);
      status.textContent = all.length ? 'Choose your main device:' : 'No main device found. Type its address below.';
      // one known tablet found again: connect without asking
      var mine = box && all.filter(function (r) { return r.box === box; })[0];
      if (mine && mode !== 'change') use(mine.url);
    }, function () { status.textContent = 'Search failed. Type the address below.'; })
      .then(function () { searching = false; $('search').disabled = false; });
  }

  function use(addr) {
    $('err').textContent = '';
    status.textContent = 'Connecting…';
    D.use(addr).then(function (ok) {
      if (!ok) { status.textContent = ''; $('err').textContent = 'No Tellex POS main device answered at that address. Check the address and that sharing is on.'; }
      else if (auto) clearInterval(auto);
    });
  }

  function retry(quiet) {
    if (!quiet) status.textContent = 'Trying…';
    searching = true;
    D.retry().then(function (ok) { searching = false; if (!ok && !quiet) status.textContent = 'Still cannot reach it. Trying again every 20 seconds.'; });
  }

  $('search').onclick = search;
  $('retry').onclick = function () { retry(false); };
  $('go').onclick = function () { use($('addr').value); };
  $('addr').onkeydown = function (e) { if (e.key === 'Enter') use($('addr').value); };
  if (mode === 'lost') retry(true); else search();
})();
