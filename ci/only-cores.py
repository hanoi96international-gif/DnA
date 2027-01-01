#!/usr/bin/env python3
"""Hält die Bremse (slow-device.sh) bei den Kernen des Geräts. Aufruf: only-cores.py <Gruppe> <Faden eines Kerns>…

Ein neuer Faden erbt die Gruppe dessen, der ihn anlegt. Öffnet eine App eine Zeichenfläche oder einen Decoder, legt ein Kern des Geräts im Emulator die Fäden dafür
an. So teilten sich bis zum 01.01. der Grafikchip und der Decoder des Geräts das knappe Viertel, das diesem Kern blieb: Ein Bild zu zeichnen dauerte 1,1 s und das erste
bis zu 4 s, ungebremst 0,17 s. Kein Gerät ist so gebaut, und gemeint war nur das Rechnen. Die Kerne bleiben gebremst, alles andere kommt gleich wieder heraus.

Je herausgeholtem Faden eine Zeile. Endet mit dem Emulator."""
import glob
import sys
import time


def name(tid):
    try:
        with open(f"/proc/{tid}/comm") as f:
            return f.read().strip()
    except OSError:
        return "schon zu Ende"


def strangers(group, cores):
    """Fäden in den gebremsten Gruppen, die kein Kern sind: (Gruppe des Kerns, Faden)."""
    for path in sorted(glob.glob(group + "/kern*/cgroup.threads")):
        with open(path) as f:
            for tid in f.read().split():
                if tid not in cores:
                    yield path.split("/")[-2], tid


def free(group, cores):
    moved = 0
    for core, tid in list(strangers(group, cores)):
        try:
            with open(group + "/cgroup.threads", "w") as f:
                f.write(tid)
        except ProcessLookupError:
            continue  # inzwischen beendet
        print(time.strftime("%H:%M:%S"), core, tid, name(tid), flush=True)
        moved += 1
    return moved


def main(group, cores):
    while any(glob.glob(f"/proc/{core}") for core in cores):
        free(group, cores)
        time.sleep(0.02)


if __name__ == "__main__":
    main(sys.argv[1].rstrip("/"), set(sys.argv[2:]))
