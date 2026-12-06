# Cruze Launcher

Saját főképernyő (launcher) a Chevrolet Cruze utólagos Android-fejegységére
(TS10S / UIS7862, Android 12, 768×1024 álló kijelző).

A felépítés: egy natív Kotlin app, amiben egy teljes képernyős WebView fut. A felület
HTML/CSS/JS (`app/src/main/assets/web`), a natív funkciókat a `window.HeadUnit` JS-híd adja.

```
app/src/main/
├── AndroidManifest.xml            HOME launcher, engedélyek, értesítésfigyelő
├── java/hu/cruze/launcher/
│   ├── MainActivity.kt            WebView, eseményküldés a JS-nek (emit)
│   ├── HeadUnitBridge.kt          window.HeadUnit: appok, navigáció, média, helyzet
│   ├── MediaWatcher.kt            más appok MediaSession-je (YT Music, rádió)
│   ├── MediaListenerService.kt    üres értesítésfigyelő, a MediaSession-ökhöz kell
│   └── LocationWatcher.kt         GNSS-helyzet és -sebesség
└── assets/web/
    ├── index.html, style.css      a főképernyő
    ├── bridge.js                  hu.call / hu.json / hu.on + böngészős szimuláció
    └── app.js                     óra, időjárás, sebesség, média, csempék, panelek
```

## Ami már megvan

Tesla-szerű, lapos felület, nappal világos, este sötét téma (napkelte/napnyugta szerint;
az órára koppintva kézzel is váltható: automatikus → világos → sötét).

- Állapotsor: Chevrolet embléma, GPS, külső hőmérséklet (Open-Meteo), óra
- Autópanel: nagy GPS-sebesség, irány, max sebesség, felülnézeti autó a sávban
  (a szaggatott sávok a sebességgel arányosan mozognak)
- Élő térkép (OpenStreetMap-csempék), az autó helyével és irányával; húzható, a célkereszt visszaállítja a követést
- **Navigáció Waze-zel** (ha nincs telepítve, Google Térkép a tartalék), kedvenc célokkal
- Lebegő lejátszó: borító, cím, előadó, előző/lejátszás/következő (MediaSession, vagy médiagomb-esemény)
- Alsó sáv: appok, zene, zenekeresés (`MEDIA_PLAY_FROM_SEARCH` → YouTube Music), rádió, YouTube, hangerő
- YouTube csak álló autóban (3 km/h alatt) indítható
- Rádió gomb: első nyomásra kiválasztod a gyári rádió appot, hosszan nyomva újraválasztható
- Vissza/Home gomb bezárja a nyitott panelt

A térképcsempék az OpenStreetMap ingyenes szerveréről jönnek; ez személyes, kis forgalmú
használatra rendben van, a jelölést („© OpenStreetMap-közreműködők”) ne vedd le.

## Sebességkorlát-tábla

A műszerfal jobb felső sarkában az aktuális út megengedett sebessége, alatta az út neve (`speedlimit.js`).
- Forrás: OpenStreetMap, nyilvános Overpass-szerverek (nincs kulcs). Kb. 500 m-es környéket tölt le, és csak 300 m után kér újat; több szervert próbál sorban, hiba esetén egyre ritkábban.
- Illesztés: a legközelebbi útszakasz, a haladási irányt is figyelembe véve; kereszteződésben csak 2 egyező jel után vált.
- Ha az útnak nincs `maxspeed` címkéje: autópálya 130, autóút 110, lakó-pihenő 20, lakóút 50 (szaggatott keret = becsült). Egyébként nem mutat semmit.
- Túllépés (+5%, legalább +3 km/h, 2 mp-ig): a sebesség és a tábla pirosra vált, és dupla sípszó szól (legfeljebb 30 mp-enként). A táblára koppintva a hang némítható.
- Az asszisztens is tudja az aktuális korlátot és az út nevét („mennyivel mehetek itt?”).
- Az OSM-adat nem mindig pontos vagy friss: a kitett KRESZ-tábla az irányadó.

## Hangasszisztens

**Alap mód (ingyenes, kulcs nélkül):** a gyakori magyar parancsokat helyben ismeri fel (`LocalCommands.kt`, tesztek: `LocalCommandsTest.kt`):
„navigálj Győrbe”, „vigyél haza / munkába”, „játssz Metallicát”, „következő”, „szünet”, „halkíts (nagyon)”, „nyisd meg a rádiót”,
„milyen idő van?”, „hány óra van?”, „mennyivel mehetek?”, „mit tudsz?”, „mégse”. Az otthoni és a munkahelyi címet az Asszisztens panelen lehet megadni.
Ha van Claude API-kulcs, a fel nem ismert kérdések a Claude-hoz mennek; ha nincs, az asszisztens elmondja, mit ért.

### Claude (opcionális)

Mikrofon gomb az alsó sávon, a kormány hang-/keresőgombja, vagy (kísérleti, alapból kikapcsolva) a „Hé Cruze” ébresztőszó.
Folyamat: Android beszédfelismerő (hu-HU) → Claude (`claude-opus-5-5`, alacsony effort) eszközökkel → magyar felolvasás (TTS), a zene közben lehalkul.

- Eszközök: `navigate` (Waze, tartalék: Google Térkép), `play_music` (YouTube Music), `media_control`, `set_volume`, `open_app`, `get_weather` (Open-Meteo), plusz webkeresés friss infóhoz.
- Minden kérdéshez megkapja az időt, a sebességet, a helyzetet és a most szóló zenét. 3 perc csend után új beszélgetést kezd.
- **API-kulcs:** Appok → *Asszisztens* panel. A kulcs csak a fejegység SharedPreferences-ében van, a felület (JS) sem látja; **soha ne tedd a repóba vagy a GitHub-titkok közé** (a tároló és a kiadások nyilvánosak). Kulcs: console.anthropic.com → API Keys.
- A szerveroldali modell-tartalék (`server-side-fallback-2026-07-01`, `fallbacks: "default"`) be van kapcsolva: ha a fő modell elutasítana egy kérést, a szerver automatikusan másik modellel próbálja.
- Kell hozzá: mikrofon-engedély (első használatkor kéri), telepített beszédfelismerő (Google app) magyar nyelvvel és magyar TTS-hang.

## A felület fejlesztése a Macen (autó nélkül)

Böngészőben a `bridge.js` szimulált adatokat ad (zene, sebesség, appok):

```bash
python3 -m http.server 8765 --directory app/src/main/assets/web
```

Utána: http://localhost:8765. (A felderítő szkript: `./felderites.sh`, az ADB-t a `../platform-tools` mappában is megtalálja.) A böngészőben érdemes 768×1024-es méretet beállítani.

## Fordítás és frissítés (GitHub)

Az appot a GitHub fordítja le (`.github/workflows/build.yml`), Android Studio nem kell.
Minden `main`-re küldött változás után új kiadás (Release) készül három fájllal:
`cruze-launcher.apk`, `web.zip` (a felület) és `update.json`.

A fejegységen futó app indulás után és 6 óránként megnézi a legutóbbi kiadást:
- **csak a felület változott** → csendben letölti, és újratölti (menet közben a következő visszatéréskor);
- **a natív rész is változott** → az állapotsorban megjelenik a „Frissítés” gomb, egy koppintás, és az Android telepíti.
  Első alkalommal engedélyezni kell az „ismeretlen forrásból telepítést” ennek az appnak.

Szükséges GitHub-titkok (Settings → Secrets and variables → Actions):

| Titok | Mi ez |
|---|---|
| `KEYSTORE_B64` | az aláíró kulcs (`release.p12`) base64-ben |
| `KEYSTORE_PASSWORD` | a kulcs jelszava |
| `UPDATE_TOKEN` | csak privát tárolónál: csak olvasási jogú token a kiadások letöltéséhez |

**Az aláíró kulcsot őrizd meg** (a Macen: `~/.cruze-launcher/`). Ha elveszik, az app csak
eltávolítás után telepíthető újra, mert az Android csak azonos kulccsal aláírt frissítést fogad el.

### Első telepítés a fejegységre (egyszer, ADB-vel)

A legutóbbi kiadásból töltsd le a `cruze-launcher.apk`-t, majd:

```bash
adb install -r cruze-launcher.apk
```

Engedélyek és beállítás főképernyőnek:

```bash
adb shell pm grant hu.cruze.launcher android.permission.ACCESS_FINE_LOCATION
```

```bash
adb shell cmd notification allow_listener hu.cruze.launcher/hu.cruze.launcher.MediaListenerService
```

```bash
adb shell cmd package set-home-activity hu.cruze.launcher/.MainActivity
```

### Visszaállás a gyári launcherre

**Ezt mentsd el, mielőtt átállítod a főképernyőt!** A gyári launcher neve a felderítés
`home_activity.txt` fájljában van (pl. `com.xxx.launcher/.Launcher`). Visszaállítás:

```bash
adb shell cmd package set-home-activity <gyári.csomag/.Activity>
```

Vagy a fejegységen: Beállítások → Alkalmazások → Alapértelmezett appok → Kezdőképernyő.

## A JS-híd (`window.HeadUnit`, a felületből `hu.call(...)`)

| Metódus | Visszatérés | Mit csinál |
|---|---|---|
| `getDeviceInfo()` | JSON | gyártó, modell, Android, kijelző |
| `listApps()` | JSON tömb | indítható appok `{pkg, label}` |
| `getAppIcon(pkg, méret)` | data: URL | app ikonja PNG-ben |
| `isInstalled(pkg)` / `launchApp(pkg)` | bool | |
| `navigate(cél, "waze"\|"maps"\|"")` | bool | navigáció indítása (a felület Waze-t használ) |
| `volume("up"\|"down"\|"mute")` | – | zenei hangerő |
| `media("play"\|"pause"\|"toggle"\|"next"\|"prev")` | – | médiavezérlés |
| `getNowPlaying()` | JSON | ld. `media` esemény |
| `hasMediaAccess()` / `openMediaAccessSettings()` | bool / – | értesítés-hozzáférés |
| `playFromSearch(keresés, pkg)` | bool | hangkeresés-szerű lejátszás (alapból YT Music) |
| `startVoice()` / `stopVoice()` | – | asszisztens indítása / leállítása; állapot a `voice` eseményben |
| `getAssistantSettings()` | JSON | `{hasApiKey, wakeWord, recognizer, state}` (a kulcsot nem adja vissza) |
| `setApiKey(kulcs)` / `setWakeWord(bool)` | – | asszisztens-beállítások |
| `getLastLocation()` | JSON | ld. `location` esemény |
| `openSystemSettings()` / `openAppSettings()` | – | |

Események (`hu.on(név, fn)`): `media`, `location`, `back`, `home`, `resume`.

A WebView debug buildben Chrome-ból vizsgálható: `chrome://inspect` (ADB-kapcsolat kell hozzá).

## Következő lépések

- [ ] `felderites.sh` futtatása → a gyári rádió app csomagneve, és hogy ad-e MediaSession-t
- [ ] AI asszisztens: ébresztőszó → beszédfelismerés → LLM API → felolvasás (TTS)
- [ ] YouTube automatikus megállítása induláskor (most csak az indítást tiltja)
- [ ] CAN-box adatai (ajtók, kormánygombok), ha a felderítés talál hozzáférhető szolgáltatást
- [ ] Fejlesztői mód: a felület a Macről töltődjön (gyors frissítés újrafordítás nélkül)
