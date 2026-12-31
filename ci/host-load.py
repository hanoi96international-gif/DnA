#!/usr/bin/env python3
"""Was der Testrechner tut, während im Emulator etwas läuft: welche Fäden des Emulators und welche Programme wie viel rechnen, ob der Rechner
selbst ausgebremst wird (steal) und wie lange die gebremsten Kerne angehalten waren. Aufruf: ci/host-load.py <Sekunden je Messung> [Suchwort]
Eine Zeile je Messung, bis das Programm beendet wird."""
import glob
import os
import sys
import time

TICK = os.sysconf("SC_CLK_TCK")
step = float(sys.argv[1]) if len(sys.argv) > 1 else 5.0
wanted = sys.argv[2] if len(sys.argv) > 2 else "qemu-system"


def stat(path):
    """Name, gerechnete Zeit und Zustand aus einer stat-Datei."""
    with open(path) as f:
        text = f.read()
    name = text[text.index("(") + 1:text.rindex(")")]
    rest = text[text.rindex(")") + 2:].split()
    return name, int(rest[11]) + int(rest[12]), rest[0]


def look():
    threads, programs, stopped = {}, {}, {}
    for d in glob.glob("/proc/[0-9]*"):
        pid = d[6:]
        try:
            name, ticks, _ = stat(d + "/stat")
            programs[pid] = (name, ticks)
            with open(d + "/cmdline") as f:
                if wanted not in f.read().split("\0")[0]:
                    continue
            for t in glob.glob(d + "/task/*"):
                name, ticks, _ = stat(t + "/stat")
                threads[t] = (name, ticks)
        except (OSError, ValueError):
            pass  # inzwischen beendet
    for path in glob.glob("/sys/fs/cgroup/langsam/kern*/cpu.stat"):
        try:
            with open(path) as f:
                stopped[path.split("/")[-2]] = int(dict(line.split() for line in f).get("throttled_usec", 0))
        except (OSError, ValueError):
            pass
    with open("/proc/stat") as f:
        cpu = [int(v) for v in f.readline().split()[1:]]
    return time.monotonic(), threads, programs, stopped, cpu


def top(now, before, seconds, most):
    used = {}
    for key, (name, ticks) in now.items():
        used[name] = used.get(name, 0) + ticks - before.get(key, (name, 0 if key in before else ticks))[1]
    best = sorted(used.items(), key=lambda e: -e[1])[:most]
    return ", ".join(f"{name} {100 * t / TICK / seconds:.0f} %" for name, t in best if t > 0) or "nichts"


last = look()
while True:
    time.sleep(step)
    now = look()
    seconds = now[0] - last[0]
    cpu = [a - b for a, b in zip(now[4], last[4])]
    total = max(1, sum(cpu[:8]))
    halted = [f"{100 * (v - last[3].get(k, v)) / 1e6 / seconds:.0f}" for k, v in sorted(now[3].items())]
    print(
        time.strftime("%H:%M:%S"), f"Rechner frei {100 * (cpu[3] + cpu[4]) / total:.0f} %, weggenommen {100 * cpu[7] / total:.0f} %",
        f"Kerne angehalten {'/'.join(halted) or '-'} %", "Emulator: " + top(now[1], last[1], seconds, 9),
        "Programme: " + top(now[2], last[2], seconds, 4), sep=" | ", flush=True,
    )
    last = now
