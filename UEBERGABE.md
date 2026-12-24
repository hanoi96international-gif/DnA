# Übergabe DnA-TV

Stand: 24.12.2026, Arbeit an **0.74.4** (versionCode 203) auf dem Zweig `claude/admiring-johnson-fb4dw8`.
Diese Datei ist nur für die Arbeit am Zweig gedacht: vor dem Zusammenführen löschen.

Das Repository ist öffentlich. Keine Zugangsdaten, Anbieter- oder Proxy-Adressen und keine Kurzberichte hier ablegen.

## Wo wir stehen

- **0.74.3 ist veröffentlicht** (PR #58, `de93f54` auf `main`). Geprüft: versionCode 202, gleiche Signatur wie 0.74.2, alle sechs
  Dateien im Release.
- **0.74.4 ist nicht veröffentlicht und hat noch keinen Pull Request.** Veröffentlichen erst nach ausdrücklichem OK des Nutzers.
- Zielgerät des Nutzers: Fire TV Stick (Android 11, 32 Bit, MediaTek-Decoder, 1,6 GB RAM), Receiver am HDMI, nur eine Verbindung
  zum Anbieter erlaubt, alles über einen Proxy. Einstellungen: Puffer Stabil, Ton automatisch, Bildwiederholrate fest 50 Hz.

## Fertig für 0.74.4 (mit Unit-Tests)

| Thema | Wo |
| --- | --- |
| Grünes Bild: weitere Absicherung der Decoder | `DecoderReleases`, `DecoderQuarantine`, `AppRestart` |
| AVI-Filme mit eigenem Leser | `AviDemuxer`, `AviFrames` |
| Filme mit 24 Bildern/s an 50 Hz mit 25 Bildern/s | `FilmPace` |
| 50 Hz: jeder Rücksprung des Fernsehers wird in Sekunden berichtigt, die App verlangt nie 59,94 Hz | `FixedRateGuard`, `FrameRateMatcher`, `FrameRatePolicy` |
| Spurliste im Strom wird nach Inhalt verglichen, nicht nach Versionsnummer | `TsDemuxer` (`newPmt`) |
| Lücken im Sender (1,5–15 s) werden für Bild und Ton gemeinsam geschlossen | `LiveTimeline` (`closeHole`) |

## Gerade in Arbeit: 1080i-Sportsender verliert mehr als die Hälfte der Bilder

Befund aus dem Kurzbericht: Decoder gab rund 73 Bilder/s aus, obwohl der Sender 50 Halbbilder/s schickt. Er schaffte nur 72–75 %
Echtzeit, dazu 15 Sprünge zum Schlüsselbild und Pausen bis 860 ms.

1. **Zeitstempel des zweiten Halbbilds** (`TsDemuxer.AccessUnits.emit`, `FieldSpacing`, `H264Sps.isField/infoIn`): eingebaut, Tests in
   `TsSplitPesTest`. Fertig; diese Tests sowie `TsDemuxerTest`, `LiveReconnectTest` und `LiveTimelineTest` sind grün.
2. **Doppeltes Zeichnen** (`GlDeinterlacer.draw`): noch offen. `intervalUs` wird an den *gezeigten* Bildern gemessen. Nach
   ausgelassenen Bildern beträgt der Abstand 40–100 ms, die Umrechnung hält 50 Bilder/s für 25 und zeichnet jedes doppelt.
   Lösung: Abstand aus allen Ausgaben des Decoders messen und hineinreichen.
3. **Decoder, der selbst 50 Bilder/s ausgibt:** ohne Umweg über die GPU direkt auf die Bildfläche. Nur wenn er bei 1080i nachweislich
   selbst umrechnet (Vollbilder hinein, doppelt so viele Bilder heraus). 720p50/1080p50 zählt nicht als Nachweis.
4. **Doppelte Ausgaben** (unter 12 ms Abstand zum letzten Bild) nicht zeichnen.
5. **Teufelskreis beenden:** dritter Sprung zum Schlüsselbild in 20 s bei mindestens 2 s Vorrat → Decoder frisch anlegen, über den
   vorhandenen Weg `release()` → `feedVideo()`, damit der Schutz gegen das grüne Bild greift. Höchstens alle 30 s, dreimal je Strom.
6. **Protokoll:** hineingegebene Proben/s und Ausgaben/s in die 5-Sekunden-Zeile (`noteLateness`).

Die eigentliche Ursache der 73 Bilder/s ist **nicht bewiesen**. Punkt 6 soll das am Gerät klären.

## Offen

### Bild soll ohne Ton weiterlaufen (`DnaEngineCore.audioLoop`, `handleSample`, `handleTracks`)
- Wechselt der Strom seine Tonspur, den Ton der alten Spur im Vorrat noch ausspielen. Heute verwirft
  `if (sample.track != audioTrack) continue` bis zu 20 s. Danach an der laufenden Uhr einsteigen (`joinLate`).
- Liefert die gewählte Spur 3 s lang nichts, eine andere aber schon: wechseln, und zurück, sobald sie wieder kommt.
- Tonvorrat leer, Bild mindestens 4 s weiter als der letzte Ton: nicht puffern, Tonausgabe freigeben, Bild läuft weiter, Ton steigt
  später an der richtigen Stelle ein. Puffern richtet sich dann nach dem Bild. Zeile ins Protokoll.
- Vorbild: `desktop/.../DesktopEngine.kt` (`letVideoRunOn`, `videoFarAheadLocked`). Dort den Spurwechsel ebenfalls prüfen.

### Ton an den Receiver fällt bis zum App-Neustart aus
`passthroughCache` merkt „geht nicht“ für die ganze Sitzung, auch wenn mitten im HDMI-Umschalten gefragt wurde, und nach zwei kurzen
Hängern (`passthroughStalls`). Lösung: Hänger rund um ein Umschalten nicht zählen, nach HDMI-Neuverbindung und nach einiger Zeit neu
prüfen. Eigene kleine Klasse mit Tests.

### Bedienung im Player bis 1,2 s blockiert
Fünfmal im Mittel 567 ms und einmal 1221 ms an einer Stelle, die selbst nichts tut (`PlayerActivity.getPlayer`), in demselben
Zeitraum wie die Decoder-Pausen. **Vermutung, nicht belegt:** Die ganze App stand (Speicherbereinigung oder überlastetes Gerät). Zuerst
messen: Der Prüf-Thread in `UiPerformance` soll merken, wenn er selbst zu spät drankommt, dazu die Bereinigungszeiten aus
`Debug.getRuntimeStat`. Außerdem ruckeln Start und Live TV in den Menüs.

### App öffnet sich nach dem Update nicht wieder (`Updater.reopen`)
Android 11 verbietet den Start aus dem Hintergrund. Erlaubten Weg suchen oder vorher ansagen. Der Code läuft in der *neuen* Fassung.

### 50 Hz
Vorrang des Nutzers (24.12.): „Fest 50 Hz“ muss halten. Eigene Regeln in `FixedRateGuard` (Tests mit nachgebautem Fernseher in
`FixedRateGuardTest`): Jedes Fenster verlangt immer 50 Hz, nie die laufende Rate; kommt der Fernseher nicht selbst zurück, stößt die App
es nach 3 s an, bei wiederholtem Springen in größeren Abständen, ohne aufzugeben. Bis dahin verlangte die App selbst 59,94 Hz: beim
Warten auf den nächsten Versuch, nach dem letzten Versuch und nach der Rückkehr in die App. Außerdem können Modi nach „HDMI wieder da“
neue Nummern haben; eine unbekannte Nummer beachtet Android nicht und nimmt den Standard.
**Nicht belegt:** was den Fernseher überhaupt springen lässt, und ob das Zurückstellen am echten Fire TV in Sekunden klappt. Der
Kurzbericht nennt jetzt „feste Rate N× verlassen (zusammen …, längstens …)“.

### Abschluss von 0.74.4
Alle Android- und Windows-Tests, Gerätetests kompilieren, `ci/test-remux.sh`, README, wip-Commits zusammenfassen, Pull Request,
Gerätetest im Emulator, Ergebnis ansehen, Freigabe einholen, nach der Veröffentlichung Dateien und Signatur prüfen.

## Prüfen

- Android: `./gradlew testDebugUnitTest` (einzeln mit `--tests '*TsSplitPesTest*'`), Gerätetests kompilieren mit
  `./gradlew compileDebugAndroidTestKotlin`. Java 17, Android-SDK nötig.
- Windows: `gradle -p desktop test`. Neue Dateien der Engine, die Windows mitbenutzt, in `desktop/build.gradle.kts` eintragen.
- FFmpeg-Bibliothek: `bash ci/test-remux.sh <Ordner>`.
- Der Gerätetest legt seine Ergebnisse auf dem Zweig `ci-results` ab (`results.txt`, `logcat.txt`, `restart*.txt`, `update_*.txt`).
- Drosselt Maven Central (HTTP 429), hilft ein lokales Init-Skript mit Googles Spiegel
  `https://maven-central.storage-download.googleapis.com/maven2/`.

## Vereinbart mit dem Nutzer

- Antworten kurz und auf Deutsch, ohne Fachsprache. Ehrlich sagen, was belegt ist und was nicht.
- Nichts darf dem Stick schaden: nie einen zweiten Decoder neben einem hängenden anlegen.
- Lieber von selbst beheben als den Nutzer mit Hinweisen beschäftigen.
- Tests nie abschalten oder überspringen.
