#!/usr/bin/env python3
"""Was das Testgerät gerade tut, je Kern: womit er beschäftigt ist, welche Geräte ihn unterbrechen, welche Fäden dort laufen. Dauert etwa 6 s."""
import subprocess


def shell(command):
    return subprocess.run(["adb", "shell", command], capture_output=True, text=True, timeout=60).stdout.replace("\r", "")


def cores(text):
    """Je Kern: user+nice, system, frei, irq+softirq, weggenommen."""
    result = {}
    for line in text.splitlines():
        p = line.split()
        if p and p[0].startswith("cpu") and p[0] != "cpu":
            v = [int(x) for x in p[1:9]]
            result[p[0]] = (v[0] + v[1], v[2], v[3] + v[4], v[5] + v[6], v[7])
    return result


def interrupts(text):
    result, count = {}, 0
    for line in text.splitlines():
        p = line.split()
        if not count:
            count = sum(1 for x in p if x.startswith("CPU"))
        elif len(p) > count and p[0].endswith(":") and all(x.isdigit() for x in p[1:count + 1]):
            result[p[0] + " ".join(p[count + 1:])[-40:]] = [int(x) for x in p[1:count + 1]]
    return result


look = "cat /proc/stat; echo ====; cat /proc/interrupts"
before = shell(look).split("====")
threads = shell("top -H -b -q -d 5 -n 2 -m 400 -o PID,TID,CPU,%CPU,CMD -k -%CPU 2>&1")
after = shell(look).split("====")
old, new = cores(before[0]), cores(after[0])
for core in sorted(new):
    d = [b - a for a, b in zip(old[core], new[core])]
    total = max(1, sum(d))
    print(core + ":", ", ".join(f"{name} {100 * v // total} %" for name, v in zip(("rechnet", "System", "frei", "Unterbrechung", "angehalten"), d)))
old, new = interrupts(before[1]), interrupts(after[1])
moved = {k: [b - a for a, b in zip(old.get(k, [0] * len(v)), v)] for k, v in new.items()}
for name, d in sorted(moved.items(), key=lambda e: -sum(e[1]))[:9]:
    print("Unterbrechungen", name, "/".join(map(str, d)))
# Der erste Durchgang zählt seit dem Start des Geräts, der zweite die letzten fünf Sekunden.
rows = [line.split(None, 4) for line in threads.splitlines()]
rows = [r for r in rows if len(r) == 5 and r[0].isdigit()]
rows = rows[len(rows) // 2:]
for r in sorted(rows, key=lambda r: -float(r[3]) if r[3].replace(".", "").isdigit() else 0)[:14]:
    print("Faden", r[4].strip(), "Kern", r[2], r[3], "%")
if not rows:
    print("top:", threads[:400])
