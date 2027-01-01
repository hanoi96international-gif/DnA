#!/usr/bin/env python3
"""Film mit gesprochener Sprache für den Untertitel-Test (SubtitleSearchTest): eine Stimme aus espeak-ng spricht Sätze in
unregelmäßigen Abständen, dazu leises Raumrauschen. Legt im aktuellen Ordner an:
  gesprochen.mkv          ohne eigene Untertitel
  gesprochen_spur.mkv     mit eingebetteter englischer Spur, deren Zeiten genau stimmen
  gesprochen_ohne_angabe.mkv  mit eingebetteter deutscher Spur ohne Namen und Sprachkürzel
  gesprochen_fremd.mkv    nur mit einer Spur für fremdsprachige Stellen: sechs Zeilen in zwei Szenen, von Hand getippt (leicht daneben)
  untertitel/genau.srt    die Zeiten im Film
  untertitel/versatz.srt  4,3 s zu spät (andere Fassung)
  untertitel/schnitt.srt  2 s zu spät, nach einer fehlenden Szene 6 s zu früh
  untertitel/falsch.srt   Datei eines anderen Films
  untertitel/knapp.srt    Datei eines anderen Films, in der zufällig jede fünfte Zeile passt: am Ton gerade noch ein Treffer
"""
import array, os, random, subprocess, sys, tempfile, wave

TOTAL = int(sys.argv[1]) if len(sys.argv) > 1 else 600
RATE = 16000
R = random.Random(7)
SENTENCES = [
    "Ich habe dir gesagt, wir hätten nie hierher kommen dürfen.", "Wo ist mein Bruder?", "Er war gestern noch hier, das weiß ich genau.",
    "Wir müssen los, bevor es dunkel wird.", "Danke für alles.", "Das glaube ich dir nicht.", "Warum hast du mich nicht angerufen?",
    "Setz dich bitte und hör mir zu.", "Der Zug fährt in zehn Minuten ab.", "Nein, auf keinen Fall!", "Wer hat dir die Schlüssel gegeben?",
    "Ich kenne diesen Mann nicht.", "Morgen früh fahren wir ans Meer.", "Es tut mir leid, wirklich.", "Ruf sofort die Polizei!",
]
VOICES = ["de", "de+f2", "de+m3"]


def speak(folder, text, voice, name):
    raw, out = f"{folder}/{name}.raw.wav", f"{folder}/{name}.wav"
    subprocess.run(["espeak-ng", "-v", voice, "-s", "165", "-w", raw, text], check=True)
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", raw, "-ac", "1", "-ar", str(RATE), out], check=True)
    with wave.open(out) as w:
        return array.array("h", w.readframes(w.getnframes()))


def stamp(seconds):
    ms = max(0, round(seconds * 1000))
    return f"{ms // 3600000:02d}:{ms // 60000 % 60:02d}:{ms // 1000 % 60:02d},{ms % 1000:03d}"


def srt(path, lines):
    with open(path, "w") as f:
        f.write("\n".join(f"{i + 1}\n{stamp(a)} --> {stamp(b)}\n{text}\n" for i, (a, b, text) in enumerate(lines)))


with tempfile.TemporaryDirectory() as folder:
    clips = {(i, v): speak(folder, text, v, f"{i}_{n}") for i, text in enumerate(SENTENCES) for n, v in enumerate(VOICES)}
noise = array.array("h", [int(120 * (R.random() * 2 - 1)) for _ in range(RATE * 7)])
sound = noise * (TOTAL // 7 + 1)
del sound[TOTAL * RATE:]
at, lines = 20.0, []
while at < TOTAL - 20:
    i, voice = R.randrange(len(SENTENCES)), R.choice(VOICES)
    clip, first, gain = clips[i, voice], int(at * RATE), R.uniform(.5, .9)
    sound[first:first + len(clip)] = array.array("h", [int(s * gain) for s in clip])
    length = len(clip) / RATE
    lines.append((at, at + length, f"{SENTENCES[i]} ({len(lines) + 1})"))
    at += length + R.choice([.4, .7, 1.1, 1.9, 3.2, 5.5, 9.0]) * R.uniform(.7, 1.3)
del sound[TOTAL * RATE:]
with wave.open("gesprochen.wav", "wb") as w:
    w.setnchannels(1)
    w.setsampwidth(2)
    w.setframerate(RATE)
    w.writeframes(sound.tobytes())

os.makedirs("untertitel", exist_ok=True)
srt("untertitel/genau.srt", lines)
srt("untertitel/versatz.srt", [(a + 4.3, b + 4.3, t) for a, b, t in lines])
middle = lines[len(lines) // 2][0]
srt("untertitel/schnitt.srt", [(a + 2, b + 2, t) if a < middle else (a - 6, b - 6, t) for a, b, t in lines])
gaps = [n[0] - p[1] for p, n in zip(lines, lines[1:])] + [1.0]
R.shuffle(gaps)
at, wrong = 12.0, []
for (a, b, t), gap in zip(lines, gaps):
    wrong.append((at, at + b - a, "Falscher Film: " + t))
    at += b - a + gap
srt("untertitel/falsch.srt", wrong)
fits = [(a - 11.3, b - 11.3, "Falscher Film: " + t) for a, b, t in lines[::5] if a > 11.3]
srt("untertitel/knapp.srt", sorted(fits + [(a + 4.51, b + 4.51, t) for a, b, t in wrong if all(a + 4.51 >= d + .2 or b + 4.51 <= c - .2 for c, d, _ in fits)]))
srt("untertitel/spur.srt", [(a, b, f"Line {i + 1}: where is my brother?") for i, (a, b, _) in enumerate(lines)])
subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25", "-i", "gesprochen.wav", "-t", str(TOTAL),
                "-c:v", "libx264", "-preset", "veryfast", "-b:v", "400k", "-g", "50", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "96k", "-ar", "48000",
                "gesprochen.mkv"], check=True)
subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", "gesprochen.mkv", "-i", "untertitel/spur.srt", "-map", "0", "-map", "1", "-c", "copy",
                "-c:s", "srt", "-metadata:s:s:0", "language=eng", "gesprochen_spur.mkv"], check=True)
subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", "gesprochen.mkv", "-i", "untertitel/genau.srt", "-map", "0", "-map", "1", "-c", "copy",
                "-c:s", "srt", "gesprochen_ohne_angabe.mkv"], check=True)
third, late = len(lines) // 3, len(lines) * 3 // 4
foreign = [lines[i] for i in (third, third + 1, third + 2, late, late + 1, late + 2)]
srt("fremd.srt", [(a + d, b + d + e, t) for (a, b, t), d, e in zip(foreign, (.06, -.08, .02, .1, -.04, .05), (.2, -.1, .15, .1, -.15, .2))])
subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", "gesprochen.mkv", "-i", "fremd.srt", "-map", "0", "-map", "1", "-c", "copy",
                "-c:s", "srt", "-metadata:s:s:0", "language=ger", "-disposition:s:0", "forced", "gesprochen_fremd.mkv"], check=True)
os.remove("fremd.srt")
os.remove("gesprochen.wav")
print(f"Gesprochener Film: {TOTAL} s, {len(lines)} Zeilen")
