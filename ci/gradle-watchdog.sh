#!/usr/bin/env bash
# Gradle mit Zeitlimit: Hängt der Bau (z. B. KSP oder der Kotlin-Compiler), nach 12 Minuten einmal und nach
# $1 Minuten noch einmal die arbeitenden Threads aller Java-Prozesse ausgeben (zeigt, woran gerechnet oder
# worauf gewartet wird), dann abbrechen. Lehnt der Server für die Bausteine (Maven) ab, weil er überlastet ist, sagt das nichts
# über unseren Code: nach einer Minute noch einmal, höchstens dreimal.
set -u
minutes="$1"; shift
log=$(mktemp)
build() { ./gradlew "$@" > >(tee "$log") 2>&1 & gradle=$!; }
build "$@"
attempt=1
start=$(date +%s)
end=$(( start + minutes * 60 ))
probe=$(( start + 12 * 60 ))

dump() {
  for pid in $(jps -q 2>/dev/null); do
    echo "===== $(jps -l 2>/dev/null | grep "^$pid ") ====="
    # Nur Threads, die mit dem Bau zu tun haben (KSP, Kotlin, Gradle-Worker), ganze Blöcke
    jstack "$pid" 2>/dev/null | awk -v RS= '/devtools\.ksp|jetbrains\.kotlin|Execution worker|WorkerExecutor|androidx\.room/' | head -1500
  done
}

while true; do
  while kill -0 "$gradle" 2>/dev/null; do
    now=$(date +%s)
    if [ "$probe" -gt 0 ] && [ "$now" -ge "$probe" ]; then
      echo "::warning::Bau läuft seit 12 Minuten – Zwischenstand der Threads"
      dump
      probe=0
    fi
    if [ "$now" -ge "$end" ]; then
      echo "::error::Bau nach $minutes Minuten nicht fertig – Thread-Dumps folgen"
      dump
      kill "$gradle" 2>/dev/null
      pkill -f KotlinCompileDaemon 2>/dev/null
      exit 1
    fi
    sleep 20
  done
  wait "$gradle" && exit 0
  code=$?
  if [ "$attempt" -ge 3 ] || ! grep -qE "Received status code (429|50[0-9])" "$log"; then exit "$code"; fi
  echo "::warning::Maven ist überlastet (Versuch $attempt von 3), in einer Minute noch einmal"
  attempt=$((attempt + 1))
  sleep "${MAVEN_PAUSE:-60}"
  build "$@"
done
