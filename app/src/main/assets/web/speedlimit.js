/*
 * Sebességkorlát-tábla az OpenStreetMap adataiból (Overpass API, nem kell kulcs).
 *
 * - A környék (≈500 m) útjait geometriával együtt letölti, és csak akkor kér újat,
 *   ha az autó 300 m-nél messzebb jutott a legutóbbi lekérés közepétől.
 * - Minden GPS-jelnél helyben megkeresi a legközelebbi, a haladási irányhoz illő útszakaszt.
 * - Ha az útnak nincs maxspeed címkéje, a magyar alapértékekből becsül (pl. autópálya 130),
 *   ezt szaggatott keret jelzi. Ha nem lehet tudni, a tábla eltűnik.
 * - Túllépésnél a sebesség és a tábla pirosra vált, és egy rövid hangjelzés szól
 *   (a táblára koppintva némítható).
 */
(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);

  const FETCH_RADIUS = 500;      // m
  const REFETCH_DIST = 300;      // m
  const MATCH_MAX_DIST = 35;     // m – ennél messzebbi úthoz nem kötjük az autót
  const RETRY_MS = 30_000;      // hiba után ennyit várunk (sorozatos hibánál egyre többet, max. 5 perc)
  // Nyilvános Overpass-szerverek; ha az egyik túlterhelt, a következőt próbáljuk.
  const ENDPOINTS = [
    'https://overpass-api.de/api/interpreter',
    'https://overpass.private.coffee/api/interpreter',
    'https://overpass.kumi.systems/api/interpreter',
    'https://maps.mail.ru/osm/tools/overpass/api/interpreter',
  ];
  const ROADS = 'motorway|motorway_link|trunk|trunk_link|primary|primary_link|secondary|secondary_link|' +
    'tertiary|tertiary_link|unclassified|residential|living_street|service|road';

  // Magyar alapértékek (KRESZ) a címke nélküli utakhoz, illetve a "HU:..." értékekhez.
  const ZONE = { 'HU:urban': 50, 'HU:rural': 90, 'HU:trunk': 110, 'HU:motorway': 130, 'HU:living_street': 20 };
  const IMPLICIT = { motorway: 130, trunk: 110, living_street: 20, residential: 50 };

  let ways = [];                 // [{ id, tags, pts: [[x,y]...] }] – helyi méter-koordinátákban
  let origin = null;             // { lat, lon } – a vetítés és a lekérés középpontja
  let fetching = false, lastFail = 0, failCount = 0, epIndex = 0;
  let current = null;            // { wayId, limit, implicit, name }
  let candidate = null, candidateHits = 0;
  let overSince = 0, lastBeep = 0;
  const sound = { on: localStorage.getItem('speedLimitSound') !== '0' };

  // --- Vetítés: kis területen elég az egyenközű közelítés ---------------------------
  const R = 6371000, rad = Math.PI / 180;
  function toXY(lat, lon) {
    return [(lon - origin.lon) * rad * R * Math.cos(origin.lat * rad), (lat - origin.lat) * rad * R];
  }
  function dist(a, b) { return Math.hypot(a[0] - b[0], a[1] - b[1]); }

  // --- Letöltés -----------------------------------------------------------------------
  async function fetchArea(lat, lon) {
    fetching = true;
    const q = `[out:json][timeout:20];way(around:${FETCH_RADIUS},${lat.toFixed(6)},${lon.toFixed(6)})` +
      `[highway~"^(${ROADS})$"];out tags geom;`;
    for (let k = 0; k < ENDPOINTS.length; k++) {
      const ep = ENDPOINTS[(epIndex + k) % ENDPOINTS.length];
      try {
        const ctl = new AbortController();
        const timer = setTimeout(() => ctl.abort(), 20_000);
        const res = await fetch(ep, { signal: ctl.signal, method: 'POST', body: 'data=' + encodeURIComponent(q),
          headers: { 'Content-Type': 'application/x-www-form-urlencoded' } });
        clearTimeout(timer);
        if (!res.ok) throw new Error('HTTP ' + res.status);
        const data = await res.json();          // hibás szerver HTML-t ad: ez is kivételt dob
        if (data.remark && !data.elements?.length) throw new Error(data.remark);
        origin = { lat, lon };
        ways = (data.elements || []).filter((e) => e.geometry && e.geometry.length > 1).map((e) => ({
          id: e.id, tags: e.tags || {}, pts: e.geometry.map((g) => toXY(g.lat, g.lon)),
        }));
        fetching = false;
        failCount = 0;
        epIndex = (epIndex + k) % ENDPOINTS.length;   // legközelebb a bevált szerverrel kezdünk
        return;
      } catch (err) {
        console.warn('Overpass hiba', ep, err);
      }
    }
    fetching = false;
    failCount++;
    lastFail = Date.now();
  }

  // --- Korlát értelmezése --------------------------------------------------------------
  function parseSpeed(v) {
    if (!v) return null;
    v = String(v).trim();
    if (ZONE[v]) return ZONE[v];
    if (v === 'none') return null;
    if (v === 'walk') return 10;
    const m = v.match(/^(\d+)\s*(mph)?/);
    if (!m) return null;
    return m[2] ? Math.round(+m[1] * 1.609) : +m[1];
  }

  /** forward: az út rajzolási irányában haladunk-e (a maxspeed:forward/backward miatt). */
  function limitOf(tags, forward) {
    const dir = forward ? tags['maxspeed:forward'] : tags['maxspeed:backward'];
    const explicit = parseSpeed(dir) ?? parseSpeed(tags.maxspeed) ?? parseSpeed(tags['zone:maxspeed']) ??
      parseSpeed(tags['maxspeed:type']);
    if (explicit) return { limit: explicit, implicit: false };
    const imp = IMPLICIT[tags.highway];
    return imp ? { limit: imp, implicit: true } : null;
  }

  // --- Útillesztés ---------------------------------------------------------------------
  function angleDiff(a, b) { const d = Math.abs(((a - b) % 360 + 360) % 360); return d > 180 ? 360 - d : d; }

  function match(lat, lon, bearing, speed) {
    const p = toXY(lat, lon);
    const useHeading = bearing != null && speed > 8;
    let best = null;
    for (const w of ways) {
      const oneway = w.tags.oneway === 'yes' || w.tags.highway === 'motorway' || w.tags.junction === 'roundabout';
      for (let i = 1; i < w.pts.length; i++) {
        const a = w.pts[i - 1], b = w.pts[i];
        const dx = b[0] - a[0], dy = b[1] - a[1];
        const len2 = dx * dx + dy * dy;
        if (!len2) continue;
        const t = Math.max(0, Math.min(1, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / len2));
        const d = dist(p, [a[0] + t * dx, a[1] + t * dy]);
        if (d > MATCH_MAX_DIST) continue;
        const segBearing = (Math.atan2(dx, dy) / rad + 360) % 360;
        let forward = true, penalty = 0;
        if (useHeading) {
          const diff = angleDiff(bearing, segBearing);
          forward = diff <= 90;
          const off = forward ? diff : 180 - diff;          // eltérés az út tengelyétől
          penalty = off > 40 ? 40 : off * 0.4;
          if (oneway && !forward) penalty += 60;            // egyirányú, szemből
        }
        const score = d + penalty;
        if (!best || score < best.score) best = { score, way: w, forward };
      }
    }
    return best;
  }

  // --- Megjelenítés --------------------------------------------------------------------
  const sign = $('limit-sign'), num = $('limit-num'), road = $('limit-road'), speedEl = $('speed');

  function show(info) {
    current = info;
    sign.hidden = !info;
    road.textContent = info?.name || '';
    if (info) {
      num.textContent = info.limit;
      sign.classList.toggle('implicit', info.implicit);
      sign.classList.toggle('muted', !sound.on);
    }
    if (window.HeadUnit) hu.call('setSpeedLimit', info ? info.limit : 0, info?.name || '');
  }

  function beep() {
    try {
      const ctx = beep.ctx || (beep.ctx = new (window.AudioContext || window.webkitAudioContext)());
      if (ctx.state === 'suspended') ctx.resume();
      [0, 0.18].forEach((t0) => {
        const o = ctx.createOscillator(), g = ctx.createGain();
        o.type = 'sine'; o.frequency.value = 1320;
        g.gain.setValueAtTime(0.0001, ctx.currentTime + t0);
        g.gain.exponentialRampToValueAtTime(0.35, ctx.currentTime + t0 + 0.02);
        g.gain.exponentialRampToValueAtTime(0.0001, ctx.currentTime + t0 + 0.14);
        o.connect(g).connect(ctx.destination);
        o.start(ctx.currentTime + t0); o.stop(ctx.currentTime + t0 + 0.16);
      });
    } catch (e) { /* hang nélkül is működik */ }
  }

  function checkOver(speed) {
    const lim = current?.limit;
    // Tűrés: a GPS-sebesség pontos, de pár km/h-ért ne sípoljon (≈ +5%, legalább 3 km/h).
    const over = lim && speed > lim + Math.max(3, lim * 0.05);
    const now = Date.now();
    if (!over) { overSince = 0; sign.classList.remove('over'); speedEl.classList.remove('over'); return; }
    if (!overSince) overSince = now;
    if (now - overSince < 2000) return;                    // rövid kiugrásra ne jelezzen
    sign.classList.add('over'); speedEl.classList.add('over');
    if (sound.on && now - lastBeep > 30_000) { lastBeep = now; beep(); }
  }

  sign.addEventListener('click', () => {
    sound.on = !sound.on;
    localStorage.setItem('speedLimitSound', sound.on ? '1' : '0');
    sign.classList.toggle('muted', !sound.on);
    window.dispatchEvent(new CustomEvent('hu-toast', {
      detail: sound.on ? 'Sebességtúllépés-hang bekapcsolva' : 'Sebességtúllépés-hang némítva' }));
  });

  // --- Fő ciklus ---------------------------------------------------------------------
  hu.on('location', (loc) => {
    if (!loc || loc.lat == null) return;
    if (loc.provider !== 'gps' && loc.accuracy > 50) return;   // hálózati helyzet túl pontatlan
    const speed = loc.hasSpeed ? loc.speedKmh : 0;

    const needFetch = !origin || dist(toXY(loc.lat, loc.lon), [0, 0]) > REFETCH_DIST;
    if (needFetch && !fetching && Date.now() - lastFail > Math.min(RETRY_MS * failCount, 300_000)) fetchArea(loc.lat, loc.lon);
    if (!origin) return;

    const m = match(loc.lat, loc.lon, loc.bearing, speed);
    const lim = m && limitOf(m.way.tags, m.forward);
    const next = lim ? { wayId: m.way.id, ...lim, name: m.way.tags.name || m.way.tags.ref || '' } : null;

    // Kereszteződésben ne ugráljon: új úthoz (vagy semmihez) csak 2 egymás utáni egyezés után váltunk.
    const key = next ? next.wayId + ':' + next.limit : 'none';
    const curKey = current ? current.wayId + ':' + current.limit : 'none';
    if (key === curKey) { candidate = null; candidateHits = 0; }
    else if (candidate === key) { if (++candidateHits >= 2) { show(next); candidate = null; } }
    else { candidate = key; candidateHits = 1; }

    checkOver(speed);
  });
})();
