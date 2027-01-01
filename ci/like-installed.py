#!/usr/bin/env python3
"""Macht aus der Testfassung eine App, die Android so behandelt wie die des Nutzers.

Aufruf: like-installed.py app-debug.apk ausgabe.apk

Die Testfassung trägt „debuggable“, weil zwei Prüfskripte ihre Dateien mit „run-as“ abholen. Für solche Apps lässt Android allen vorübersetzten Code liegen und
beginnt bei jedem Start mit dem Auslegen Befehl für Befehl. Auf dem gebremsten Gerät übersetzte es deshalb mitten in der Wiedergabe die Ton-Schleife (01.01., bis
zu neunmal in 80 s), obwohl ci/run-slow-device.sh die ganze App vorher hatte übersetzen lassen: Gemessen wurde ein Gerät, das es so nicht gibt.

Geändert wird nur diese eine Angabe im Manifest, danach wird neu signiert. Der Code ist Byte für Byte derselbe.
"""
import glob
import os
import struct
import subprocess
import sys
import tempfile
import zipfile

DEBUGGABLE = 0x0101000F
STRINGS, RESOURCES, START = 0x0001, 0x0180, 0x0102


def switch_off(manifest):
    """Setzt android:debuggable im übersetzten Manifest auf falsch und ergibt es mit der Zahl der Stellen."""
    data = bytearray(manifest)
    kind, head, size = struct.unpack_from("<HHI", data, 0)
    if kind != 0x0003 or size != len(data):
        sys.exit("Das ist kein übersetztes Manifest")
    at, ids, changed = head, [], 0
    while at < len(data):
        kind, head, size = struct.unpack_from("<HHI", data, at)
        if kind == RESOURCES:
            ids = list(struct.unpack_from(f"<{(size - head) // 4}I", data, at + head))
        elif kind == START:
            start, each, count = struct.unpack_from("<HHH", data, at + head + 8)
            for i in range(count):
                a = at + head + start + i * each
                name = struct.unpack_from("<I", data, a + 4)[0]
                if name < len(ids) and ids[name] == DEBUGGABLE:
                    # Ein Wahrheitswert (0x12): -1 = ja, 0 = nein.
                    if data[a + 15] != 0x12:
                        sys.exit("debuggable ist kein einfacher Wert")
                    struct.pack_into("<I", data, a + 16, 0)
                    changed += 1
        at += size
    return bytes(data), changed


def tool(name):
    found = sorted(glob.glob(os.path.join(os.environ["ANDROID_HOME"], "build-tools", "*", name)), key=lambda p: [int(x) if x.isdigit() else 0 for x in p.split(os.sep)[-2].split(".")])
    return found[-1] if found else sys.exit(f"{name} fehlt (build-tools)")


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    source, target = sys.argv[1:]
    with tempfile.TemporaryDirectory() as tmp:
        plain = os.path.join(tmp, "plain.apk")
        with zipfile.ZipFile(source) as old, zipfile.ZipFile(plain, "w") as new:
            for entry in old.infolist():
                if entry.filename.startswith("META-INF/") and entry.filename.rsplit(".", 1)[-1] in ("SF", "RSA", "MF"):
                    continue
                content = old.read(entry)
                if entry.filename == "AndroidManifest.xml":
                    content, changed = switch_off(content)
                    if changed != 1:
                        sys.exit(f"debuggable steht {changed}-mal im Manifest, erwartet einmal")
                info = zipfile.ZipInfo(entry.filename, entry.date_time)
                info.compress_type = entry.compress_type
                info.external_attr = entry.external_attr
                new.writestr(info, content, compresslevel=1)
        subprocess.run([tool("zipalign"), "-f", "-p", "4", plain, target], check=True)
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    # Ohne die Signatur v4: Liegt deren Datei (.idsig) daneben, installiert adb die App stückweise („Incremental Install“) und Android liest sie beim Laufen nach. So kommt
    # sie bei niemandem auf das Gerät, und der vorübersetzte Code galt auch nicht (01.01., 53192892454).
    subprocess.run([tool("apksigner"), "sign", "--v4-signing-enabled", "false", "--ks", os.path.join(root, "signing", "ayutv.keystore"), "--ks-pass", "pass:android", target], check=True)
    if os.path.exists(target + ".idsig"):
        sys.exit(f"{target}.idsig liegt noch da: adb würde stückweise installieren")
    print(f"{os.path.basename(target)}: nicht mehr debuggable")


main()
