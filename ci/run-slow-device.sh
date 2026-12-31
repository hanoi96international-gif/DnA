#!/usr/bin/env bash
# Läuft im gestarteten Emulator, gebremst auf das Tempo eines Sticks (slow-device.sh). $1: keys = Tasten, tour = ganzer Rundgang, vorrat = Live-Vorrat, filmton = Filmton, liste = Playlist mit 17.831 Sendern.
set -x
part=${1:-keys}
adb wait-for-device
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Der Test-Build ist nicht vorübersetzt; auf dem Stick übersetzt Android die App nach dem Update erst in der Nacht vor. Zwei der vier Geräte
# für den Filmton bleiben deshalb so, wie sie gleich nach einem Update sind. Der Dienst fehlt kurz nach dem Start manchmal noch
# („Can't find service: package“, 31.12.): Dann lief das Gerät unbemerkt ohne Vorübersetzen.
case "$part" in
  filmton3 | filmton4) echo "nicht vorübersetzt" ;;
  *)
    for try in 1 2 3 4 5 6 7 8 9 10; do
      adb shell cmd package compile -m speed -f de.ayutv 2>&1 | tee /tmp/compile.txt
      grep -q Success /tmp/compile.txt && break
      [ "$try" = 10 ] && { echo "::error::Vorübersetzen klappt nicht"; exit 1; }
      sleep 3
    done
    ;;
esac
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
  timeout "$limit" adb shell am instrument -w -e class "de.ayutv.$class" "$@" de.ayutv.test/de.ayutv.TvRunner > "/tmp/$name.txt"
  adb logcat -d -v time > "/tmp/log_$name.txt" 2>&1 || true
  { set +x; } 2>/dev/null
  echo "== $name"
  grep -E "$tags" "/tmp/log_$name.txt" | cut -c1-420 | tail -600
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
    # Stürzte ein Dienst von Android ab (31.12. zweimal der Bildschirm-Dienst, gleich nachdem der Player zuging): wo, und was die App davor tat.
    if grep -q "Fatal signal" "/tmp/log_$name.txt"; then
      echo "-- Absturz"
      grep -E " F/DEBUG" "/tmp/log_$name.txt" | cut -c1-200 | head -60
      echo "-- Unmittelbar davor"
      grep -m1 -B60 "Fatal signal" "/tmp/log_$name.txt" | cut -c1-220
    fi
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
if [ "$part" = tour ]; then
  run rundgang 9000 DeviceTourTest "AyuTour|AyuHaenger"
elif [[ "$part" = vorrat* ]]; then
  run vorrat 1500 LiveSupplyTest "AyuVorrat|Vorrat leer|Nachschub in|Neuer Stream|Bild: im Mittel|Bild fiel gleich|Ton kurz angehalten|abgerissen|wieder Daten nach|wiederholte|Neu verbunden|Verbindung lieferte"
  { set +x; } 2>/dev/null
  echo "-- Abrufe beim Testserver"
  grep -E "\.ts" http.log | tail -120
  # Während der Wiedergabe kommt im Emulator auch über eine zweite, unabhängige Leitung viel weniger an: 2 bis 3 statt 14 bis 25 MB/s, auf
  # manchen Testrechnern 0,5. Die Bremse ist es nicht: Ganz ohne sie sind es ebenfalls 2,3 (Lauf 52988592317). Der Decoder auf anderen Kernen
  # hilft nur wenig (52996296054). Vermutung: Beim Dekodieren hält der Emulator seine große Sperre, und an der steht auch sein Netz an. Gemessen
  # wird deshalb die Laufzeit der Pakete, worauf seine Fäden warten, und derselbe Abruf auf drei Wegen: wie immer, durch die Leitung von adb
  # und ohne das nachgebildete WLAN. Zählt nicht mit.
  adb root; sleep 3; adb wait-for-device
  echo "-- Gegenmessung"
  adb shell ip route get 10.0.2.2
  sudo python3 ci/emulator-locks.py 5
  adb shell ping -i 0.2 -c 15 10.0.2.2 | tail -2
  for way in wie adb wlan wie adb wlan; do
    adb shell iptables -t nat -D OUTPUT -p tcp -d 10.0.2.2 --dport 8000 -j REDIRECT --to-ports 8000 2> /dev/null
    adb shell svc wifi enable
    case "$way" in
      adb)
        adb reverse tcp:8000 tcp:8000
        adb shell iptables -t nat -A OUTPUT -p tcp -d 10.0.2.2 --dport 8000 -j REDIRECT --to-ports 8000
        ;;
      wlan) adb shell svc wifi disable ;;
    esac
    sleep 8
    adb shell am force-stop de.ayutv
    adb logcat -c
    (sleep 14; sudo python3 ci/emulator-locks.py 5 > /tmp/sperre.txt 2>&1; adb shell ping -i 0.2 -c 25 10.0.2.2 > /tmp/laufzeit.txt 2>&1) & load=$!
    timeout 240 adb shell am instrument -w -e class de.ayutv.LiveSupplyTest -e messen 1 de.ayutv.test/de.ayutv.TvRunner > /tmp/messen.txt
    wait "$load"
    echo "== Weg $way: $(adb shell ip route get 10.0.2.2 | head -1)"
    adb shell iptables -t nat -L OUTPUT -v -n | grep 8000
    adb logcat -d -v time -s AyuVorrat | grep -E "Leitung|Runde" | cut -c1-200
    grep -q "^OK (" /tmp/messen.txt || tail -5 /tmp/messen.txt
    tail -2 /tmp/laufzeit.txt
    cut -c1-200 /tmp/sperre.txt
  done
  set -x
elif [[ "$part" = liste* ]]; then
  python3 ci/make-big-list.py ci-media || exit 1
  run liste 5400 BigListTest "AyuListe|PlaylistRepository"
elif [[ "$part" = filmton* ]]; then
  sound="AyuFilmton|Neuer Stream|Bild: im Mittel|Ton: |Ton-Uhr|hinter der Uhr"
  run filmton 1500 FilmSoundTest "$sound"
  # Am engsten ist es beim ersten Film nach dem Start der App: noch dreimal, jedes Mal in einem frischen Prozess.
  for cold in 1 2 3; do
    adb shell am force-stop de.ayutv
    run "filmton_kalt$cold" 600 FilmSoundTest "$sound" -e runden 1
  done
  { set +x; } 2>/dev/null
  echo "-- Abrufe beim Testserver"
  grep -E "\.mkv" http.log | tail -80
  set -x
else
  run warten 1200 ImportWaitTest "AyuWarten|unable to grant|EPG-Quelle"
  adb shell am force-stop de.ayutv
  run loeschen 600 PlaylistDeleteTest "AyuLoeschen|PlaylistRepository"
  adb shell am force-stop de.ayutv
  run frueh 1200 EarlyKeysTest "AyuFrueh"
  adb shell am force-stop de.ayutv
  # Mehr Runden als sonst: Was dem Hauptthread hier nur manchmal dazwischenkommt, fiel mit acht nur in einem von zwei Läufen auf (31.12.).
  run pause 900 PausePositionTest "AyuPause|DnaEngine" -e runden 24
  adb shell am force-stop de.ayutv
  for seed in 11 12 13; do
    run "tasten$seed" 900 RandomKeysTest "AyuKeys" -e sekunden 420 -e schwach 1 -e seed "$seed"
    adb shell am force-stop de.ayutv
  done
fi
exit $status
