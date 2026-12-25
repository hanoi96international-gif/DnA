#!/usr/bin/env python3
"""Gibt es die Dateien noch, die sich die App aus dem Internet holt? Im Dezember 2026 hatte ein Dienst seine TV-Guide-Listen umbenannt;
aufgefallen ist es erst, als bei Sport-Sendern das Programm nicht mehr stimmte. Meldet Warnungen, bricht den Lauf nie ab: Ein Dienst,
der gerade klemmt, ist kein Fehler dieser Änderung. Adressen stehen nicht im Protokoll, nur Quelltextdatei und laufende Nummer."""
import base64
import concurrent.futures
import datetime
import pathlib
import re
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
MAIN = ROOT / "app/src/main/java/de/ayutv"
KEY = bytes(int(b, 16) for b in re.findall(r"0x([0-9A-Fa-f]{2})", re.search(r"byteArrayOf\(.*", (MAIN / "data/parse/Hid.kt").read_text())[0]))


def plain(text):
    def show(m):
        data = base64.b64decode(m[1] + "=" * (-len(m[1]) % 4))
        return '"' + bytes(b ^ KEY[i % len(KEY)] for i, b in enumerate(data)).decode("utf-8", "replace") + '"'
    return re.sub(r'Hid\.s\("([^"]*)"\)', show, text)


def source(name):
    return plain(next(MAIN.rglob(name)).read_text())


def constant(text, name):
    return re.search(name + r'\s*=\s*"([^"]+)"', text)[1]


def addresses():
    guide = source("EpgSources.kt")
    for base, file in re.findall(r'Source\((?:(\w+) \+ )?"([^"]+)"', guide):
        yield "EpgSources", (constant(guide, base) if base else "") + file
    ocr = source("SubtitleOcr.kt")
    yield "SubtitleOcr", constant(ocr, "BASE") + "/" + constant(ocr, "MODEL")
    translator = source("OnDeviceTranslator.kt")
    for file in re.findall(r'OpusMtModel\.\w+ to "([^"]+)"', translator):
        yield "OnDeviceTranslator", constant(translator, "BASE") + "/opus-mt-en-de/resolve/main/" + file
    scores = source("LiveScores.kt")
    today = datetime.date.today()
    season = today.year if today.month >= 7 else today.year - 1
    league = constant(scores, r"private val base: String")
    for path in ("getmatchdata/bl1", f"getbltable/bl1/{season}", f"getavailableteams/bl1/{season}"):
        yield "LiveScores", f"{league}/{path}"
    world = constant(scores, r"private val intlBase: String")
    for path in ("ger.1/teams", f"uefa.champions/scoreboard?dates={today:%Y%m%d}"):
        yield "LiveScores", f"{world}/apis/site/v2/sports/soccer/{path}"
    yield "NationalTeams", re.search(r'"(https://[^"$]+)\$it\.png"', source("NationalTeams.kt"))[1] + "de.png"


def check(url):
    request = urllib.request.Request(url, headers={"User-Agent": "DnA-TV", "Range": "bytes=0-255"})
    for attempt in range(2):
        try:
            with urllib.request.urlopen(request, timeout=15) as answer:
                return None if answer.read(64) else "leer"
        except urllib.error.HTTPError as e:
            # Zu viele Abrufe oder gesperrt für Rechenzentren: Die Datei gibt es.
            return f"HTTP {e.code}" if e.code in (404, 410) else None
        except Exception as e:
            problem = type(e).__name__
    return problem


jobs = list(addresses())
assert len(jobs) > 12, "Adressen im Quelltext nicht gefunden"
with concurrent.futures.ThreadPoolExecutor(8) as pool:
    results = list(pool.map(lambda job: check(job[1]), jobs))
for number, ((name, _), problem) in enumerate(zip(jobs, results), 1):
    if problem:
        print(f"::warning::{name}: Adresse {number} von {len(jobs)} antwortet nicht mehr richtig ({problem})")
print(f"{len(jobs)} Adressen geprüft, {sum(1 for r in results if r)} auffällig")
