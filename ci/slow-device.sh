#!/usr/bin/env bash
# Bremst die Prozessorkerne des laufenden Emulators, etwa auf das Tempo eines Fire TV Sticks. Aufruf: ci/slow-device.sh 25 (Prozent)
# Nur die Kerne des Geräts: Das Zeichnen übernimmt im Emulator der Rechner (auf dem Stick der Grafikchip) und bleibt ungebremst.
# Zwei Fehler in 0.74.8 zeigten sich nur auf einem sehr langsamen Gerät – die übrigen Läufe sind dafür zu schnell.
set -e
percent=${1:-25}
pid=$(pgrep -f qemu-system | head -1)
[ -n "$pid" ] || { echo "Emulator läuft nicht"; exit 1; }
measure() { adb shell 's=$(date +%s%N); i=0; while [ $i -lt 300000 ]; do i=$((i+1)); done; e=$(date +%s%N); echo $(((e-s)/1000000)) ms'; }
echo "Rechenprobe vorher: $(measure)"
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
  # Kurze Takte (10 ms): langsam, aber ohne lange Aussetzer.
  echo "$((percent * 100)) 10000" | sudo tee "$group/kern$i/cpu.max" > /dev/null
  echo "$tid" | sudo tee "$group/kern$i/cgroup.threads" > /dev/null
  i=$((i + 1))
done
echo "${#cores[@]} Kerne auf je $percent % gebremst, Rechenprobe danach: $(measure)"
