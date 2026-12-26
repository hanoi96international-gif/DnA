#!/usr/bin/env python3
"""Liest eine Aufzeichnung der Bildausgabe (atrace gfx view) und zeigt, was während des längsten Wartens auf ein freies Bild
(dequeueBuffer im Zeichen-Faden der App) geschah: Wer wartete, was tat surfaceflinger, welches Fenster wurde seine Bilder nicht los?
Aufruf: frame-stall.py <Datei>"""
import collections
import re
import sys

LINE = re.compile(r"^\s*(.+?)-(\d+)\s+(?:\(\s*[\d-]+\)\s+)?\[\d+\].*?\s(\d+\.\d+): tracing_mark_write: (.*)$")

# Warum surfaceflinger ein fertiges Bild liegen lässt (BufferQueueLayer/BufferLayer, Android 11), so wie es in der Aufzeichnung steht.
REASONS = ("!frameIsAvailable", "frameIsAvailable", "!fenceHasSignaled()", "!layer->shouldPresentNow()", "sync point")


def read(path):
    slices, counters, names, open_ = [], [], {}, collections.defaultdict(list)
    for line in open(path, encoding="utf-8", errors="replace"):
        m = LINE.match(line)
        if not m:
            # Erst ab hier zeichnen alle Kerne auf. Was vorher begann, hat sein Ende womöglich verloren und gälte sonst als „offen“.
            if "buffer started" in line:
                open_.clear()
            continue
        task, tid, at, mark = m[1].strip(), int(m[2]), float(m[3]), m[4]
        names[tid] = task
        if mark.startswith("B|"):
            open_[tid].append((at, mark.split("|", 2)[-1]))
        elif mark.startswith("E") and open_[tid]:
            start, name = open_[tid].pop()
            slices.append((start, at, task, tid, len(open_[tid]), name))
        elif mark.startswith("C|"):
            parts = mark.split("|")
            counters.append((at, task, "|".join(parts[2:-1]), parts[-1]))
    # Noch offen, als die Aufzeichnung endete.
    end = max([s[1] for s in slices] + [c[0] for c in counters] + [0.0])
    for tid, stack in open_.items():
        for depth, (start, name) in enumerate(stack):
            slices.append((start, end, names[tid], tid, depth, name + " (offen)"))
    return sorted(slices), counters


def main():
    slices, counters = read(sys.argv[1])
    print(f"{len(slices)} Abschnitte, {len(counters)} Zähler")
    waits = [s for s in slices if "dequeueBuffer" in s[5] and s[1] - s[0] > 0.5]
    if not waits:
        print("kein Warten über 0,5 s in der Aufzeichnung")
        return
    for s in sorted(waits)[:12]:
        print(f"gewartet: {s[1] - s[0]:.2f} s ab {s[0]:.3f} · {s[2]}-{s[3]} · {s[5][:120]}")
    worst = max(waits, key=lambda s: s[1] - s[0])
    a, b = worst[0] - 0.6, worst[1] + 0.3
    inside = [s for s in slices if s[1] > a and s[0] < b]
    print(f"-- {a:.3f} bis {b:.3f}: lange Abschnitte")
    for s in [s for s in inside if s[1] - s[0] > 0.1][:60]:
        print(f"  {s[0] - worst[0]:+.3f} s {s[1] - s[0]:.3f} s  {s[2]}-{s[3]}  {'  ' * s[4]}{s[5][:110]}")
    flinger = [s for s in inside if s[2] == "surfaceflinger"]
    print("-- surfaceflinger je halbe Sekunde")
    at = a
    while at < b:
        names = collections.Counter(re.sub(r"\d+", "N", s[5])[:60] for s in flinger if at <= s[0] < at + 0.5)
        print(f"  {at - worst[0]:+.1f} s: " + (", ".join(f"{n}×{c}" for n, c in names.most_common(14)) or "nichts"))
        at += 0.5
    kept = [s for s in flinger if s[1] > worst[0] and s[0] < worst[1]]
    print("-- so oft ließ surfaceflinger dabei ein fertiges Bild liegen: " + ", ".join(
        f"{r}×{sum(s[5] == r if r != 'sync point' else r in s[5] for s in kept)}" for r in REASONS))
    print("-- Bilder in der Warteschlange (Fenster der App)")
    last = {}
    shown = 0
    for t, _, name, value in counters:
        if "ayutv" not in name or t > b:
            continue
        if last.get(name) != value and t >= a and shown < 90:
            print(f"  {t - worst[0]:+.3f} s {name[-90:]} = {value}")
            shown += 1
        last[name] = value
    print("-- zuletzt: " + "; ".join(f"{n[-70:]}={v}" for n, v in last.items())[:1500])


main()
