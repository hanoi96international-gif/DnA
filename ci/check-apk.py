#!/usr/bin/env python3
"""Prüft eine optimierte APK, ohne sie zu starten: Findet jeder Aufruf sein Ziel, und blieb der eigene Code, wie er ist?

R8 optimiert nur die Bausteine der Oberfläche (siehe optimizedParts in app/build.gradle.kts). Würde es dabei etwas wegwerfen, das noch
gebraucht wird, fiele das erst auf dem Fernseher auf, und zwar als Absturz an genau dieser Stelle. Hier fällt es beim Bauen auf.

  check-apk.py <app.apk> <android.jar>                  jeder Verweis der App auf Klassen, Methoden und Variablen hat ein Ziel
  check-apk.py <app.apk> <android.jar> <ohne-r8.apk>    zusätzlich: Klassen außerhalb der optimierten Bausteine sind vollständig
  check-apk.py <app.apk> <android.jar> --tests <test.apk>   jeder Verweis der Gerätetests auf die App hat dort ein Ziel. R8 kennt die Tests
                                                        nicht: Was nur sie brauchen, wirft es weg, und das fiel erst im Emulator auf (30.12.)

Immer auch: Keine eigene Methode ist so lang, dass Android sie nie übersetzt (LONGEST).
"""
import os
import re
import struct
import sys
import zipfile

# Dort steht, was R8 bearbeitet.
BUILD_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "build.gradle.kts")
# Vom Übersetzer erzeugte Hilfsklassen: Ihre Nummern wechseln von Bau zu Bau.
GENERATED = re.compile(r"\$\$(ExternalSynthetic|Lambda|InternalSynthetic)|-\$\$|^L[^;]*\$\$SyntheticLambda")


# So viele Befehlseinheiten übersetzt Android höchstens (ART, IsHugeMethod). Längere Methoden überspringt es beim Installieren und auch beim Laufen: Sie
# bleiben für immer langsam, und nichts meldet es. Die Ton-Schleife war am 01.01. bei 9860.
LONGEST = 10000


class Dex:
    def __init__(self, data):
        self.lengths = {}
        self.b = data
        word = lambda at: struct.unpack_from("<I", data, at)[0]
        self.strings_n, self.strings_at = word(56), word(60)
        self.types_n, self.types_at = word(64), word(68)
        self.protos_n, self.protos_at = word(72), word(76)
        self.fields_n, self.fields_at = word(80), word(84)
        self.methods_n, self.methods_at = word(88), word(92)
        self.classes_n, self.classes_at = word(96), word(100)
        self.word = word
        self.strings = [None] * self.strings_n

    def string(self, i):
        if self.strings[i] is None:
            at = self.word(self.strings_at + 4 * i)
            while self.b[at] & 0x80:
                at += 1
            at += 1
            self.strings[i] = self.b[at:self.b.index(b"\0", at)].decode("utf-8", "replace")
        return self.strings[i]

    def type(self, i):
        return self.string(self.word(self.types_at + 4 * i))

    def types(self, at):
        return [self.type(struct.unpack_from("<H", self.b, at + 4 + 2 * k)[0]) for k in range(self.word(at))] if at else []

    def proto(self, i):
        _, result, params = struct.unpack_from("<III", self.b, self.protos_at + 12 * i)
        return "(" + "".join(self.types(params)) + ")" + self.type(result)

    def method(self, i):
        owner, proto, name = struct.unpack_from("<HHI", self.b, self.methods_at + 8 * i)
        return self.type(owner), self.string(name) + self.proto(proto)

    def field(self, i):
        owner, kind, name = struct.unpack_from("<HHI", self.b, self.fields_at + 8 * i)
        return self.type(owner), self.string(name) + ":" + self.type(kind)

    def leb(self, at):
        value = shift = 0
        while True:
            x = self.b[at]
            at += 1
            value |= (x & 0x7F) << shift
            shift += 7
            if not x & 0x80:
                return value, at

    def classes(self):
        """name -> (Oberklasse, Schnittstellen, Methoden, Variablen)"""
        for i in range(self.classes_n):
            name, _, parent, interfaces, _, _, data, _ = struct.unpack_from("<IIIIIIII", self.b, self.classes_at + 32 * i)
            methods, fields = set(), set()
            if data:
                counts, at = [], data
                for _ in range(4):
                    n, at = self.leb(at)
                    counts.append(n)
                for n in counts[:2]:
                    index = 0
                    for _ in range(n):
                        step, at = self.leb(at)
                        _, at = self.leb(at)
                        index += step
                        fields.add(self.field(index)[1])
                for n in counts[2:]:
                    index = 0
                    for _ in range(n):
                        step, at = self.leb(at)
                        _, at = self.leb(at)
                        code, at = self.leb(at)
                        index += step
                        owner, what = self.method(index)
                        methods.add(what)
                        if code:
                            self.lengths[f"{owner}->{what}"] = self.word(code + 12)
            yield self.type(name), (self.type(parent) if parent != 0xFFFFFFFF else None, self.types(interfaces), methods, fields)


class Apk:
    def __init__(self, path):
        self.classes, self.dexes = {}, []
        with zipfile.ZipFile(path) as z:
            for name in sorted(n for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n)):
                dex = Dex(z.read(name))
                self.dexes.append(dex)
                for owner, content in dex.classes():
                    self.classes.setdefault(owner, content)

    def missing(self, platform):
        """Verweise auf Klassen, Methoden und Variablen der App, die es nicht (mehr) gibt."""
        found, self.platform = set(), platform
        for dex in self.dexes:
            for i in range(dex.types_n):
                name = dex.type(i).lstrip("[")
                if name.startswith("L") and name not in self.classes and name not in platform:
                    found.add(name)
            for n, read, part in ((dex.methods_n, dex.method, 2), (dex.fields_n, dex.field, 3)):
                for i in range(n):
                    owner, what = read(i)
                    if owner in self.classes and owner not in platform and not self.has(owner, what, part, set()):
                        found.add(f"{owner}->{what}")
        return found

    def has(self, owner, what, part, seen):
        if owner is None or owner in seen:
            return False
        seen.add(owner)
        content = self.classes.get(owner)
        # Von Android geerbt: Das steht nicht in der App. (Für Klassen neuer Android-Fassungen legt R8 leere Platzhalter an, damit ältere
        # Geräte nicht darüber stolpern; benutzt wird die echte.)
        if content is None or owner in self.platform:
            return owner != "Ljava/lang/Object;" or part == 2 and what.split("(")[0] in OBJECT
        # Konstruktoren erbt niemand: Sie stehen in der Klasse selbst oder gar nicht.
        if part == 2 and what.startswith("<init>("):
            return what in content[part]
        return what in content[part] or any(self.has(x, what, part, seen) for x in [content[0], *content[1]])


# Angaben nur für den Compiler; sie fehlen in jeder App.
COMPILE_ONLY = "Lkotlin/annotations/jvm/"
OBJECT = {"equals", "hashCode", "toString", "getClass", "notify", "notifyAll", "wait", "clone", "finalize", "<init>"}


def platform_classes(jar):
    with zipfile.ZipFile(jar) as z:
        return {"L" + n[:-6] + ";" for n in z.namelist() if n.endswith(".class")}


def optimized_parts():
    text = open(BUILD_FILE, encoding="utf-8").read()
    block = re.search(r"val optimizedParts = listOf\((.*?)\)", text, re.S)
    parts = re.findall(r'"([\w.]+)\.\*\*"', block.group(1)) if block else []
    if not parts:
        sys.exit("optimizedParts nicht gefunden (app/build.gradle.kts)")
    return tuple("L" + p.replace(".", "/") + "/" for p in parts)


def check_tests(app, platform, path):
    tests = Apk(path)
    own = len(tests.classes)
    # Auf dem Gerät liegen beide zusammen, die der Tests zuerst.
    for name, content in app.classes.items():
        tests.classes.setdefault(name, content)
    # Fehlt eine ganze Klasse, zählt nur, was aus der App kommen müsste. Testbibliotheken nennen auch solche, die es hier nicht gibt.
    ours = optimized_parts() + ("Lde/ayutv/",)
    bad = sorted(m for m in tests.missing(platform) if "->" in m or m.startswith(ours) and not m.startswith(COMPILE_ONLY))
    print(f"{os.path.basename(path)}: {own} Klassen")
    for line in bad[:60]:
        print(f"Die App hat das nicht (mehr), ein Gerätetest braucht es: {line}")
    print(f"{len(bad)} Lücken" if bad else "Alle Aufrufe der Gerätetests haben ein Ziel.")
    sys.exit(1 if bad else 0)


def main():
    if len(sys.argv) == 5 and sys.argv[3] == "--tests":
        return check_tests(Apk(sys.argv[1]), platform_classes(sys.argv[2]), sys.argv[4])
    if len(sys.argv) not in (3, 4):
        sys.exit(__doc__)
    app, platform = Apk(sys.argv[1]), platform_classes(sys.argv[2])
    methods = sum(len(c[2]) for c in app.classes.values())
    print(f"{os.path.basename(sys.argv[1])}: {len(app.dexes)} dex, {len(app.classes)} Klassen, {methods} Methoden")
    missing, parts = app.missing(platform), optimized_parts()
    bad = []
    if len(sys.argv) == 4:
        plain = Apk(sys.argv[3])
        # Manche Bibliothek nennt Klassen, die es nur auf anderen Geräten gibt: Was schon ohne R8 kein Ziel hat, ist kein Fehler von R8.
        missing -= plain.missing(platform)
        for name, (_, _, wanted, _) in sorted(plain.classes.items()):
            if name.startswith(parts) or GENERATED.search(name):
                continue
            if name not in app.classes:
                bad.append(f"Klasse fehlt: {name}")
                continue
            gone = {m for m in wanted - app.classes[name][2] if not re.match(r"(lambda\$|access\$|\$)", m) and "$$" not in m}
            bad += [f"Methode fehlt: {name}->{m}" for m in sorted(gone)]
        touched = sum(1 for n in plain.classes if n.startswith(parts))
        print(f"Bausteine der Oberfläche: {touched} -> {sum(1 for n in app.classes if n.startswith(parts))} Klassen")
    else:
        # Ohne Vergleich nur, was sicher zur App gehört: Lücken in vorhandenen Klassen und fehlende Klassen der optimierten Bausteine.
        missing = {m for m in missing if "->" in m or m.startswith(parts) and not m.startswith(COMPILE_ONLY)}
    bad = [f"Ziel fehlt: {m}" for m in sorted(missing)] + bad
    lengths = {m: n for dex in app.dexes for m, n in dex.lengths.items() if m.startswith("Lde/ayutv/")}
    longest = sorted(lengths.items(), key=lambda x: -x[1])
    print("Die längsten eigenen Methoden: " + ", ".join(f"{m.split('(')[0]} {n}" for m, n in longest[:3]))
    bad = [f"Zu lang, Android übersetzt sie nie ({n} von höchstens {LONGEST} Befehlseinheiten): {m}" for m, n in longest if n > LONGEST] + bad
    for line in bad[:60]:
        print(line)
    print(f"{len(bad)} Lücken" if bad else "Alle Aufrufe haben ein Ziel.")
    sys.exit(1 if bad else 0)


main()
