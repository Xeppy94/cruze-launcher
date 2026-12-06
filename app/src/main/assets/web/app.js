/* Főképernyő logika. A natív funkciókat a `hu` objektum adja (bridge.js). */
(function () {
  'use strict';

  const $ = (id) => document.getElementById(id);
  const PKG = {
    ytMusic: 'com.google.android.apps.youtube.music',
    youtube: 'com.google.android.youtube',
  };
  // Ennél gyorsabban már "mozgó autó": a YouTube nem indul.
  const PARK_SPEED_KMH = 3;

  const state = { speed: 0, loc: null, media: null, sun: null };

  if (!hu.isNative) $('sim-badge').hidden = false;

  // --- Kis segédek -------------------------------------------------------------
  let toastTimer;
  function toast(msg) {
    const t = $('toast');
    t.textContent = msg;
    t.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { t.hidden = true; }, 2600);
  }
  window.addEventListener('hu-sim', (e) => toast(e.detail));
  window.addEventListener('hu-toast', (e) => toast(e.detail));

  const store = {
    get: (k, d) => { try { return JSON.parse(localStorage.getItem(k)) ?? d; } catch { return d; } },
    set: (k, v) => localStorage.setItem(k, JSON.stringify(v)),
  };

  function onLongPress(el, ms, fn) {
    let t;
    el.addEventListener('pointerdown', () => { t = setTimeout(fn, ms); });
    ['pointerup', 'pointerleave', 'pointercancel'].forEach((ev) => el.addEventListener(ev, () => clearTimeout(t)));
  }

  // --- Téma: nappal világos, este sötét ------------------------------------------
  // Mód: 'auto' (napkelte/napnyugta szerint), 'light', 'dark'. Az órára koppintva váltható.
  const THEME_NAMES = { auto: 'Automatikus téma', light: 'Világos téma', dark: 'Sötét téma' };
  function isDaytime(now = new Date()) {
    if (state.sun) return now >= state.sun.rise && now < state.sun.set;
    const h = now.getHours();
    return h >= 7 && h < 17;
  }
  function applyTheme() {
    const mode = store.get('theme', 'auto');
    const light = mode === 'light' || (mode === 'auto' && isDaytime());
    if (document.body.classList.contains('light') !== light) {
      document.body.classList.toggle('light', light);
      map.reloadTiles();
    }
  }
  $('time').addEventListener('click', () => {
    const order = ['auto', 'light', 'dark'];
    const next = order[(order.indexOf(store.get('theme', 'auto')) + 1) % order.length];
    store.set('theme', next);
    applyTheme();
    toast(THEME_NAMES[next]);
  });

  // --- Óra ---------------------------------------------------------------------
  function tickClock() {
    const d = new Date();
    $('time').textContent = d.toLocaleTimeString('hu-HU', { hour: '2-digit', minute: '2-digit' });
  }

  // --- Térkép (OpenStreetMap) -----------------------------------
  const map = (function () {
    const TILE = 256, Z = 16;
    const el = $('map'), layer = $('tiles'), marker = $('car-marker');
    const tiles = new Map();
    let base = null;          // a csemperéteg origója (számpontosság miatt)
    let view = null;          // a nézet középpontja világ-pixelben
    let follow = true;
    let car = null, bearing = 0;

    function project(lat, lon) {
      const n = TILE * 2 ** Z;
      const s = Math.sin((lat * Math.PI) / 180);
      return { x: ((lon + 180) / 360) * n, y: (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * n };
    }
    // OpenStreetMap-csempék (nem kell kulcs). A sötét/világos megjelenést CSS-szűrő adja.
    function url(x, y) {
      const n = 2 ** Z;
      const wx = ((x % n) + n) % n;
      return `https://tile.openstreetmap.org/${Z}/${wx}/${y}.png`;
    }
    // Az autó a nézet 50%/42%-ánál legyen, mint a Teslán (előre többet lát).
    const anchor = () => ({ x: el.clientWidth * 0.5, y: el.clientHeight * 0.42 });

    function render(animate) {
      if (!view) return;
      const W = el.clientWidth, H = el.clientHeight, a = anchor();
      const left = view.x - a.x, top = view.y - a.y;
      if (!base) base = { x: Math.floor(left / TILE) * TILE, y: Math.floor(top / TILE) * TILE };

      const need = new Set();
      const tx0 = Math.floor(left / TILE) - 1, tx1 = Math.floor((left + W) / TILE) + 1;
      const ty0 = Math.floor(top / TILE) - 1, ty1 = Math.floor((top + H) / TILE) + 1;
      for (let ty = ty0; ty <= ty1; ty++) {
        for (let tx = tx0; tx <= tx1; tx++) {
          const key = tx + ':' + ty;
          need.add(key);
          if (!tiles.has(key)) {
            const img = new Image();
            img.decoding = 'async';
            img.style.left = tx * TILE - base.x + 'px';
            img.style.top = ty * TILE - base.y + 'px';
            img.src = url(tx, ty);
            layer.appendChild(img);
            tiles.set(key, img);
          }
        }
      }
      for (const [key, img] of tiles) if (!need.has(key)) { img.remove(); tiles.delete(key); }

      const dur = animate ? '1s' : '0s';
      layer.style.transitionDuration = dur;
      layer.style.transform = `translate3d(${-(left - base.x)}px, ${-(top - base.y)}px, 0)`;

      if (car) {
        const p = project(car.lat, car.lon);
        marker.style.transitionDuration = dur;
        marker.style.transform = `translate3d(${p.x - left - 23}px, ${p.y - top - 23}px, 0) rotate(${bearing}deg)`;
      }
    }

    function setCar(lat, lon, b) {
      car = { lat, lon };
      if (b != null) bearing = b;
      if (follow || !view) view = project(lat, lon);
      render(true);
    }

    function reloadTiles() {
      for (const img of tiles.values()) img.remove();
      tiles.clear();
      render(false);
    }

    function recenter() {
      follow = true;
      $('recenter').classList.remove('off');
      if (car) { view = project(car.lat, car.lon); render(true); }
    }

    // Húzással mozgatható; a célkereszt gomb visszaállítja a követést.
    let drag = null;
    el.addEventListener('pointerdown', (e) => { drag = { x: e.clientX, y: e.clientY }; el.setPointerCapture(e.pointerId); });
    el.addEventListener('pointermove', (e) => {
      if (!drag || !view) return;
      const dx = e.clientX - drag.x, dy = e.clientY - drag.y;
      if (follow && Math.abs(dx) + Math.abs(dy) < 6) return;
      follow = false;
      $('recenter').classList.add('off');
      view = { x: view.x - dx, y: view.y - dy };
      drag = { x: e.clientX, y: e.clientY };
      render(false);
    });
    ['pointerup', 'pointercancel'].forEach((ev) => el.addEventListener(ev, () => { drag = null; }));
    $('recenter').addEventListener('click', recenter);
    window.addEventListener('resize', () => { base = null; reloadTiles(); });

    return { setCar, reloadTiles };
  })();

  // --- Sebesség, sávanimáció ------------------------------------------------------
  const DIRS = ['É', 'ÉK', 'K', 'DK', 'D', 'DNy', 'Ny', 'ÉNy'];
  const lanes = [$('lane-l'), $('lane-r')];
  let maxSpeed = 0;

  hu.on('location', (loc) => {
    if (!loc || loc.lat == null) return;
    state.loc = loc;
    state.speed = loc.hasSpeed ? loc.speedKmh : 0;
    const v = Math.round(state.speed);

    $('speed').textContent = v;
    if (v > maxSpeed) { maxSpeed = v; $('max-speed').textContent = v; }
    $('heading').textContent = (loc.bearing != null && state.speed > 3) ? DIRS[Math.round(loc.bearing / 45) % 8] : '—';
    $('gps-text').textContent = loc.provider === 'gps' ? 'GPS' : 'Hálózat';
    $('gps-status').classList.toggle('ok', loc.provider === 'gps');

    // A szaggatott sávok a sebességgel arányosan "jönnek szembe".
    const moving = state.speed > 1;
    lanes.forEach((l) => {
      l.classList.toggle('moving', moving);
      if (moving) l.style.animationDuration = Math.max(0.08, 60 / (state.speed * 4)) + 's';
    });

    document.querySelector('[data-action="youtube"]').classList.toggle('locked', state.speed > PARK_SPEED_KMH);
    map.setCar(loc.lat, loc.lon, state.speed > 3 ? loc.bearing : null);
    maybeUpdateWeather();
  });

  // --- Időjárás + napkelte/napnyugta (Open-Meteo, nem kell API-kulcs) ----------------
  const WMO = {
    0: ['sun', 'Derült'], 1: ['partly', 'Többnyire derült'], 2: ['partly', 'Részben felhős'], 3: ['cloud', 'Borult'],
    45: ['fog', 'Köd'], 48: ['fog', 'Zúzmarás köd'],
    51: ['rain', 'Gyenge szitálás'], 53: ['rain', 'Szitálás'], 55: ['rain', 'Erős szitálás'],
    56: ['rain', 'Ónos szitálás'], 57: ['rain', 'Ónos szitálás'],
    61: ['rain', 'Gyenge eső'], 63: ['rain', 'Eső'], 65: ['rain', 'Erős eső'],
    66: ['rain', 'Ónos eső'], 67: ['rain', 'Ónos eső'],
    71: ['snow', 'Gyenge havazás'], 73: ['snow', 'Havazás'], 75: ['snow', 'Erős havazás'], 77: ['snow', 'Hószemcse'],
    80: ['rain', 'Zápor'], 81: ['rain', 'Zápor'], 82: ['storm', 'Heves zápor'],
    85: ['snow', 'Hózápor'], 86: ['snow', 'Erős hózápor'],
    95: ['storm', 'Zivatar'], 96: ['storm', 'Zivatar jégesővel'], 99: ['storm', 'Zivatar jégesővel'],
  };
  let lastWeather = { t: 0, lat: 0, lon: 0 };
  function maybeUpdateWeather() {
    const l = state.loc;
    if (!l) return;
    const age = Date.now() - lastWeather.t;
    const moved = Math.abs(l.lat - lastWeather.lat) + Math.abs(l.lon - lastWeather.lon) > 0.2;
    if (age < 15 * 60 * 1000 && !moved) return;
    lastWeather = { t: Date.now(), lat: l.lat, lon: l.lon };
    const url = `https://api.open-meteo.com/v1/forecast?latitude=${l.lat.toFixed(3)}&longitude=${l.lon.toFixed(3)}` +
                `&current=temperature_2m,weather_code&daily=sunrise,sunset&forecast_days=1&timezone=auto`;
    fetch(url)
      .then((r) => r.json())
      .then((j) => {
        const c = j.current;
        const [ic] = WMO[c.weather_code] || ['cloud'];
        $('w-icon').setAttribute('href', '#w-' + ic);
        $('w-temp').textContent = `${Math.round(c.temperature_2m)}°C`;
        if (j.daily && j.daily.sunrise) {
          // Az Open-Meteo helyi időt ad eltolás nélkül; a fejegység is helyi időben van.
          state.sun = { rise: new Date(j.daily.sunrise[0]), set: new Date(j.daily.sunset[0]) };
          applyTheme();
        }
      })
      .catch(() => { lastWeather.t = Date.now() - 14 * 60 * 1000; });
  }

  // --- Média ------------------------------------------------------------------
  const SOURCES = { [PKG.ytMusic]: 'YouTube Music', [PKG.youtube]: 'YouTube', 'com.spotify.music': 'Spotify' };
  function renderMedia(m) {
    state.media = m;
    const card = $('media');
    $('m-access').hidden = !(m && m.access === false);
    if (!m || !m.active) {
      card.classList.remove('playing');
      $('m-source').textContent = 'Média';
      $('m-title').textContent = 'Nincs lejátszás';
      $('m-artist').innerHTML = '&nbsp;';
      $('m-art').removeAttribute('src');
      $('m-bar').style.width = '0';
      return;
    }
    card.classList.toggle('playing', !!m.playing);
    $('m-source').textContent = SOURCES[m.pkg] || (store.get('radioPkg') === m.pkg && 'Rádió') || m.pkg;
    $('m-title').textContent = m.title || '—';
    $('m-artist').textContent = m.artist || m.album || ' ';
    if (m.art) { if ($('m-art').getAttribute('src') !== m.art) $('m-art').src = m.art; }
    else $('m-art').removeAttribute('src');
    renderProgress();
  }
  function renderProgress() {
    const m = state.media;
    $('m-bar').style.width = m && m.duration ? `${Math.min(100, (m.position / m.duration) * 100)}%` : '0';
  }
  hu.on('media', renderMedia);
  setInterval(() => {
    const m = state.media;
    if (m && m.playing) { m.position += 1000; renderProgress(); }
  }, 1000);
  setInterval(() => { const m = hu.json('getNowPlaying'); if (m) renderMedia(m); }, 10000);

  document.querySelectorAll('[data-media]').forEach((b) =>
    b.addEventListener('click', () => hu.call('media', b.dataset.media)));
  $('m-access').addEventListener('click', () => hu.call('openMediaAccessSettings'));

  // --- Hangerő -------------------------------------------------------------------
  document.querySelectorAll('[data-vol]').forEach((b) =>
    b.addEventListener('click', () => hu.call('volume', b.dataset.vol)));

  // --- Panelek -----------------------------------------------------------------
  let pickRadio = false;
  function openSheet(id) {
    closeSheets();
    $(id).hidden = false;
    const input = $(id).querySelector('input');
    if (input) setTimeout(() => input.focus(), 50);
  }
  function closeSheets() {
    document.querySelectorAll('.sheet').forEach((s) => { s.hidden = true; });
    document.activeElement?.blur?.();
    pickRadio = false;
  }
  const anySheetOpen = () => [...document.querySelectorAll('.sheet')].some((s) => !s.hidden);
  document.querySelectorAll('.sheet').forEach((s) => {
    s.addEventListener('click', (e) => { if (e.target === s || e.target.matches('[data-close]')) closeSheets(); });
  });
  hu.on('back', () => { if (anySheetOpen()) closeSheets(); });
  hu.on('home', closeSheets);

  // --- Navigáció ------------------------------------------------------------------
  function renderFavs() {
    const favs = store.get('navFavs', []);
    const box = $('nav-favs');
    box.innerHTML = '';
    favs.forEach((f, i) => {
      const b = document.createElement('button');
      b.className = 'fav';
      b.innerHTML = '<svg><use href="#i-pin"/></svg><span></span>';
      b.querySelector('span').textContent = f;
      b.addEventListener('click', () => startNav(f));
      onLongPress(b, 800, () => { favs.splice(i, 1); store.set('navFavs', favs); renderFavs(); toast('Kedvenc törölve'); });
      box.appendChild(b);
    });
  }
  // Navigáció Waze-zel; ha a Waze nincs telepítve, a Google Térkép a tartalék.
  function startNav(q) {
    q = (q || '').trim();
    if (!q) { toast('Írj be egy címet'); return; }
    if (hu.call('navigate', q, 'waze') === false) {
      if (hu.call('navigate', q, 'maps') === false) toast('Nincs navigációs app telepítve');
      else toast('A Waze nincs telepítve, Google Térképpel indult');
    }
    closeSheets();
  }
  $('nav-go').addEventListener('click', () => startNav($('nav-q').value));
  $('nav-q').addEventListener('keydown', (e) => { if (e.key === 'Enter') startNav(e.target.value); });
  $('nav-add-fav').addEventListener('click', () => {
    const q = $('nav-q').value.trim();
    if (!q) { toast('Előbb írj be egy címet'); return; }
    const favs = store.get('navFavs', []);
    if (!favs.includes(q)) { favs.push(q); store.set('navFavs', favs); }
    renderFavs();
    toast('Mentve');
  });

  // --- Zenekeresés -------------------------------------------------------------------
  function doSearch() {
    const q = $('search-q').value.trim();
    if (!q) { toast('Mit keressek?'); return; }
    hu.call('playFromSearch', q, '');
    closeSheets();
  }
  $('search-go').addEventListener('click', doSearch);
  $('search-q').addEventListener('keydown', (e) => { if (e.key === 'Enter') doSearch(); });

  // --- Alkalmazásfiók -------------------------------------------------------------------
  function renderApps() {
    const apps = hu.json('listApps') || [];
    const grid = $('app-grid');
    grid.innerHTML = '';
    apps.forEach((a) => {
      const b = document.createElement('button');
      b.className = 'app';
      const icon = hu.call('getAppIcon', a.pkg, 144);
      b.innerHTML = icon ? '<img alt="">' : '<div class="ph"></div>';
      if (icon) b.querySelector('img').src = icon;
      else b.querySelector('.ph').textContent = a.label.charAt(0).toUpperCase();
      const label = document.createElement('span');
      label.textContent = a.label;
      b.appendChild(label);
      b.addEventListener('click', () => {
        if (pickRadio) {
          store.set('radioPkg', a.pkg);
          toast(`Rádió gomb: ${a.label}`);
          closeSheets();
          return;
        }
        hu.call('launchApp', a.pkg);
        closeSheets();
      });
      grid.appendChild(b);
    });
  }
  $('open-settings').addEventListener('click', () => { hu.call('openSystemSettings'); closeSheets(); });

  // --- Frissítés -------------------------------------------------------------------
  function renderVersion() {
    const v = hu.json('getVersionInfo');
    $('version-text').textContent = v ? `Verzió: ${v.version} · felület ${String(v.webHash).slice(0, 7)}` : 'Verzió: –';
  }
  hu.on('update', (u) => {
    if (u.error) { toast('Frissítés: ' + u.error); return; }
    if (u.needsPermission) { toast('Engedélyezd a telepítést ennek az appnak, majd koppints újra'); return; }
    if (u.downloading) { toast('Frissítés letöltése…'); return; }
    $('update-chip').hidden = !u.available;
    if (u.available) $('update-chip').textContent = `Frissítés: ${u.version}`;
    else if (!u.silent) toast('A legfrissebb verzió fut');
    renderVersion();
  });
  $('update-chip').addEventListener('click', () => hu.call('installUpdate'));
  $('check-update').addEventListener('click', () => { toast('Frissítés keresése…'); hu.call('checkForUpdate'); });

  // --- Hangasszisztens ---------------------------------------------------------------
  const VOICE_LABEL = { listening: 'Figyelek…', thinking: 'Gondolkodom…', speaking: 'Cruze', error: 'Hiba' };
  const VOICE_ERR = {
    nokey: 'Előbb add meg a Claude API-kulcsot.',
    norecognizer: 'Ezen a készüléken nincs beszédfelismerő.',
  };
  let voiceHide = null;
  hu.on('voice', (v) => {
    const el = $('voice');
    clearTimeout(voiceHide);
    document.querySelector('.bb.mic').classList.toggle('on', v.state !== 'idle' && v.state !== 'error');
    if (v.state === 'idle') { voiceHide = setTimeout(() => { el.hidden = true; }, 1200); return; }
    el.hidden = false;
    el.dataset.state = v.state;
    $('v-state').textContent = VOICE_LABEL[v.state] || '';
    if (v.text !== undefined) $('v-text').textContent = v.text ? `„${v.text}”` : '';
    $('v-reply').textContent = v.reply || (v.state === 'error' ? (VOICE_ERR[v.error] || 'Nem sikerült. Próbáld újra.') : '');
    $('v-hint').hidden = !(v.state === 'listening' && !v.text);
    if (v.state === 'listening') $('v-reply').textContent = '';
    if (v.state === 'error') {
      if (v.error === 'nokey') setTimeout(openVoiceSettings, 1500);
      voiceHide = setTimeout(() => { el.hidden = true; }, 4000);
    }
  });
  $('voice').addEventListener('click', () => { hu.call('stopVoice'); $('voice').hidden = true; });

  function renderVoiceSettings() {
    const st = hu.json('getAssistantSettings') || {};
    $('v-key-status').textContent = st.hasApiKey ? '✓ Kulcs elmentve – a Claude is be van kapcsolva' : 'Nincs kulcs: alap mód (ingyenes)';
    $('v-home').value = st.home || '';
    $('v-work').value = st.work || '';
    $('v-key-status').classList.toggle('ok', !!st.hasApiKey);
    $('v-wake').checked = !!st.wakeWord;
    $('v-key').value = '';
  }
  function openVoiceSettings() { renderVoiceSettings(); openSheet('sheet-voice'); }
  $('open-voice-settings').addEventListener('click', openVoiceSettings);
  $('v-key-save').addEventListener('click', () => {
    const k = $('v-key').value.trim();
    if (!/^sk-ant-/.test(k)) { toast('Ez nem tűnik Claude API-kulcsnak (sk-ant-…)'); return; }
    hu.call('setApiKey', k); renderVoiceSettings(); toast('Kulcs elmentve');
  });
  $('v-key-clear').addEventListener('click', () => { hu.call('setApiKey', ''); renderVoiceSettings(); });
  $('v-places-save').addEventListener('click', () => {
    hu.call('setPlace', 'home', $('v-home').value); hu.call('setPlace', 'work', $('v-work').value);
    toast('Címek elmentve');
  });
  $('v-wake').addEventListener('change', (e) => hu.call('setWakeWord', e.target.checked));

  // --- Gombok -----------------------------------------------------------------------
  const actions = {
    nav() { renderFavs(); openSheet('sheet-nav'); },
    music() { if (!hu.call('launchApp', PKG.ytMusic)) toast('A YouTube Music nincs telepítve'); },
    youtube() {
      if (state.speed > PARK_SPEED_KMH) { toast('A YouTube csak álló autóban indítható'); return; }
      if (!hu.call('launchApp', PKG.youtube)) toast('A YouTube nincs telepítve');
    },
    search() { openSheet('sheet-search'); },
    voice() {
      if (!$('voice').hidden && $('voice').dataset.state !== 'error') { hu.call('stopVoice'); return; }
      hu.call('startVoice');
    },
    radio() {
      const pkg = store.get('radioPkg', null);
      if (pkg && hu.call('launchApp', pkg) !== false) return;
      // Még nem tudjuk, melyik a gyári rádió app: válassza ki a felhasználó.
      renderApps();
      openSheet('sheet-apps');
      pickRadio = true;
      toast('Válaszd ki a rádió appot');
    },
    apps() { renderApps(); renderVersion(); openSheet('sheet-apps'); },
  };
  document.querySelectorAll('[data-action]').forEach((t) => {
    t.addEventListener('click', () => actions[t.dataset.action]());
    // A Rádió gombon hosszan nyomva újra lehet választani az appot.
    if (t.dataset.action === 'radio') onLongPress(t, 800, () => store.set('radioPkg', null));
  });

  // --- Indulás -------------------------------------------------------------------------
  tickClock();
  setInterval(() => { tickClock(); applyTheme(); }, 1000);
  applyTheme();
  hu.on('resume', () => { tickClock(); const m = hu.json('getNowPlaying'); if (m) renderMedia(m); });
  const m0 = hu.json('getNowPlaying'); if (m0) renderMedia(m0);
  const l0 = hu.json('getLastLocation'); if (l0 && l0.lat != null) hu._emit('location', l0);
})();
