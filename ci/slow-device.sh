#!/usr/bin/env bash
# Bremst die Prozessorkerne des laufenden Emulators, etwa auf das Tempo eines Fire TV Sticks. Aufruf: ci/slow-device.sh 2300 (so viele
# Millisekunden soll die Rechenprobe dauern, ungebremst sind es 550 bis 1000). Immer dasselbe Tempo: Bis zum 26.12. galten 25 % des
# Testrechners, und die sind verschieden schnell (Rechenprobe danach 2200 bis 3400 ms). Derselbe Rundgang war dann mal grün, mal rot.
# Nur die Kerne des Geräts: Das Zeichnen übernimmt im Emulator der Rechner (auf dem Stick der Grafikchip) und bleibt ungebremst. Dafür sorgt
# only-cores.py, denn neue Fäden erben die Bremse. Welche das waren, steht in /tmp/entbremst.txt.
# Zwei Fehler in 0.74.8 zeigten sich nur auf einem sehr langsamen Gerät – die übrigen Läufe sind dafür zu schnell.
set -e
target=${1:-2300}
pid=$(pgrep -f qemu-system | head -1)
[ -n "$pid" ] || { echo "Emulator läuft nicht"; exit 1; }
# Gerechnet wird hier: Das Gerät rechnet mit 32 Bit, „danach“ kamen negative Zeiten heraus. Von drei Messungen die mittlere.
measure() {
  local n
  for n in 1 2 3; do
    adb shell 'date +%s%N; i=0; while [ $i -lt 300000 ]; do i=$((i+1)); done; date +%s%N' | tr -d '\r' | { read -r s; read -r e; echo $(((e - s) / 1000000)); }
  done | sort -n | sed -n 2p
}
before=$(measure)
echo "Rechenprobe vorher: $before ms"
# Ein Kern des Geräts ist ein Faden, der in KVM_RUN steckt (ioctl 0xae80).
declare -A cores
for _ in $(seq 1 40); do
  for task in /proc/"$pid"/task/*; do
    call=$(sudo cat "$task/syscall" 2>/dev/null || true)
    [[ "$call" =~ ^16\ 0x[0-9a-f]+\ 0xae80\  ]] && cores[${task##*/}]=1
  done
  sleep 0.05
done
[ ${#cores[@]} -gt 0 ] || { echo "Keine Kerne gefunden"; exit 1; }
echo "Gebremst werden: $(for tid in "${!cores[@]}"; do cat "/proc/$pid/task/$tid/comm"; done | sort | paste -sd,)"
group=/sys/fs/cgroup/langsam
sudo mkdir -p "$group"
echo "$pid" | sudo tee "$group/cgroup.procs" > /dev/null
i=0
for tid in "${!cores[@]}"; do
  sudo mkdir -p "$group/kern$i"
  echo threaded | sudo tee "$group/kern$i/cgroup.type" > /dev/null
  i=$((i + 1))
done
echo "+cpu" | sudo tee "$group/cgroup.subtree_control" > /dev/null
i=0
for tid in "${!cores[@]}"; do
  echo "$tid" | sudo tee "$group/kern$i/cgroup.threads" > /dev/null
  i=$((i + 1))
done
sudo setsid nohup python3 "$(dirname "$0")/only-cores.py" "$group" "${!cores[@]}" > /tmp/entbremst.txt 2>&1 < /dev/null &
# Kurze Takte (10 ms): langsam, aber ohne lange Aussetzer. In µs je Takt, damit es sich fein genug einstellen lässt.
share=$((10000 * before / target))
for try in 1 2 3 4 5; do
  [ "$share" -lt 500 ] && share=500
  [ "$share" -gt 10000 ] && share=10000
  for ((k = 0; k < ${#cores[@]}; k++)); do echo "$share 10000" | sudo tee "$group/kern$k/cpu.max" > /dev/null; done
  now=$(measure)
  echo "${#cores[@]} Kerne auf je $((share / 100)) % gebremst, Rechenprobe danach: $now ms (Ziel $target ms)"
  # Auf 7 % genau genügt.
  [ $((now * 100)) -ge $((target * 93)) ] && [ $((now * 100)) -le $((target * 107)) ] && break
  share=$((share * now / target))
  [ "$try" = 5 ] && echo "::warning::Gebremstes Gerät: Ziel $target ms nicht genau getroffen (zuletzt $now ms)"
done
pgrep -f only-cores.py > /dev/null || { echo "::error::Die Bremse träfe auch das Zeichnen:"; cat /tmp/entbremst.txt; exit 1; }
