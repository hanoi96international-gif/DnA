#!/usr/bin/env bash
# Läuft im gestarteten Emulator: Rundgang-Test, Messwerte, Absturz-Check der Release-APK.
set -x
mkdir -p ci-out
ci/wait-device.sh || exit 1
if [ -f previous-debug.apk ]; then
  # Vorversion starten, damit sie ihre Datenbank anlegt; dann die neue Version darüber installieren.
  adb install previous-debug.apk
  adb shell am start -W -n de.ayutv/.MainActivity
  sleep 10
  adb shell am force-stop de.ayutv
  # Eigene Daten in der Vorversion anlegen (eigene Gruppe mit Sender, Favorit, ausgeblendete Gruppe). Der Test prüft
  # nach dem Update, dass alles noch da ist: ein Update über die App darf nichts davon löschen.
  SEED="INSERT INTO custom_groups(name, position) VALUES('Upgrade-Test', 99);
INSERT INTO custom_group_items(groupId, [key], position) VALUES((SELECT id FROM custom_groups WHERE name='Upgrade-Test'), '99:c:1', 1);
INSERT INTO favorites([key], addedAt, position) VALUES('99:c:1', 1, 0);
INSERT INTO hidden_groups(playlistId, kind, name) VALUES(99, 'LIVE', 'Upgrade-Test');"
  if echo "$SEED" | adb shell "run-as de.ayutv sqlite3 databases/ayu.db" && \
     echo "SELECT COUNT(*) FROM custom_groups;" | adb shell "run-as de.ayutv sqlite3 databases/ayu.db" | grep -q '^[1-9]'; then
    UPGRADE_SEEDED=true
  else
    echo "Upgrade-Test: Daten ließen sich in der Vorversion nicht anlegen (sqlite3 fehlt?)"
  fi
fi
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell dumpsys gfxinfo de.ayutv reset >/dev/null 2>&1 || true
# Groß genug für den ganzen Rundgang: Bisher reichte das Protokoll nur für die letzten Minuten, stille Fehler davor sah niemand.
adb logcat -G 32M
adb logcat -c
# Meldet der Rundgang einen Hänger (HangWatch), zusätzlich festhalten, wo die Threads in nativem Code und im System stehen.
( adb logcat -v time AyuHaenger:W '*:S' | grep -m1 "HÄNGT in" > ci-out/haenger_wann.txt
  PID=$(adb shell pidof de.ayutv | tr -d '\r')
  adb shell "su 0 debuggerd -b $PID" > ci-out/haenger_nativ.txt 2>&1
  adb shell "ps -A -T -o PID,TID,S,WCHAN,TIME,CMD | grep -w $PID" > ci-out/haenger_threads.txt 2>&1 ) &
HANG_WATCH=$!
timeout 3000 adb shell am instrument -w -e class de.ayutv.DeviceTourTest -e upgradeSeeded "${UPGRADE_SEEDED:-false}" de.ayutv.test/de.ayutv.TvRunner | tee ci-out/instrument.txt
pkill -P $HANG_WATCH 2>/dev/null; kill $HANG_WATCH 2>/dev/null || true
adb shell dumpsys gfxinfo de.ayutv > ci-out/gfxinfo.txt 2>&1 || true
adb logcat -d -v time '*:W' AyuSubtitles:I AyuTour:I DnaEngine:I DnaReader:I DnaHls:I DnaEnginePlayer:I AyuPlayer:I > ci-out/logcat_warnings.txt 2>&1 || true
# Alles, was die App selbst schrieb (auch ihr Übersetzer), ohne den Rest des Systems.
adb logcat -d -v time > /tmp/voll.txt 2>&1 || true
APP_PIDS=$(grep -oE "Start proc [0-9]+:de\.ayutv(:mt)?/" /tmp/voll.txt | grep -oE "[0-9]+" | sort -u | paste -sd'|')
grep -E "\( *(${APP_PIDS:-0})\):" /tmp/voll.txt | grep -vE "/(SurfaceUtils|MediaCodec|ACodec|CCodec|BufferPool|Codec2|OMXClient|AudioTrack|EGL_emulation|HostConnection|OpenGLRenderer|FMQ|Choreographer|InputMethod)" | gzip > ci-out/logcat_app.txt.gz
{ set +x; } 2>/dev/null
echo "== Warnungen der App im Rundgang (je einmal, Zahlen als N)"
gzip -dc ci-out/logcat_app.txt.gz | grep -E "^[0-9-]+ [0-9:.]+ [WE]/(Ayu|Dna|DnA|DNA|Playlist|Subtit|Epg|EPG|Record|Translat|Remote|Setup)" | grep -vE "[WE]/[^:]*:[[:space:]]+at " |
  sed -E 's/^[0-9-]+ [0-9:.]+ //; s/\( *[0-9]+\)//; s/[0-9]+/N/g' | cut -c1-220 | sort | uniq -c | sort -rn | head -60 | tee ci-out/app_warnungen.txt
set -x
adb exec-out run-as de.ayutv tar c -C files ci | tar x -C ci-out --strip-components=1 || true
adb logcat -d -v time AyuTour:I ActivityTaskManager:I ActivityManager:I PlayerActivity:I ExoPlayerImpl:W MediaCodec:W AndroidRuntime:E PlaylistRepository:W Subtitles:I '*:E' > ci-out/logcat.txt 2>&1 || true

# Nach allem, was der Rundgang tat (Anmeldung beim Anbieter, Filme, Aufnahmen, Suche): Server und Zugangsdaten des Testanbieters stehen in
# keiner Datei der App (files/ci schreibt der Test selbst) und nicht im Protokoll.
TRACE='10\.0\.2\.2:80|/ayu/test/|username.{1,3}ayu'
for look in "run-as de.ayutv grep -rlaE '$TRACE' ." "grep -rlaE '$TRACE' /sdcard/Android/data/de.ayutv"; do
  adb shell "$look 2>/dev/null" | tr -d '\r' | grep -v "^\./files/ci/"
done > ci-out/lesbar.txt
gzip -dc ci-out/logcat_app.txt.gz | grep -v "AyuTour" | grep -E "$TRACE" | cut -c1-300 | head -40 > ci-out/lesbar_protokoll.txt

# App startet sich selbst neu, wenn der Bild-Decoder hängt (RestartActivity im eigenen Prozess): Der alte Prozess muss enden und
# derselbe Sender in einem neuen wieder ein Bild zeigen. Von außen, weil das Ende der App auch den Rundgang beendet.
adb shell am force-stop de.ayutv
adb shell am start -W -n de.ayutv/.MainActivity
sleep 8
adb logcat -c
OLD_PID=$(adb shell pidof de.ayutv | tr -d '\r')
adb shell su 0 am start -n de.ayutv/.player.RestartActivity --ei restart_pid "${OLD_PID:-0}" --es live_url http://10.0.2.2:8000/hd50.ts --es live_name Neustart-Test --es restarted_because Rundgang | tee ci-out/restart.txt
for i in $(seq 1 30); do
  adb logcat -d -v threadtime DnaEngine:I '*:S' | grep -q "erstes Bild gezeigt" && break
  sleep 2
done
NEW_PID=$(adb shell pidof de.ayutv | tr -d '\r')
adb exec-out screencap -p > ci-out/restart.png
echo "alt=$OLD_PID neu=$NEW_PID" >> ci-out/restart.txt
adb shell dumpsys activity activities | grep -m3 -i "ResumedActivity" >> ci-out/restart.txt || true
adb logcat -d -v threadtime AyuPlayer:I DnaEngine:I DnaEnginePlayer:I ActivityTaskManager:I ActivityManager:I AndroidRuntime:E '*:S' > ci-out/restart_log.txt 2>&1 || true
# Zurück muss ins Menü führen (die App wurde mit ihm darunter geöffnet), nicht aus der App.
# Höchstens viermal: Kurz nach dem Start schließt das erste noch die Senderinfo, das nächste öffnet die Senderliste neben dem Bild.
for i in 1 2 3 4; do
  adb shell input keyevent KEYCODE_BACK
  sleep 4
  adb shell dumpsys activity activities | grep -m3 -i "ResumedActivity" > ci-out/restart_back.txt || true
  echo "Zurück $i" >> ci-out/restart_back.txt
  grep -q "ResumedActivity.*PlayerActivity" ci-out/restart_back.txt || break
done
adb shell am force-stop de.ayutv

# Update aus der App heraus: Die Release-APK über den Installer des Geräts über die Debug-Version installieren, wie es der Updater
# tut (Android 11). Das beendet den Test mitten im Lauf – geprüft wird, ob danach „Öffnen“ zu sehen ist und zurück in die App führt.
adb shell appops set de.ayutv REQUEST_INSTALL_PACKAGES allow
adb push app/build/outputs/apk/release/app-release.apk /data/local/tmp/update.apk
adb shell "run-as de.ayutv mkdir -p cache/update && cat /data/local/tmp/update.apk | run-as de.ayutv sh -c 'cat > cache/update/test.apk'"
adb logcat -c
timeout 240 adb shell am instrument -w -e class de.ayutv.UpdateInstallTest#installsWithTheDevicesInstaller de.ayutv.test/de.ayutv.TvRunner | tee ci-out/update_install.txt
for i in $(seq 1 30); do adb shell dumpsys package de.ayutv | grep -q "flags=.*DEBUGGABLE" || break; sleep 2; done
for i in $(seq 1 30); do
  adb shell uiautomator dump /data/local/tmp/fenster.xml >/dev/null 2>&1
  adb shell cat /data/local/tmp/fenster.xml > ci-out/update_window.xml 2>/dev/null
  grep -qi 'text="open"' ci-out/update_window.xml && break
  sleep 1
done
adb exec-out screencap -p > ci-out/update_open.png
adb shell input tap $(sed -nE 's/.*text="(Open|OPEN)"[^>]*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\2 \3 \4 \5/p' ci-out/update_window.xml | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
for i in $(seq 1 30); do
  adb shell dumpsys activity activities | grep -m3 -i "ResumedActivity" > ci-out/update_reopened.txt || true
  grep -q "de.ayutv/.MainActivity" ci-out/update_reopened.txt && break
  sleep 1
done
# Offen heißt offen: Die App bleibt nach „Öffnen“ stehen, und solange sie zu sehen ist, übersetzt sie nichts.
compiled() { adb logcat -d -v time DnASelfCompile:I '*:S' > ci-out/update_compiled.txt 2>&1 || true; grep -q "$1" ci-out/update_compiled.txt; }
sleep 20
adb shell dumpsys activity activities | grep -m3 -i "ResumedActivity" > ci-out/update_still_open.txt || true
OLD_CODE_PID=$(adb shell pidof de.ayutv | tr -d '\r')
compiled "beginnt" && echo "zu früh" > ci-out/update_too_early.txt
# Verlassen: Nach einer Minute übersetzt sie sich (SelfCompile). Auch dabei muss sie sich öffnen lassen und offen bleiben.
adb shell input keyevent KEYCODE_HOME
for i in $(seq 1 120); do compiled "beginnt" && break; sleep 1; done
adb shell am start -W -n de.ayutv/.MainActivity > ci-out/update_open_while.txt 2>&1 || true
for i in $(seq 1 90); do compiled "angefragt" && break; sleep 2; done
sleep 5
adb shell dumpsys activity activities | grep -m3 -i "ResumedActivity" >> ci-out/update_open_while.txt || true
# Wieder verlassen: Nach wenigen Sekunden endet der alte Prozess, damit der schnelle Code gilt. Lädt gerade noch eine Playlist, wartet
# die App damit, bis sie fertig ist.
adb shell input keyevent KEYCODE_HOME
for i in $(seq 1 60); do compiled "Neustart im Hintergrund" && break; sleep 1; done
sleep 2
adb shell am start -W -n de.ayutv/.MainActivity > ci-out/update_fast_start.txt 2>&1 || true
NEW_CODE_PID=$(adb shell pidof de.ayutv | tr -d '\r')
echo "Prozess nach dem Update $OLD_CODE_PID, nach dem Verlassen $NEW_CODE_PID" >> ci-out/update_compiled.txt
cat ci-out/update_compiled.txt ci-out/update_still_open.txt ci-out/update_open_while.txt
adb logcat -d -v time DnASelfCompile:I DnAUpdate:I PackageManager:I PackageInstaller:I PackageInstallerSession:I dex2oat:I ActivityTaskManager:W AndroidRuntime:E '*:S' > ci-out/update_log.txt 2>&1 || true
timeout 120 adb shell am instrument -w -e class de.ayutv.UpdateInstallTest#reportsCompilation de.ayutv.test/de.ayutv.TvRunner | tee ci-out/update_status.txt

# Release-APK (R8-optimiert) über die Debug-Version installieren: gleiche Signatur, Daten bleiben erhalten.
adb uninstall de.ayutv.test || true
adb install -r app/build/outputs/apk/release/app-release.apk
# Wie auf dem Fire TV nach der Installation: Baseline-Profil anwenden (sonst erst später im Leerlauf).
adb shell cmd package compile -f -m speed-profile de.ayutv || true
adb shell am force-stop de.ayutv
adb logcat -c
adb shell am start -W -n de.ayutv/.MainActivity | tee ci-out/release_start.txt
sleep 12
adb exec-out screencap -p > ci-out/release_home.png
key() { adb shell input keyevent "$@"; }
# Ruckler im Dauerbetrieb messen (ohne Kaltstart): Live TV mit 3000 Sendern und TV-Guide durchscrollen.
adb shell dumpsys gfxinfo de.ayutv reset >/dev/null
key KEYCODE_DPAD_DOWN KEYCODE_DPAD_CENTER; sleep 2
key KEYCODE_DPAD_RIGHT; sleep 1
for i in $(seq 1 25); do key KEYCODE_DPAD_DOWN; done; sleep 1
key KEYCODE_DPAD_RIGHT; sleep 1
for i in $(seq 1 40); do key KEYCODE_DPAD_DOWN; done; sleep 1
adb exec-out screencap -p > ci-out/release_live.png
# Release-APK (R8) auch abspielen lassen: Sender öffnen, Bild und Ton der DNA Engine im Protokoll festhalten.
key KEYCODE_DPAD_CENTER; sleep 12
adb exec-out screencap -p > ci-out/release_play.png
adb logcat -d -v time DnaEngine:I DnaEnginePlayer:I AndroidRuntime:E DEBUG:F libc:F '*:S' > ci-out/release_play.txt 2>&1 || true
# Erstes Zurück: Senderliste mit kleinem Bild, zweites: Menüs. Mit nur einem lief alles Weitere im Player (TV-Guide nie gemessen).
key KEYCODE_BACK; sleep 2
key KEYCODE_BACK; sleep 2
for i in $(seq 1 20); do key KEYCODE_DPAD_UP; done; sleep 1
adb shell dumpsys gfxinfo de.ayutv > ci-out/release_gfxinfo_live.txt 2>&1 || true
adb shell dumpsys gfxinfo de.ayutv reset >/dev/null
for i in $(seq 1 6); do key KEYCODE_DPAD_LEFT; done; sleep 1
key KEYCODE_DPAD_DOWN KEYCODE_DPAD_CENTER; sleep 3
key KEYCODE_DPAD_RIGHT; sleep 1
for i in $(seq 1 30); do key KEYCODE_DPAD_DOWN; done
for i in $(seq 1 8); do key KEYCODE_DPAD_RIGHT; done; sleep 1
adb exec-out screencap -p > ci-out/release_guide.png
adb shell dumpsys gfxinfo de.ayutv > ci-out/release_gfxinfo_guide.txt 2>&1 || true
# Beliebige Tasten in der Release-APK: Die Testfassung ist genauso optimiert, behält aber wegen der Tests mehr Bausteine
# (proguard-tests.pro). So kommen auch hier Sport, Filme, Suche, Einstellungen, Dialoge und die Menüs im Player dran. Immer dieselbe
# Folge. Nicht „monkey“: Das drückt auch „Auflegen“, danach ist der Bildschirm aus und alles Weitere geht ins Leere.
RANDOM=751
KEYS=(DPAD_RIGHT DPAD_RIGHT DPAD_DOWN DPAD_DOWN DPAD_DOWN DPAD_LEFT DPAD_UP DPAD_CENTER DPAD_CENTER BACK MENU MEDIA_PLAY_PAUSE MEDIA_FAST_FORWARD)
in_app() { adb shell dumpsys activity activities | grep -m1 ResumedActivity | grep -o "de.ayutv/[A-Za-z.]*"; }
for i in $(seq 1 60); do
  batch=(); for k in $(seq 1 25); do batch+=("${KEYS[RANDOM % ${#KEYS[@]}]}"); done
  adb shell input keyevent "${batch[@]}"
  in_app || { echo "verlassen"; adb shell am start -W -n de.ayutv/.MainActivity > /dev/null; }
done > ci-out/release_tasten.txt 2>&1
sort ci-out/release_tasten.txt | uniq -c
adb exec-out screencap -p > ci-out/release_tasten.png
adb logcat -d -v time ActivityManager:E '*:S' 2>/dev/null | grep "ANR in de.ayutv" > ci-out/release_haenger.txt || true
adb logcat -d -v time AndroidRuntime:E '*:S' > ci-out/release_crash.txt 2>&1 || true
# Job nur grün, wenn wirklich alles stimmt: jeder Abschnitt des Rundgangs bestanden und die
# Release-APK ohne Absturz gestartet (vorher stand ein Fehler nur in results.txt).
status=0
# Den Player darf nur der Hauptthread fragen. Woanders bricht die Funktion still ab (so nie eine Zeitvorlage für Untertitel, bis 0.74.7).
if gzip -dc ci-out/logcat_app.txt.gz | grep -q "accessed on the wrong thread"; then echo "::error::Player im falschen Thread gefragt (siehe logcat_app.txt.gz)"; status=1; fi
grep -q "^OK (" ci-out/instrument.txt || { echo "::error::Rundgang im Emulator fehlgeschlagen (siehe results.txt)"; grep "FEHLER in" ci-out/results.txt | sed 's/^/::error::/'; status=1; }
[ -n "$OLD_PID" ] && [ -n "$NEW_PID" ] && [ "$OLD_PID" != "$NEW_PID" ] && grep -q "ResumedActivity.*PlayerActivity" ci-out/restart.txt && \
  grep "erstes Bild gezeigt" ci-out/restart_log.txt | grep -q " $NEW_PID " && ! grep -q "FATAL EXCEPTION" ci-out/restart_log.txt && \
  grep -q "ResumedActivity.*MainActivity" ci-out/restart_back.txt || \
  { echo "::error::Neustart der App bei hängendem Bild-Decoder klappt nicht (siehe restart.txt, restart_log.txt, restart_back.txt)"; status=1; }
grep -qi 'text="open"' ci-out/update_window.xml || { echo "::error::Update aus der App: nicht installiert oder kein Knopf „Öffnen“ (siehe update_window.xml, update_open.png, update_log.txt)"; status=1; }
grep -q "de.ayutv/.MainActivity" ci-out/update_reopened.txt || { echo "::error::Update aus der App: „Öffnen“ führt nicht zurück in die App (siehe update_reopened.txt)"; status=1; }
grep -q "übersetzt: true" ci-out/update_compiled.txt || { echo "::error::Nach dem Update übersetzt sich die App nicht selbst (siehe update_compiled.txt, update_log.txt)"; status=1; }
grep -q "de.ayutv/.MainActivity" ci-out/update_still_open.txt || { echo "::error::Nach dem Update blieb die App nicht offen (siehe update_still_open.txt, update_log.txt)"; status=1; }
[ ! -f ci-out/update_too_early.txt ] || { echo "::error::Die App übersetzt sich, während sie zu sehen ist (siehe update_compiled.txt)"; status=1; }
grep -q "ResumedActivity.*de.ayutv/.MainActivity" ci-out/update_open_while.txt || { echo "::error::Beim Übersetzen ließ sich die App nicht öffnen (siehe update_open_while.txt, update_log.txt)"; status=1; }
grep -q "Neustart im Hintergrund" ci-out/update_compiled.txt && [ -n "$NEW_CODE_PID" ] && [ "$OLD_CODE_PID" != "$NEW_CODE_PID" ] || \
  { echo "::error::Nach dem Übersetzen gilt der schnelle Code nicht beim nächsten Öffnen (siehe update_compiled.txt)"; status=1; }
grep -q "^OK (" ci-out/update_status.txt || { echo "::error::Kurzbericht erkennt die Übersetzung nicht (siehe update_status.txt)"; status=1; }
# Nur DnA-TV zählt: Die Tasten führen auch in die Einstellungen von Android, und dort stürzte am 26.12. die Klingeltonauswahl ab.
grep -qE "Process: de\.ayutv[,:]" ci-out/release_crash.txt && { echo "::error::Release-APK abgestürzt"; grep -A25 "FATAL EXCEPTION" ci-out/release_crash.txt | head -60; status=1; }
[ ! -s ci-out/release_haenger.txt ] || { echo "::error::Release-APK antwortet nicht mehr auf Tasten"; cat ci-out/release_haenger.txt; status=1; }
[ "$(grep -c "PlayerActivity" ci-out/release_tasten.txt)" -gt 0 ] && [ "$(grep -c "MainActivity" ci-out/release_tasten.txt)" -gt 0 ] || { echo "::error::Zufällige Tasten in der Release-APK kamen nicht in Menüs und Player an"; status=1; }
[ ! -s ci-out/lesbar.txt ] || { echo "::error::Zugangsdaten oder Server stehen lesbar in Dateien der App (siehe lesbar.txt)"; cat ci-out/lesbar.txt; status=1; }
[ ! -s ci-out/lesbar_protokoll.txt ] || { echo "::error::Zugangsdaten oder Server stehen im Protokoll (siehe lesbar_protokoll.txt)"; head -10 ci-out/lesbar_protokoll.txt; status=1; }
grep -qE "FATAL EXCEPTION|Fatal signal" ci-out/release_play.txt && { echo "::error::Release-APK beim Abspielen abgestürzt"; status=1; }
grep -E "erstes Bild gezeigt|Ton läuft|Neuer Stream" ci-out/release_play.txt | head -5 || true
exit $status
