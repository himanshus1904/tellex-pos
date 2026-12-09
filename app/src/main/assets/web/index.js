/* Launcher: pair this browser once, then pick which screen it shows. */
(function () {
  'use strict';
  var t = TX.t, el = TX.el, main = TX.$('main');
  var params = new URLSearchParams(location.search);
  TX.$('bar').appendChild(TX.langButton());
  main.className = 'wrap';

  TX.hello().then(function (h) {
    if (h.restaurant) { TX.$('title').textContent = h.restaurant; document.title = h.restaurant + ' · Tellex POS'; }
    if (!h.paired) return pairForm(params.get('pair') || '');
    var home = null; try { home = localStorage.getItem('tx.home'); } catch (e) {}
    if (home && !params.has('menu')) { location.replace(home); return; }
    menu(h);
  }, TX.fail);

  function pairForm(secret) {
    TX.clear(main);
    var card = el('div', 'card'); card.style.maxWidth = '520px'; card.style.margin = '20px auto';
    var logo = el('img'); logo.src = 'logo.png'; logo.alt = 'Tellex'; logo.style.height = '52px'; card.appendChild(logo);
    card.appendChild(el('h2', null, t('Connect this screen', 'यह स्क्रीन जोड़ें')));
    card.appendChild(el('p', 'muted', secret
      ? t('Give this screen a name and tap Connect.', 'इस स्क्रीन को नाम दें और जोड़ें दबाएँ।')
      : t('On the main device open More → Devices & screens → Add device → Computer / TV. Type the 6-digit code shown there.', 'मुख्य डिवाइस पर More → डिवाइस और स्क्रीन → डिवाइस जोड़ें → कंप्यूटर / TV खोलें। वहाँ दिखा 6 अंकों का कोड डालें।')));
    var nameL = el('label', 'f', t('Name of this screen', 'इस स्क्रीन का नाम'));
    var name = el('input', 'in'); name.maxLength = 30;
    name.value = /Android|iPhone|iPad/.test(navigator.userAgent) ? t('Phone', 'फ़ोन') : t('Counter computer', 'काउंटर कंप्यूटर');
    var codeL = el('label', 'f', t('Code', 'कोड')); codeL.style.marginTop = '12px';
    var code = el('input', 'in mono'); code.inputMode = 'numeric'; code.maxLength = 6; code.style.fontSize = '30px'; code.style.letterSpacing = '6px'; code.autocomplete = 'off';
    var btn = el('button', 'btn big pay', t('Connect', 'जोड़ें')); btn.style.marginTop = '16px'; btn.style.width = '100%';
    var msg = el('p', null, ''); msg.style.color = 'var(--danger)'; msg.style.fontWeight = '700';
    card.appendChild(nameL); card.appendChild(name);
    if (!secret) { card.appendChild(codeL); card.appendChild(code); }
    card.appendChild(btn); card.appendChild(msg); main.appendChild(card);
    (secret ? name : code).focus();
    function go() {
      var c = secret || code.value.replace(/\D/g, '');
      if (!secret && c.length !== 6) { msg.textContent = t('Enter the 6-digit code.', '6 अंकों का कोड डालें।'); return; }
      btn.disabled = true;
      TX.api('POST', '/api/pair', { code: c, name: name.value.trim() }).then(function () { location.replace('/'); },
        function (e) { btn.disabled = false; msg.textContent = e.message; });
    }
    btn.onclick = go;
    code.onkeydown = name.onkeydown = function (e) { if (e.key === 'Enter') go(); };
  }

  function menu(h) {
    TX.clear(main);
    var head = el('p', 'muted', t('This screen: ', 'यह स्क्रीन: ') + h.deviceName); main.appendChild(head);
    var screens = [
      ['billing.html', t('Billing (counter)', 'बिलिंग (काउंटर)'), t('Take orders, send KOT, make bills and take payment. Staff log in with their PIN.', 'ऑर्डर लें, KOT भेजें, बिल बनाएँ और भुगतान लें। स्टाफ अपने PIN से लॉग इन करे।')],
      ['kitchen.html', t('Kitchen screen', 'किचन स्क्रीन'), t('Shows KOTs as they arrive. Tap Start and Ready. Best on a TV in the kitchen.', 'KOT आते ही दिखते हैं। शुरू और तैयार दबाएँ। किचन के TV के लिए।')],
      ['counter.html', t('Counter display', 'काउंटर डिस्प्ले'), t('Live tables, running orders, bill requests and food ready to serve.', 'लाइव टेबल, चालू ऑर्डर, बिल की माँग और परोसने को तैयार खाना।')],
      ['dashboard.html', t('Sales dashboard', 'बिक्री डैशबोर्ड'), t("Today's sales, payments and top items. Manager PIN needed.", 'आज की बिक्री, भुगतान और टॉप आइटम। मैनेजर PIN चाहिए।')],
    ];
    var grid = el('div', 'grid'); grid.style.gridTemplateColumns = 'repeat(auto-fit, minmax(260px, 1fr))';
    var remember = el('label'); var cb = el('input'); cb.type = 'checkbox'; remember.appendChild(cb);
    remember.appendChild(document.createTextNode(' ' + t('Always open this screen on this device', 'इस डिवाइस पर हमेशा यही स्क्रीन खोलें')));
    screens.forEach(function (s) {
      var b = el('button', 'card'); b.type = 'button'; b.style.textAlign = 'left'; b.style.minHeight = '140px';
      b.appendChild(el('h2', null, s[1])); b.appendChild(el('div', 'muted', s[2]));
      b.onclick = function () { if (cb.checked) { try { localStorage.setItem('tx.home', s[0]); } catch (e) {} } location.href = s[0]; };
      grid.appendChild(b);
    });
    main.appendChild(grid);
    remember.style.display = 'block'; remember.style.marginTop = '16px'; main.appendChild(remember);
  }
})();
