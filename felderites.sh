#!/usr/bin/env bash
# Fejegység-felderítés vezeték nélküli ADB-n.
#
# Használat:
#   ./felderites.sh <IP[:PORT]>                         # régi stílus (adb tcpip 5555), alapport: 5555
#   ./felderites.sh <IP:PORT> <PAIR_IP:PAIR_PORT> <KÓD>  # Android 11+ "Vezeték nélküli hibakeresés" párosítással
#
# Példa (telefonos hotspot, a fejegység IP-je a hotspot "Csatlakoztatott eszközök" listájában látszik):
#   ./felderites.sh 192.168.43.120
#   ./felderites.sh 192.168.43.120:41235 192.168.43.120:37099 482913
#
# Az eredmény egy felderites_<időbélyeg>/ mappába kerül, parancsonként külön fájlba,
# plusz egy összesített osszesito.txt.

set -u

if [[ $# -lt 1 ]]; then
  sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# --- ADB megkeresése ---------------------------------------------------------
if command -v adb >/dev/null 2>&1; then
  ADB="$(command -v adb)"
elif [[ -x "$SCRIPT_DIR/platform-tools/adb" ]]; then
  ADB="$SCRIPT_DIR/platform-tools/adb"
elif [[ -x "$SCRIPT_DIR/../platform-tools/adb" ]]; then
  ADB="$SCRIPT_DIR/../platform-tools/adb"
elif [[ -x "$HOME/Library/Android/sdk/platform-tools/adb" ]]; then
  ADB="$HOME/Library/Android/sdk/platform-tools/adb"
else
  echo "HIBA: nem találom az adb-t. Telepítsd (brew install android-platform-tools)," >&2
  echo "vagy tedd a platform-tools mappát a szkript mellé." >&2
  exit 1
fi

TARGET="$1"
[[ "$TARGET" == *:* ]] || TARGET="$TARGET:5555"

# --- Párosítás (opcionális, Android 11+) ---------------------------------------
if [[ $# -ge 3 ]]; then
  echo ">> Párosítás: $2"
  "$ADB" pair "$2" "$3" || { echo "HIBA: a párosítás nem sikerült." >&2; exit 1; }
fi

# --- Csatlakozás -------------------------------------------------------------------
echo ">> Csatlakozás: $TARGET"
"$ADB" connect "$TARGET"
sleep 1
STATE="$("$ADB" -s "$TARGET" get-state 2>/dev/null || true)"
if [[ "$STATE" != "device" ]]; then
  echo "HIBA: az eszköz állapota '${STATE:-nincs kapcsolat}'." >&2
  echo "Ha 'unauthorized': fogadd el az RSA-kulcsot a fejegység képernyőjén, és futtasd újra." >&2
  exit 1
fi

OUT="$SCRIPT_DIR/felderites_$(date +%Y%m%d_%H%M%S)"
mkdir -p "$OUT"
SUMMARY="$OUT/osszesito.txt"
{
  echo "Fejegység-felderítés"
  echo "Dátum:   $(date)"
  echo "Eszköz:  $TARGET"
  echo
} > "$SUMMARY"

# Egy parancs futtatása a fejegységen; kimenet külön fájlba és az összesítőbe.
run() {
  local name="$1" cmd="$2"
  echo ">> $name"
  {
    echo "\$ $cmd"
    "$ADB" -s "$TARGET" shell "$cmd" 2>&1
    echo "[kilépési kód: $?]"
  } > "$OUT/$name.txt"
  {
    echo "=================================================================="
    echo "== $name"
    echo "=================================================================="
    cat "$OUT/$name.txt"
    echo
  } >> "$SUMMARY"
}

# --- A kért parancsok --------------------------------------------------------------
run build_type          "getprop ro.build.type"
run packages            "pm list packages"
run media_session       "dumpsys media_session"
run media_camera        "dumpsys media.camera"
run lshal_radio         "lshal 2>&1 | grep -i radio"

# --- Kiegészítők (később hasznosak a launcherhez és a rádióhoz) ---------------------
run getprop_all         "getprop"
run packages_3rdparty   "pm list packages -3 -f"
run home_activity       "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME"
run display             "wm size; wm density"
run lshal_full          "lshal 2>&1"
run notification_listeners "settings get secure enabled_notification_listeners"

echo
echo "Kész. Eredmény: $OUT"
echo "Összesítő:     $SUMMARY"
