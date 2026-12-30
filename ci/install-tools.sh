#!/usr/bin/env bash
# Programme für die Tests nachladen (Paketnamen als Argumente). Am 29.12. lieferte der Paketserver so zäh, dass allein das 47 Minuten brauchte und
# der Prüflauf an seiner Zeitgrenze endete, bevor er fertig war. Deshalb bekommt jedes Laden höchstens 3 Minuten und dann einen neuen Versuch.
set -uo pipefail
quick="-o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20 -o Acquire::Retries=2"
for attempt in 1 2 3 4; do
  # Nur das Laden darf abbrechen: Ein halb eingerichtetes Paket wäre schlimmer als ein langsames.
  if sudo timeout 180 apt-get $quick update -qq && sudo timeout 180 apt-get $quick install -y -qq --download-only "$@" > /dev/null; then
    sudo apt-get install -y -qq "$@" > /dev/null && exit 0
  fi
  echo "::warning::Pakete laden, Versuch $attempt gescheitert oder zu langsam"
  sleep 5
done
exit 1
