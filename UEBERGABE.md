# Übergabe und To-do (Stand 01.01.2027, 01:15 Uhr MEZ)

Veröffentlicht ist **0.80.5**. In Arbeit ist **0.81.0** (versionCode 220) auf dem Zweig **`claude/clever-tesla-wfqj1i`**, alles eingecheckt und
hochgeladen. **0.81.0 ist nicht veröffentlicht.** Der Nutzer dazu: „Vor 0.81.0 muss wirklich alles endgültig behoben sein“, und als goldene
Regel: keine halbfertigen Fixes, immer an der Wurzel. Zusammenführen und veröffentlichen nur, wenn der Nutzer es für diese Version ausdrücklich sagt.
CI starten und die Umgebung ändern darf ohne Nachfrage geschehen. Es gelten die Regeln in `CLAUDE.md`.

## Vorrang: Bild und Ton müssen zusammenbleiben, ohne Ruckler

Auftrag des Nutzers vom 31.12.: Wiedergabefehler, die die App verursacht, müssen weg. Seine Grenze: **Versatz unter 10 ms, und zwar als
Höchstwert, nicht im Mittel.**

### Belegte Fehler der App (alle in 0.80.5)

| | Fehler | Stand |
|---|---|---|
| 1 | Decoder zu langsam: Das Bild pendelte dauernd 40 bis 240 ms hinter dem Ton, weil erst ab 120 ms eingegriffen wurde | eingebaut (Android, Windows) |
| 2 | Durchgereichter Ton (Dolby an Soundbar): fehlende Rahmen summierten sich zu Versatz | eingebaut (Windows reicht nicht durch) |
| 3 | Stand die Tonausgabe kurz (HDMI, Soundbar), kamen Bild und Ton nie wieder zusammen | Android eingebaut |
| 4 | Eigener Ton-Decoder: AC-3/E-AC-3 32 ms, DTS 11 ms falsch beschriftet | behoben, native Tests grün |
| 5 | Software-Bild und Windows: Bilder folgen den Schritten der Tonausgabe, ungleichmäßig | eingebaut (Android, Windows: höchstens 1,8 ms im Test) |
| 6 | Tonausgabe ohne Zeitstempel: Laufzeit nicht abgezogen | Android eingebaut |
| 7 | Senderstart: Der Ton lief mit dem ersten Bild los, das zweite war oft noch in Arbeit (30 bis 80 ms zurück) | Android eingebaut |
| 8 | Lief der Ton langsam aus seiner Zeit, wurde das erst ab 40 ms ausgeglichen (Windows 60 ms) | eingebaut: `SoundAhead` sieht die Lücke, bevor sie gespielt wird |
| 9 | Windows: Java Sound hielt den Ton 23 ms zu früh für gespielt, das Bild lief voraus (höchstens 25,6 ms, am Ausgang gemessen) | behoben und gemessen: `WasapiLine` höchstens 2,5 ms, Ersatz Java Sound höchstens 9,0 ms |
| 10 | Windows: Zeichnen und Bildwechsel zog niemand ab, das Bild kam auf dem Bildschirm im Mittel 23 ms nach seinem Ton | behoben und gemessen: am Bildschirm im Mittel −1,1 ms, höchstens −3,4 ms (562 Bilder, Lauf 53055051913) |
| 11 | Decoder viel zu langsam: Das Bild lief bis über eine Sekunde hinterher, bevor es zum Schlüsselbild sprang | eingebaut (Android, Windows), siehe unten |
| 12 | Eigener Decoder (Android): Die letzten Bilder eines Films kamen nie (5 bei 4 Threads) | behoben (`drain`), native Tests grün |

„Eingebaut“ heißt: verdrahtet, Unit-Tests grün. **Auf einem echten Fire TV ist von 0.81.0 noch nichts gelaufen.**

### Zu langsamer Decoder (Fehler 1 und 11): der letzte Stand

- Derselbe Fall am Windows-Player (Decoder 70 %, 250 Bilder, jedes wird gebraucht): 0.80.5 zeigte 104 Bilder, bis 615 ms zu spät. Jetzt 187, nach der
  Lernphase (die ersten sechs Bilder, bis 168 ms) keins zu spät.
- **Selbst eingebauter Fehler, nie veröffentlicht, in `ce7848a` noch enthalten:** Ein Decoder, der mitkommt, aber nur wenige fertige Bilder vorlegen kann,
  sah langsam aus, weil ihn der Bildschirm bremst. Jedes weggelassene Bild verstärkte das: Im Nachbau fiel bei 60 Bildern/s und drei Puffern jedes
  zweite weg, ebenso bei doppeltem Abspieltempo. Jetzt zählt `LeadKeeper` Warten auf freien Platz nicht als Arbeitszeit und merkt sich, wie viele Bilder
  der Decoder überhaupt vorlegen kann (`most`; eigener Decoder und Windows nennen ihre Plätze mit `room`).
- Festgehalten in `SlowDecoderTest` (über 100 nachgebaute Fälle: 25/50/60 Bilder/s, 2 bis 6 Puffer, Tempo 1/1,05/2, Umschalten mittendrin, Uhr neu
  gestellt): Wer mitkommt, verliert kein Bild. Wer zu langsam ist, zeigt im laufenden Betrieb keins über 10 ms zu spät.
- Ausnahmen im Nachbau: bis drei Bilder in der ersten Sekunde, eins nach einem Hänger bei einem Decoder unter Echtzeit (27 ms), und Sender mit
  Schlüsselbildern nur alle 10 s (dort lieber späte Bilder als 8 s Stillstand).

### Die Bausteine (`app/src/main/java/de/ayutv/player/dna/engine/`, je mit Test)

- `LeadKeeper` sagt vor dem Dekodieren voraus, ob ein Bild zu spät käme; `SparePictures` erkennt entbehrliche Bilder (H.264, HEVC, MPEG-2);
  `LateSkip` verbindet beides, für den Decoder des Geräts, den eigenen und Windows. Ersetzt `HurryPacer`. Reicht Auslassen nicht, endet
  die Bildgruppe früher, und es geht beim nächsten Schlüsselbild pünktlich weiter.
- `SoundTrust` (Fehler 3), `SoundTimes` (2), `SteadyClock` und `FrameGrid` (5), `OutputLatency` (6), `awaitPictureLead` in `DnaEngineCore` (7).
- `LateWatch.lingers`: Ohne entbehrliche Bilder hält der Ton einmal kurz an, wenn das Bild 3 s lang im Mittel 10 ms zurückliegt.

### To-do, in dieser Reihenfolge

1. **Den Fehler mit den wenigen Puffern am echten Player nachstellen.** Der neue `DesktopEngineTest.smoothPictureStaysSmooth` (60 Bilder/s, 659 von 659
   Bildern) ist auch mit dem alten Code grün, er beweist also nichts: Im Test ist der Weg zum Bildschirm 0 ms. Mit `meanDelayUs = { 25_000 }` und einem
   knapperen Decoder muss er mit `LateSkip`/`LeadKeeper`/`DesktopEngine` aus `ce7848a` rot und mit dem neuen Stand grün sein. Für Android ebenso prüfen,
   ob sich das im Emulator zeigt („Bild: im Mittel …“, verworfene Bilder bei einem Sender, der flüssig laufen müsste).
2. **Volle Windows-Tests und volle App-Tests** auf dem neuen Stand. Gelaufen sind bisher nur die Tests von `dna.engine` (App, grün) und die zwei
   Decoder-Tests unter Windows (grün).
3. **CI auf dem neuen Stand:** `build.yml` gewöhnlich und mit `langsam_teil` `alle`, `vorrat`, `filmton`, dazu `desktop.yml` und `windows-ton.yml`
   (diese zwei starten beim Hochladen von selbst, `build.yml` muss von Hand gestartet werden). Im Rundgang
   die Zeilen „Bild: im Mittel …“ mit dem alten vergleichen (Zweig `ci-results`, Stand 9de53b1: bis 1529 ms zu spät bei Decoder 16 bis 54 %).
4. Die Läufe auf `ce7848a` (53057297416 alle, 53057329551, 53057331333) enthalten den Fehler mit den wenigen Puffern. Sie taugen nur zum Vergleich. Windows
   (53057299085) und Windows-Ton (53057299004) sind dort grün.
5. Was rot ist, an der Ursache beheben. Erst wenn alles grün ist, den Nutzer nach der Veröffentlichung fragen und ihm vorher einen Test auf seinem
   Fire TV anbieten.

### Was dabei offen gesagt werden muss

- Ein Bild erscheint nur zum Bildwechsel des Fernsehers: bis 10 ms (50 Hz) bzw. 8 ms (60 Hz) sind dadurch immer möglich.
- Der Bildschirm der Windows-CI ist virtuell. Das Zielen auf den Bildwechsel ist nur im Nachbau belegt (`PictureDelayTest`).
- Steht das Gerät selbst kurz, sind einzelne Bilder zu spät; danach ist das Bild wieder beim Ton.
- Schafft ein Decoder weniger, als die unentbehrlichen Bilder brauchen (etwa unter 55 bis 60 %), hilft nur der Sprung zum Schlüsselbild.
- Was Fernseher oder Soundbar selbst verzögern, meldet Android nicht immer. Dasselbe gilt für Bildschirme am PC.

## Die Punkte der vorigen Übergaben

1. **Live-Vorrat lief selten leer** (53034021740, vorrat3): Die Tonausgabe des Emulators lief 2,1 s voraus, der Sender hat 2 s Vorlauf.
   `LiveSupplyTest` wiederholt eine solche Runde (gemessen an den gespielten Proben); jedes andere Leerlaufen bleibt rot. Seither alle vier Teile grün; mit Punkt 3 oben bestätigen.
2. **Große Playlists: erledigt und belegt** (53033503781, `slow (liste)`).
3. **„Nur verschlüsselt: An“ 9 s bis zum Bild** (beide `keys`-Läufe): Fehler des Tests. Alle drei Sender zeigen denselben Film, `SenderCheck` hielt ihn
   für einen Ersatzfilm. Der Test vergisst das jetzt vor jedem Öffnen; „An“ und „Aus“ sind seither beide grün.
4. **Update-Hinweis:** Ein Fix vom 03.12. (Zweig `claude/epic-mendel-ihik6m`) kam nie nach `main`. Nachgeholt für Fire TV, Handy und Windows: alle 30 Minuten
   nachsehen, vor dem Laden noch einmal, der Hinweis verschwindet dabei nicht.

5. **Playlist im falschen Moment geändert** (gefunden durch einen selten roten `SyncTest`): Unter Windows konnte eine gelöschte Playlist samt Inhalt
   zurückkommen; auf allen Geräten ging ein Umbenennen oder Ausschalten verloren, wenn das Laden gerade seinen Stand eintrug. Jetzt unteilbar.

Offene Pull Requests gibt es nicht. Der Zweig `cool-feynman` (DNA-OS) ist ein eigenes Vorhaben und gehört nicht hierher.

## Prüfungen

- Volle Unit-Tests der App (7cd2f1d): grün. Windows: 208 Tests, 0 Fehler, 3 übersprungen (brauchen ein echtes VPN oder Übersetzungsmodell).
- `windows-ton.yml` misst Bild und Ton unter Windows am wirklichen Ausgang: virtuelle Tonkarte (`ci/windows-tonkarte.ps1`), Aufnahme dessen, was
  Windows ausgibt, und der Bildschirm über Desktop Duplication (`WindowsSoundTest`).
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
