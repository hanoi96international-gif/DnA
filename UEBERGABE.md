# Übergabe und To-do (Stand 31.12.2026, 22:35 Uhr MEZ, pausiert)

Veröffentlicht ist **0.80.5**. In Arbeit ist **0.81.0** (versionCode 220) auf dem Zweig **`claude/youthful-mayer-ouaolx`**, alles eingecheckt und
hochgeladen. **0.81.0 ist nicht veröffentlicht.** Zusammenführen und veröffentlichen nur, wenn der Nutzer es für diese Version ausdrücklich sagt.
CI starten und die Umgebung ändern darf ohne Nachfrage geschehen. Es gelten die Regeln in `CLAUDE.md`.

## Vorrang: Bild und Ton müssen zusammenbleiben, ohne Ruckler

Auftrag des Nutzers vom 31.12.: Wiedergabefehler, die die App verursacht, müssen weg. Seine Grenze: **Versatz unter 10 ms, und zwar als
Höchstwert, nicht im Mittel.**

### Belegte Fehler der App (alle in 0.80.5)

| | Fehler | Stand |
|---|---|---|
| 1 | Decoder zu langsam: Das Bild pendelte dauernd 40 bis 240 ms hinter dem Ton, weil erst ab 120 ms eingegriffen wurde | Android eingebaut, Windows offen |
| 2 | Durchgereichter Ton (Dolby an Soundbar): fehlende Rahmen summierten sich zu Versatz | Android eingebaut (Windows reicht nicht durch) |
| 3 | Stand die Tonausgabe kurz (HDMI, Soundbar), kamen Bild und Ton nie wieder zusammen | Android eingebaut |
| 4 | Eigener Ton-Decoder: AC-3/E-AC-3 32 ms, DTS 11 ms falsch beschriftet | behoben, native Tests grün |
| 5 | Software-Bild und Windows: Bilder folgen den Schritten der Tonausgabe, ungleichmäßig | Android eingebaut, **Windows offen** (nachgestellt: jedes vierte Bild rund 20 ms daneben) |
| 6 | Tonausgabe ohne Zeitstempel: Laufzeit nicht abgezogen | Android eingebaut |
| 7 | Senderstart: Der Ton lief mit dem ersten Bild los, das zweite war oft noch in Arbeit (30 bis 80 ms zurück) | Android eingebaut |
| 8 | Läuft der Ton langsam aus seiner Zeit, wird das erst ab 40 ms ausgeglichen, unter Windows ab 60 ms, beim Durchreichen bleiben bis 16 ms | **offen** |

„Eingebaut“ heißt: verdrahtet, übersetzt, die Bausteine einzeln getestet. **Auf einem Gerät oder im Emulator ist davon noch nichts gelaufen.**

### Die Bausteine (`app/src/main/java/de/ayutv/player/dna/engine/`, je mit Test)

- `LeadKeeper` sagt vor dem Dekodieren voraus, ob ein Bild zu spät käme; `SparePictures` erkennt entbehrliche Bilder (H.264, HEVC, MPEG-2);
  `LateSkip` verbindet beides, für den Decoder des Geräts und den eigenen. Ersetzt `HurryPacer`. Im Nachbau (Decoder 70 bis 97 % Tempo) kommt kein
  Bild zu spät, der knappste Vorlauf ist 8 ms.
- `SoundTrust` (Fehler 3), `SoundTimes` (2), `SteadyClock` und `FrameGrid` (5), `OutputLatency` (6), `awaitPictureLead` in `DnaEngineCore` (7).
- `LateWatch.lingers`: Ohne entbehrliche Bilder hält der Ton einmal kurz an, wenn das Bild 3 s lang im Mittel 10 ms zurückliegt.

### To-do, in dieser Reihenfolge

1. **Volle Unit-Tests der App** (`:app:testDebugUnitTest`) und die Gerätetests übersetzen: siehe „Prüfungen“ unten.
2. **Ton enger führen (Fehler 8), noch nichts davon geändert.** `AudioDrift`: `START_US` 40 → etwa 6 ms, `STOP_US` 5 → etwa 1,5 ms,
   `STRETCH_OVER_US` 4 → 2 s; in `smallHole` alles unter `HOLE_US` dem Strecken überlassen. `SoundTimes`: Abweichungen unter der Grenze mitteln und ab
   etwa 4 ms die Uhr nachstellen. Die Tests in `AudioDriftTest` auf 10 ms verschärfen, das Zittern sauberer Ströme darf weiter nichts auslösen.
3. **Windows umbauen (`DesktopEngine.kt`), noch nichts davon geändert:**
   - Dekodieren und Anzeigen trennen: eigener Anzeige-Thread, Vorrat von 6 fertigen Bildern (4K: 4). Heute wird erst dekodiert, wenn das vorige Bild
     gezeigt ist, also ohne Vorlauf. Bilder beim Beenden schließen (`yuv.close()`), `checkEnded` muss den Vorrat berücksichtigen.
   - `LateSkip` vor dem Dekodieren, mit `FieldPairs` und `H264Sps.fieldParity` für Halbbilder.
   - `SteadyClock` in `Clock.nowUs()` für den Ton-Zweig: zurücksetzen bei neuer Tonausgabe; nach einer Pause mit der gehaltenen Stelle beginnen, sonst
     springt sie zurück.
   - `AudioDrift` und `PcmStretch` statt der festen Grenze `GAP_US` (60 ms).
   - In die Liste in `desktop/build.gradle.kts`: `SteadyClock`, `LeadKeeper`, `SparePictures`, `LateSkip`, `InterlaceFlow`, `AudioDrift`, `PcmStretch`.
   - **`DesktopEngineTest.coarseSoundPositionDoesNotMakeThePictureStutter` ist bis dahin absichtlich rot**, er stellt den Fehler nach. Grenze nicht
     lockern.
4. **CI auf dem neuen Stand starten:** `build.yml` gewöhnlich und mit `langsam_teil` `tour`, `filmton`, `vorrat`, dazu `desktop.yml`. In den Zeilen
   „Bild: im Mittel …“ die Werte „knappster“ und „Vorsprung“ mit dem Rundgang vom 31.12. vergleichen (Zweig `ci-results`).
5. `ci/test-remux.sh`: `audio_test` auch mit AC-3 aufrufen. `fuzz_test.c` ist geändert, aber lokal nicht gebaut.

### Was dabei offen gesagt werden muss

- Ein Bild erscheint nur zum Bildwechsel des Fernsehers: bis 10 ms (50 Hz) bzw. 8 ms (60 Hz) sind dadurch immer möglich.
- Steht das Gerät selbst kurz, sind einzelne Bilder zu spät; danach ist das Bild wieder beim Ton.
- Schafft ein Decoder weniger, als die unentbehrlichen Bilder brauchen (etwa unter 55 bis 60 %), hilft nur der Sprung zum Schlüsselbild.
- Was Fernseher oder Soundbar selbst verzögern, meldet Android nicht immer. Unter Windows ist die Laufzeit hinter Java Sound nicht geprüft.

## Die drei Punkte der vorigen Übergabe

1. **Live-Vorrat läuft selten leer.** Lauf 53034021740 (ec8b849): vorrat1, 2 und 4 grün, vorrat3 rot (eine von zwölf Runden, „Wackelige Leitung“,
   92 %, einmal angehalten). Belegt durch die neue Protokollzeile: Uhr und Ton liefen der echten Zeit in 28 s gemeinsam um 2,1 s voraus, also etwa
   7 % zu schnell; im selben Lauf blieben sie ein andermal 2,4 s zurück. Der Anbieter liefert nur in Echtzeit, der Vorrat war damit aufgebraucht.
   Uhr und Ton laufen dabei gleich weit, das spricht für die Tonausgabe des Emulators und gegen einen Sprung der App-Uhr. Noch zu tun: im Test
   (`LiveSupplyTest`, Rohwerte stehen im Protokoll) das Tempo der Tonausgabe herausrechnen, ohne die Grenze zu lockern.
2. **Große Playlists: erledigt und belegt.** Lauf 53033503781, `slow (liste)` grün: Gruppen ausblenden 144 bis 614 ms, gelöschte Playlist nach 621 ms
   aus dem Bild.
3. **„Nur verschlüsselt: An“ auf dem Fire TV (9 bis 13 s bis zum Bild):** Der Vergleich „An“ gegen „Aus“ läuft im Auftrag `keys` in 53033503781 und
   53034021740, beide noch nicht fertig. Auswerten: Logcat-Tag `AyuOeffnen`.

Ebenfalls noch unterwegs: `device` in beiden Läufen. `phone`, `security`, `arm32`, `build` und `release` sind dort grün, ebenso der Windows-Lauf
53034023640. **Alle diese Läufe prüfen Stände vor dem Umbau von Bild und Ton.**

## Prüfungen auf dem Stand af6b2a1

- Grün: die Tests der neuen Bausteine sowie `LateWatchTest` und `InterlaceFlowTest`; native Ton-Tests (14 Fälle, höchstens 0,5 ms daneben).
- Volle Unit-Tests der App: liefen beim Schreiben noch, Ergebnis unbekannt.
- Rot, absichtlich: der Windows-Test oben.
- Lokal bauen: `ANDROID_HOME=/opt/android-sdk ./gradlew …`; Windows ist ein eigener Bau (`-p desktop`) und braucht JDK 17
  (`apt-get install openjdk-17-jdk-headless`).

## Danach

- Ist alles grün: den Nutzer fragen, ob 0.81.0 veröffentlicht werden soll. Vor dem Zusammenführen diese Datei löschen.
- Nach dem Update den nächsten Kurzbericht des Nutzers auswerten.
- Media3 auf 1.11.2 (nicht Teil von 0.81.0).
- Eigener verschlüsselter Proxy 2 auf einem kleinen gemieteten Server: Angebot steht, Entscheidung des Nutzers. Nicht ungefragt bauen.

## Fertig in 0.81.0

- **„Nur verschlüsselt: An“** öffnet Sender wie „Aus“ (`ProviderTls`), unter Windows gemessen. Gilt auch für Anbieter ganz ohne HTTPS.
- **Sender öffnen:** Schweigt der Video-Server, nimmt die App die andere Fassung des Senders und nennt den Grund. Aufnahmen ebenso.
- **Playlist löschen** bricht das Laden wirklich ab, auf Fire TV, Handy und Windows.
- **Große Playlists:** Gruppen, Länder, Synchronisieren und TV-Guide beschleunigt.
- **Senderstart:** Der Startschub des Anbieters wird nicht mehr übersprungen.

## Was nicht geht

Kann der Video-Server des Anbieters kein HTTPS, ist das Stück zwischen ihm und dem Proxy nicht verschlüsselbar. Das kann keine App ändern.
