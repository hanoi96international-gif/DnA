# Übergabe DnA-TV

Stand: 24.12.2026, Arbeit an **0.74.4** (versionCode 203) auf dem Zweig `claude/pensive-maxwell-375uan`.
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
| 1080i: Abstand am Decoder messen, doppelte Bilder nicht zeichnen, Sprungkette beenden | `GlDeinterlacer`, `InterlaceFlow` |
| Setzt der Ton aus, läuft das Bild weiter; andere Tonspur springt ein; fehlender Ton wird mit Stille gefüllt | `AudioGap`, `SpareAudio`, `AudioDrift`, `DnaEngineCore.audioLoop` |
| Ton an den Receiver: Antworten verfallen, Hänger beim Umschalten zählen nicht | `ReceiverMemory` |
| Bedienung: Hänger werden mit Ursache gemessen (stand die ganze App, Speicherbereinigung), Zugangsdaten nicht mehr im Haupt-Thread entschlüsselt | `UiPerformance`, `SettingsStore` |
| Anbieter beendet einen Sender immer gleich wieder: länger warten, andere Fassung anbieten | `ProviderRefusal.waitAfterShortMs`, `LiveTimeshift`, `ConnectionDrops` |
| HLS: Ton in eigener Liste wird geladen (war stumm), erster Abschnitt nicht mehr doppelt, Neustart der Zählung | `HlsSound`, `HlsLoader` |

## Offen

### Nur am echten Gerät zu klären
- **1080i-Sportsender:** Woher die 73 Bilder/s kamen, ist nicht bewiesen. Die 5-Sekunden-Zeile nennt jetzt hineingegebene Proben/s und
  Ausgaben/s.
- **Ruckeln auf Start und in Live TV (Menüs):** Ursache nicht belegt. Der nächste Kurzbericht zeigt, ob die ganze App stand.
- **App öffnet sich nach dem Update nicht wieder:** Android 11 erlaubt den Start aus dem Hintergrund nach dem eigenen Update nicht
  (geprüft im Android-Quelltext, keine Ausnahme passt). Die App sagt es deshalb vor dem Installieren.
- **Aufnahmen von HLS-Sendern mit Ton in eigener Liste** enthalten nur das Bild (Windows und Android nicht angepasst).
- **Windows, Live-TV:** Nach dem Wechsel der Tonspur von Hand fehlt der Ton für die Länge des Vorrats; das Bild läuft weiter.

### 50 Hz
Eingebaut, am Gerät nicht belegt. Vorrang des Nutzers (24.12.): „Fest 50 Hz“ muss halten. Eigene Regeln in `FixedRateGuard` (Tests mit nachgebautem Fernseher in
`FixedRateGuardTest`): Jedes Fenster verlangt immer 50 Hz, nie die laufende Rate; kommt der Fernseher nicht selbst zurück, stößt die App
es nach 3 s an, bei wiederholtem Springen in größeren Abständen, ohne aufzugeben. Bis dahin verlangte die App selbst 59,94 Hz: beim
Warten auf den nächsten Versuch, nach dem letzten Versuch und nach der Rückkehr in die App. Außerdem können Modi nach „HDMI wieder da“
neue Nummern haben; eine unbekannte Nummer beachtet Android nicht und nimmt den Standard.
**Nicht belegt:** was den Fernseher überhaupt springen lässt, und ob das Zurückstellen am echten Fire TV in Sekunden klappt. Der
Kurzbericht nennt jetzt „feste Rate N× verlassen (zusammen …, längstens …)“.

### Abschluss von 0.74.4
Gerätetest im Emulator (lässt sich ohne Pull Request auf dem Zweig starten: Workflow „Build“ von Hand), Ergebnis ansehen,
wip-Commits zusammenfassen, diese Datei löschen, Pull Request, Freigabe einholen, nach der Veröffentlichung Dateien und Signatur prüfen.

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
