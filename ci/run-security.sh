#!/usr/bin/env bash
# Läuft im gestarteten Emulator: Was die App speichert, ist nicht lesbar (auch nach dem Update von der Vorversion), beim Schließen
# verschwinden die Spuren, und ohne VPN geht nichts hinaus.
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
  fi
}
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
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
run vpn 400 DeviceVpnTest "Notschalter: Ohne VPN geht etwas hinaus, oder mit VPN nichts"
run tunnel 400 TunnelTest "Eigener VPN-Tunnel klappt nicht"
exit $status
