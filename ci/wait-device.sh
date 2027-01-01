#!/usr/bin/env bash
# Wartet, bis Android im Emulator wirklich läuft. „Gestartet“ meldet es schon, während die Dienste noch hochfahren: Am 01.01. stürzte sein Hauptprozess
# eine Sekunde danach ab (in libmemtrack, beim ersten Messen des Speichers) und startete neu, und mitten darin begann die Prüfung schon mit der
# Installation („Can't find service: package“, alles rot). Fertig ist es, wenn derselbe Prozess eine Weile läuft und die Dienste antworten.
steady=${1:-20}
adb wait-for-device
last="" seconds=0
for _ in $(seq 1 300); do
  pid=""
  if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && adb shell pm path android 2>/dev/null | grep -q '^package:' &&
    adb shell am get-current-user 2>/dev/null | grep -q '^[0-9]'; then
    pid=$(adb shell pidof system_server 2>/dev/null | tr -d '\r')
    # Schon hier den Speicher messen lassen, nicht erst mitten in der Prüfung.
    [ "$seconds" = 0 ] && [ -n "$pid" ] && adb shell dumpsys meminfo system_server > /dev/null 2>&1
  fi
  if [ -n "$pid" ] && [ "$pid" = "$last" ]; then seconds=$((seconds + 1)); else
    [ -n "$last" ] && [ "$seconds" -gt 0 ] && echo "Android startet neu (Hauptprozess $last endete nach $seconds s)"
    seconds=0
  fi
  last=$pid
  if [ "$seconds" -ge "$steady" ]; then
    # Was die Werkzeuge beim Start eingestellt haben, ist nach einem Neustart womöglich wieder weg.
    for what in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $what 0.0; done
    echo "Android läuft seit $seconds s (Hauptprozess $pid)"
    exit 0
  fi
  sleep 1
done
echo "::error::Android im Emulator startet nicht (Hauptprozess ${last:-fehlt})"
adb logcat -d -v time '*:F' 2>/dev/null | tail -60
exit 1
