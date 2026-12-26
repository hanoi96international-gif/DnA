#!/usr/bin/env bash
# Läuft im gestarteten Emulator, gebremst auf das Tempo eines Sticks (slow-device.sh). $1: keys = Tasten, tour = ganzer Rundgang.
set -x
part=${1:-keys}
adb wait-for-device
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Der Test-Build ist nicht vorübersetzt; auf dem Stick läuft die Release-Fassung.
adb shell cmd package compile -m speed -f de.ayutv
adb logcat -G 32M
ci/slow-device.sh "${LANGSAM:-2300}" || exit 1
status=0
app_log() { # Alles, was die App selbst meldete, je einmal
  grep -E " [WE]/|unable to grant|Davey|Skipped [0-9]{3,}|ANR in|FATAL" "$1" |
    grep -E "/(Ayu|Dna|DnA|DNA|Playlist|Subtit|Epg|EPG|Record|Translat|Remote|Setup|SQLite|Room|AndroidRuntime|System.err|OpenGLRenderer|StrictMode|ActivityManager)" |
    grep -vE ":[[:space:]]+at |Accessing hidden" | sed -E 's/^[0-9-]+ [0-9:.]+ //; s/\( *[0-9]+\)//; s/[0-9]+/N/g' | cut -c1-240 | sort | uniq -c | sort -rn | head -70
}
run() { # Name, Zeitgrenze, Klasse, Merkmale im Protokoll, weitere Angaben
  local name=$1 limit=$2 class=$3 tags=$4; shift 4
  adb logcat -c
  timeout "$limit" adb shell am instrument -w -e class "de.ayutv.$class" "$@" de.ayutv.test/androidx.test.runner.AndroidJUnitRunner > "/tmp/$name.txt"
  adb logcat -d -v time > "/tmp/log_$name.txt" 2>&1 || true
  { set +x; } 2>/dev/null
  echo "== $name"
  grep -E "$tags" "/tmp/log_$name.txt" | cut -c1-420 | tail -160
  # Was tat der Player vor jedem Fehler? (Der Auszug oben zeigt nur das Ende.)
  if grep -q "FEHLER in" "/tmp/log_$name.txt"; then
    echo "-- Vor jedem Fehler"
    grep -E "/(AyuTour|AyuPlayer|DnaEngine|DnaEnginePlayer|DnaTs|AyuHaenger)" "/tmp/log_$name.txt" | grep -vE "AyuTour.*:[[:space:]]+at " |
      awk '/FEHLER in/ { for (i = NR - 90; i < NR; i++) if (i in l) print l[i]; print; print "…"; delete l } { l[NR] = $0; delete l[NR - 90] }' | cut -c1-330
  fi
  echo "-- Meldungen der App"
  app_log "/tmp/log_$name.txt"
  if ! grep -q "^OK (" "/tmp/$name.txt"; then
    echo "::error::Langsames Gerät, $name"
    grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" "/tmp/$name.txt" | tail -40
    grep -E "AndroidRuntime|ANR in|Fatal signal" "/tmp/log_$name.txt" | cut -c1-240 | tail -40
    grep -E "dequeueBuffer|Davey! duration=[0-9]{4,}|Input event dispatching timed out|SurfaceFlinger" "/tmp/log_$name.txt" | cut -c1-200 | tail -20
    # Hing die Bedienung, legt Android die Stapel aller Fäden ab. Am 26.12. wartete der Hauptthread 6 s auf den Zeichen-Faden, und worauf der
    # wartete, stand in keinem Protokoll.
    if grep -q "keyDispatchingTimedOut" "/tmp/$name.txt"; then
      adb root > /dev/null 2>&1; adb wait-for-device
      trace=$(adb shell ls -t /data/anr 2>/dev/null | head -1 | tr -d '\r')
      echo "-- Fäden beim Hänger (${trace:-nichts abgelegt})"
      if [ -n "$trace" ] && adb pull "/data/anr/$trace" "/tmp/faeden_$name.txt" > /dev/null 2>&1; then
        grep -E -A24 '^"(main|RenderThread|hwuiTask[0-9]+)"' "/tmp/faeden_$name.txt" | grep -vE "^  \| (group|sysTid|stack|held|state)" | cut -c1-220 | head -110
      fi
    fi
    status=1
  fi
  set -x
}
# Womit ist der Zeichen-Faden beschäftigt? Am 26.12. rechnete er in den langen Wartezeiten durchgehend, statt auf etwas zu warten. Mit dem, was
# die App zeichnet, oder damit, die Befehle für die nachgebildete Grafik des Emulators zu verpacken (goldfish, GLESv2_enc – das gibt es auf dem
# Stick nicht)? Nur Auskunft, nie rot.
profile() {
  adb root > /dev/null 2>&1; adb wait-for-device
  adb shell am instrument -w -e class de.ayutv.RandomKeysTest -e sekunden 150 -e schwach 1 -e seed 11 de.ayutv.test/androidx.test.runner.AndroidJUnitRunner > /tmp/profil.txt 2>&1 &
  local test=$! pid
  sleep 45
  { set +x; } 2>/dev/null
  pid=$(adb shell pidof de.ayutv | tr -d '\r')
  echo "== Profil (App $pid)"
  adb shell dumpsys gfxinfo de.ayutv reset > /dev/null
  adb shell simpleperf record -e cpu-clock -f 200 -g -p "$pid" --duration 60 -o /data/local/tmp/perf.data 2>&1 | tail -3
  adb shell dumpsys gfxinfo de.ayutv | grep -E "Total frames|Janky|percentile|Number" | head -14
  report() { adb shell simpleperf report -i /data/local/tmp/perf.data "$@" 2>&1 | cut -c1-200; }
  echo "-- Fäden"; report --sort comm | head -24
  echo "-- Zeichen-Faden nach Bibliothek"; report --comms RenderThread --sort dso | head -24
  echo "-- Zeichen-Faden nach Funktion"; report --comms RenderThread --sort dso,symbol | head -60
  echo "-- Zeichen-Faden, samt allem darunter"; report --comms RenderThread --children --sort symbol | head -90
  set -x
  wait "$test"
}
if [ "$part" = tour ]; then
  run rundgang 9000 DeviceTourTest "AyuTour|AyuHaenger"
else
  run warten 1200 ImportWaitTest "AyuWarten|unable to grant|EPG-Quelle"
  adb shell am force-stop de.ayutv
  run frueh 1200 EarlyKeysTest "AyuFrueh"
  adb shell am force-stop de.ayutv
  run pause 900 PausePositionTest "AyuPause|DnaEngine"
  adb shell am force-stop de.ayutv
  for seed in 11 12 13; do
    run "tasten$seed" 900 RandomKeysTest "AyuKeys" -e sekunden 420 -e schwach 1 -e seed "$seed"
    adb shell am force-stop de.ayutv
  done
  profile || true
fi
exit $status
