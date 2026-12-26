#!/usr/bin/env bash
# Läuft im gestarteten Emulator: Was die App speichert, ist nicht lesbar (auch nach dem Update von der Vorversion), beim Schließen
# verschwinden die Spuren, ein Ausfall des Schlüsselspeichers kostet keine Daten, und ohne VPN geht nichts hinaus. Mit „vpn“ als Angabe
# nur die letzten beiden Punkte (für ein neueres Android).
set -x
mkdir -p ci-sicher
adb wait-for-device
adb logcat -G 16M
status=0
# run <Datei> <Höchstdauer in s> <Klasse> <Meldung, wenn es scheitert> [weitere Angaben für am instrument]
run() {
  local name=$1 limit=$2 class=$3 problem=$4; shift 4
  adb logcat -c
  timeout "$limit" adb shell am instrument -w -e class "de.ayutv.$class" "$@" de.ayutv.test/androidx.test.runner.AndroidJUnitRunner > "ci-sicher/$name.txt"
  adb logcat -d -v time > "ci-sicher/logcat_$name.txt" 2>&1 || true
  grep -E "AyuTresor|AyuVpn|AyuTunnel|AyuTraces|TestVpn" "ci-sicher/logcat_$name.txt" | grep -vE "[[:space:]]at [a-z]" | cut -c1-300 | tail -30
  # Ein übersprungener Test meldet auch „OK“, hier muss aber jeder laufen.
  if ! grep -q "^OK (" "ci-sicher/$name.txt" || grep -q "AssumptionViolated\|ASSUMPTION" "ci-sicher/$name.txt"; then
    echo "::error::$problem"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" "ci-sicher/$name.txt" | tail -40; status=1
    # Die Dateien dazu gibt es nur zum Herunterladen, das Wichtigste daraus gleich hier.
    grep -E "TestRunner.*(started|failed|finished):|Recording|ForegroundService|AyuVpnTest|TestFill|Autofill|AndroidRuntime" "ci-sicher/logcat_$name.txt" | cut -c1-300 | tail -120
  fi
}
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Notschalter, dabei ein Mitschnitt der echten Leitung (WLAN und Mobilfunk): Zu den Adressen des Ausfall-Versuchs (203.0.113.60, über den
# Proxy .61) darf nichts gehen, auch kein Rest einer alten Verbindung mit der Adresse des VPN. Nach „…anbieter.example“ darf niemand fragen.
vpn() {
  local file=/data/local/tmp/leitung.txt own
  adb root; sleep 2; adb wait-for-device
  adb shell "rm -f $file; for i in radio0 wlan0 eth0; do [ -e /sys/class/net/\$i ] && (nohup tcpdump -i \$i -n -l 'tcp and (host 203.0.113.60 or host 203.0.113.61) or port 53' >> $file 2>/dev/null </dev/null &); done; sleep 2"
  run "vpn$1" 600 DeviceVpnTest "Notschalter: Ohne VPN geht etwas hinaus, oder mit VPN nichts"
  # Gegenprobe: Verbindung und Namensabfrage am VPN vorbei müssen im Mitschnitt stehen, sonst sagt er nichts aus.
  adb shell "echo x | timeout 3 nc 203.0.113.60 81; ping -c 1 -W 2 gegenprobe.example"
  sleep 1
  adb shell pkill tcpdump
  adb pull "$file" "ci-sicher/leitung$1.txt"
  own=$(grep -E "> 203\.0\.113\.6[01]\.|anbieter\.example" "ci-sicher/leitung$1.txt" | grep -v "> 203\.0\.113\.60\.81:")
  echo "Neben dem VPN:"; echo "$own" | head -20
  grep -q "> 203\.0\.113\.60\.81:" "ci-sicher/leitung$1.txt" && grep -q "gegenprobe\.example" "ci-sicher/leitung$1.txt" || { echo "::error::Der Mitschnitt der Leitung funktioniert nicht"; status=1; }
  if [ -n "$own" ]; then
    echo "::error::Beim Ausfall des VPN ging etwas daran vorbei"; status=1
    # Was lief in diesen Minuten? Beide Uhren sind die des Geräts.
    for minute in $(echo "$own" | cut -c1-5 | sort -u); do
      grep -E "^[0-9-]+ $minute:" "ci-sicher/logcat_vpn$1.txt" | grep -E "TestRunner.*(started|failed|finished):|AyuVpn|AyuProxy|AyuTunnel|TestVpn.*(an |aus)" | cut -c1-250 | head -150
    done
  fi
}
# Der Schlüsselspeicher des Geräts antwortet beim Start nicht: Die App muss warten, ohne eine einzige Datei anzufassen, und danach mit allen
# Daten aufgehen. Bis 0.75.0 legte sie einen neuen Schlüssel an und war leer.
keystore() {
  local service=keystore data=/data/data/de.ayutv before after front
  adb root; sleep 2; adb wait-for-device
  [ -n "$(adb shell getprop init.svc.keystore2)" ] && service=keystore2
  files() { adb shell "find $data/databases $data/files $data/shared_prefs -type f | sort | xargs md5sum"; }
  front() { adb shell dumpsys activity activities | grep -m1 -oE "(mResumedActivity|topResumedActivity).*" | grep -oE "de\.ayutv/[A-Za-z.]+"; }
  run "schluessel_anlegen$1" 300 DataAtRestTest "Daten für die Prüfung des Schlüsselspeichers ließen sich nicht anlegen" -e schritt anlegen
  adb shell am force-stop de.ayutv
  before=$(files)
  adb logcat -c
  adb shell stop $service
  adb shell am start -n de.ayutv/.MainActivity
  for _ in $(seq 40); do sleep 1; [ "$(front)" = de.ayutv/.KeyWaitActivity ] && break; done
  front=$(front); sleep 5; after=$(files)
  { set +x; } 2>/dev/null
  adb exec-out screencap -p > "ci-sicher/schluessel$1.png"
  echo "Schlüsselspeicher aus: $front, $(echo "$before" | wc -l) Dateien"
  [ "$front" = de.ayutv/.KeyWaitActivity ] || { echo "::error::Schlüsselspeicher antwortet nicht: Der Hinweis fehlt"; status=1; }
  [ -n "$before" ] && [ "$before" = "$after" ] || { echo "::error::Schlüsselspeicher antwortet nicht: Die App hat Dateien verändert"; diff <(echo "$before") <(echo "$after"); status=1; }
  set -x
  adb shell start $service
  for _ in $(seq 40); do sleep 1; [ "$(front)" = de.ayutv/.MainActivity ] && break; done
  [ "$(front)" = de.ayutv/.MainActivity ] || { echo "::error::Schlüsselspeicher wieder da: Die App geht nicht von selbst auf"; status=1; }
  adb logcat -d -v time > "ci-sicher/logcat_schluessel$1.txt" 2>&1 || true
  run "schluessel_pruefen$1" 300 DataAtRestTest "Nach einem Ausfall des Schlüsselspeichers fehlen Daten" -e schritt pruefen
  # Der Hauptschlüssel liegt zweimal da: Ist eine Fassung weg, gilt die andere.
  run "schluessel_anlegen2$1" 300 DataAtRestTest "Daten für die zweite Fassung des Schlüssels ließen sich nicht anlegen" -e schritt anlegen
  adb shell am force-stop de.ayutv
  adb shell rm $data/shared_prefs/db_key.xml
  run "schluessel_kopie$1" 300 DataAtRestTest "Ohne die erste Fassung des Schlüssels fehlen Daten" -e schritt pruefen
  # Ist er für immer verloren, geht die App leer auf und räumt weg, was niemand mehr öffnen kann.
  run "schluessel_verlieren$1" 300 DataAtRestTest "Der Schlüssel ließ sich nicht löschen" -e schritt verlieren
  run "schluessel_verloren$1" 300 DataAtRestTest "Ohne den Schlüssel startet die App nicht, oder Unlesbares bleibt liegen" -e schritt verloren
}
if [ "$1" = vpn ]; then
  adb install -r app/build/outputs/apk/debug/app-debug.apk
  adb install -r "$test_apk"
  keystore -neu
  vpn -neu
  exit $status
fi
if [ -f previous-debug.apk ]; then
  # Daten in der Vorversion anlegen, dann die neue Version darüber: Alles muss noch da und nichts mehr lesbar sein.
  adb install previous-debug.apk
  adb install -r "$test_apk"
  run anlegen 300 DataAtRestTest "In der Vorversion ließen sich keine Daten anlegen" -e schritt anlegen
  adb install -r app/build/outputs/apk/debug/app-debug.apk
  run update 300 DataAtRestTest "Nach dem Update: Daten lesbar oder verloren" -e schritt pruefen
else
  echo "::warning::Keine Vorversion, nur ohne Update geprüft"
fi
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r "$test_apk"
run ablage 300 DataAtRestTest "Gespeicherte Daten sind lesbar"
run spuren 400 TracesTest "Beim Schließen bleiben Spuren"
run fenster 200 PrivateWindowTest "Der Passwort-Manager des Geräts sieht die Felder der App"
run tunnel 400 TunnelTest "Eigener VPN-Tunnel klappt nicht"
keystore ""
vpn ""
exit $status
