(() => {
  const BASE = location.pathname.replace(/\/index\.html$/, '').replace(/\/+$/, '');
  const urlOf = (p) => (typeof p === 'string' && p.startsWith('/')) ? (BASE + p) : p;
  const app = document.getElementById('app');
  const toastEl = document.getElementById('toast');
  const tg = window.Telegram && window.Telegram.WebApp;
  if (tg) { tg.ready(); tg.expand(); }

  const ICON_ARROW_LEFT = '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M19 12H5"/><path d="m12 19-7-7 7-7"/></svg>';
  const ICON_ARROW_RIGHT = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 12h14"/><path d="m12 5 7 7-7 7"/></svg>';
  const ICON_CHECK = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M20 6 9 17l-5-5"/></svg>';

  let isConsoleChrome = false;
  let isOpeningCabinet = false;
  const SHELL_MODES = ['is-welcome', 'is-done', 'is-stub'];

  function setShellMode(mode) {
    for (const m of SHELL_MODES) app.classList.toggle(m, m === mode);
  }

  let backButtonHandler = null;
  if (tg && tg.BackButton && typeof tg.BackButton.onClick === 'function') {
    tg.BackButton.onClick(() => {
      if (typeof backButtonHandler === 'function') backButtonHandler();
    });
  }
  function syncBackButton(handler) {
    backButtonHandler = typeof handler === 'function' ? handler : null;
    if (!tg || !tg.BackButton) return;
    try {
      if (backButtonHandler) tg.BackButton.show();
      else tg.BackButton.hide();
    } catch (_) {}
  }

  function isMobileClient() {
    if (devMode) {
      const qs = new URLSearchParams(window.location.search);
      const forced = qs.get('platform');
      if (forced === 'mobile') return true;
      if (forced === 'desktop') return false;
    }
    const p = tg && tg.platform ? String(tg.platform).toLowerCase() : '';
    if (p === 'tdesktop' || p === 'macos' || p === 'unigram') return false;
    if (p === 'ios' || p === 'android' || p === 'android_x') return true;
    if (navigator.userAgentData && navigator.userAgentData.mobile === true) return true;
    const ua = navigator.userAgent || '';
    if (/Android|webOS|iPhone|iPad|iPod|BlackBerry|IEMobile|Opera Mini/i.test(ua)) return true;
    if (/Macintosh/i.test(ua) && navigator.maxTouchPoints > 1) return true;
    if (window.matchMedia && window.matchMedia('(pointer: coarse) and (hover: none)').matches) return true;
    return false;
  }

  function formatCabinetDisplayHost(rawUrl) {
    const cleaned = String(rawUrl || '').trim().replace(/^https?:\/\//i, '').replace(/\/+$/, '');
    return cleaned || 'pixie.abs7.ru/app';
  }

  function resolveSystemTheme() {
    if (tg && (tg.colorScheme === 'dark' || tg.colorScheme === 'light')) return tg.colorScheme;
    return (window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches) ? 'dark' : 'light';
  }

  function syncTelegramChrome() {
    const t = document.documentElement.dataset.theme === 'dark' ? 'dark' : 'light';
    try {
      if (tg && tg.setBackgroundColor) tg.setBackgroundColor(t === 'dark' ? '#111021' : '#F6F5FC');
      if (tg && tg.setHeaderColor) {
        if (isConsoleChrome) tg.setHeaderColor(t === 'dark' ? '#17152B' : '#1E1C38');
        else tg.setHeaderColor(t === 'dark' ? '#111021' : '#F6F5FC');
      }
    } catch (_) {}
  }

  function applyTheme(next) {
    const t = next === 'dark' ? 'dark' : 'light';
    document.documentElement.dataset.theme = t;
    document.documentElement.dataset.palette = 'indigo-mint';
    const meta = document.querySelector('meta[name="color-scheme"]');
    if (meta) meta.content = t;
    syncTelegramChrome();
  }
  applyTheme(resolveSystemTheme());

  if (tg && typeof tg.onEvent === 'function') {
    tg.onEvent('themeChanged', () => applyTheme(resolveSystemTheme()));
    tg.onEvent('viewportChanged', () => {
      if (tg.viewportStableHeight) {
        document.documentElement.style.setProperty('--tg-viewport-stable-height', tg.viewportStableHeight + 'px');
      }
    });
  }
  if (window.matchMedia) {
    window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => {
      if (!(tg && (tg.colorScheme === 'dark' || tg.colorScheme === 'light'))) {
        applyTheme(resolveSystemTheme());
      }
    });
  }

  function renderWizardHeader(stepNum, title, counterText, isEditMode) {
    const stepLabel = isEditMode ? 'Настройка' : `Шаг ${stepNum} из 3`;
    const dots = isEditMode
      ? ''
      : `<div class="step-bar" role="progressbar" aria-valuenow="${stepNum}" aria-valuemin="1" aria-valuemax="3" aria-label="Шаг ${stepNum} из 3">
           <div class="step-dot ${stepNum >= 1 ? 'done' : ''}"></div>
           <div class="step-dot ${stepNum >= 2 ? 'done' : ''}"></div>
           <div class="step-dot ${stepNum >= 3 ? 'done' : ''}"></div>
         </div>`;
    return `
      <header class="wizard-header">
        <div class="wizard-header-top">
          <div class="wizard-title-group">
            <span class="wizard-step-label">${esc(stepLabel)}</span>
            <h1 class="wizard-title" tabindex="-1">${esc(title)}</h1>
          </div>
          ${counterText ? `<span class="badge wizard-counter" id="wCounter">${esc(counterText)}</span>` : ''}
        </div>
        ${dots}
      </header>
    `;
  }

  function renderBrandBanner(ws, subtitle) {
    return `
      <header class="brand-banner">
        <div class="brand-row">
          <div class="brand-left">
            <img class="brand-avatar" src="${esc(urlOf(ws.mascotAsset))}" alt="Пикси" width="42" height="42">
            <div style="min-width:0;">
              <h1 class="brand-title" tabindex="-1">${esc(ws.salonName)}</h1>
              <div class="brand-sub">${esc(subtitle)}</div>
            </div>
          </div>
        </div>
      </header>
    `;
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
  let wizardStep = 0; // 0 = Welcome, 1 = Competitors, 2 = Services, 3 = Schedule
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
  let isSaving = false;

  const esc = (s) => s == null ? '' : String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
  const haptic = (kind = 'light') => { try { if (tg && tg.HapticFeedback) tg.HapticFeedback.impactOccurred(kind); } catch (_) {} };
  let tTimer = null;
  const toast = (m) => { toastEl.textContent = m; toastEl.hidden = false; clearTimeout(tTimer); tTimer = setTimeout(() => toastEl.hidden = true, 3000); };

  function cancelPendingSearch() {
    clearTimeout(searchTimer);
    searchTimer = null;
    searchReqSeq++;
  }

  function finishTransition(opts = {}) {
    if (opts.resetScroll) window.scrollTo({ top: 0, behavior: 'auto' });
    if (opts.focusHeading) {
      const h = app.querySelector('h1');
      if (h) { try { h.focus({ preventScroll: true }); } catch (_) {} }
    }
  }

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

  function buildCompRowHtml(c, compLimit) {
    const chk = selectedCompIds.has(c.companyId);
    const dis = !chk && selectedCompIds.size >= compLimit;
    return `<label class="item-row ${chk ? 'checked' : ''}">
      <div style="min-width:0;">
        <strong>${esc(c.name)}</strong>
        <div class="muted" style="font-size:12px;">${esc(c.address)}</div>
        <div class="rating-meta">${formatRatingLine(c)}</div>
      </div>
      <input type="checkbox" data-cid="${c.companyId}" ${chk ? 'checked' : ''} ${dis ? 'disabled' : ''}>
    </label>`;
  }

  function buildSvcRowHtml(s, svcLimit) {
    const chk = selectedSvcIds.has(s.serviceId);
    const dis = !chk && selectedSvcIds.size >= svcLimit;
    return `<label class="item-row ${chk ? 'checked' : ''}">
      <div style="min-width:0;">
        <strong>${esc(s.title)}</strong>
        <div class="muted" style="font-size:12px;">${Number(s.price).toLocaleString('ru-RU')} ₽</div>
      </div>
      <input type="checkbox" data-sid="${s.serviceId}" ${chk ? 'checked' : ''} ${dis ? 'disabled' : ''}>
    </label>`;
  }

  function syncStep1UI(compLimit) {
    const cnt = selectedCompIds.size;
    const counter = document.getElementById('wCounter');
    if (counter) counter.textContent = `${cnt} из ${compLimit}`;
    const nextBtn = document.getElementById('btnNext1');
    if (nextBtn) nextBtn.disabled = isSaving || cnt === 0;
    const list = document.getElementById('wCompList');
    if (list) {
      list.querySelectorAll('input[data-cid]').forEach(cb => {
        const id = Number(cb.dataset.cid);
        const chk = selectedCompIds.has(id);
        cb.checked = chk;
        cb.disabled = !chk && cnt >= compLimit;
        const row = cb.closest('.item-row');
        if (row) row.classList.toggle('checked', chk);
      });
    }
  }

  function syncStep2UI(svcLimit) {
    const cnt = selectedSvcIds.size;
    const counter = document.getElementById('wCounter');
    if (counter) counter.textContent = `${cnt} из ${svcLimit}`;
    const nextBtn = document.getElementById('btnNext2');
    if (nextBtn) nextBtn.disabled = isSaving || cnt === 0;
    const list = document.getElementById('wSvcList');
    if (list) {
      list.querySelectorAll('input[data-sid]').forEach(cb => {
        const id = Number(cb.dataset.sid);
        const chk = selectedSvcIds.has(id);
        cb.checked = chk;
        cb.disabled = !chk && cnt >= svcLimit;
        const row = cb.closest('.item-row');
        if (row) row.classList.toggle('checked', chk);
      });
    }
  }

  function render() {
    if (!state) return;
    const ws = state.workspace;
    if (!ws.onboardingCompleted) {
      editReturnToConsole = false;
      renderWizard({ resetScroll: true });
    } else {
      renderConsole({ resetScroll: true });
    }
  }

  function renderWelcome(ws, compLimit, svcLimit, transitionOpts = {}) {
    isConsoleChrome = false;
    syncTelegramChrome();
    syncBackButton(null);
    setShellMode('is-welcome');

    const schedStepDesc = ws.isDaily
      ? 'Укажите удобное время ежедневной отправки отчёта в Telegram'
      : 'Укажите удобный день и время получения отчётов в Telegram';

    app.innerHTML = `
      <div class="welcome-screen">
        <div class="welcome-hero">
          <div class="welcome-mascot-wrap">
            <img class="welcome-mascot" src="${esc(urlOf('/assets/pixie/pixie_welcome.png?v=4.0.0'))}" alt="Пикси" width="152" height="152" fetchpriority="high" decoding="async">
          </div>
          <h1 class="welcome-title" tabindex="-1">Привет! Я Пикси</h1>
          <p class="welcome-sub">Настроим мониторинг конкурентов для «${esc(ws.salonName)}» за 3 шага</p>
        </div>

        <ol class="card welcome-steps" aria-label="Шаги настройки">
          <li class="welcome-step">
            <span class="welcome-step-num" aria-hidden="true">1</span>
            <div class="welcome-step-body">
              <strong>Конкуренты</strong>
              <span>Выберите до ${compLimit} салонов рядом, с кем будем сравнивать цены и загрузку</span>
            </div>
          </li>
          <li class="welcome-step">
            <span class="welcome-step-num" aria-hidden="true">2</span>
            <div class="welcome-step-body">
              <strong>Ключевые услуги</strong>
              <span>Отметьте до ${svcLimit} позиций вашего прайса для отслеживания</span>
            </div>
          </li>
          <li class="welcome-step">
            <span class="welcome-step-num" aria-hidden="true">3</span>
            <div class="welcome-step-body">
              <strong>Расписание отчётов</strong>
              <span>${esc(schedStepDesc)}</span>
            </div>
          </li>
        </ol>

        <button type="button" class="primary btn-cta-welcome" id="btnStartWizard">
          Начать ${ICON_ARROW_RIGHT}
        </button>
      </div>
    `;

    document.getElementById('btnStartWizard').addEventListener('click', () => {
      haptic('medium');
      wizardStep = 1;
      renderWizard({ resetScroll: true, focusHeading: true });
    });

    finishTransition(transitionOpts);
  }

  function renderWizard(transitionOpts = {}) {
    cancelPendingSearch();
    isSaving = false;
    const ws = state.workspace;
    const compLimit = ws.competitorsLimit || 5;
    const svcLimit = ws.servicesLimit || 10;

    if (wizardStep === 0 && !editReturnToConsole) {
      renderWelcome(ws, compLimit, svcLimit, transitionOpts);
      return;
    }

    isConsoleChrome = false;
    syncTelegramChrome();
    syncBackButton(null);
    setShellMode('');

    if (wizardStep <= 1) {
      wizardStep = 1;
      const allComps = [...(state.competitorCandidates || [])];
      for (const ex of extraSearchedComps) {
        if (!allComps.some(c => c.companyId === ex.companyId)) allComps.unshift(ex);
      }
      app.innerHTML = `
        ${renderWizardHeader(1, 'Конкуренты', `${selectedCompIds.size} из ${compLimit}`, editReturnToConsole)}
        <div class="card">
          <input type="search" id="wSearch" placeholder="Найти салон по всему городу (от 2 букв)…" aria-label="Поиск салона по всему городу">
          <div id="wSearchBox" style="display:flex; flex-direction:column; gap:8px;"></div>
          <div id="wCompList" style="display:flex; flex-direction:column; gap:8px;">
            ${allComps.map(c => buildCompRowHtml(c, compLimit)).join('')}
          </div>
        </div>
        <div class="bottom-bar"><div class="bottom-inner">
          ${editReturnToConsole ? `<button type="button" class="btn-back-circle" id="btnCancelEdit" aria-label="Назад">${ICON_ARROW_LEFT}</button>` : ''}
          <button type="button" class="primary btn-cta" id="btnNext1" ${selectedCompIds.size === 0 ? 'disabled' : ''}>
            ${editReturnToConsole ? `Сохранить ${ICON_CHECK}` : `Далее ${ICON_ARROW_RIGHT}`}
          </button>
        </div></div>
      `;

      document.getElementById('wCompList').addEventListener('change', (e) => {
        if (isSaving) return;
        const cb = e.target.closest('input[data-cid]');
        if (!cb) return;
        haptic('light');
        const id = Number(cb.dataset.cid);
        if (cb.checked) selectedCompIds.add(id); else selectedCompIds.delete(id);
        syncStep1UI(compLimit);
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
                <div style="min-width:0;">
                  <strong>${esc(c.name)}</strong>
                  <div class="muted" style="font-size:12px;">${esc(c.address)}</div>
                  <div class="rating-meta">${formatRatingLine(c)}</div>
                </div>
                <button type="button" class="primary btn-add-mini" data-add-found="${c.companyId}" aria-label="Добавить ${esc(c.name)}">+</button>
              </div>
            `).join('') || '<div class="muted" style="font-size:12px;">Ничего не найдено по вашему профилю</div>';
            box.querySelectorAll('[data-add-found]').forEach(b => {
              b.addEventListener('click', () => {
                if (isSaving) return;
                const id = Number(b.dataset.addFound);
                if (selectedCompIds.has(id)) { toast('Этот конкурент уже выбран'); return; }
                if (selectedCompIds.size >= compLimit) { toast(`Лимит тарифа: ${compLimit} конкурентов`); return; }
                haptic('light');
                const item = found.find(x => x.companyId === id);
                selectedCompIds.add(id);
                if (item && !allComps.some(x => x.companyId === id)) {
                  extraSearchedComps.push(item);
                  allComps.unshift(item);
                  const list = document.getElementById('wCompList');
                  if (list) list.insertAdjacentHTML('afterbegin', buildCompRowHtml(item, compLimit));
                }
                const searchRow = b.closest('.item-row');
                if (searchRow) searchRow.remove();
                syncStep1UI(compLimit);
              });
            });
          } catch (err) { if (reqId === searchReqSeq) toast(err.message); }
        }, 250);
      });

      const cBtn = document.getElementById('btnCancelEdit');
      if (cBtn) cBtn.addEventListener('click', () => {
        if (isSaving) return;
        cancelPendingSearch();
        editReturnToConsole = false;
        syncSelections();
        renderConsole({ resetScroll: true, focusHeading: true });
      });

      document.getElementById('btnNext1').addEventListener('click', async () => {
        const btn = document.getElementById('btnNext1');
        if (isSaving || btn.disabled) return;
        isSaving = true;
        cancelPendingSearch();
        btn.disabled = true;
        if (cBtn) cBtn.disabled = true;
        try {
          haptic('medium');
          state = await api('/api/miniapp/competitors', { method: 'PUT', body: JSON.stringify({ companyIds: Array.from(selectedCompIds) }) });
          isSaving = false;
          syncSelections();
          if (editReturnToConsole) {
            editReturnToConsole = false;
            toast('Конкуренты обновлены');
            renderConsole({ resetScroll: true, focusHeading: true });
          } else {
            wizardStep = 2;
            renderWizard({ resetScroll: true, focusHeading: true });
          }
        } catch (err) {
          isSaving = false;
          btn.disabled = selectedCompIds.size === 0;
          if (cBtn) cBtn.disabled = false;
          toast(err.message);
        }
      });

    } else if (wizardStep === 2) {
      const allSvcs = [...(state.services || [])];
      for (const ex of extraSearchedSvcs) {
        if (!allSvcs.some(s => s.serviceId === ex.serviceId)) allSvcs.unshift(ex);
      }
      app.innerHTML = `
        ${renderWizardHeader(2, 'Услуги', `${selectedSvcIds.size} из ${svcLimit}`, editReturnToConsole)}
        <div class="card">
          <input type="search" id="wSvcSearch" placeholder="Найти услугу в вашем прайсе (от 2 букв)…" aria-label="Поиск услуги в вашем прайсе">
          <div id="wSvcSearchBox" style="display:flex; flex-direction:column; gap:8px;"></div>
          <div id="wSvcList" style="display:flex; flex-direction:column; gap:8px;">
            ${allSvcs.map(s => buildSvcRowHtml(s, svcLimit)).join('')}
          </div>
        </div>
        <div class="bottom-bar"><div class="bottom-inner">
          <button type="button" class="btn-back-circle" id="btnBack2" aria-label="Назад">${ICON_ARROW_LEFT}</button>
          <button type="button" class="primary btn-cta" id="btnNext2" ${selectedSvcIds.size === 0 ? 'disabled' : ''}>
            ${editReturnToConsole ? `Сохранить ${ICON_CHECK}` : `Далее ${ICON_ARROW_RIGHT}`}
          </button>
        </div></div>
      `;

      document.getElementById('wSvcList').addEventListener('change', (e) => {
        if (isSaving) return;
        const cb = e.target.closest('input[data-sid]');
        if (!cb) return;
        haptic('light');
        const sid = Number(cb.dataset.sid);
        if (cb.checked) selectedSvcIds.add(sid); else selectedSvcIds.delete(sid);
        syncStep2UI(svcLimit);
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
                <div style="min-width:0;"><strong>${esc(s.title)}</strong><div class="muted" style="font-size:12px;">${Number(s.price).toLocaleString('ru-RU')} ₽</div></div>
                <button type="button" class="primary btn-add-mini" data-add-svc="${s.serviceId}" aria-label="Добавить ${esc(s.title)}">+</button>
              </div>
            `).join('') || '<div class="muted" style="font-size:12px;">Услуга не найдена в вашем прайсе</div>';
            box.querySelectorAll('[data-add-svc]').forEach(b => {
              b.addEventListener('click', () => {
                if (isSaving) return;
                const sid = Number(b.dataset.addSvc);
                if (selectedSvcIds.has(sid)) { toast('Эта услуга уже выбрана'); return; }
                if (selectedSvcIds.size >= svcLimit) { toast(`Лимит тарифа: ${svcLimit} услуг`); return; }
                haptic('light');
                const item = found.find(x => x.serviceId === sid);
                selectedSvcIds.add(sid);
                if (item && !allSvcs.some(x => x.serviceId === sid)) {
                  extraSearchedSvcs.push(item);
                  allSvcs.unshift(item);
                  const list = document.getElementById('wSvcList');
                  if (list) list.insertAdjacentHTML('afterbegin', buildSvcRowHtml(item, svcLimit));
                }
                const searchRow = b.closest('.item-row');
                if (searchRow) searchRow.remove();
                syncStep2UI(svcLimit);
              });
            });
          } catch (err) { if (reqId === searchReqSeq) toast(err.message); }
        }, 250);
      });

      const backBtn2 = document.getElementById('btnBack2');
      backBtn2.addEventListener('click', () => {
        if (isSaving) return;
        cancelPendingSearch();
        haptic('light');
        if (editReturnToConsole) { editReturnToConsole = false; syncSelections(); renderConsole({ resetScroll: true, focusHeading: true }); }
        else { wizardStep = 1; renderWizard({ resetScroll: true, focusHeading: true }); }
      });

      document.getElementById('btnNext2').addEventListener('click', async () => {
        const btn = document.getElementById('btnNext2');
        if (isSaving || btn.disabled) return;
        isSaving = true;
        cancelPendingSearch();
        btn.disabled = true;
        backBtn2.disabled = true;
        try {
          haptic('medium');
          state = await api('/api/miniapp/services', { method: 'PUT', body: JSON.stringify({ serviceIds: Array.from(selectedSvcIds) }) });
          isSaving = false;
          syncSelections();
          if (editReturnToConsole) {
            editReturnToConsole = false;
            toast('Услуги обновлены');
            renderConsole({ resetScroll: true, focusHeading: true });
          } else {
            wizardStep = 3;
            renderWizard({ resetScroll: true, focusHeading: true });
          }
        } catch (err) {
          isSaving = false;
          btn.disabled = selectedSvcIds.size === 0;
          backBtn2.disabled = false;
          toast(err.message);
        }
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
        ${renderWizardHeader(3, 'Расписание отчётов', '', editReturnToConsole)}
        <div class="card">
          ${ws.isDaily
            ? `<div class="badge badge-ok" style="align-self:flex-start;">Тариф «Горизонт» · отчёт каждый день</div>`
            : `
              <div class="field-label">День получения регулярного отчёта</div>
              <div class="day-grid" id="wDayGrid">
                ${DAYS_RU.map(d => `<button type="button" class="day-btn ${d.id === schedDay ? 'active' : ''}" data-day="${d.id}" aria-pressed="${d.id === schedDay}" aria-label="${d.full}">${d.short}</button>`).join('')}
              </div>
            `}
          <label class="field-label" for="wHourSel">Время доставки в Telegram</label>
          <select id="wHourSel">
            ${hours.map(h => `<option value="${h}" ${h === schedHour ? 'selected' : ''}>${String(h).padStart(2, '0')}:00</option>`).join('')}
          </select>
          <label class="field-label" for="wTzSel">Часовой пояс</label>
          <select id="wTzSel">
            ${tzOptions.map(t => `<option value="${esc(t.id)}" ${t.id === schedTz ? 'selected' : ''}>${esc(t.label)}</option>`).join('')}
          </select>
        </div>
        <div class="bottom-bar"><div class="bottom-inner">
          <button type="button" class="btn-back-circle" id="btnBack3" aria-label="Назад">${ICON_ARROW_LEFT}</button>
          <button type="button" class="primary btn-cta" id="btnFinish3">
            ${editReturnToConsole ? `Сохранить ${ICON_CHECK}` : `Запустить Пикси ${ICON_CHECK}`}
          </button>
        </div></div>
      `;

      const dg = document.getElementById('wDayGrid');
      if (dg) {
        dg.addEventListener('click', (e) => {
          if (isSaving) return;
          const btn = e.target.closest('button[data-day]');
          if (!btn) return;
          haptic('light');
          schedDay = Number(btn.dataset.day);
          dg.querySelectorAll('button[data-day]').forEach(b => {
            const active = Number(b.dataset.day) === schedDay;
            b.classList.toggle('active', active);
            b.setAttribute('aria-pressed', String(active));
          });
        });
      }
      document.getElementById('wHourSel').addEventListener('change', (e) => { schedHour = Number(e.target.value); });
      document.getElementById('wTzSel').addEventListener('change', (e) => { schedTz = e.target.value; });

      const backBtn3 = document.getElementById('btnBack3');
      backBtn3.addEventListener('click', () => {
        if (isSaving) return;
        haptic('light');
        if (editReturnToConsole) { editReturnToConsole = false; syncSelections(); renderConsole({ resetScroll: true, focusHeading: true }); }
        else { wizardStep = 2; renderWizard({ resetScroll: true, focusHeading: true }); }
      });

      document.getElementById('btnFinish3').addEventListener('click', async () => {
        const btn = document.getElementById('btnFinish3');
        if (isSaving || btn.disabled) return;
        isSaving = true;
        btn.disabled = true;
        backBtn3.disabled = true;
        try {
          haptic('medium');
          state = await api('/api/miniapp/schedule', {
            method: 'PUT',
            body: JSON.stringify({ reportDayOfWeek: schedDay, reportHour: schedHour, timezone: schedTz })
          });
          syncSelections();
          if (editReturnToConsole) {
            isSaving = false;
            editReturnToConsole = false;
            toast('Расписание обновлено');
            renderConsole({ resetScroll: true, focusHeading: true });
            return;
          }
          const completed = await api('/api/miniapp/onboarding/complete', { method: 'POST' });
          isSaving = false;
          lastCabinetAccess = completed.cabinetAccess || null;
          state = completed;
          syncSelections();
          renderDoneScreen({ resetScroll: true, focusHeading: true });
        } catch (err) {
          isSaving = false;
          btn.disabled = false;
          backBtn3.disabled = false;
          toast(err.message);
        }
      });
    }

    finishTransition(transitionOpts);
  }

  function renderDoneScreen(transitionOpts = {}) {
    cancelPendingSearch();
    const access = lastCabinetAccess;
    const mobile = isMobileClient();
    const displayHost = formatCabinetDisplayHost(access && access.cabinetUrl);
    const hasCode = !!(access && access.formattedCode);
    isConsoleChrome = false;
    syncTelegramChrome();
    syncBackButton(null);
    setShellMode('is-done');

    const pcTitle = mobile ? 'Вход на ПК' : 'Вход в другом браузере';
    const pcHint = mobile
      ? 'Введите в браузере на компьютере:'
      : 'Если авто-вход не сработал, откройте:';

    app.innerHTML = `
      <div class="done-screen">
        <div class="done-main">
          <div class="done-hero">
            <div class="done-mascot-wrap">
              <img class="done-mascot" id="doneMascotImg" src="${esc(urlOf('/assets/pixie/pixie_done.png?v=4.1.0'))}" alt="Пикси" width="152" height="152" fetchpriority="high" decoding="async">
            </div>
            <h1 class="done-title" tabindex="-1">Пикси настроен!</h1>
          </div>
          <button type="button" class="primary btn-cta-done" id="btnDoneCabinet">Личный кабинет</button>
        </div>

        <section class="card done-pc-card" aria-label="${esc(pcTitle)}">
          <h2 class="done-pc-title">${esc(pcTitle)}</h2>
          <p class="done-pc-hint">${esc(pcHint)}</p>
          <span class="done-pc-domain">${esc(displayHost)}</span>
          <div class="done-code-block">
            <span class="done-code-label">Одноразовый код (10 мин)</span>
            ${hasCode
              ? `<span class="done-code-digits num">${esc(access.formattedCode)}</span>`
              : '<span class="done-code-fallback">Получите новый код в боте Пикси</span>'}
          </div>
        </section>
      </div>
    `;

    const doneImg = document.getElementById('doneMascotImg');
    if (doneImg) {
      doneImg.addEventListener('error', () => {
        if (doneImg.dataset.fb) return;
        doneImg.dataset.fb = '1';
        doneImg.src = urlOf('/assets/pixie/pixie_welcome.png?v=4.1.0');
      });
    }

    const cabBtn = document.getElementById('btnDoneCabinet');
    if (cabBtn) {
      cabBtn.addEventListener('click', () => {
        haptic('medium');
        if (mobile) {
          renderCabinetStubScreen({ resetScroll: true, focusHeading: true });
        } else {
          openCabinetMagicLink(cabBtn);
        }
      });
    }

    finishTransition(transitionOpts);
  }

  // === TEMPORARY MOBILE CABINET STUB (delete when PixieApp Mini App ships) ===
  function renderCabinetStubScreen(transitionOpts = {}) {
    cancelPendingSearch();
    isConsoleChrome = false;
    syncTelegramChrome();
    setShellMode('is-stub');

    const returnToDone = () => {
      haptic('light');
      renderDoneScreen({ resetScroll: true, focusHeading: true });
    };
    syncBackButton(returnToDone);

    app.innerHTML = `
      <div class="stub-screen">
        <div class="stub-topbar">
          <button type="button" class="btn-back-circle" id="btnStubBack" aria-label="Назад">${ICON_ARROW_LEFT}</button>
        </div>
        <div class="card stub-body">
          <div class="stub-icon-wrap" aria-hidden="true">
            <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/></svg>
          </div>
          <h1 class="stub-title" tabindex="-1">Личный кабинет</h1>
          <p class="stub-desc">Мобильная версия кабинета в Telegram скоро появится здесь.</p>
        </div>
      </div>
    `;

    const backBtn = document.getElementById('btnStubBack');
    if (backBtn) backBtn.addEventListener('click', returnToDone);

    finishTransition(transitionOpts);
  }
  // === END TEMPORARY MOBILE CABINET STUB ===

  function renderConsole(transitionOpts = {}) {
    cancelPendingSearch();
    const ws = state.workspace;
    isConsoleChrome = true;
    syncTelegramChrome();
    syncBackButton(null);
    setShellMode('');

    let body = '';
    if (activeTab === 'home') {
      const access = lastCabinetAccess;
      const pdfBlock = ws.hasLatestReport
        ? '<button type="button" class="full" id="btnDownloadPdf">Скачать последний PDF-отчёт</button>'
        : (ws.firstReportStatus === 'QUEUED' || ws.firstReportStatus === 'GENERATING'
            ? '<div class="muted" style="font-size:12.5px;">Первый PDF-отчёт сейчас формируется и придёт в чат бота.</div><button type="button" class="full" id="btnRefreshState">Обновить статус отчёта</button>'
            : '');
      body = `
        ${renderBrandBanner(ws, `Тариф «${ws.tariffName}» · ${selectedCompIds.size}/${ws.competitorsLimit} конк. · ${selectedSvcIds.size}/${ws.servicesLimit} усл.`)}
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
        ${renderBrandBanner(ws, 'Настройка мониторинга')}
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
      body = renderBrandBanner(ws, `Текущий тариф: «${ws.tariffName}»`) + (state.plans || []).map(p => {
        const cur = p.code === ws.tariffCode;
        return `<div class="card tariff-card ${cur ? 'current' : ''}">
          <div class="header">
            <img src="${esc(urlOf(p.mascot))}" alt="${esc(p.nameRu)}" width="44" height="44" loading="lazy">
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
      body = renderBrandBanner(ws, 'Частые вопросы') + `<div class="card"><div class="card-title">Ответы</div>${(state.faq || []).map(f => `
        <details class="faq-item"><summary>${esc(f.q)}</summary><p>${esc(f.a)}</p></details>
      `).join('')}</div>`;
    }

    app.innerHTML = `${body}
      <div class="bottom-bar dock-mode"><nav class="bottom-dock" aria-label="Разделы">
        <button type="button" class="tab-btn ${activeTab === 'home' ? 'active' : ''}" data-tab="home">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/></svg>
          <span>Главная</span>
        </button>
        <button type="button" class="tab-btn ${activeTab === 'setup' ? 'active' : ''}" data-tab="setup">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.604.852.997 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>
          <span>Настройка</span>
        </button>
        <button type="button" class="tab-btn ${activeTab === 'tariffs' ? 'active' : ''}" data-tab="tariffs">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="2" y="5" width="20" height="14" rx="2"/><line x1="2" y1="10" x2="22" y2="10"/></svg>
          <span>Тарифы</span>
        </button>
        <button type="button" class="tab-btn ${activeTab === 'faq' ? 'active' : ''}" data-tab="faq">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="10"/><path d="M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3"/><line x1="12" y1="17" x2="12.01" y2="17"/></svg>
          <span>FAQ</span>
        </button>
      </nav></div>
    `;

    app.querySelectorAll('[data-tab]').forEach(b => b.addEventListener('click', () => {
      haptic('light');
      activeTab = b.dataset.tab;
      renderConsole({ resetScroll: true });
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
        syncSelections();
        wizardStep = 0;
        editReturnToConsole = false;
        renderWizard({ resetScroll: true, focusHeading: true });
      } catch (e) { rBtn.disabled = false; toast(e.message); }
    });

    const ecBtn = document.getElementById('btnEditComps');
    if (ecBtn) ecBtn.addEventListener('click', () => { editReturnToConsole = true; wizardStep = 1; renderWizard({ resetScroll: true, focusHeading: true }); });
    const esBtn = document.getElementById('btnEditSvcs');
    if (esBtn) esBtn.addEventListener('click', () => { editReturnToConsole = true; wizardStep = 2; renderWizard({ resetScroll: true, focusHeading: true }); });
    const edBtn = document.getElementById('btnEditSched');
    if (edBtn) edBtn.addEventListener('click', () => { editReturnToConsole = true; wizardStep = 3; renderWizard({ resetScroll: true, focusHeading: true }); });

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

    finishTransition(transitionOpts);
  }

  function openExternal(url) {
    if (tg && tg.openLink) tg.openLink(url);
    else window.open(url, '_blank', 'noopener');
  }

  function hasNativeTelegramOpenLink() {
    const p = tg && tg.platform ? String(tg.platform).toLowerCase() : '';
    return !!(tg && typeof tg.openLink === 'function' && (
      p === 'tdesktop' || p === 'macos' || p === 'unigram' ||
      p === 'ios' || p === 'android' || p === 'android_x'
    ));
  }

  async function openCabinetMagicLink(btn) {
    if (isOpeningCabinet || (btn && btn.disabled)) return;
    isOpeningCabinet = true;
    const origText = btn ? btn.textContent : '';
    if (btn) {
      btn.disabled = true;
      btn.textContent = 'Открываем…';
    }
    const useNative = hasNativeTelegramOpenLink();
    const pendingWin = !useNative ? window.open('', '_blank') : null;
    if (pendingWin) {
      try { pendingWin.opener = null; } catch (_) {}
    }
    try {
      const r = await api('/api/miniapp/magic-link', { method: 'POST' });
      const targetUrl = r && typeof r.url === 'string' ? r.url : '';
      if (!/^https?:\/\//i.test(targetUrl)) {
        throw new Error('Некорректная ссылка для входа');
      }
      if (pendingWin && !pendingWin.closed) {
        pendingWin.location.href = targetUrl;
      } else if (useNative) {
        tg.openLink(targetUrl);
      } else {
        openExternal(targetUrl);
      }
    } catch (e) {
      if (pendingWin && !pendingWin.closed) {
        try { pendingWin.close(); } catch (_) {}
      }
      toast((e && e.message) ? e.message : 'Не удалось открыть кабинет');
    } finally {
      isOpeningCabinet = false;
      if (btn) {
        btn.disabled = false;
        btn.textContent = origText;
      }
    }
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
      wizardStep = 0;
      render();
    } catch (e) {
      app.innerHTML = `<div class="card"><strong>Ошибка подключения</strong><div class="muted">${esc(e.message)}</div></div>`;
    }
  }
  void boot();
})();
