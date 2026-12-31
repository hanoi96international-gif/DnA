#!/usr/bin/env python3
"""Playlist und TV-Guides in der Größe, bei der die App unbedienbar langsam war (Rückmeldung 31.12.2026: M3U mit 17.831 Sendern).

Namen und Gruppen sind erfunden, aber geschmückt wie bei echten Anbietern: Land davor, Qualität dahinter, viele Fassungen desselben Senders.
Wie viele Filme in der Liste des Nutzers stehen, wissen wir nicht; 60.000 sind für eine vollständige Liste eines Anbieters üblich.
"""
import datetime as dt
import gzip
import os
import random
import sys

random.seed(7)
root = os.path.join(sys.argv[1] if len(sys.argv) > 1 else "ci-media", "gross")
os.makedirs(root, exist_ok=True)
CHANNELS, FILMS = 17_831, 60_000
OTHERS = ["UK", "US", "CA", "FR", "IT", "ES", "PT", "NL", "BE", "PL", "TR", "RU", "UA", "RO", "BG", "HU", "CZ", "SK", "EXYU", "AL", "SE", "DK", "NO",
          "FI", "AR", "IR", "KU", "IN", "PK", "AF", "LAT", "MX", "AU", "AFR"]
KINDS = ["SPORT", "NEWS", "KIDS", "KINO", "MUSIC", "DOKU", "REGIONAL", "ENTERTAINMENT", "VIP", "PPV"]
LOOKS = [" HD", " FHD", " 4K", " SD", " HEVC", " ᴿᴬᵂ", " ᵁᴴᴰ ³⁸⁴⁰ᴾ", ""]
PARTS = ["nor", "vik", "tal", "mer", "sol", "ber", "gan", "lis", "ker", "dom", "fal", "rin", "zet", "mol", "pan", "tur", "wes", "hal", "bri", "kon"]


def names(count):
    found = {}
    while len(found) < count:
        name = "".join(random.choice(PARTS) for _ in range(3)).capitalize()
        if random.random() < 0.4:
            name += random.choice([" TV", " Sport", " Kino", " Eins", " Plus"])
        if random.random() < 0.3:
            name += f" {random.randint(1, 9)}"
        found[name] = True
    return list(found)


def variants(land, count, base):
    """count Sender eines Landes: jeder Name in mehreren Fassungen, wie die Anbieter sie führen."""
    out, i = [], 0
    while len(out) < count:
        name = base[i % len(base)]
        for look in random.sample(LOOKS, random.randint(1, 5)):
            if len(out) < count:
                out.append((f"{land}: {name.upper()}{look}", f"{land}| {KINDS[(i // 12) % len(KINDS)]}{' ᴿᴬᵂ' if look == ' ᴿᴬᵂ' else ''}"))
        i += 1
    return out


german, austrian, swiss, greek = names(700), names(160), names(200), names(260)
channels = variants("DE", 1500, german) + variants("AT", 250, austrian + german[:60]) + variants("CH", 300, swiss + german[:80]) + variants("GR", 400, greek)
loose = 1400
each = (CHANNELS - len(channels) - loose) // len(OTHERS)
for land in OTHERS:
    channels += variants(land, each, names(260))
for i in range(CHANNELS - len(channels)):
    channels.append((f"24/7: {random.choice(german).upper()} {i}" if i % 2 else f"I4KI {random.choice(german).upper()} EVENT {i} UHD/4K", f"I4KI WELT {i // 40}"))
assert len(channels) == CHANNELS

with open(os.path.join(root, "liste.m3u"), "w") as f:
    f.write("#EXTM3U\n")
    for i, (name, group) in enumerate(channels):
        f.write(f'#EXTINF:-1 tvg-id="" tvg-name="{name}" tvg-logo="http://203.0.113.9/logo/{i}.png" group-title="{group}",{name}\n')
        f.write(f"http://203.0.113.9:8080/nutzer/kennwort/{100000 + i}\n")
    lands = ["DE", "AT"] + OTHERS
    for i in range(FILMS):
        # Wie beim Anbieter: Kategorie für Kategorie hintereinander.
        group = f"{lands[(i // 200) % len(lands)]}| FILME {KINDS[(i // 200) % len(KINDS)]} {i // 200}"
        f.write(f'#EXTINF:-1 tvg-id="" tvg-name="Film {i}" tvg-logo="http://203.0.113.9/plakat/{i}.jpg" group-title="{group}",{lands[(i // 200) % len(lands)]} - Film Nummer {i} ({1980 + i % 46})\n')
        f.write(f"http://203.0.113.9:8080/movie/nutzer/kennwort/{500000 + i}.mkv\n")

start = dt.datetime.now(dt.timezone.utc).replace(minute=0, second=0, microsecond=0) - dt.timedelta(hours=6)
stamp = lambda t: t.strftime("%Y%m%d%H%M%S +0000")
text = "Eine Beschreibung in der Länge, wie sie in den freien Quellen üblich ist, mit Mitwirkenden, Land und Jahr der Herstellung."


def source(number, land, known, extra):
    """Eine freie Quelle: Sender, die es in der Liste gibt, und viele, die es dort nicht gibt."""
    ids = [(f"{n.replace(' ', '.')}.{land}", n) for n in known + names(extra)]
    with gzip.open(os.path.join(root, f"quelle{number}.xml.gz"), "wt", compresslevel=4) as f:
        f.write('<?xml version="1.0" encoding="UTF-8"?>\n<tv>\n')
        for cid, name in ids:
            f.write(f'<channel id="{cid}"><display-name lang="de">{name}</display-name></channel>\n')
        for cid, _ in ids:
            t = start
            for i in range(150):
                e = t + dt.timedelta(minutes=random.choice([30, 45, 60, 90]))
                f.write(f'<programme start="{stamp(t)}" stop="{stamp(e)}" channel="{cid}"><title lang="de">Sendung {i} auf {cid}</title><desc lang="de">{text}</desc><category lang="de">Unterhaltung</category></programme>\n')
                t = e
        f.write("</tv>\n")


# Reihenfolge wie EpgSources.SOURCES: DE, Deutschland, AT, Österreich, CH, zweimal FAST, GR.
source(0, "de", german[:350], 450)
source(1, "de", german[300:380], 350)
source(2, "at", austrian[:60], 340)
source(3, "at", austrian[50:70], 180)
source(4, "ch", swiss[:90], 310)
source(5, "de", german[380:390], 290)
source(6, "de", german[390:392], 200)
source(7, "gr", greek[:120], 180)
for name in sorted(os.listdir(root)):
    print(name, os.path.getsize(os.path.join(root, name)) // 1024, "KB")
