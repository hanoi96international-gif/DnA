#!/usr/bin/env bash
# Läuft im gestarteten Emulator, gebremst auf das Tempo eines Sticks (slow-device.sh). $1: keys = Tasten, tour = ganzer Rundgang, vorrat = Live-Vorrat, filmton = Filmton, liste = Playlist mit 17.831 Sendern,
# bild = ein Sender mit 50 Bildern je Sekunde, den der Decoder nicht schafft (bild1 ungebremst mit zwei Kernen wie der Rundgang, dann immer langsamer).
set -x
part=${1:-keys}
ci/wait-device.sh || exit 1
# Derselbe Code, aber so, dass Android den vorübersetzten auch benutzt: Für die Testfassung selbst lässt es ihn liegen.
python3 ci/like-installed.py app/build/outputs/apk/debug/app-debug.apk /tmp/app.apk || { echo "::error::Testfassung nicht umzustellen"; exit 1; }
adb install -r /tmp/app.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Der Test-Build ist nicht vorübersetzt; auf dem Stick übersetzt Android die App nach dem Update erst in der Nacht vor. Zwei der vier Geräte
# für den Filmton bleiben deshalb so, wie sie gleich nach einem Update sind.
case "$part" in
  filmton3 | filmton4) fast=; echo "nicht vorübersetzt" ;;
  *) fast=1; adb shell cmd package compile -m speed -f de.ayutv 2>&1 | tee /tmp/compile.txt; grep -q Success /tmp/compile.txt || { echo "::error::Vorübersetzen klappt nicht"; exit 1; } ;;
esac
echo "-- So hält Android den Code der App vor"; adb shell dumpsys package dexopt | grep -A8 -F "[de.ayutv]" | head -12
adb logcat -G 32M
# Der Testserver ist über adb zu erreichen, nicht über das nachgebildete Netz des Emulators: Während ein Video läuft, schafft das nur 0,4 bis 4 MB/s,
# adb auf denselben vier Rechnern 22 bis 80 (Lauf 53001795270). Der Sender braucht 1; gemessen wäre sonst der Emulator und nicht die App.
adb root; sleep 3; adb wait-for-device
# -w: Android ändert seine Netzregeln nach dem Start selbst noch und hält dafür die Sperre; ohne -w gibt iptables dann sofort auf (01.01., zwei von sechs Geräten).
adb reverse tcp:8000 tcp:8000 && adb shell iptables -w -t nat -A OUTPUT -p tcp -d 10.0.2.2 --dport 8000 -j REDIRECT --to-ports 8000 &&
  adb shell iptables -w -t nat -C OUTPUT -p tcp -d 10.0.2.2 --dport 8000 -j REDIRECT --to-ports 8000 || { echo "::error::Kein Weg über adb zum Testserver"; exit 1; }
case "$part" in
  bild1) ;;
  bild2) ci/slow-device.sh 1300 || exit 1 ;;
  *) ci/slow-device.sh "${LANGSAM:-2300}" || exit 1 ;;
esac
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
  # Die Bild-Entscheidungen eines roten Abschnitts ganz: Nur damit lässt er sich nachrechnen.
  grep -E "$tags" "/tmp/log_$name.txt" | awk '{ print (/ Bilder: /) ? $0 : substr($0, 1, 420) }' | tail -600
  # Was tat der Player vor jedem Fehler? (Der Auszug oben zeigt nur das Ende.)
  if grep -q "FEHLER in" "/tmp/log_$name.txt"; then
    echo "-- Vor jedem Fehler"
    grep -E "/(AyuTour|AyuPlayer|DnaEngine|DnaEnginePlayer|DnaTs|AyuHaenger)" "/tmp/log_$name.txt" | grep -vE "AyuTour.*:[[:space:]]+at " |
      awk '/FEHLER in/ { for (i = NR - 90; i < NR; i++) if (i in l) print l[i]; print; print "…"; delete l } { l[NR] = $0; delete l[NR - 90] }' | cut -c1-330
  fi
  # Was Android beim Start der App über ihren Code sagt, und was es erst beim Laufen übersetzen musste.
  echo "-- Übersetzter Code"
  grep -E "AyuStart.*vorübersetzte|/de\.ayutv\(.*(ClassLoader|duplicate classes|oat|odex|vdex|JIT allocated)" "/tmp/log_$name.txt" | cut -c1-240 | head -25
  if [ -n "$fast" ] && ! grep -q "AyuStart.*Der vorübersetzte Code gilt" "/tmp/log_$name.txt"; then
    echo "::error::Langsames Gerät, $name: Die App lief ohne den vorübersetzten Code"
    status=1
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
  set -x
elif [[ "$part" = liste* ]]; then
  python3 ci/make-big-list.py ci-media || exit 1
  run liste 5400 BigListTest "AyuListe|PlaylistRepository"
elif [[ "$part" = bild* ]]; then
  adb shell am instrument -w -e class de.ayutv.HalfPicturesTest de.ayutv.test/de.ayutv.TvRunner > /tmp/halb.txt
  grep -q "^OK (" /tmp/halb.txt || { echo "::error::Halbbilder falsch"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" /tmp/halb.txt | tail -40; status=1; }
  # Sechs Runden: Wie viele Bilder die erste Sekunde zeigt, schwankt zwischen 7 und 32; mit zwei war ein Lauf Zufall (01.01.).
  run bild 1500 SlowPictureTest "AyuBild |AyuBild:|AyuBild\(|DnaEngine|DnaEnginePlayer|DnaSender" -e runden 6
  { set +x; } 2>/dev/null
  echo "-- Mitschrift (LateSkip.notes)"
  grep -E "AyuBildNotiz" /tmp/log_bild.txt | sed -E 's/^.*AyuBildNotiz[^:]*: //'
  echo "-- Was Android zur Tonausgabe sagt"
  grep -E "AudioFlinger|AudioTrack|AudioMixer|AudioStream|audio_hw|ranchu|pcm_|[Uu]nderrun" /tmp/log_bild.txt | grep -v AyuBildNotiz | cut -c1-260 | head -150
  adb shell dumpsys media.audio_flinger | cut -c1-220 | head -160
  set -x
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
{ set +x; } 2>/dev/null
if [ -f /tmp/entbremst.txt ]; then
  echo "-- Neue Fäden des Emulators, die nicht mit gebremst werden (Anzahl, Name)"
  awk '{ $1 = $2 = $3 = ""; print }' /tmp/entbremst.txt | sort | uniq -c | sort -rn | head -30
  pgrep -f only-cores.py > /dev/null || { echo "::error::Der Wächter über die Bremse lief nicht bis zum Ende"; status=1; }
fi
exit $status
