#!/usr/bin/env bash
# Läuft im gestarteten Emulator: beschädigte Datenbank und zufällige Tasten der Fernbedienung quer durch die App (RandomKeysTest).
# Mit „suche <Anfang>“ nur die Tasten, zwölf Läufe ab diesem Anfang: Damit lässt sich ein seltener Hänger einfangen.
set -x
mkdir -p ci-keys
runs=("1" "2 -e schwach 1" "3" "4 -e schwach 1")
look=""
if [ "$1" = suche ]; then
  runs=() look="-e nachsehen 1"
  for i in $(seq "$2" $(($2 + 11))); do [ $((i % 2)) = 0 ] && runs+=("$i -e schwach 1") || runs+=("$i"); done
fi
ci/wait-device.sh || exit 1
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
status=0
adb logcat -G 16M
if [ "$1" != suche ]; then
# Zuerst: Beschädigte Datenbank – die App muss starten, Playlists und Favoriten müssen zurückkommen (DatabaseDamageTest).
adb logcat -c
timeout 300 adb shell am instrument -w -e class de.ayutv.DatabaseDamageTest,de.ayutv.GuideDamageTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/schaden.txt
adb logcat -d -v time > ci-keys/logcat_schaden.txt 2>&1 || true
grep -E "AyuSchaden" ci-keys/logcat_schaden.txt | cut -c1-500
grep -q "^OK (" ci-keys/schaden.txt || { echo "::error::Beschädigte Datenbank: App erholt sich nicht"; tail -30 ci-keys/schaden.txt; status=1; }
# Endete die App mitten in der Wiedergabe, sagt sie es beim nächsten Start: einmal, und OK schließt den Hinweis (UncleanEndTest).
adb shell am force-stop de.ayutv
timeout 200 adb shell am instrument -w -e class de.ayutv.UncleanEndTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/hinweis.txt
grep -q "^OK (" ci-keys/hinweis.txt || { echo "::error::Hinweis nach einem harten Ende der App"; tail -30 ci-keys/hinweis.txt; status=1; }
adb shell am force-stop de.ayutv
# Untertitel aus dem Internet: suchen, laden, an der Spur des Films bzw. am gesprochenen Ton ausrichten (SubtitleSearchTest).
adb logcat -c
timeout 1200 adb shell am instrument -w -e class de.ayutv.SubtitleSearchTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/untertitel.txt
adb logcat -d -v time > ci-keys/logcat_untertitel.txt 2>&1 || true
grep -E "AyuUntertitel|AyuSubtitles|DnAAudioAhead|Einblendungen laut" ci-keys/logcat_untertitel.txt | cut -c1-600
grep -q "^OK (" ci-keys/untertitel.txt || { echo "::error::Untertitel werden nicht richtig ausgerichtet"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/untertitel.txt | tail -40; status=1; }
adb shell am force-stop de.ayutv
# Tasten gleich nach dem Start eines Senders, während 3000 Sender noch laden (EarlyKeysTest).
adb logcat -c
timeout 600 adb shell am instrument -w -e class de.ayutv.EarlyKeysTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/frueh.txt
adb logcat -d -v time > ci-keys/logcat_frueh.txt 2>&1 || true
grep -E "AyuFrueh" ci-keys/logcat_frueh.txt | cut -c1-400
grep -q "^OK (" ci-keys/frueh.txt || { echo "::error::Tasten gleich nach dem Start gehen ins Leere"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/frueh.txt | tail -40; status=1; }
adb shell am force-stop de.ayutv
# Live anhalten: Die Stelle bleibt stehen, weiter geht es genau dort (PausePositionTest).
adb logcat -c
timeout 600 adb shell am instrument -w -e class de.ayutv.PausePositionTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/pause.txt
adb logcat -d -v time > ci-keys/logcat_pause.txt 2>&1 || true
grep -E "AyuPause" ci-keys/logcat_pause.txt | grep -v " Pause: " | cut -c1-400
grep -q "^OK (" ci-keys/pause.txt || { echo "::error::Die Stelle wandert in der Pause"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/pause.txt | tail -40; grep -E "AyuPause|DnaEngine" ci-keys/logcat_pause.txt | cut -c1-420 | tail -120; status=1; }
adb shell am force-stop de.ayutv
# Spulen und Umschalten, während der vorige Strom seinen Decoder noch freigibt: Das Bild kommt trotzdem gleich (SeekWhileBusyTest).
adb logcat -c
timeout 400 adb shell am instrument -w -e class de.ayutv.SeekWhileBusyTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/spulen.txt
adb logcat -d -v time > ci-keys/logcat_spulen.txt 2>&1 || true
grep -E "AyuSpulen|Freigabe des vorigen|Hängt seit" ci-keys/logcat_spulen.txt | cut -c1-500
grep -q "^OK (" ci-keys/spulen.txt || { echo "::error::Nach dem Spulen kommt kein Bild"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/spulen.txt | tail -40; grep -E "AyuSpulen|DnaEngine" ci-keys/logcat_spulen.txt | cut -c1-420 | tail -120; status=1; }
adb shell am force-stop de.ayutv
# Die Seite geht langsam auf, der Sender ist schon da: Der Ton wartet auf das Bild (LateSurfaceTest).
adb logcat -c
timeout 200 adb shell am instrument -w -e class de.ayutv.LateSurfaceTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/flaeche.txt
adb logcat -d -v time > ci-keys/logcat_flaeche.txt 2>&1 || true
grep -E "AyuFlaeche" ci-keys/logcat_flaeche.txt | cut -c1-500
grep -q "^OK (" ci-keys/flaeche.txt || { echo "::error::Der Ton beginnt ohne das Bild"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/flaeche.txt | tail -40; grep -E "AyuFlaeche|DnaEngine" ci-keys/logcat_flaeche.txt | cut -c1-420 | tail -80; status=1; }
adb shell am force-stop de.ayutv
# Der Decoder des Geräts kommt nicht nach: Der eigene übernimmt im laufenden Sender, und der bessere bleibt (BetterDecoderTest).
adb logcat -c
timeout 500 adb shell am instrument -w -e class de.ayutv.BetterDecoderTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/besser.txt
adb logcat -d -v time > ci-keys/logcat_besser.txt 2>&1 || true
grep -E "AyuBesser|Bild-Decoder neu|der eigene Decoder bleibt" ci-keys/logcat_besser.txt | cut -c1-500
grep -q "^OK (" ci-keys/besser.txt || { echo "::error::Ein zu langsamer Decoder wird nicht richtig abgelöst"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/besser.txt | tail -40; grep -E "AyuBesser|DnaEngine" ci-keys/logcat_besser.txt | cut -c1-420 | tail -160; status=1; }
adb shell am force-stop de.ayutv
# Jeder Ton liegt auf die Millisekunde dort, wo er hingehört, und ein zu langsamer Ton-Decoder wird ohne Lücke abgelöst (SoundPlaceTest).
adb logcat -c
timeout 500 adb shell am instrument -w -e class de.ayutv.SoundPlaceTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/tonlage.txt
adb logcat -d -v time > ci-keys/logcat_tonlage.txt 2>&1 || true
grep -E "AyuTonlage" ci-keys/logcat_tonlage.txt | cut -c1-500
grep -q "^OK (" ci-keys/tonlage.txt || { echo "::error::Der Ton liegt falsch oder reißt ab"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/tonlage.txt | tail -40; grep -E "AyuTonlage|DnaEngine" ci-keys/logcat_tonlage.txt | cut -c1-420 | tail -120; status=1; }
adb shell am force-stop de.ayutv
# „Durchgehend“ sperrt den Sender: Der Player bietet den Weg über das VPN an, nach OK läuft er. Und die Einstellungen vergleichen die Standorte
# des VPNs. Lehnt der Anbieter den VPN-Server ab, bietet der Player die Proxys an (alles EncryptOfferTest). Wo der Videoserver steht, sagen öffentliche Verzeichnisse (PlaceDirectoryTest, nur fürs Protokoll).
adb logcat -c
timeout 600 adb shell am instrument -w -e class de.ayutv.EncryptOfferTest,de.ayutv.PlaceDirectoryTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/angebot.txt
adb logcat -d -v time > ci-keys/logcat_angebot.txt 2>&1 || true
grep -E "AyuAngebot" ci-keys/logcat_angebot.txt | cut -c1-900
grep -q "^OK (" ci-keys/angebot.txt || { echo "::error::Gesperrter Sender: Der Player hilft nicht weiter"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/angebot.txt | tail -60; status=1; }
adb shell am force-stop de.ayutv
# Ein Video-Server des Anbieters schweigt, oder es gibt den Sender gerade nicht: andere Fassung (auch bei einer Aufnahme), von selbst weiter, Grund im Bild und im Kurzbericht (ChannelStartTest).
adb logcat -c
timeout 900 adb shell am instrument -w -e class de.ayutv.ChannelStartTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/oeffnen.txt
adb logcat -d -v time > ci-keys/logcat_oeffnen.txt 2>&1 || true
grep -E "AyuOeffnen" ci-keys/logcat_oeffnen.txt | cut -c1-400
grep -q "^OK (" ci-keys/oeffnen.txt || { echo "::error::Sender geht nicht auf, und der Player findet keinen anderen Weg"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/oeffnen.txt | tail -80; status=1; }
adb shell am force-stop de.ayutv
# Neue Seiten und Favoriten, während der TV-Guide eingelesen wird (ImportWaitTest).
adb logcat -c
timeout 600 adb shell am instrument -w -e class de.ayutv.ImportWaitTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/warten.txt
adb logcat -d -v time > ci-keys/logcat_warten.txt 2>&1 || true
grep -E "AyuWarten|unable to grant|EPG-Quelle" ci-keys/logcat_warten.txt | cut -c1-400
grep -q "^OK (" ci-keys/warten.txt || { echo "::error::App wartet, während der TV-Guide eingelesen wird"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/warten.txt | tail -40; status=1; }
adb shell am force-stop de.ayutv
# Playlist löschen: sofort weg, auch während anderes lädt oder schreibt, und danach restlos aufgeräumt (PlaylistDeleteTest).
adb logcat -c
timeout 300 adb shell am instrument -w -e class de.ayutv.PlaylistDeleteTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/loeschen.txt
adb logcat -d -v time > ci-keys/logcat_loeschen.txt 2>&1 || true
grep -E "AyuLoeschen|PlaylistRepository" ci-keys/logcat_loeschen.txt | cut -c1-300
grep -q "^OK (" ci-keys/loeschen.txt || { echo "::error::Playlist löschen dauert oder lässt Reste"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/loeschen.txt | tail -40; status=1; }
adb shell am force-stop de.ayutv
# Mehrere TV-Guide-Quellen: Jeder Sender bekommt sein eigenes Programm (GuideSourcesTest).
adb logcat -c
timeout 300 adb shell am instrument -w -e class de.ayutv.GuideSourcesTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/quellen.txt
adb logcat -d -v time > ci-keys/logcat_quellen.txt 2>&1 || true
grep -E "AyuQuellen|EPG-Quelle" ci-keys/logcat_quellen.txt | cut -c1-900
grep -q "^OK (" ci-keys/quellen.txt || { echo "::error::Sender bekommen ein falsches Programm"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/quellen.txt | tail -40; status=1; }
adb shell am force-stop de.ayutv
# Startseite: ▶ und OK auf „Start“ führen zum großen Vorschlag (StartPageTest). Ruhebildschirm: nur über den Menüs, nie hinter dem
# Player (IdleScreenTest). Listen: nach jeder Änderung sofort der neue Stand, obwohl sie im Speicher bleiben (FreshListsTest). Textfelder:
# Zurück und Enter beenden nur die Eingabe (TextFieldTest). Einstellungen: jede Seite, Playlists umbenennen und löschen (SettingsPagesTest),
# Gruppen, Länder, TV-Guide zuordnen, Sprache und Profile (SubPagesTest). Tempo der Animationen (MotionScaleTest).
adb logcat -c
timeout 1200 adb shell am instrument -w -e class de.ayutv.StartPageTest,de.ayutv.FreshListsTest,de.ayutv.IdleScreenTest,de.ayutv.TextFieldTest,de.ayutv.SettingsPagesTest,de.ayutv.SubPagesTest,de.ayutv.MotionScaleTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/ruhe.txt
adb logcat -d -v time > ci-keys/logcat_ruhe.txt 2>&1 || true
grep -E "AyuStart|AyuRuhe|AyuSeiten|Seitenwechsel: Player schließt" ci-keys/logcat_ruhe.txt | cut -c1-300
grep -q "^OK (" ci-keys/ruhe.txt || { echo "::error::Startseite, Listen, Ruhebildschirm, Textfelder oder Einstellungen verhalten sich falsch"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/ruhe.txt | tail -40; echo "--- Gerät vor dem ersten Fehler"; grep -m1 -B150 "TestRunner.*failed:" ci-keys/logcat_ruhe.txt | cut -c1-240; status=1; }
adb shell am force-stop de.ayutv
# Zurück aus dem Player, während sich an seinem Fenster noch etwas ändert: Die App darf dabei nicht stehen bleiben, und der eigene Decoder
# darf nicht in eine Bildfläche zeichnen, die es nicht mehr gibt (PlayerCloseTest). Halbbilder: nie beide zugleich (HalfPicturesTest).
adb logcat -c
timeout 600 adb shell am instrument -w -e class de.ayutv.PlayerCloseTest,de.ayutv.HalfPicturesTest de.ayutv.test/de.ayutv.TvRunner > ci-keys/schluss.txt
adb logcat -d -v time > ci-keys/logcat_schluss.txt 2>&1 || true
grep -E "AyuSchluss|dequeueBuffer failed|EGL_BAD_SURFACE|no connected producer|Decoder gab die Bildfläche|Bildfläche nach" ci-keys/logcat_schluss.txt | cut -c1-500
grep -q "^OK (" ci-keys/schluss.txt || { echo "::error::App steht beim Schließen des Players, zeichnet danach weiter oder zeigt Halbbilder falsch"; grep -vE "^\s+at (android|java|kotlin|androidx|org.junit)" ci-keys/schluss.txt | tail -40; status=1; }
adb shell am force-stop de.ayutv
fi
# Bildausgabe mitschreiben: Steht sie, steht der Grund in dieser Aufzeichnung. Beim Suchen liest ihn der Test auch gleich ab
# (RandomKeysTest.lookAtDisplay).
adb root > /dev/null 2>&1 && adb wait-for-device
adb shell atrace --async_start -c -b 16384 gfx view
# Jeder Lauf beginnt mit der App frisch gestartet, aber mit dem Stand (Einstellungen, Verlauf) des vorigen.
for run in "${runs[@]}"; do
  seed=${run%% *}
  adb logcat -c
  # Startet das ganze Gerät neu, ist sein Protokoll weg (29.12., Lauf 3). Deshalb schreibt der Rechner mit, auch was der Kern meldet.
  boot=$(adb shell cat /proc/sys/kernel/random/boot_id | tr -d '\r')
  adb logcat -v time > "ci-keys/strom_$seed.txt" 2>&1 & stream=$!
  adb shell dmesg -w > "ci-keys/kern_$seed.txt" 2>&1 & kernel=$!
  timeout 420 adb shell am instrument -w -e class de.ayutv.RandomKeysTest -e sekunden 180 $look -e seed $run de.ayutv.test/de.ayutv.TvRunner > "ci-keys/lauf_$seed.txt"
  adb logcat -d -v time > "ci-keys/logcat_$seed.txt" 2>&1 || true
  kill "$stream" "$kernel" 2> /dev/null
  # Stand die Bildausgabe, die Aufzeichnung der letzten Sekunden gleich sichern: Sie läuft weiter und überschreibt sich.
  if grep -q "dequeueBuffer failed" "ci-keys/logcat_$seed.txt"; then
    adb shell atrace --async_dump -b 16384 gfx view > "ci-keys/bild_$seed.txt"
    python3 -I ci/frame-stall.py "ci-keys/bild_$seed.txt" || true
  fi
  { set +x; } 2>/dev/null
  echo "== Lauf $seed"
  grep -E "AyuKeys|AyuStart" "ci-keys/logcat_$seed.txt" | cut -c1-400 | tail -140
  if grep -q "accessed on the wrong thread" "ci-keys/logcat_$seed.txt"; then
    echo "::error::Zufällige Tasten, Lauf $seed: Player im falschen Thread gefragt"
    grep -B1 -A12 "accessed on the wrong thread" "ci-keys/logcat_$seed.txt" | cut -c1-220 | head -40
    status=1
  fi
  if ! grep -q "^OK (" "ci-keys/lauf_$seed.txt"; then
    echo "::error::Zufällige Tasten, Lauf $seed: Absturz oder Hänger"
    timeout 180 adb wait-for-device shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 1; done'
    if [ "$(adb shell cat /proc/sys/kernel/random/boot_id | tr -d '\r')" != "$boot" ]; then
      echo "::error::Zufällige Tasten, Lauf $seed: Das ganze Gerät startete neu"
      echo "-- Grund laut Gerät"
      adb shell getprop | grep -iE "boot.*reason|reboot"
      # Stürzte der Kern ab (30.12.: kernel_panic), steht seine Spur nur noch hier. Lesen darf das nur Root.
      echo "-- Absturzspur des Kerns"
      adb root > /dev/null 2>&1 && adb wait-for-device
      adb shell 'cat /sys/fs/pstore/console-ramoops*' > "ci-keys/absturz_kern_$seed.txt" 2>&1
      grep -vE "x86/PAT|healthd" "ci-keys/absturz_kern_$seed.txt" | tail -90 | cut -c1-240
      echo "-- Letzte Meldungen des Kerns"
      grep -vE "x86/PAT|healthd" "ci-keys/kern_$seed.txt" | tail -30 | cut -c1-240
      echo "-- Letztes Protokoll davor"
      grep -E "AndroidRuntime|FATAL|Fatal signal|DEBUG  |Watchdog|SurfaceFlinger|lowmemorykiller|lmkd|ShutdownThread|PowerManager|init  |AyuKeys" "ci-keys/strom_$seed.txt" | tail -40 | cut -c1-300
      tail -60 "ci-keys/strom_$seed.txt" | cut -c1-240
    fi
    tail -20 "ci-keys/lauf_$seed.txt"
    # „Process crashed“ heißt nur: Der Prozess ist weg. Ob Programmfehler, Speichermangel oder von der App selbst beendet, weiß Android.
    echo "-- Warum der Prozess endete"
    adb shell dumpsys activity exit-info de.ayutv 2>/dev/null | grep -vE "^\s*$" | head -30 | cut -c1-300
    grep -E "ActivityManager|lowmemorykiller|lmkd|crash_dump|tombstoned|debuggerd|Zygote|libc |AyuPlayer|DnaEngine|AyuApp" "ci-keys/logcat_$seed.txt" | tail -60 | cut -c1-260
    grep -E "AndroidRuntime|ANR in|Fatal signal|DEBUG  " "ci-keys/logcat_$seed.txt" | tail -60
    # Was das System dazu sagt: Am 24.12. stand der Hauptthread 4 s, weil die Bildausgabe des Emulators keinen Speicher hergab
    # („dequeueBuffer failed“), und der nächste Lauf bekam nie den Fokus. Ohne diese Zeilen war das nur mühsam zu finden.
    echo "-- Bildausgabe und Fenster"
    grep -E "dequeueBuffer|Davey! duration=[0-9]{4,}|Skipped [0-9]{3,} frames|notifyANR|Input event dispatching timed out|SurfaceFlinger" "ci-keys/logcat_$seed.txt" | cut -c1-200 | tail -20
    # Die zehn Sekunden vor dem Stillstand: welcher Seitenwechsel lief, was tat der Player?
    stop=$(grep -m1 -nE "AyuKeys.*seit [0-9]+ ms" "ci-keys/logcat_$seed.txt" | cut -d: -f1)
    [ -n "$stop" ] && head -n "$stop" "ci-keys/logcat_$seed.txt" | grep -vE "OMX|gralloc|goldfish|InputReader|AudioFlinger|APM::|audio.service|ACodec|SurfaceUtils|chatty" | tail -120 | cut -c1-220
    adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp|mFocusedWindow|mTopFullscreen" | head -8
    adb root > /dev/null 2>&1 && adb wait-for-device
    for trace in $(adb shell ls -t /data/anr 2>/dev/null | head -1 | tr -d '\r'); do
      adb pull "/data/anr/$trace" "ci-keys/faeden_$seed.txt" > /dev/null 2>&1
      grep -E -A14 '^"(main|RenderThread)"' "ci-keys/faeden_$seed.txt" | head -60
    done
    status=1
  fi
  set -x
  adb exec-out screencap -p > "ci-keys/ende_$seed.png"
  adb shell am force-stop de.ayutv
done
exit $status
