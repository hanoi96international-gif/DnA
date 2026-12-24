#!/usr/bin/env bash
# Läuft im gestarteten Emulator: zufällige Tasten der Fernbedienung quer durch die App (RandomKeysTest).
set -x
mkdir -p ci-keys
adb wait-for-device
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
status=0
# Jeder Lauf beginnt mit der App frisch gestartet, aber mit dem Stand (Einstellungen, Verlauf) des vorigen.
for run in "1" "2 -e schwach 1" "3" "4 -e schwach 1"; do
  seed=${run%% *}
  adb logcat -c
  timeout 420 adb shell am instrument -w -e class de.ayutv.RandomKeysTest -e sekunden 180 -e seed $run de.ayutv.test/androidx.test.runner.AndroidJUnitRunner > "ci-keys/lauf_$seed.txt"
  adb logcat -d -v time > "ci-keys/logcat_$seed.txt" 2>&1 || true
  { set +x; } 2>/dev/null
  echo "== Lauf $seed"
  grep -E "AyuKeys" "ci-keys/logcat_$seed.txt" | cut -c1-400 | tail -40
  if ! grep -q "^OK (" "ci-keys/lauf_$seed.txt"; then
    echo "::error::Zufällige Tasten, Lauf $seed: Absturz oder Hänger"
    tail -20 "ci-keys/lauf_$seed.txt"
    grep -E "AndroidRuntime|ANR in|Fatal signal|DEBUG  " "ci-keys/logcat_$seed.txt" | tail -60
    status=1
  fi
  set -x
  adb exec-out screencap -p > "ci-keys/ende_$seed.png"
  adb shell am force-stop de.ayutv
done
exit $status
