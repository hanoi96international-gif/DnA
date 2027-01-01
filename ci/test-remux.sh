#!/usr/bin/env bash
# Test des Umverpackens auf dem Rechner (ohne Android): FFmpeg wie in der App bauen, Testfilme erzeugen (HEVC + DTS 5.1
# in MKV, H.264 + zwei AAC-Spuren in MP4, H.264 + E-AC3 in MKV), in Stücke umverpacken und prüfen:
# alle Bilder da, keine Dekodierfehler, jedes Stück für sich abspielbar, DTS als AC3.
# Braucht das Programm ffmpeg (mit libx265) zum Erzeugen und Prüfen.
set -euo pipefail
WORK="$(realpath -m "${1:-remux-test}")"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# shellcheck source=remux-config.sh
source "$ROOT/ci/remux-config.sh"
# shellcheck source=sources.sh
source "$ROOT/ci/sources.sh"
mkdir -p "$WORK" && cd "$WORK"
fetch_source ffmpeg "$FFMPEG_URL" "$FFMPEG_COMMIT"
if [ ! -f host/lib/libavformat.a ]; then
  # Ohne Assembler (nasm fehlt auf den Runnern; für den Test zählt nur das Ergebnis, nicht das Tempo).
  mkdir -p build-host && cd build-host
  "$WORK/ffmpeg/configure" --prefix="$WORK/host" "${REMUX_FFMPEG_CONFIG[@]}" --disable-x86asm > configure.log 2>&1 \
    || { tail -30 configure.log; tail -30 ffbuild/config.log 2>/dev/null; exit 1; }
  make -j"$(nproc)" > make.log 2>&1 || { tail -40 make.log; exit 1; }
  make install > /dev/null
  cd "$WORK"
fi
gcc -O1 -Wall -Werror -o remux_test "$ROOT/app/src/test/native/remux_test.c" "$ROOT/app/src/main/cpp/remux/dnaremux.c" \
  -I"$ROOT/app/src/main/cpp/remux" -Ihost/include -Lhost/lib -lavformat -lavcodec -lswresample -lavutil -lm -lpthread

mkdir -p media
src() { ffmpeg -v error -y -f lavfi -i "testsrc2=s=640x360:r=$2" -f lavfi -i "sine=f=440:r=48000" -f lavfi -i "sine=f=660:r=48000" -t "$3" "${@:4}" "media/$1"; }
[ -f media/hevc_dts.mkv ] || src hevc_dts.mkv 24000/1001 65 -map 0:v -map 1:a -c:v libx265 -x265-params bframes=3:keyint=50:log-level=error -c:a dca -strict -2 -ac 6 -metadata:s:a:0 language=ger
[ -f media/h264_aac.mp4 ] || src h264_aac.mp4 24 50 -map 0:v -map 1:a -map 2:a -c:v libx264 -bf 3 -g 48 -c:a aac -ac 1 -metadata:s:a:0 language=eng -metadata:s:a:1 language=ger
[ -f media/h264_eac3.mkv ] || src h264_eac3.mkv 25 40 -map 0:v -map 1:a -c:v libx264 -bf 2 -g 50 -c:a eac3 -ac 2
# Offene GOP mit vielen B-Bildern (x265 „slow“, x264 --open-gop): Bilder nach dem Schlüsselbild, die davor angezeigt werden.
[ -f media/hevc_b8_truehd.mkv ] || src hevc_b8_truehd.mkv 24000/1001 30 -map 0:v -map 1:a -c:v libx265 -x265-params bframes=8:b-pyramid=1:keyint=48:open-gop=1:log-level=error -c:a truehd -strict -2 -ac 2
# Film mit eingebetteten Untertiteln (SRT und ASS, je 10 Zeilen über 40 s verteilt).
if [ ! -f media/h264_subs.mkv ]; then
  : > media/subs.srt
  for i in $(seq 0 9); do printf '%d\n00:00:%02d,500 --> 00:00:%02d,500\nZeile %d\n\n' $((i + 1)) $((i * 4)) $((i * 4 + 2)) "$i" >> media/subs.srt; done
  ffmpeg -v error -y -f lavfi -i "testsrc2=s=640x360:r=25" -f lavfi -i "sine=f=440:r=48000" -i media/subs.srt -i media/subs.srt -t 41 \
    -map 0:v -map 1:a -map 2:s -map 3:s -c:v libx264 -g 50 -c:a aac -c:s:0 srt -c:s:1 ass \
    -metadata:s:s:0 language=ger -metadata:s:s:1 language=eng media/h264_subs.mkv
fi
[ -f media/h264_open_flac.mkv ] || src h264_open_flac.mkv 25 30 -map 0:v -map 1:a -c:v libx264 -bf 3 -g 50 -x264-params open-gop=1 -c:a flac

# Erste nicht leere Zeile; liest zu Ende („grep -m1“ hört vorher auf, dann bricht ffprobe je nach Tempo mit 141 ab).
first() { awk 'NF && !n++ { print } END { exit !n }'; }

fail=0
check() {
  local file=$1 want_audio=$2
  local out="out-${file%.*}"
  rm -rf "$out" && mkdir -p "$out"
  ./remux_test "media/$file" "$out" 4 > "$out/log.txt"
  local frames_in frames_out errors audio
  frames_in=$(ffprobe -v error -count_frames -select_streams v:0 -show_entries stream=nb_read_frames -of csv=p=0 "media/$file" | first)
  frames_out=$(ffprobe -v error -allowed_extensions ALL -count_frames -select_streams v:0 -show_entries stream=nb_read_frames -of csv=p=0 "$out/list.m3u8" | first)
  # Dekodierfehler beim Abspielen der ganzen Liste. (Die Meldung „non monotonically increasing dts to muxer“ kommt
  # vom Prüfwerkzeug selbst: Es rät bei HLS 24 statt 23,976 Bilder/s und rundet zwei Bilder auf denselben Platz.)
  errors=$(ffmpeg -v error -allowed_extensions ALL -i "$out/list.m3u8" -f null - 2>&1 | grep -vc "non monotonically increasing dts to muxer" || true)
  # Anzeigezeiten der Bilder: jede nur einmal, in der Anzeige-Reihenfolge streng aufsteigend.
  local dup
  dup=$(ffprobe -v error -allowed_extensions ALL -select_streams v:0 -show_entries frame=best_effort_timestamp -of csv=p=0 "$out/list.m3u8" \
    | grep -E '^[0-9]+' | awk 'NR > 1 && $1 <= last { n++ } { last = $1 } END { print n + 0 }')
  errors=$((errors + dup))
  audio=$(ffprobe -v error -select_streams a:0 -show_entries stream=codec_name -of csv=p=0 "$out/000.ts" | first)
  # Jedes Stück für sich (so beginnt der Fernseher nach dem Springen): fast alle Bilder dekodierbar. Bei offener GOP
  # fehlen nur die wenigen vorgezogenen Bilder nach dem ersten Schlüsselbild (sie bräuchten das vorige Stück).
  local single=0 pk fr
  for seg in "$out"/*.ts; do
    pk=$(ffprobe -v error -count_packets -select_streams v:0 -show_entries stream=nb_read_packets -of csv=p=0 "$seg" | first)
    fr=$(ffprobe -v error -count_frames -select_streams v:0 -show_entries stream=nb_read_frames -of csv=p=0 "$seg" 2>/dev/null | first)
    [[ "$fr" =~ ^[0-9]+$ ]] || fr=0
    [ "$fr" -ge $((pk - 16)) ] || single=$((single + 1))
  done
  # Ton an den Stückgrenzen: Ende des einen = Anfang des nächsten (keine Lücke, nichts doppelt), auf 1 ms genau.
  local gaps
  gaps=$(python3 - "$out" <<'PY'
import glob, json, subprocess, sys
prev, bad = None, 0
for seg in sorted(glob.glob(sys.argv[1] + "/[0-9][0-9][0-9].ts")):
    out = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "packet=pts_time,duration_time",
                          "-of", "json", seg], capture_output=True, text=True).stdout
    pk = [p for p in json.loads(out).get("packets", []) if "pts_time" in p]
    if not pk:
        bad += 1
        continue
    first = float(pk[0]["pts_time"])
    if prev is not None and abs(first - prev) > 0.001:
        bad += 1
    prev = float(pk[-1]["pts_time"]) + float(pk[-1].get("duration_time") or 0)
print(bad)
PY
)
  echo "$file: Bilder $frames_out/$frames_in, Fehler $errors, Stücke mit Fehlern $single, Tonlücken $gaps, Ton $audio (erwartet $want_audio)"
  if [ "$frames_out" != "$frames_in" ] || [ "$errors" != 0 ] || [ "$single" != 0 ] || [ "$gaps" != 0 ] || [ "$audio" != "$want_audio" ]; then
    fail=1
    cat "$out/log.txt"
  fi
}
check hevc_dts.mkv ac3
check h264_aac.mp4 aac
check h264_eac3.mkv eac3
check hevc_b8_truehd.mkv ac3
check h264_open_flac.mkv ac3
check h264_subs.mkv aac
# Eingebettete Text-Untertitel (SRT und ASS) kommen beim Umverpacken vollständig mit, jede Zeile genau einmal.
for track in 2 3; do
  got=$(awk -F'\t' -v t=$track '$1 == t' out-h264_subs/cues.txt | sort -u | wc -l)
  dupes=$(awk -F'\t' -v t=$track '$1 == t { print $2 }' out-h264_subs/cues.txt | sort | uniq -d | wc -l)
  echo "Untertitelspur $track: $got Zeilen (erwartet 10), doppelt $dupes"
  [ "$got" = 10 ] && [ "$dupes" = 0 ] || fail=1
done
# Ton-Decoder der DNA Engine (dnaaudio.c): DTS 5.1, TrueHD, AC-3, E-AC-3, FLAC, MP2 – die ganze Dauer als PCM, 5.1 bleibt 5.1.
gcc -O1 -Wall -Werror -o audio_test "$ROOT/app/src/test/native/audio_test.c" "$ROOT/app/src/main/cpp/remux/dnaaudio.c" \
  -I"$ROOT/app/src/main/cpp/remux" -Ihost/include -Lhost/lib -lavformat -lavcodec -lswresample -lavutil -lm -lpthread
[ -f media/h264_mp2.ts ] || src h264_mp2.ts 25 20 -map 0:v -map 1:a -c:v libx264 -g 50 -c:a mp2 -ac 2
# Jede Bündelung muss den ganzen Ton ergeben. Bis 0.80.5 blieb TrueHD stumm, wenn die Pakete einzeln kamen.
for n in 1 2 3 24 96; do ./audio_test media/hevc_b8_truehd.mkv truehd 2 $n || fail=1; done
for n in 1 3 7; do ./audio_test media/hevc_dts.mkv dca 6 $n || fail=1; done
./audio_test media/h264_eac3.mkv eac3 2 || fail=1
# AC-3 5.1 ist der häufigste Ton bei Sendern und Filmen: auf Geräten ohne eigenen Decoder dekodiert ihn die App selbst.
[ -f media/h264_ac3.mkv ] || src h264_ac3.mkv 25 20 -map 0:v -map 1:a -c:v libx264 -g 50 -c:a ac3 -ac 6
for n in 1 3 7; do ./audio_test media/h264_ac3.mkv ac3 6 $n || fail=1; done
./audio_test media/h264_open_flac.mkv flac 1 || fail=1
./audio_test media/h264_mp2.ts mp2 2 || fail=1
# AAC, HE-AAC und HE-AAC v2 liegen auf die Millisekunde dort, wo sie hingehören (aac_test.c).
gcc -O1 -Wall -Werror -o aac_test "$ROOT/app/src/test/native/aac_test.c" "$ROOT/app/src/main/cpp/remux/dnaaudio.c" \
  -I"$ROOT/app/src/main/cpp/remux" -Ihost/include -Lhost/lib -lavformat -lavcodec -lswresample -lavutil -lm -lpthread
for f in "lc 2048" "he 4096" "he32 4096" "hev2 6144"; do ./aac_test "$ROOT/app/src/test/resources/dna/aac_${f% *}.mkv" "${f#* }" || fail=1; done
# Bild-Decoder der DNA Engine (dnavideo.c) für H.264, HEVC und die alten Formate aus AVI: jedes Bild gleich dem, was ffmpeg daraus macht.
gcc -O1 -Wall -Werror -o video_test "$ROOT/app/src/test/native/video_test.c" "$ROOT/app/src/main/cpp/remux/dnavideo.c" \
  -I"$ROOT/app/src/main/cpp/remux" -Ihost/include -Lhost/lib -lavformat -lavcodec -lswscale -lswresample -lavutil -lm -lpthread
video() { # Name (ohne Endung: AVI), Decoder, was ffmpeg daraus machen soll
  local name=$1 decoder=$2 file=$1
  shift 2
  [[ $file == *.* ]] || file=$file.avi
  ffmpeg -v error -y -f lavfi -i "testsrc2=s=640x352:r=25" -t 4 "$@" "media/$file"
  # Üblicher Helligkeitsumfang (16–235) ausdrücklich: Bei MJPEG lässt ffmpeg ab Version 7 sonst den vollen stehen.
  ffmpeg -v error -y -i "media/$file" -vf scale=out_range=tv -fps_mode passthrough -pix_fmt yuv420p -f rawvideo "$name.yuv"
  ./video_test "media/$file" "$decoder" "$name.yuv" || fail=1
  rm -f "$name.yuv"
}
video h264 h264 -c:v libx264 -bf 3 -g 25
video h264_open h264 -c:v libx264 -bf 3 -g 25 -x264-params open-gop=1
video hevc.mkv hevc -c:v libx265 -x265-params bframes=4:keyint=25:log-level=error
video xvid mpeg4 -c:v mpeg4 -vtag XVID -bf 2 -g 50 -b:v 900k
video div3 msmpeg4 -c:v msmpeg4 -g 50 -b:v 900k
video mp42 msmpeg4v2 -c:v msmpeg4v2 -g 50 -b:v 900k
video wmv1 wmv1 -c:v wmv1 -g 50 -b:v 900k
video wmv2 wmv2 -c:v wmv2 -g 50 -b:v 900k
video mjpeg mjpeg -c:v mjpeg -q:v 5
video mpeg1 mpeg1video -c:v mpeg1video -bf 2 -g 25 -b:v 2M
video mpeg2 mpeg2video -c:v mpeg2video -bf 2 -g 25 -b:v 2M
# Nach einem Sprung nimmt der Decoder das Schlüsselbild an, ohne vorher leerzulaufen (Splice.kt).
gcc -O1 -Wall -Werror -o splice_test "$ROOT/app/src/test/native/splice_test.c" "$ROOT/app/src/main/cpp/remux/dnavideo.c" \
  -I"$ROOT/app/src/main/cpp/remux" -Ihost/include -Lhost/lib -lavformat -lavcodec -lswscale -lswresample -lavutil -lm -lpthread
./splice_test "$ROOT/desktop/src/test/resources/selftest/splice_cra.ts" hevc || fail=1
./splice_test "$ROOT/desktop/src/test/resources/selftest/splice_idr.ts" h264 || fail=1
# Halbbilder (1080i): erkannt, in der richtigen Reihenfolge, und die Farben bleiben getrennt. Jedes Halbbild zeigt ein anderes Bild in anderen Farben;
# gemischt wäre die Abweichung ein Vielfaches. Bei 4:2:2 fällt jede zweite Farbzeile weg, da passierte genau das.
halves() { # Name, Decoder, 1 = oberes zuerst, 2 = unteres, was ffmpeg daraus machen soll
  local name=$1 decoder=$2 order=$3 first=top
  shift 3
  [ "$order" = 1 ] || first=bottom
  ffmpeg -v error -y -f lavfi -i "testsrc2=s=640x352:r=50,hue=h='90*mod(n,2)'" -t 4 -vf "tinterlace=interleave_$first,setfield=${first:0:1}ff" "$@" "media/$name.avi"
  ffmpeg -v error -y -i "media/$name.avi" -vf "separatefields,scale=out_range=tv:flags=neighbor,format=yuv420p,weave=$first" -fps_mode passthrough -f rawvideo "$name.yuv"
  ./video_test "media/$name.avi" "$decoder" "$name.yuv" "$order" || fail=1
  rm -f "$name.yuv"
}
halves i_mpeg2 mpeg2video 1 -c:v mpeg2video -flags +ilme+ildct -bf 2 -g 25 -b:v 8M
halves i_h264 h264 1 -c:v libx264 -flags +ilme+ildct -x264-params tff=1 -bf 3 -g 25
halves i_h264_422 h264 1 -c:v libx264 -flags +ilme+ildct -x264-params tff=1 -pix_fmt yuv422p10le -bf 3 -g 25
halves i_h264_bff h264 2 -c:v libx264 -flags +ilme+ildct -x264-params bff=1 -pix_fmt yuv422p -bf 3 -g 25
video h263 h263 -c:v h263p -g 50 -b:v 900k
video flv1 flv -c:v flv -g 50 -b:v 900k -vtag FLV1
# Beschädigte Dateien (fuzz_test.c): Filme und Sender kommen von fremden Servern. Bild, Ton und Umverpacken bekommen jede Probe tausendfach
# zerrissen; der Compiler bricht ab, sobald außerhalb des eigenen Speichers gelesen oder geschrieben wird, auch in FFmpeg.
san=(-fsanitize=address,undefined -fno-sanitize-recover=bounds -fno-omit-frame-pointer -g -O1)
if [ ! -f host-san/lib/libavformat.a ]; then
  mkdir -p build-san && cd build-san
  "$WORK/ffmpeg/configure" --prefix="$WORK/host-san" "${REMUX_FFMPEG_CONFIG[@]}" --disable-asm --disable-stripping \
    --extra-cflags="${san[*]}" --extra-ldflags="-fsanitize=address,undefined" > configure.log 2>&1 || { tail -30 configure.log; exit 1; }
  make -j"$(nproc)" > make.log 2>&1 || { tail -40 make.log; exit 1; }
  make install > /dev/null
  cd "$WORK"
fi
gcc "${san[@]}" -Wall -Werror -o fuzz_test "$ROOT/app/src/test/native/fuzz_test.c" "$ROOT"/app/src/main/cpp/remux/{dnaremux,dnaaudio,dnavideo}.c \
  -I"$ROOT/app/src/main/cpp/remux" -Ihost-san/include -Lhost-san/lib -lavformat -lavcodec -lswscale -lswresample -lavutil -lm -lpthread
mkdir -p fuzz
piece() { [ -f "fuzz/$1" ] || ffmpeg -v error -y -i "media/$2" -map 0 -c copy -t 5 "fuzz/$1"; }
piece dts.mkv hevc_dts.mkv; piece aac.mp4 h264_aac.mp4; piece eac3.mkv h264_eac3.mkv; piece thd.mkv hevc_b8_truehd.mkv
piece flac.mkv h264_open_flac.mkv; piece mp2.ts h264_mp2.ts; piece xvid.avi xvid.avi; piece mpeg2.avi mpeg2.avi
piece i422.avi i_h264_422.avi; piece impeg2.avi i_mpeg2.avi
# Der Ton wechselt mitten im Sender von 5.1 auf Stereo.
for ch in 6 2; do ffmpeg -v error -y -f lavfi -i testsrc2=s=320x180:r=25 -f lavfi -i sine=r=48000 -t 3 -c:v libx264 -g 25 -c:a ac3 -ac $ch "fuzz/teil$ch.ts"; done
cat fuzz/teil6.ts fuzz/teil2.ts > fuzz/wechsel.ts && rm fuzz/teil6.ts fuzz/teil2.ts
fuzz_one() { # 124: Die Zeit ist um, ohne Fund.
  local code=0
  ASAN_OPTIONS=allocator_may_return_null=1 timeout "$FUZZ_SECONDS" ./fuzz_test "fuzz/$1" 0 1000000 > "fuzz/$1.log" 2>&1 || code=$?
  if [ "$code" != 0 ] && [ "$code" != 124 ]; then
    echo "$1 beschädigt: FEHLER ($code)"; tr '\r' '\n' < "fuzz/$1.log" | grep -a -A25 "ERROR: \|runtime error" | head -40; return 1
  fi
  echo "$1 beschädigt: $(tr '\r' '\n' < "fuzz/$1.log" | grep -a "^Lauf" | tail -1), kein Fund"
}
export -f fuzz_one; export FUZZ_SECONDS="${FUZZ_SECONDS:-25}"
find fuzz -type f ! -name '*.log' -printf '%f\n' | sort | xargs -P "$(nproc)" -I{} bash -c 'fuzz_one "$1"' _ {} || fail=1
[ "$fail" = 0 ] && echo "Umverpacken: alles in Ordnung" || { echo "Umverpacken: FEHLER"; exit 1; }
