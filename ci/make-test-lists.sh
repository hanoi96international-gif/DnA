#!/usr/bin/env bash
# Playlist und TV-Guide zu den Testfilmen (make-test-media.sh). Der TV-Guide beginnt zwei Stunden vor jetzt, deshalb entsteht er
# in jedem Auftrag neu, kurz vor der Prüfung. Braucht nur Python.
set -euo pipefail
cd "${1:-ci-media}"
[ -s hd50.ts ] || { echo "::error::Die Testfilme fehlen (Auftrag „media“)"; exit 1; }

# Eine eigene Liste, damit der Rundgang ihn nicht auch noch durchgeht.
cat > ohne_ton.m3u <<'M3U'
#EXTM3U
#EXTINF:-1 group-title="Test HD",HD ohne Ton 50fps
http://10.0.2.2:8000/hd50_ohne_ton.ts
M3U

cat > playlist.m3u <<'M3U'
#EXTM3U url-tvg="http://10.0.2.2:8000/epg.xml"
#EXTINF:-1 tvg-id="hd.test" tvg-chno="1" group-title="Test HD",HD Test 50fps
http://10.0.2.2:8000/hd50.ts
#EXTINF:-1 tvg-id="uhd.test" tvg-chno="2" group-title="Test 4K",UHD Test HEVC
http://10.0.2.2:8000/uhd.ts
#EXTINF:-1 tvg-id="hls.test" tvg-chno="3" group-title="Test HD",HLS Test
http://10.0.2.2:8000/hls/index.m3u8
#EXTINF:-1 tvg-chno="4" group-title="Test Ton",Atmos Ton Test
http://10.0.2.2:8000/atmos.ts
#EXTINF:-1 tvg-chno="5" group-title="Test Ton",EAC3 Ton Test
http://10.0.2.2:8000/eac3.ts
#EXTINF:-1 tvg-chno="6" group-title="Test HD",Wackelige Leitung
http://10.0.2.2:8000/flaky.ts
#EXTINF:-1 tvg-chno="7" group-title="Test HD",Hängende Leitung
http://10.0.2.2:8000/stall.ts
#EXTINF:-1 tvg-chno="8" group-title="Test Untertitel",DVB Untertitel Test
http://10.0.2.2:8000/dvbsub.ts
#EXTINF:-1 tvg-chno="9" group-title="Test Ton",Ton setzt aus
http://10.0.2.2:8000/tongap.ts
#EXTINF:-1 tvg-chno="10" group-title="Test Ton",Tonspur setzt aus
http://10.0.2.2:8000/tonspur.ts
#EXTINF:-1 tvg-chno="11" group-title="Test Ton",HLS Ton getrennt
http://10.0.2.2:8000/hls_ton/master.m3u8
#EXTINF:-1 group-title="Filme Test",Testfilm (2024)
http://10.0.2.2:8000/movie/test/test/1001.mkv
#EXTINF:-1 group-title="Tontest",Tontest TrueHD 5.1 (2025)
http://10.0.2.2:8000/movie/test/test/1002.mkv
#EXTINF:-1 group-title="Tontest",Tontest DTS 5.1 erzeugt (2025)
http://10.0.2.2:8000/dts.mkv
#EXTINF:-1 group-title="Tontest",Tontest DTS-HD MA (2025)
http://10.0.2.2:8000/movie/test/test/2001.mkv
#EXTINF:-1 group-title="Tontest",Tontest DTS-X (2025)
http://10.0.2.2:8000/movie/test/test/2002.mkv
#EXTINF:-1 group-title="Tontest",Tontest DTS echt (2025)
http://10.0.2.2:8000/movie/test/test/2003.mkv
#EXTINF:-1 group-title="Filme Test",Stummfilm ohne Untertitel (2023)
http://10.0.2.2:8000/movie/test/test/1003.mkv
#EXTINF:-1 group-title="Filme Test",Bilduntertitel Test (2024)
http://10.0.2.2:8000/movie/test/test/1004.mkv
#EXTINF:-1 group-title="Filme Test",Avitest XviD mit MP3 (2003)
http://10.0.2.2:8000/movie/test/test/3001.avi
#EXTINF:-1 group-title="Filme Test",Avitest DivX 3 mit AC3 (2001)
http://10.0.2.2:8000/movie/test/test/3002.avi
#EXTINF:-1 group-title="Filme Test",Avitest H264 mit AC3 5.1 (2008)
http://10.0.2.2:8000/movie/test/test/3003.avi
#EXTINF:-1 group-title="Filme Test",Avitest ohne Verzeichnis (2004)
http://10.0.2.2:8000/movie/test/test/3004.avi
#EXTINF:-1 group-title="Filme Test",Avitest Halbbilder in 4:2:2 (2015)
http://10.0.2.2:8000/movie/test/test/3005.avi
M3U

# Ein Sender, der minutenlang weiterläuft (PausePositionTest). In einer eigenen Liste: Der Rundgang zählt die Sender der ersten.
cat > dauer.m3u <<'M3U'
#EXTM3U
#EXTINF:-1 group-title="Test HD",Läuft und läuft
http://10.0.2.2:8000/dauer.ts
M3U

python3 - <<'PY'
import datetime as dt
now = dt.datetime.now(dt.timezone.utc).replace(minute=0, second=0, microsecond=0) - dt.timedelta(hours=2)
fmt = lambda t: t.strftime("%Y%m%d%H%M%S +0000")
out = ['<?xml version="1.0" encoding="UTF-8"?>', "<tv>"]
for cid, name in [("hd.test", "HD Test 50fps"), ("uhd.test", "UHD Test HEVC"), ("hls.test", "HLS Test")]:
    out.append(f'<channel id="{cid}"><display-name>{name}</display-name></channel>')
for cid in ["hd.test", "uhd.test", "hls.test"]:
    t = now
    for i in range(24):
        e = t + dt.timedelta(minutes=30 if i % 2 else 45)
        out.append(f'<programme start="{fmt(t)}" stop="{fmt(e)}" channel="{cid}"><title>Sendung {i+1} auf {cid}</title><desc>Beschreibung der Sendung {i+1}.</desc></programme>')
        t = e
out.append("</tv>")
open("epg.xml", "w").write("\n".join(out))
PY
# Belastungstest: großer Anbieter mit 3000 Sendern in 60 Gruppen und 36.000 EPG-Einträgen (gzip)
python3 - <<'PY'
import datetime as dt, gzip, random
random.seed(1)
streams = ["hd50.ts", "hls/index.m3u8"]
lines = ['#EXTM3U']
for i in range(3000):
    g = i // 50
    lines.append(f'#EXTINF:-1 tvg-id="big{i}" tvg-chno="{100+i}" tvg-logo="" group-title="Land {g:02d} | Gruppe",Sender {i:04d} {"HD" if i % 3 else "UHD"}')
    lines.append(f"http://10.0.2.2:8000/{streams[i % 2]}?ch={i}")
open("playlist_big.m3u", "w").write("\n".join(lines))
now = dt.datetime.now(dt.timezone.utc).replace(minute=0, second=0, microsecond=0) - dt.timedelta(hours=2)
fmt = lambda t: t.strftime("%Y%m%d%H%M%S +0000")
out = ['<?xml version="1.0" encoding="UTF-8"?>', "<tv>"]
for i in range(3000):
    out.append(f'<channel id="big{i}"><display-name>Sender {i:04d}</display-name></channel>')
for i in range(3000):
    t = now
    for j in range(12):
        e = t + dt.timedelta(minutes=random.choice([30, 45, 60, 90]))
        out.append(f'<programme start="{fmt(t)}" stop="{fmt(e)}" channel="big{i}"><title>Programm {j} auf {i}</title><desc>Text {j}</desc></programme>')
        t = e
out.append("</tv>")
with gzip.open("epg_big.xml.gz", "wt") as f:
    f.write("\n".join(out))
PY
ls -la playlist_big.m3u epg_big.xml.gz
