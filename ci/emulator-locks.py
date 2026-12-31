#!/usr/bin/env python3
"""Worauf die Fäden des Emulators warten, während er etwas tut. Aufruf (als root): ci/emulator-locks.py <Sekunden> [Suchwort]
Das Netz des Geräts läuft im Hauptfaden des Emulators (der auf Ereignisse wartet: ppoll). Hält ein Kern des Geräts die große Sperre, etwa weil er
gerade ein Bild dekodieren lässt, steht der Hauptfaden so lange an ihr an (futex), und kein Paket kommt durch."""
import collections
import glob
import sys
import time

seconds = float(sys.argv[1]) if len(sys.argv) > 1 else 5.0
wanted = sys.argv[2] if len(sys.argv) > 2 else "qemu-system"
NAMES = {"16": "ioctl", "202": "Sperre", "271": "Ereignis", "7": "Ereignis", "232": "Ereignis", "281": "Ereignis", "running": "rechnet"}


def look(task):
    try:
        with open(task + "/syscall") as f:
            p = f.read().split()
    except OSError:
        return None
    if p[0] == "16":
        return "Gerät" if len(p) > 2 and p[2] == "0xae80" else "ioctl"
    return NAMES.get(p[0], "anderes")


pid = None
for d in glob.glob("/proc/[0-9]*"):
    try:
        with open(d + "/cmdline") as f:
            if wanted in f.read().split("\0")[0]:
                pid = d
    except OSError:
        pass
if not pid:
    sys.exit("Emulator läuft nicht")
seen = collections.defaultdict(collections.Counter)
longest = collections.Counter()  # längste Strecke an der Sperre, je Faden
since = {}
end = time.monotonic() + seconds
rounds = 0
while time.monotonic() < end:
    for task in glob.glob(pid + "/task/*"):
        what = look(task)
        now = time.monotonic()
        if what is None:
            continue
        seen[task][what] += 1
        if what == "Sperre":
            longest[task] = max(longest[task], now - since.setdefault(task, now))
        else:
            since.pop(task, None)
    rounds += 1
    time.sleep(0.002)
print(f"{rounds} Blicke in {seconds:.0f} s auf {len(seen)} Fäden")
for task, count in sorted(seen.items(), key=lambda e: -e[1]["rechnet"]):
    core, waits = count["Gerät"] > 0, count["Ereignis"] > 0
    # Kerne des Geräts, der Hauptfaden (wartet mal auf Ereignisse, mal an der Sperre) und wer sonst viel rechnet.
    if not (core or waits and count["Sperre"] or count["rechnet"] * 10 > rounds):
        continue
    kind = "Kern" if core else "Ereignisse" if waits else "Faden"
    parts = ", ".join(f"{name} {100 * n / rounds:.0f} %" for name, n in count.most_common(5))
    print(f"{kind} {task.split('/')[-1]}: {parts}, längste Zeit an der Sperre {1000 * longest[task]:.0f} ms")
