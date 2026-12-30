# Fremder Quellcode, der in die App einfließt, auf den Stand genau festgelegt (Prüfsumme des Commits): Verschiebt dort jemand einen Zweig oder
# eine Marke, baut dieser Ablauf nichts anderes, sondern bricht ab. Neuer Stand: hier eintragen, dann entstehen beide Bibliotheken neu.
FFMPEG_URL=https://github.com/FFmpeg/FFmpeg.git
FFMPEG_COMMIT=573f2b81ebd97da81def2ba762e81b0328547004   # release/6.0 vom 21.10.2026, mit allen Korrekturen bis dahin
MEDIA3_URL=https://github.com/androidx/media.git
MEDIA3_COMMIT=8c6678b657ede1e7883fc164ef73ed483c7796c3   # 1.11.1, wie media3 in app/build.gradle.kts

# Schutz im übersetzten C-Code: Überschriebene Rücksprungadressen fallen auf (Stack-Wächter), Kopierbefehle prüfen die Größe des Ziels.
HARDEN_CFLAGS="-fstack-protector-strong -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2"

fetch_source() { # Ordner, Adresse, Commit
  if [ ! -d "$1" ]; then
    git init -q "$1"
    git -C "$1" fetch -q --depth 1 "$2" "$3"
    git -C "$1" -c advice.detachedHead=false checkout -q FETCH_HEAD
  fi
  local got; got=$(git -C "$1" rev-parse HEAD)
  [ "$got" = "$3" ] || { echo "::error::$1 steht auf $got statt auf $3"; exit 1; }
}
