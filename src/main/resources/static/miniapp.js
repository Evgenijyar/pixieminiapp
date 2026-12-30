(() => {
  const BASE = location.pathname.replace(/\/index\.html$/, '').replace(/\/+$/, '');
  const urlOf = (p) => (typeof p === 'string' && p.startsWith('/')) ? (BASE + p) : p;
  const app = document.getElementById('app');
  const toastEl = document.getElementById('toast');
  const tg = window.Telegram && window.Telegram.WebApp;
  if (tg) { tg.ready(); tg.expand(); }

  function applyTheme(next, persist) {
    const t = next === 'dark' ? 'dark' : 'light';
    document.documentElement.dataset.theme = t;
    document.documentElement.dataset.palette = 'indigo-mint';
    const meta = document.querySelector('meta[name="color-scheme"]');
    if (meta) meta.content = t;
    if (persist) { try { localStorage.setItem('pixie-miniapp-theme', t); } catch (_) {} }
    try {
      if (tg && tg.setHeaderColor) tg.setHeaderColor(t === 'dark' ? '#17152B' : '#1E1C38');
      if (tg && tg.setBackgroundColor) tg.setBackgroundColor(t === 'dark' ? '#111021' : '#F6F5FC');
    } catch (_) {}
  }
  applyTheme(document.documentElement.dataset.theme || 'light', false);

  function themeIconSvg() {
    const isDark = document.documentElement.dataset.theme === 'dark';
    return isDark
      ? '<svg viewBox="0 0 24 24" fill="none" stroke="#F2B05E" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="4"/><line x1="12" y1="2" x2="12" y2="4"/><line x1="12" y1="20" x2="12" y2="22"/><line x1="4.93" y1="4.93" x2="6.34" y2="6.34"/><line x1="17.66" y1="17.66" x2="19.07" y2="19.07"/><line x1="2" y1="12" x2="4" y2="12"/><line x1="20" y1="12" x2="22" y2="12"/><line x1="6.34" y1="17.66" x2="4.93" y2="19.07"/><line x1="19.07" y1="4.93" x2="17.66" y2="17.66"/></svg>'
      : '<svg viewBox="0 0 24 24" fill="none" stroke="#2CE5A7" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>';
  }

  function renderBrandBanner(ws, subtitle, stepNum) {
    const dots = stepNum
      ? `<div class="step-bar"><div class="step-dot ${stepNum >= 1 ? 'done' : ''}"></div><div class="step-dot ${stepNum >= 2 ? 'done' : ''}"></div><div class="step-dot ${stepNum >= 3 ? 'done' : ''}"></div></div>`
      : '';
    return `
      <div class="brand-banner">
        <div class="brand-row">
          <div class="brand-left">
            <img class="brand-avatar" src="${esc(urlOf(ws.mascotAsset))}" alt="Пикси">
            <div style="min-width:0;">
              <div class="brand-title">${esc(ws.salonName)} <span class="brand-badge">AI</span></div>
              <div class="brand-sub">${esc(subtitle)}</div>
            </div>
          </div>
          <button type="button" class="theme-toggle-pill" id="btnThemeToggle" aria-label="Переключить тему">${themeIconSvg()}</button>
        </div>
        ${dots}
      </div>
    `;
  }

  function bindThemeToggle(rerenderFn) {
    const btn = document.getElementById('btnThemeToggle');
    if (btn) {
      btn.addEventListener('click', () => {
        haptic('light');
        const next = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
        applyTheme(next, true);
        btn.innerHTML = themeIconSvg();
        if (rerenderFn) rerenderFn();
      });
    }
  }

  const DAYS_RU = [
    { id: 1, short: 'Пн', full: 'Понедельник' },
    { id: 2, short: 'Вт', full: 'Вторник' },
    { id: 3, short: 'Ср', full: 'Среда' },
    { id: 4, short: 'Чт', full: 'Четверг' },
    { id: 5, short: 'Пт', full: 'Пятница' },
    { id: 6, short: 'Сб', full: 'Суббота' },
    { id: 7, short: 'Вс', full: 'Воскресенье' }
  ];

  const TIMEZONES = [
    { id: 'Europe/Kaliningrad', label: 'Калининград (UTC+2)' },
    { id: 'Europe/Moscow', label: 'Москва / Краснодар / СПб (UTC+3)' },
    { id: 'Europe/Samara', label: 'Самара / Ижевск (UTC+4)' },
    { id: 'Asia/Yekaterinburg', label: 'Екатеринбург / Уфа / Пермь (UTC+5)' },
    { id: 'Asia/Omsk', label: 'Омск (UTC+6)' },
    { id: 'Asia/Krasnoyarsk', label: 'Новосибирск / Красноярск (UTC+7)' },
    { id: 'Asia/Irkutsk', label: 'Иркутск (UTC+8)' },
    { id: 'Asia/Yakutsk', label: 'Якутск (UTC+9)' },
    { id: 'Asia/Vladivostok', label: 'Владивосток / Хабаровск (UTC+10)' }
  ];

  let jwt = null;
  let state = null;
  let wizardStep = 1;
  let editReturnToConsole = false;
  let activeTab = 'home';
  let selectedCompIds = new Set();
  let selectedSvcIds = new Set();
  let extraSearchedComps = [];
  let extraSearchedSvcs = [];
  let schedDay = 1;
  let schedHour = 9;
  let schedTz = 'Europe/Moscow';
  let lastCabinetAccess = null;
  let devMode = false;
  let searchTimer = null;
  let searchReqSeq = 0;

  const esc = (s) => s == null ? '' : String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
  const haptic = (kind = 'light') => { try { if (tg && tg.HapticFeedback) tg.HapticFeedback.impactOccurred(kind); } catch (_) {} };
  let tTimer = null;
  const toast = (m) => { toastEl.textContent = m; toastEl.hidden = false; clearTimeout(tTimer); tTimer = setTimeout(() => toastEl.hidden = true, 3000); };

  async function api(url, opts = {}) {
    const res = await fetch(urlOf(url), {
      ...opts,
      headers: { 'Content-Type': 'application/json', ...(jwt ? { Authorization: 'Bearer ' + jwt } : {}), ...(opts.headers || {}) }
    });
    const d = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(d.error || `HTTP ${res.status}`);
    return d;
  }

  function syncSelections() {
    selectedCompIds = new Set((state.competitorCandidates || []).filter(c => c.selected).map(c => c.companyId));
    selectedSvcIds = new Set((state.services || []).filter(s => s.selected).map(s => s.serviceId));
    extraSearchedComps = [];
    extraSearchedSvcs = [];
    if (state.schedule) {
      schedDay = state.schedule.reportDayOfWeek || 1;
      schedHour = state.schedule.reportHour != null ? state.schedule.reportHour : 9;
      schedTz = state.schedule.timezone || 'Europe/Moscow';
    }
  }

  function formatRatingLine(c) {
    const parts = [];
    if (c.distanceHuman) parts.push(esc(c.distanceHuman));
    if (c.yandexRating != null) parts.push(`Я ${Number(c.yandexRating).toFixed(1)}`);
    if (c.twoGisRating != null) parts.push(`2ГИС ${Number(c.twoGisRating).toFixed(1)}`);
    return parts.join(' · ');
  }

  function formatScheduleSummary(ws) {
    const hh = String(schedHour).padStart(2, '0') + ':00';
    if (ws && ws.isDaily) return `Каждый день в ${hh}`;
    const d = DAYS_RU.find(x => x.id === schedDay) || DAYS_RU[0];
    return `${d.full}, ${hh}`;
  }

  function render() {
    if (!state) return;
    const ws = state.workspace;
    if (!ws.onboardingCompleted) {
      editReturnToConsole = false;
      renderWizard();
    } else {
      renderConsole();
    }
  }

  function renderWizard() {
    const ws = state.workspace;
    const compLimit = ws.competitorsLimit || 5;
    const svcLimit = ws.servicesLimit || 10;

    if (wizardStep === 1) {
      const allComps = [...(state.competitorCandidates || [])];
      for (const ex of extraSearchedComps) {
        if (!allComps.some(c => c.companyId === ex.companyId)) allComps.unshift(ex);
      }
      app.innerHTML = `
        ${renderBrandBanner(ws, `Шаг 1 из 3 · Конкуренты (${selectedCompIds.size} из ${compLimit})`, 1)}
        <div class="card">
          <input type="search" id="wSearch" placeholder="Найти салон по всему городу (от 2 букв)…">
          <div id="wSearchBox" style="display:flex; flex-direction:column; gap:8px;"></div>
          <div id="wCompList" style="display:flex; flex-direction:column; gap:8px;">
            ${allComps.map(c => {
              const chk = selectedCompIds.has(c.companyId);
              const dis = !chk && selectedCompIds.size >= compLimit;
              return `<label class="item-row ${chk ? 'checked' : ''}">
                <div>
                  <strong>${esc(c.name)}</strong>
                  <div class="muted" style="font-size:12px;">${esc(c.address)}</div>
                  <div class="rating-meta">${formatRatingLine(c)}</div>
                </div>
                <input type="checkbox" data-cid="${c.companyId}" ${chk ? 'checked' : ''} ${dis ? 'disabled' : ''}>
              </label>`;
            }).join('')}
          </div>
        </div>
        <div class="bottom-bar"><div class="bottom-inner">
          ${editReturnToConsole ? '<button type="button" id="btnCancelEdit">Назад</button>' : ''}
          <button type="button" class="primary full" id="btnNext1" ${selectedCompIds.size === 0 ? 'disabled' : ''}>${editReturnToConsole ? 'Сохранить конкурентов' : 'Всё верно, далее →'}</button>
        </div></div>
      `;

      bindThemeToggle();
      document.getElementById('wCompList').addEventListener('change', (e) => {
        const cb = e.target.closest('input[data-cid]');
        if (!cb) return;
        haptic('light');
        const id = Number(cb.dataset.cid);
        if (cb.checked) selectedCompIds.add(id); else selectedCompIds.delete(id);
        renderWizard();
      });

      document.getElementById('wSearch').addEventListener('input', (e) => {
        clearTimeout(searchTimer);
        const q = e.target.value.trim();
        const box = document.getElementById('wSearchBox');
        const reqId = ++searchReqSeq;
        if (q.length < 2) { box.innerHTML = ''; return; }
        searchTimer = setTimeout(async () => {
          try {
            const found = await api(`/api/miniapp/competitors/search?q=${encodeURIComponent(q)}`);
            if (reqId !== searchReqSeq) return;
            box.innerHTML = found.map(c => `
              <div class="item-row">
                <div>
                  <strong>${esc(c.name)}</strong>
                  <div class="muted" style="font-size:12px;">${esc(c.address)}</div>
                  <div class="rating-meta">${formatRatingLine(c)}</div>
                </div>
                <button type="button" class="primary" style="padding:6px 10px; font-size:12px;" data-add-found="${c.companyId}">+</button>
              </div>
            `).join('') || '<div class="muted" style="font-size:12px;">Ничего не найдено по вашему профилю</div>';
            box.querySelectorAll('[data-add-found]').forEach(b => {
              b.addEventListener('click', () => {
                const id = Number(b.dataset.addFound);
                if (selectedCompIds.has(id)) { toast('Этот конкурент уже выбран'); return; }
                if (selectedCompIds.size >= compLimit) { toast(`Лимит тарифа: ${compLimit} конкурентов`); return; }
                haptic('light');
                const item = found.find(x => x.companyId === id);
                if (item && !extraSearchedComps.some(x => x.companyId === id)) extraSearchedComps.push(item);
                selectedCompIds.add(id);
                renderWizard();
              });
            });
          } catch (err) { if (reqId === searchReqSeq) toast(err.message); }
        }, 250);
      });

      const cBtn = document.getElementById('btnCancelEdit');
      if (cBtn) cBtn.addEventListener('click', () => { editReturnToConsole = false; syncSelections(); renderConsole(); });

      document.getElementById('btnNext1').addEventListener('click', async () => {
        const btn = document.getElementById('btnNext1');
        if (btn.disabled) return;
        btn.disabled = true;
        try {
          haptic('medium');
          state = await api('/api/miniapp/competitors', { method: 'PUT', body: JSON.stringify({ companyIds: Array.from(selectedCompIds) }) });
          syncSelections();
          if (editReturnToConsole) {
            editReturnToConsole = false;
            toast('Конкуренты обновлены');
            renderConsole();
          } else {
            wizardStep = 2;
            renderWizard();
          }
        } catch (err) { btn.disabled = false; toast(err.message); }
      });

    } else if (wizardStep === 2) {
      const allSvcs = [...(state.services || [])];
      for (const ex of extraSearchedSvcs) {
        if (!allSvcs.some(s => s.serviceId === ex.serviceId)) allSvcs.unshift(ex);
      }
      app.innerHTML = `
        ${renderBrandBanner(ws, `Шаг 2 из 3 · Услуги (${selectedSvcIds.size} из ${svcLimit})`, 2)}
        <div class="card">
          <input type="search" id="wSvcSearch" placeholder="Найти услугу в вашем прайсе (от 2 букв)…">
          <div id="wSvcSearchBox" style="display:flex; flex-direction:column; gap:8px;"></div>
          <div id="wSvcList" style="display:flex; flex-direction:column; gap:8px;">
            ${allSvcs.map(s => {
              const chk = selectedSvcIds.has(s.serviceId);
              const dis = !chk && selectedSvcIds.size >= svcLimit;
              return `<label class="item-row ${chk ? 'checked' : ''}">
                <div><strong>${esc(s.title)}</strong><div class="muted" style="font-size:12px;">${Number(s.price).toLocaleString('ru-RU')} ₽</div></div>
                <input type="checkbox" data-sid="${s.serviceId}" ${chk ? 'checked' : ''} ${dis ? 'disabled' : ''}>
              </label>`;
            }).join('')}
          </div>
        </div>
        <div class="bottom-bar"><div class="bottom-inner">
          <button type="button" id="btnBack2">← Назад</button>
          <button type="button" class="primary full" id="btnNext2" ${selectedSvcIds.size === 0 ? 'disabled' : ''}>${editReturnToConsole ? 'Сохранить услуги' : 'Далее →'}</button>
        </div></div>
      `;

      bindThemeToggle();
      document.getElementById('wSvcList').addEventListener('change', (e) => {
        const cb = e.target.closest('input[data-sid]');
        if (!cb) return;
        haptic('light');
        const sid = Number(cb.dataset.sid);
        if (cb.checked) selectedSvcIds.add(sid); else selectedSvcIds.delete(sid);
        renderWizard();
      });

      document.getElementById('wSvcSearch').addEventListener('input', (e) => {
        clearTimeout(searchTimer);
        const q = e.target.value.trim();
        const box = document.getElementById('wSvcSearchBox');
        const reqId = ++searchReqSeq;
        if (q.length < 2) { box.innerHTML = ''; return; }
        searchTimer = setTimeout(async () => {
          try {
            const found = await api(`/api/miniapp/services/search?q=${encodeURIComponent(q)}`);
            if (reqId !== searchReqSeq) return;
            box.innerHTML = found.map(s => `
              <div class="item-row">
                <div><strong>${esc(s.title)}</strong><div class="muted" style="font-size:12px;">${Number(s.price).toLocaleString('ru-RU')} ₽</div></div>
                <button type="button" class="primary" style="padding:6px 10px; font-size:12px;" data-add-svc="${s.serviceId}">+</button>
              </div>
            `).join('') || '<div class="muted" style="font-size:12px;">Услуга не найдена в вашем прайсе</div>';
            box.querySelectorAll('[data-add-svc]').forEach(b => {
              b.addEventListener('click', () => {
                const sid = Number(b.dataset.addSvc);
                if (selectedSvcIds.size >= svcLimit) { toast(`Лимит тарифа: ${svcLimit} услуг`); return; }
                haptic('light');
                const item = found.find(x => x.serviceId === sid);
                if (item && !extraSearchedSvcs.some(x => x.serviceId === sid)) extraSearchedSvcs.push(item);
                selectedSvcIds.add(sid);
                renderWizard();
              });
            });
          } catch (err) { if (reqId === searchReqSeq) toast(err.message); }
        }, 250);
      });

      document.getElementById('btnBack2').addEventListener('click', () => {
        if (editReturnToConsole) { editReturnToConsole = false; syncSelections(); renderConsole(); }
        else { wizardStep = 1; renderWizard(); }
      });

      document.getElementById('btnNext2').addEventListener('click', async () => {
        const btn = document.getElementById('btnNext2');
        if (btn.disabled) return;
        btn.disabled = true;
        try {
          haptic('medium');
          state = await api('/api/miniapp/services', { method: 'PUT', body: JSON.stringify({ serviceIds: Array.from(selectedSvcIds) }) });
          syncSelections();
          if (editReturnToConsole) {
            editReturnToConsole = false;
            toast('Услуги обновлены');
            renderConsole();
          } else {
            wizardStep = 3;
            renderWizard();
          }
        } catch (err) { btn.disabled = false; toast(err.message); }
      });

    } else if (wizardStep === 3) {
      const hours = [];
      for (let h = 8; h <= 21; h++) hours.push(h);
      if (!hours.includes(schedHour) && schedHour >= 0 && schedHour <= 23) {
        hours.push(schedHour);
        hours.sort((a, b) => a - b);
      }
      const tzInList = TIMEZONES.some(t => t.id === schedTz);
      const tzOptions = tzInList ? TIMEZONES : [{ id: schedTz, label: schedTz }, ...TIMEZONES];

      app.innerHTML = `
        ${renderBrandBanner(ws, 'Шаг 3 из 3 · Расписание отчётов', 3)}
        <div class="card">
          ${ws.isDaily
            ? `<div class="badge badge-ok" style="align-self:flex-start;">Тариф «Горизонт» · отчёт каждый день</div>`
            : `
              <div class="field-label">День получения регулярного отчёта</div>
              <div class="day-grid" id="wDayGrid">
                ${DAYS_RU.map(d => `<button type="button" class="day-btn ${d.id === schedDay ? 'active' : ''}" data-day="${d.id}">${d.short}</button>`).join('')}
              </div>
            `}
          <div class="field-label">Время доставки в Telegram</div>
          <select id="wHourSel">
            ${hours.map(h => `<option value="${h}" ${h === schedHour ? 'selected' : ''}>${String(h).padStart(2, '0')}:00</option>`).join('')}
          </select>
          <div class="field-label">Часовой пояс</div>
          <select id="wTzSel">
            ${tzOptions.map(t => `<option value="${esc(t.id)}" ${t.id === schedTz ? 'selected' : ''}>${esc(t.label)}</option>`).join('')}
          </select>
        </div>
        <div class="bottom-bar"><div class="bottom-inner">
          <button type="button" id="btnBack3">← Назад</button>
          <button type="button" class="primary full" id="btnFinish3">${editReturnToConsole ? 'Сохранить расписание' : 'Запустить Пикси ✓'}</button>
        </div></div>
      `;

      bindThemeToggle();
      const dg = document.getElementById('wDayGrid');
      if (dg) {
        dg.addEventListener('click', (e) => {
          const btn = e.target.closest('button[data-day]');
          if (!btn) return;
          haptic('light');
          schedDay = Number(btn.dataset.day);
          renderWizard();
        });
      }
      document.getElementById('wHourSel').addEventListener('change', (e) => { schedHour = Number(e.target.value); });
      document.getElementById('wTzSel').addEventListener('change', (e) => { schedTz = e.target.value; });

      document.getElementById('btnBack3').addEventListener('click', () => {
        if (editReturnToConsole) { editReturnToConsole = false; syncSelections(); renderConsole(); }
        else { wizardStep = 2; renderWizard(); }
      });

      document.getElementById('btnFinish3').addEventListener('click', async () => {
        const btn = document.getElementById('btnFinish3');
        btn.disabled = true;
        try {
          haptic('medium');
          state = await api('/api/miniapp/schedule', {
            method: 'PUT',
            body: JSON.stringify({ reportDayOfWeek: schedDay, reportHour: schedHour, timezone: schedTz })
          });
          syncSelections();
          if (editReturnToConsole) {
            editReturnToConsole = false;
            toast('Расписание обновлено');
            renderConsole();
            return;
          }
          const completed = await api('/api/miniapp/onboarding/complete', { method: 'POST' });
          lastCabinetAccess = completed.cabinetAccess || null;
          state = completed;
          syncSelections();
          renderDoneScreen();
        } catch (err) {
          btn.disabled = false;
          toast(err.message);
        }
      });
    }
  }

  function renderDoneScreen() {
    const ws = state.workspace;
    const access = lastCabinetAccess;
    app.innerHTML = `
      <div class="hero-dark-card">
        <img class="hero-mascot" src="${esc(urlOf(ws.mascotAsset))}" alt="Пикси">
        <h2>Пикси настроен! <span class="brand-badge">AI</span></h2>
        <div class="hero-sub">
          Тариф «${esc(ws.tariffName)}» · конкурентов: ${selectedCompIds.size} · услуг: ${selectedSvcIds.size}<br>
          Отчёты: ${esc(formatScheduleSummary(ws))}
        </div>
        <button type="button" class="primary full" id="btnReturnChat">Вернуться в чат за первым отчётом</button>
      </div>
      <div class="card">
        <div class="card-title">Доступ в личный кабинет на ПК</div>
        ${access && access.formattedCode ? `
          <div class="code-box">
            <div>
              <div class="muted" style="font-size:11.5px;">Одноразовый код для входа (10 мин)</div>
              <div class="code-digits">${esc(access.formattedCode)}</div>
            </div>
            <button type="button" id="btnCopyDoneCode">Копировать</button>
          </div>
          <div class="muted" style="font-size:12px;">Откройте на компьютере: <strong>${esc(access.cabinetUrl)}</strong></div>
        ` : ''}
        <button type="button" class="full" id="btnOpenCabDone">Открыть кабинет в 1 клик</button>
        <button type="button" class="full" id="btnToConsole">Перейти в пульт Mini App</button>
      </div>
    `;

    document.getElementById('btnReturnChat').addEventListener('click', () => {
      haptic('medium');
      if (tg && tg.close) tg.close();
      else { activeTab = 'home'; renderConsole(); }
    });

    const copyBtn = document.getElementById('btnCopyDoneCode');
    if (copyBtn && access && access.code) {
      copyBtn.addEventListener('click', () => copyText(access.code, 'Код скопирован'));
    }

    document.getElementById('btnOpenCabDone').addEventListener('click', () => {
      if (access && access.magicLinkUrl) openExternal(access.magicLinkUrl);
      else openCabinetMagicLink();
    });
    document.getElementById('btnToConsole').addEventListener('click', () => { activeTab = 'home'; renderConsole(); });
  }

  function renderConsole() {
    const ws = state.workspace;
    let body = '';
    if (activeTab === 'home') {
      const access = lastCabinetAccess;
      const pdfBlock = ws.hasLatestReport
        ? '<button type="button" class="full" id="btnDownloadPdf">Скачать последний PDF-отчёт</button>'
        : (ws.firstReportStatus === 'QUEUED' || ws.firstReportStatus === 'GENERATING'
            ? '<div class="muted" style="font-size:12.5px;">Первый PDF-отчёт сейчас формируется и придёт в чат бота.</div><button type="button" class="full" id="btnRefreshState">Обновить статус отчёта</button>'
            : '');
      body = `
        ${renderBrandBanner(ws, `Тариф «${ws.tariffName}» · ${selectedCompIds.size}/${ws.competitorsLimit} конк. · ${selectedSvcIds.size}/${ws.servicesLimit} усл.`, 0)}
        <div class="card">
          <div style="display:flex; align-items:center; justify-content:space-between; gap:8px;">
            <span class="card-title">Отчёты</span>
            <span class="badge badge-ok">${esc(formatScheduleSummary(ws))}</span>
          </div>
          ${pdfBlock}
        </div>
        <div class="card">
          <div class="card-title">Личный кабинет на компьютере</div>
          ${access && access.formattedCode ? `
            <div class="code-box">
              <div>
                <div class="muted" style="font-size:11.5px;">Код входа на ПК (10 мин)</div>
                <div class="code-digits">${esc(access.formattedCode)}</div>
              </div>
              <button type="button" id="btnCopyHomeCode">Копировать</button>
            </div>
            <div class="muted" style="font-size:12px;">Сайт: <strong>${esc(access.cabinetUrl)}</strong></div>
          ` : ''}
          <button type="button" class="primary full" id="btnGetAuthCode">Получить 6-значный код для ПК</button>
          <button type="button" class="full" id="btnMagicCab">Открыть кабинет в 1 клик</button>
          ${devMode ? '<button type="button" class="full" id="btnRestartTest">Сбросить онбординг (тест визарда)</button>' : ''}
        </div>
      `;
    } else if (activeTab === 'setup') {
      body = `
        ${renderBrandBanner(ws, 'Настройка мониторинга', 0)}
        <div class="card">
          <div style="display:flex; align-items:center; justify-content:space-between;">
            <span class="card-title">Конкуренты</span>
            <span class="badge">${selectedCompIds.size} из ${ws.competitorsLimit}</span>
          </div>
          <button type="button" class="primary full" id="btnEditComps">Изменить конкурентов</button>
        </div>
        <div class="card">
          <div style="display:flex; align-items:center; justify-content:space-between;">
            <span class="card-title">Отслеживаемые услуги</span>
            <span class="badge">${selectedSvcIds.size} из ${ws.servicesLimit}</span>
          </div>
          <button type="button" class="primary full" id="btnEditSvcs">Изменить услуги</button>
        </div>
        <div class="card">
          <div style="display:flex; align-items:center; justify-content:space-between; gap:8px;">
            <span class="card-title">Расписание отчётов</span>
            <span class="badge badge-ok">${esc(formatScheduleSummary(ws))}</span>
          </div>
          <button type="button" class="full" id="btnEditSched">Изменить день и время</button>
        </div>
      `;
    } else if (activeTab === 'tariffs') {
      body = renderBrandBanner(ws, `Текущий тариф: «${ws.tariffName}»`, 0) + (state.plans || []).map(p => {
        const cur = p.code === ws.tariffCode;
        return `<div class="card tariff-card ${cur ? 'current' : ''}">
          <div class="header">
            <img src="${esc(urlOf(p.mascot))}" alt="${esc(p.nameRu)}">
            <div>
              <strong>${esc(p.nameRu)}</strong> ${cur ? '<span class="badge badge-ok">Текущий</span>' : (p.code === 'rhythm' ? '<span class="badge">Популярный</span>' : '')}
              <div class="muted" style="font-size:12px;">${esc(p.tagline)}</div>
            </div>
          </div>
          <div class="tariff-price">${p.priceRub.toLocaleString('ru-RU')} ₽ <span>/ мес</span></div>
          ${cur ? '<button type="button" disabled class="full">Активен</button>'
                : (devMode
                    ? `<button type="button" class="primary full" data-plan="${esc(p.code)}">Перейти на «${esc(p.nameRu)}»</button>`
                    : '<button type="button" disabled class="full">Смена тарифа через бота Пикси</button>')}
        </div>`;
      }).join('') + (ws.autoRenew ? '<button type="button" class="full danger-subtle" id="btnCancelMini">Отключить автопродление в 1 клик</button>' : '<div class="muted" style="text-align:center;">Автопродление отключено</div>');
    } else if (activeTab === 'faq') {
      body = renderBrandBanner(ws, 'Частые вопросы', 0) + `<div class="card"><div class="card-title">Ответы</div>${(state.faq || []).map(f => `
        <details class="faq-item"><summary>${esc(f.q)}</summary><p>${esc(f.a)}</p></details>
      `).join('')}</div>`;
    }

    app.innerHTML = `${body}
      <div class="bottom-bar dock-mode"><div class="bottom-dock">
        <button type="button" class="tab-btn ${activeTab === 'home' ? 'active' : ''}" data-tab="home">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/></svg>
          <span>Главная</span>
        </button>
        <button type="button" class="tab-btn ${activeTab === 'setup' ? 'active' : ''}" data-tab="setup">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.604.852.997 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>
          <span>Настройка</span>
        </button>
        <button type="button" class="tab-btn ${activeTab === 'tariffs' ? 'active' : ''}" data-tab="tariffs">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="2" y="5" width="20" height="14" rx="2"/><line x1="2" y1="10" x2="22" y2="10"/></svg>
          <span>Тарифы</span>
        </button>
        <button type="button" class="tab-btn ${activeTab === 'faq' ? 'active' : ''}" data-tab="faq">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><path d="M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3"/><line x1="12" y1="17" x2="12.01" y2="17"/></svg>
          <span>FAQ</span>
        </button>
      </div></div>
    `;
    bindThemeToggle();

    app.querySelectorAll('[data-tab]').forEach(b => b.addEventListener('click', () => {
      haptic('light');
      activeTab = b.dataset.tab;
      renderConsole();
    }));

    const pdfBtn = document.getElementById('btnDownloadPdf');
    if (pdfBtn) pdfBtn.addEventListener('click', () => downloadLatestPdf(pdfBtn));

    const refBtn = document.getElementById('btnRefreshState');
    if (refBtn) refBtn.addEventListener('click', async () => {
      if (refBtn.disabled) return;
      refBtn.disabled = true;
      try {
        state = await api('/api/miniapp/state');
        syncSelections();
        renderConsole();
      } catch (e) { refBtn.disabled = false; toast(e.message); }
    });

    const codeBtn = document.getElementById('btnGetAuthCode');
    if (codeBtn) codeBtn.addEventListener('click', async () => {
      if (codeBtn.disabled) return;
      codeBtn.disabled = true;
      try {
        haptic('medium');
        lastCabinetAccess = await api('/api/miniapp/auth-code', { method: 'POST' });
        toast(lastCabinetAccess && lastCabinetAccess.code ? 'Код сформирован (действует 10 мин)' : 'Не удалось сформировать код');
        renderConsole();
      } catch (e) { codeBtn.disabled = false; toast(e.message); }
    });

    const copyHome = document.getElementById('btnCopyHomeCode');
    if (copyHome && lastCabinetAccess && lastCabinetAccess.code) {
      copyHome.addEventListener('click', () => copyText(lastCabinetAccess.code, 'Код скопирован'));
    }

    const mBtn = document.getElementById('btnMagicCab');
    if (mBtn) mBtn.addEventListener('click', () => openCabinetMagicLink(mBtn));

    const rBtn = document.getElementById('btnRestartTest');
    if (rBtn) rBtn.addEventListener('click', async () => {
      if (rBtn.disabled) return;
      rBtn.disabled = true;
      try {
        state = await api('/api/miniapp/onboarding/reset', { method: 'POST' });
        lastCabinetAccess = null;
        syncSelections(); wizardStep = 1; editReturnToConsole = false; renderWizard();
      } catch (e) { rBtn.disabled = false; toast(e.message); }
    });

    const ecBtn = document.getElementById('btnEditComps');
    if (ecBtn) ecBtn.addEventListener('click', () => { editReturnToConsole = true; wizardStep = 1; renderWizard(); });
    const esBtn = document.getElementById('btnEditSvcs');
    if (esBtn) esBtn.addEventListener('click', () => { editReturnToConsole = true; wizardStep = 2; renderWizard(); });
    const edBtn = document.getElementById('btnEditSched');
    if (edBtn) edBtn.addEventListener('click', () => { editReturnToConsole = true; wizardStep = 3; renderWizard(); });

    app.querySelectorAll('[data-plan]').forEach(b => b.addEventListener('click', async () => {
      if (b.disabled) return;
      b.disabled = true;
      try {
        haptic('medium');
        state = await api('/api/miniapp/tariff', { method: 'POST', body: JSON.stringify({ tariffCode: b.dataset.plan }) });
        syncSelections(); toast('Тариф обновлён'); renderConsole();
      } catch (e) { b.disabled = false; toast(e.message); }
    }));

    const cBtn = document.getElementById('btnCancelMini');
    if (cBtn) cBtn.addEventListener('click', async () => {
      if (cBtn.disabled) return;
      cBtn.disabled = true;
      try {
        state = await api('/api/miniapp/cancel', { method: 'POST' });
        toast('Автопродление отключено'); renderConsole();
      } catch (e) { cBtn.disabled = false; toast(e.message); }
    });
  }

  function openExternal(url) {
    if (tg && tg.openLink) tg.openLink(url);
    else window.open(url, '_blank');
  }

  async function openCabinetMagicLink(btn) {
    if (btn && btn.disabled) return;
    if (btn) btn.disabled = true;
    try {
      const r = await api('/api/miniapp/magic-link', { method: 'POST' });
      openExternal(r.url);
    } catch (e) { toast(e.message); }
    finally { if (btn) btn.disabled = false; }
  }

  async function downloadLatestPdf(btn) {
    if (btn && btn.disabled) return;
    if (btn) btn.disabled = true;
    try {
      const info = await api('/api/miniapp/reports/latest/download-url', { method: 'POST' });
      const dlUrl = info && info.url;
      const fileName = (info && info.fileName) || 'Pixie_Report.pdf';
      if (!dlUrl) throw new Error('Не удалось получить ссылку на отчёт');
      if (tg && typeof tg.downloadFile === 'function') {
        tg.downloadFile({ url: dlUrl, file_name: fileName }, (accepted) => {
          if (!accepted && typeof tg.openLink === 'function') {
            tg.openLink(dlUrl);
          }
        });
      } else if (tg && typeof tg.openLink === 'function') {
        tg.openLink(dlUrl);
      } else {
        window.open(dlUrl, '_blank', 'noopener');
      }
      toast('Открываю PDF-отчёт…');
    } catch (e) { toast(e.message); }
    finally { if (btn) btn.disabled = false; }
  }

  function copyText(text, okMsg) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(() => toast(okMsg)).catch(() => toast(text));
    } else {
      toast(text);
    }
  }

  async function boot() {
    try {
      const qs = new URLSearchParams(window.location.search);
      const launchToken = qs.get('launch') || '';
      const initData = tg && tg.initData ? tg.initData : '';
      let auth;
      if (initData) {
        auth = await api('/api/miniapp/auth/telegram', {
          method: 'POST',
          body: JSON.stringify({ initData, launchToken })
        });
      } else {
        const cid = qs.get('companyId') ? Number(qs.get('companyId')) : null;
        const tariff = qs.get('tariff') || null;
        auth = await api('/api/miniapp/auth/dev', {
          method: 'POST',
          body: JSON.stringify({ companyId: cid, tariffCode: tariff })
        });
      }
      jwt = auth.token;
      devMode = !!auth.devMode;
      state = await api('/api/miniapp/state');
      syncSelections();
      render();
    } catch (e) {
      app.innerHTML = `<div class="card"><strong>Ошибка подключения</strong><div class="muted">${esc(e.message)}</div></div>`;
    }
  }
  void boot();
})();
