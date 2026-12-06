/*
 * JS-oldali híd a natív apphoz.
 *
 *  - A fejegységen a Kotlin oldal `window.HeadUnit` néven ad natív metódusokat
 *    (lásd HeadUnitBridge.kt), az eseményeket pedig `hu._emit(név, adat)` hívással küldi.
 *  - Sima böngészőben (Macen fejlesztéskor) nincs `window.HeadUnit`: ilyenkor egy
 *    szimulált változat fut kamu appokkal, zenével és sebességgel, hogy a felület
 *    autó nélkül is fejleszthető legyen.
 *
 * Használat a felületből:
 *    hu.call('launchApp', 'com.waze')
 *    hu.json('listApps')                    // JSON-t visszaadó metódusok
 *    hu.on('media', data => ...)            // natív események
 */
(function () {
  const listeners = {};
  const native = window.HeadUnit;

  const hu = {
    isNative: !!native,

    /** Natív metódus hívása; ha nincs ilyen, undefined. */
    call(method, ...args) {
      const impl = hu._impl;
      if (!impl || typeof impl[method] !== 'function') {
        console.warn('[hu] ismeretlen natív metódus:', method);
        return undefined;
      }
      try {
        return impl[method](...args);
      } catch (e) {
        console.error('[hu] hiba:', method, e);
        return undefined;
      }
    },

    /** JSON-szöveget visszaadó natív metódus hívása, objektumként. */
    json(method, ...args) {
      const raw = hu.call(method, ...args);
      try { return raw ? JSON.parse(raw) : null; } catch { return null; }
    },

    on(event, fn) {
      (listeners[event] ||= []).push(fn);
      return () => { listeners[event] = listeners[event].filter(f => f !== fn); };
    },

    /** A natív oldal hívja (MainActivity.emit). */
    _emit(event, data) {
      (listeners[event] || []).forEach(fn => {
        try { fn(data); } catch (e) { console.error('[hu] eseménykezelő hiba:', event, e); }
      });
    },

    _impl: native || null,
  };

  window.hu = hu;
  if (native) return;

  // ---------------------------------------------------------------------------
  // Böngészős szimuláció
  // ---------------------------------------------------------------------------
  const apps = [
    ['com.google.android.apps.maps', 'Térkép'],
    ['com.waze', 'Waze'],
    ['com.google.android.apps.youtube.music', 'YouTube Music'],
    ['com.google.android.youtube', 'YouTube'],
    ['com.spotify.music', 'Spotify'],
    ['com.android.chrome', 'Chrome'],
    ['com.android.settings', 'Beállítások'],
    ['com.ts.radio', 'Rádió'],
    ['com.ts.bt', 'Bluetooth telefon'],
    ['com.ts.music', 'Zene (USB)'],
    ['com.ts.video', 'Videó'],
    ['com.ts.carinfo', 'Autó info'],
    ['com.android.vending', 'Play Áruház'],
    ['com.anthropic.claude', 'Claude'],
  ].map(([pkg, label]) => ({ pkg, label }))
   .sort((a, b) => a.label.localeCompare(b.label, 'hu'));

  const tracks = [
    { title: 'Éjszakai út', artist: 'Demo előadó', album: 'Autópálya', duration: 214000, hue: 35 },
    { title: 'Balaton felé', artist: 'Szimulált zenekar', album: 'Nyár', duration: 187000, hue: 200 },
    { title: 'Esőben', artist: 'Teszt Trió', album: 'Ősz', duration: 243000, hue: 280 },
  ];
  let ti = 0, playing = true, pos = 42000, lastTick = Date.now();

  function art(hue) {
    const svg = `<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 100 100'>
      <defs><linearGradient id='g' x1='0' y1='0' x2='1' y2='1'>
      <stop offset='0' stop-color='hsl(${hue},70%,55%)'/><stop offset='1' stop-color='hsl(${hue + 60},60%,25%)'/>
      </linearGradient></defs><rect width='100' height='100' fill='url(#g)'/>
      <circle cx='50' cy='50' r='22' fill='none' stroke='rgba(255,255,255,.5)' stroke-width='3'/>
      <circle cx='50' cy='50' r='4' fill='rgba(255,255,255,.8)'/></svg>`;
    return 'data:image/svg+xml;utf8,' + encodeURIComponent(svg);
  }

  function nowPlaying() {
    const t = tracks[ti];
    return { access: true, active: true, pkg: 'com.google.android.apps.youtube.music',
             title: t.title, artist: t.artist, album: t.album, duration: t.duration,
             position: pos, playing, art: art(t.hue) };
  }

  function tick() {
    const now = Date.now();
    if (playing) pos += now - lastTick;
    lastTick = now;
    if (pos >= tracks[ti].duration) { ti = (ti + 1) % tracks.length; pos = 0; hu._emit('media', nowPlaying()); }
  }
  setInterval(tick, 500);

  // Sebesség: lassan változó "vezetés", időnként megállással; a helyzet ennek megfelelően halad.
  let t0 = Date.now(), lat = 47.5000, lon = 19.0500, lastLoc = null;
  function location() {
    const s = (Date.now() - t0) / 1000;
    const cycle = s % 90;
    const speed = cycle < 12 ? 0 : Math.max(0, 52 + 28 * Math.sin(s / 9) + 6 * Math.sin(s / 2.3));
    const bearing = (40 + 60 * Math.sin(s / 40) + 360) % 360;
    return { lat, lon, accuracy: 4, hasSpeed: true, speedKmh: speed, bearing, provider: 'gps', time: Date.now() };
  }
  function step() {
    const l = location();
    const d = l.speedKmh / 3.6; // méter / mp
    const b = (l.bearing * Math.PI) / 180;
    lat += (d * Math.cos(b)) / 111320;
    lon += (d * Math.sin(b)) / (111320 * Math.cos((lat * Math.PI) / 180));
    lastLoc = { ...l, lat, lon };
    return lastLoc;
  }
  setInterval(() => hu._emit('location', step()), 1000);

  hu._impl = {
    getDeviceInfo: () => JSON.stringify({ manufacturer: 'Böngésző', model: 'Szimuláció',
      android: '—', sdk: 0, build: 'demo', screen: `${innerWidth}x${innerHeight}`, appVersion: 'dev' }),
    log: (m) => console.log('[native log]', m),
    openSystemSettings: () => toastSim('Rendszerbeállítások megnyitása'),
    openAppSettings: () => toastSim('App-beállítások megnyitása'),
    listApps: () => JSON.stringify(apps),
    getAppIcon: () => '',
    isInstalled: (pkg) => apps.some(a => a.pkg === pkg),
    launchApp: (pkg) => { toastSim('Indítás: ' + (apps.find(a => a.pkg === pkg)?.label || pkg)); return true; },
    navigate: (q, app) => { toastSim(`Navigáció (${app || 'alapértelmezett'}): ${q}`); return true; },
    media: (action) => {
      tick();
      if (action === 'toggle') playing = !playing;
      if (action === 'play') playing = true;
      if (action === 'pause') playing = false;
      if (action === 'next') { ti = (ti + 1) % tracks.length; pos = 0; }
      if (action === 'prev') { if (pos > 3000) pos = 0; else { ti = (ti + tracks.length - 1) % tracks.length; pos = 0; } }
      setTimeout(() => hu._emit('media', nowPlaying()), 80);
    },
    getNowPlaying: () => { tick(); return JSON.stringify(nowPlaying()); },
    hasMediaAccess: () => true,
    openMediaAccessSettings: () => toastSim('Értesítés-hozzáférés beállítás'),
    playFromSearch: (q) => { toastSim('YouTube Music keresés: ' + q); return true; },
    getVersionInfo: () => JSON.stringify({ version: 'dev', nativeHash: 'dev', webHash: 'dev', updates: false, latest: null }),
    checkForUpdate: () => setTimeout(() => hu._emit('update', { available: false, version: 'dev', silent: false }), 400),
    installUpdate: () => toastSim('Frissítés telepítése'),
    getLastLocation: () => JSON.stringify(lastLoc || step()),
    // Hangasszisztens-szimuláció: a kulcs csak a memóriában "él"
    getAssistantSettings: () => JSON.stringify({ hasApiKey: !!simKey, wakeWord: simWake, recognizer: true, state: 'idle', home: simPlaces.home || '', work: simPlaces.work || '' }),
    setPlace: (n, a) => { simPlaces[n] = a; },
    setApiKey: (k) => { simKey = k; },
    setWakeWord: (on) => { simWake = on; },
    startVoice: () => {
      clearVoice();
      const ask = 'vigyél Balatonfüredre';
      hu._emit('voice', { state: 'listening', text: '' });
      ask.split(' ').forEach((_, i, w) =>
        voiceT.push(setTimeout(() => hu._emit('voice', { state: 'listening', text: w.slice(0, i + 1).join(' ') }), 700 + i * 450)));
      voiceT.push(setTimeout(() => hu._emit('voice', { state: 'thinking', text: ask }), 2400));
      voiceT.push(setTimeout(() => { toastSim('Navigáció (waze): Balatonfüred');
        hu._emit('voice', { state: 'speaking', text: ask, reply: 'Indítom a navigációt Balatonfüredre a Waze-zel.' }); }, 4000));
      voiceT.push(setTimeout(() => hu._emit('voice', { state: 'idle' }), 7500));
    },
    stopVoice: () => { clearVoice(); hu._emit('voice', { state: 'idle' }); },
    volume: (dir) => toastSim(dir === 'up' ? 'Hangosítás' : dir === 'down' ? 'Halkítás' : 'Némítás'),
  };

  let simKey = '', simWake = false, voiceT = [], simPlaces = {};
  function clearVoice() { voiceT.forEach(clearTimeout); voiceT = []; }

  function toastSim(msg) {
    console.log('[szimuláció]', msg);
    window.dispatchEvent(new CustomEvent('hu-sim', { detail: msg }));
  }

  setTimeout(() => hu._emit('media', nowPlaying()), 300);
})();
