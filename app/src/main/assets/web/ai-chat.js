/*
 * Tellex AI chat widget. One file for the LAN/PC pages (through the main device) and the owner portal (the cloud build
 * copies it). Plain ES2017, no libraries, no innerHTML: answers are rendered from a tiny, safe Markdown subset into DOM
 * nodes, so nothing the model (or a menu item name it quotes) writes can become markup.
 *
 * Streaming protocol (POST, response is text/event-stream):
 *   start {conversationId, support?}  plan {todos:[{text, done}]}  tool {label, state}  delta {text}
 *   done {messageId}  error {code, message}
 */
(function (w) {
  'use strict';
  var A = {};
  w.TXAI = A;

  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined && text !== null) e.textContent = text; return e; }
  function lang() { try { return (w.TX && w.TX.lang) || localStorage.getItem('tx.lang') || 'en'; } catch (e) { return 'en'; } }
  function t(en, hi) { return lang() === 'hi' && hi ? hi : en; }

  var S = null; // state once mounted

  /**
   * opts: { enabled, endpoint, feedbackEndpoint?, headers?, screen?, context?: () => object,
   *         extra?: () => object (more request fields, e.g. the portal's chosen outlet),
   *         suggestions?: [string], offMessage?: string }
   */
  A.mount = function (opts) {
    if (!opts || !opts.enabled) { A.unmount(); return; }
    if (S) { S.opts = opts; return; }
    S = { opts: opts, conv: null, busy: false, ctrl: null, support: null };
    var fab = el('button', 'txai-fab'); fab.type = 'button';
    fab.appendChild(el('span', 'txai-spark', '✦')); fab.appendChild(el('span', null, t('Ask Tellex AI', 'Tellex AI से पूछें')));
    fab.setAttribute('aria-haspopup', 'dialog');
    var panel = el('div', 'txai-panel'); panel.setAttribute('role', 'dialog'); panel.setAttribute('aria-label', 'Tellex AI');
    var head = el('div', 'txai-head'), ht = el('div', 'txai-ht');
    ht.appendChild(el('b', null, '✦ Tellex AI')); ht.appendChild(el('span', null, t('Your restaurant assistant', 'आपका रेस्टोरेंट सहायक')));
    var newBtn = el('button', 'txai-hb', t('New chat', 'नई चैट')), close = el('button', 'txai-hb', '✕');
    close.setAttribute('aria-label', t('Close', 'बंद करें'));
    head.appendChild(ht); head.appendChild(newBtn); head.appendChild(close);
    var log = el('div', 'txai-log'); log.setAttribute('aria-live', 'polite');
    var foot = el('form', 'txai-foot'), input = el('textarea', 'txai-in'), send = el('button', 'txai-send', t('Send', 'भेजें'));
    input.rows = 1; input.maxLength = 2000; input.placeholder = t('Ask about sales, cash, items…', 'बिक्री, कैश, आइटम के बारे में पूछें…');
    send.type = 'submit';
    foot.appendChild(input); foot.appendChild(send);
    panel.appendChild(head); panel.appendChild(log); panel.appendChild(foot);
    document.body.appendChild(fab); document.body.appendChild(panel);
    S.fab = fab; S.panel = panel; S.log = log; S.input = input; S.send = send;

    fab.onclick = function () { open(true); };
    close.onclick = function () { open(false); };
    newBtn.onclick = function () { stop(); S.conv = null; TXclear(log); welcome(); input.focus(); };
    foot.onsubmit = function (e) { e.preventDefault(); if (S.busy) stop(); else ask(input.value); };
    input.addEventListener('keydown', function (e) { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); if (!S.busy) ask(input.value); } });
    input.addEventListener('input', function () { input.style.height = 'auto'; input.style.height = Math.min(140, input.scrollHeight) + 'px'; });
    document.addEventListener('keydown', function (e) { if (e.key === 'Escape' && panel.classList.contains('open')) open(false); });
    welcome();
  };

  A.unmount = function () { if (!S) return; stop(); S.fab.remove(); S.panel.remove(); S = null; };

  function TXclear(n) { while (n.firstChild) n.removeChild(n.firstChild); }
  function open(on) {
    S.panel.classList.toggle('open', on); S.fab.classList.toggle('hidden', on);
    if (on) setTimeout(function () { S.input.focus(); }, 50); else stop();
  }
  function scroll() { S.log.scrollTop = S.log.scrollHeight; }

  function welcome() {
    var b = el('div', 'txai-msg bot');
    b.appendChild(el('p', null, t('Namaste! I can look up your sales, bills, items, cash and online orders, or explain how to do something in Tellex POS. Hindi, English or Hinglish — all fine.',
      'नमस्ते! मैं आपकी बिक्री, बिल, आइटम, कैश और ऑनलाइन ऑर्डर देख सकता हूँ, या Tellex POS में कोई काम कैसे करें, समझा सकता हूँ। हिंदी, English या Hinglish — सब चलेगा।')));
    S.log.appendChild(b);
    var chips = el('div', 'txai-sugg');
    (S.opts.suggestions || [
      t('How are sales today vs last week?', 'आज की बिक्री पिछले हफ़्ते से कैसी है?'),
      t('Which items sold the most this week?', 'इस हफ़्ते कौन से आइटम सबसे ज़्यादा बिके?'),
      t('Why is cash in the drawer different?', 'गल्ले में कैश अलग क्यों है?'),
      t('How do I connect a new PC?', 'नया PC कैसे जोड़ें?'),
    ]).forEach(function (q) { var c = el('button', 'txai-chip', q); c.type = 'button'; c.onclick = function () { ask(q); }; chips.appendChild(c); });
    S.log.appendChild(chips);
  }

  function stop() { if (S && S.ctrl) { try { S.ctrl.abort(); } catch (e) {} S.ctrl = null; } }
  function setBusy(on) { S.busy = on; S.send.textContent = on ? t('Stop', 'रोकें') : t('Send', 'भेजें'); S.send.classList.toggle('stop', on); }

  function ask(text) {
    text = String(text || '').trim();
    if (!text || S.busy) return;
    var sugg = S.log.querySelector('.txai-sugg'); if (sugg) sugg.remove();
    S.input.value = ''; S.input.style.height = 'auto';
    var me = el('div', 'txai-msg me'); me.appendChild(el('p', null, text)); S.log.appendChild(me);
    var bot = el('div', 'txai-msg bot'), steps = el('div', 'txai-steps'), body = el('div', 'txai-body');
    var typing = el('div', 'txai-typing'); typing.appendChild(el('i')); typing.appendChild(el('i')); typing.appendChild(el('i'));
    bot.appendChild(steps); bot.appendChild(body); bot.appendChild(typing); S.log.appendChild(bot); scroll();
    setBusy(true);
    var raw = '', toolRows = {}, ctrl = w.AbortController ? new AbortController() : null; S.ctrl = ctrl;
    var ctx = {}; try { ctx = S.opts.context ? S.opts.context() || {} : {}; } catch (e) {}
    var headers = { 'Content-Type': 'application/json', 'Accept': 'text/event-stream' };
    for (var h in (S.opts.headers || {})) headers[h] = S.opts.headers[h];
    var finished = false, messageId = null;

    function onEvent(name, data) {
      if (name === 'start') { if (data.conversationId) S.conv = data.conversationId; if (data.support) S.support = data.support; }
      else if (name === 'plan') renderPlan(steps, data.todos || []);
      else if (name === 'tool') {
        var key = data.id || data.label, row = toolRows[key];
        if (!row) { row = el('div', 'txai-step'); toolRows[key] = row; steps.appendChild(row); }
        row.className = 'txai-step ' + (data.state === 'done' ? 'done' : data.state === 'error' ? 'err' : 'run');
        row.textContent = (data.state === 'done' ? '✓ ' : data.state === 'error' ? '! ' : '… ') + (data.label || '');
      }
      else if (name === 'delta') { raw += data.text || ''; typing.remove(); renderMd(body, raw); }
      else if (name === 'done') { finished = true; messageId = data.messageId || null; }
      else if (name === 'error') { finished = true; showError(bot, data.message || t('Something went wrong.', 'कुछ गड़बड़ हुई।'), data.code); }
      scroll();
    }

    fetch(S.opts.endpoint, { method: 'POST', credentials: 'same-origin', headers: headers, signal: ctrl ? ctrl.signal : undefined,
      body: JSON.stringify(payload(text, ctx)) })
      .then(function (r) {
        if (!r.ok || !r.body) {
          return r.text().then(function (txt) {
            var d = null; try { d = JSON.parse(txt); } catch (e) {}
            var msg = d && d.error ? (typeof d.error === 'string' ? d.error : (lang() === 'hi' && d.error.hi ? d.error.hi : d.error.en)) : t('The assistant is not available right now.', 'सहायक अभी उपलब्ध नहीं है।');
            onEvent('error', { message: msg, code: d && d.code });
          });
        }
        var reader = r.body.getReader(), dec = new TextDecoder(), buf = '';
        function pump() {
          return reader.read().then(function (res) {
            if (res.done) return;
            buf += dec.decode(res.value, { stream: true });
            var idx;
            while ((idx = buf.indexOf('\n\n')) >= 0) {
              var chunk = buf.slice(0, idx); buf = buf.slice(idx + 2);
              var ev = 'message', data = '';
              chunk.split('\n').forEach(function (line) {
                if (line.indexOf('event:') === 0) ev = line.slice(6).trim();
                else if (line.indexOf('data:') === 0) data += line.slice(5).trim();
              });
              if (ev === 'ping' || !data) continue;
              try { onEvent(ev, JSON.parse(data)); } catch (e) { /* ignore a malformed frame */ }
            }
            return pump();
          });
        }
        return pump();
      })
      .catch(function (e) {
        if (e && e.name === 'AbortError') { finished = true; body.appendChild(el('div', 'txai-note', t('Stopped.', 'रोक दिया।'))); return; }
        onEvent('error', { message: t('Could not reach the assistant. Check the internet connection.', 'सहायक से संपर्क नहीं हो सका। इंटरनेट जाँचें।') });
      })
      .then(function () {
        typing.remove();
        if (!finished && !raw) showError(bot, t('No answer came back. Please try again.', 'जवाब नहीं आया। फिर कोशिश करें।'));
        if (messageId && S.opts.feedbackEndpoint) bot.appendChild(feedback(messageId));
        if (S.ctrl === ctrl) S.ctrl = null;
        setBusy(false); scroll();
      });
  }

  function payload(text, ctx) {
    var b = { conversationId: S.conv, message: text, lang: lang(), context: ctx }, x = {};
    try { x = S.opts.extra ? S.opts.extra() || {} : {}; } catch (e) {}
    for (var k in x) if (!(k in b)) b[k] = x[k];
    return b;
  }

  function showError(bot, msg, code) {
    var e = el('div', 'txai-err', msg); bot.appendChild(e);
    if (S.support && S.support.whatsapp && code !== 'STOPPED') {
      var a = el('a', 'txai-am', t('Talk to your Account Manager', 'अपने अकाउंट मैनेजर से बात करें'));
      a.href = 'https://wa.me/' + String(S.support.whatsapp).replace(/\D/g, ''); a.target = '_blank'; a.rel = 'noopener noreferrer';
      bot.appendChild(a);
    }
  }

  function feedback(id) {
    var box = el('div', 'txai-fb'), up = el('button', null, '👍'), down = el('button', null, '👎');
    up.setAttribute('aria-label', t('Helpful', 'उपयोगी')); down.setAttribute('aria-label', t('Not helpful', 'उपयोगी नहीं'));
    function send(v) {
      up.disabled = down.disabled = true; (v > 0 ? up : down).classList.add('on');
      var headers = { 'Content-Type': 'application/json' }; for (var h in (S.opts.headers || {})) headers[h] = S.opts.headers[h];
      fetch(S.opts.feedbackEndpoint, { method: 'POST', credentials: 'same-origin', headers: headers, body: JSON.stringify({ messageId: id, rating: v }) }).catch(function () {});
    }
    up.onclick = function () { send(1); }; down.onclick = function () { send(-1); };
    box.appendChild(up); box.appendChild(down); return box;
  }

  function renderPlan(box, todos) {
    var p = box.querySelector('.txai-plan'); if (!p) { p = el('ol', 'txai-plan'); box.insertBefore(p, box.firstChild); }
    TXclear(p);
    todos.slice(0, 8).forEach(function (td) { p.appendChild(el('li', td.done ? 'done' : '', String(td.text || '').slice(0, 160))); });
  }

  // ---------- safe Markdown subset → DOM ----------
  function inline(parent, text) {
    // **bold**, `code`; everything else is plain text
    var re = /(\*\*[^*]+\*\*|`[^`]+`)/g, last = 0, m;
    while ((m = re.exec(text)) !== null) {
      if (m.index > last) parent.appendChild(document.createTextNode(text.slice(last, m.index)));
      var tok = m[0];
      if (tok.charAt(0) === '*') parent.appendChild(el('strong', null, tok.slice(2, -2)));
      else parent.appendChild(el('code', null, tok.slice(1, -1)));
      last = m.index + tok.length;
    }
    if (last < text.length) parent.appendChild(document.createTextNode(text.slice(last)));
  }
  function renderMd(box, md) {
    TXclear(box);
    var lines = md.replace(/\r/g, '').split('\n'), i = 0, list = null, listType = '';
    function endList() { list = null; listType = ''; }
    while (i < lines.length) {
      var line = lines[i];
      if (/^\s*\|.*\|\s*$/.test(line) && i + 1 < lines.length && /^\s*\|[\s:|-]+\|\s*$/.test(lines[i + 1])) {
        endList();
        var table = el('table', 'txai-table'), head = cells(line), tr = el('tr');
        head.forEach(function (c) { var th = el('th'); inline(th, c); tr.appendChild(th); });
        var thead = el('thead'); thead.appendChild(tr); table.appendChild(thead);
        var tb = el('tbody'); i += 2;
        while (i < lines.length && /^\s*\|.*\|\s*$/.test(lines[i])) {
          var r = el('tr'); cells(lines[i]).forEach(function (c) { var td = el('td'); inline(td, c); if (/^[-+]?[₹\d,.\s%]+$/.test(c.trim()) && c.trim()) td.className = 'n'; r.appendChild(td); });
          tb.appendChild(r); i++;
        }
        table.appendChild(tb); var wrap = el('div', 'txai-tw'); wrap.appendChild(table); box.appendChild(wrap); continue;
      }
      var bm = /^\s*[-*•]\s+(.*)$/.exec(line), nm = /^\s*(\d+)[.)]\s+(.*)$/.exec(line), hm = /^\s*#{1,4}\s+(.*)$/.exec(line);
      if (bm || nm) {
        var type = bm ? 'ul' : 'ol';
        if (!list || listType !== type) { list = el(type); listType = type; box.appendChild(list); }
        var li = el('li'); inline(li, bm ? bm[1] : nm[2]); list.appendChild(li);
      } else if (hm) { endList(); var h = el('p', 'txai-h'); inline(h, hm[1]); box.appendChild(h); }
      else if (!line.trim()) endList();
      else { endList(); var p = el('p'); inline(p, line); box.appendChild(p); }
      i++;
    }
  }
  function cells(line) { return line.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map(function (c) { return c.trim(); }); }
  A._renderMd = renderMd; // for tests
})(window);
