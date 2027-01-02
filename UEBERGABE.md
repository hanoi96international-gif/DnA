# Übergabe und To-do (Stand 02.01.2027, abends)

Veröffentlicht ist **0.80.5**. In Arbeit ist **0.81.0** (versionCode 220) auf dem Zweig **`claude/relaxed-euler-cudwqt`** (führt `claude/exciting-hamilton-sk4mye` fort), alles eingecheckt und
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
| 13 | Frisch geöffnet braucht ein Decoder mit Threads ein Vielfaches seiner Zeit, der Ton lief trotzdem los: die nächsten Bilder bis 78 ms zu spät oder weg | behoben (Windows, eigener Decoder): Uhr und Ton warten, bis vorgearbeitet ist, höchstens 0,4 s. Windows gemessen: 8 von 8 Läufen 300 von 300 Bildern, keins zu spät |
| 14 | Umkopieren und Umrechnen nach dem Decoder (4K: 5 bis 14 ms) rechnete niemand ein | behoben (`HandoverTime`; Windows, eigener Decoder) |
| 15 | Am Ende des Films galt der leere Vorrat als Netzproblem, die letzten Bilder kamen bis 47 ms zu spät | behoben (`stocked`, alle drei Player) |
| 16 | Windows, 1080i: Beide Halbbilder hatten dieselbe Zeit, aus 50 Bildern/s wurden 25; nach einem ausgelassenen Bild kam das zweite 20 ms zu spät | behoben (`FieldTimes`), Test `bothHalvesOfAPictureAreSeen` auf dem alten Stand rot |
| 17 | Eigener Decoder (Android), 1080i (etwa 4:2:2 oder 10 Bit, das kein Gerät kann): Kämme, 25 statt 50 Bilder/s, Farben beider Halbbilder gemischt | behoben, native Tests und Shader geprüft; auf dem Emulator: `HalfPicturesTest`, Film „Avitest Halbbilder in 4:2:2“ |
| 18 | Decoder des Geräts, Halbbilder mit dem unteren zuerst (DV, manche SD-Sender): Bild zitterte; oberste und unterste Zeile kamen vom falschen Halbbild | behoben (`H264Sps.bottomFirst`, `mpeg2BottomFirst`), Test `FieldOrderTest` |
| 19 | Anhalten (Android): Die angezeigte Stelle sprang um die Anlaufzeit des Tons zurück (bis 250 ms, `keys` auf `a7bacea`), weil die Uhr fürs Bild so lange zurückgeht | behoben (`LastPosition`); Windows war richtig |
| 20 | Windows: Uhr und Ton liefen los, bevor das erste Bild da war | behoben: Beide warten auf das erste Bild |
| 21 | Zu langsamer Decoder: Nach einem Sprung leerte sich der eigene und der von Windows, das kostete Bilder | behoben (`Splice`): Es geht nahtlos weiter. Ausnahme H.264 ohne IDR |
| 22 | Decoder des Geräts: Die App hielt fertige Bilder zurück, und mancher Decoder stand solange still (35 von 250 Bildern gezeigt, geschafft hätte er weit über 100) | behoben (`EarlyHandover`): Sie warten auf der Bildfläche, mit ihrer Anzeigezeit |
| 23 | Decoder des Geräts: Kam ein Bild heraus, das nur auf die Reihenfolge gewartet hatte, ging die Zeit davor verloren. Aus 29 ms je Bild wurden 14, er galt als doppelt so schnell wie nötig | behoben (`LeadKeeper.workFromUs`), die Aufnahme von GitHub nachgerechnet; Test `aDecoderThatKeepsTheOrderIsNotFaster`: bei halbem Tempo 97 statt 41 Bilder, bei 90 % 215 statt 197 |
| 24 | Ein Vorlauf, der nur gleich blieb, weil Bilder wegfielen, galt als voller Decoder, und alles Gelernte wurde vergessen | behoben (`sinceDrop`), derselbe Test |
| 25 | Eigener Decoder: Zeichnen auf einem langsamen Gerät (bis 2,5 s je Bild auf dem Testgerät) rechnete niemand ein, Bilder bis 7 s zu spät (Nachbau) | behoben (`DisplayPace`), Test `SlowDisplayTest`: höchstens 10 ms zu spät, gleich viele Bilder |
| 26 | Umrechnen auf der Grafik (1080i, Dolby Vision, HDR): jedes Bild fest 8 ms vorher, ohne die Zeit zum Zeichnen; zweites Halbbild nur bei Tempo 1 richtig | behoben (`GlDeinterlacer`, `InterlaceFlow.secondAtNs`). **Für das Fire TV wichtig, dort noch nicht gelaufen** |
| 27 | Selbst gezeichnete Bilder (eigener Decoder, 1080i, Dolby Vision, HDR): Das Zeichnen begann fest 24 bzw. 8 ms vorher. Bei einem Film mit 24 Hz ist das nach der Rechnung immer einen Bildwechsel (42 ms) zu spät, bei 50 Hz oft | behoben (`DisplayPace.aheadUs`, richtet sich nach dem Fernseher), Test `theLeadFitsTheScreen`. Gerechnet, nicht auf einem Gerät gemessen |
| 28 | Windows: Die Oberfläche (skiko) löst alle 30 s `System.gc()` aus, der Player stand dabei 15 bis 19 ms | behoben (`-XX:+ExplicitGCInvokesConcurrent`), Test `MemoryCleanupTest` |
| 29 | Windows: Ein Zähler, der nur Abfragen zählt, galt als Bildwechsel: auf einem zweiten Bildschirm ein Bild zu spät | behoben (`ScreenClock.counted`), Test `aCounterOfQueriesSaysNothing` |
| 30 | Windows: In 2 von 20 Filmen gingen die ersten neun Bilder 16 ms zu früh ab. Die Vorabmessung am stehenden ersten Bild wartete jedes Mal auf das vorige Zeichnen | behoben (`PictureDelay.Still.gapMs`), Test `waitingForThePictureBeforeDoesNotCount`. Messung mit 20 Filmen läuft (53129357738) |
| 31 | Prüfaufbau: Zwei langsame Geräte brachen vor dem Test ab, Android hielt die Sperre der Netzregeln | behoben (`iptables -w` in `ci/run-slow-device.sh`) |
| 32 | Decoder des Geräts zu langsam: Er stand still, weil die App nicht wusste, wie viele fertige Bilder auf der Bildfläche Platz haben, und hielt Warten für Arbeit | behoben (`EarlyHandover.most` lernt in beide Richtungen, `passes`; `LeadKeeper.blocked…`), Tests `aFullScreenDoesNotStopTheDecoder`, `EarlyHandoverTest` |
| 33 | Nach einer schweren Szene fehlte in seltenen Läufen für immer jedes dritte Bild: Ein Decoder mit 110 % galt noch als halb so schnell | behoben (`LeadKeeper.noteNeeded`, `judge`), Test `afterAHardSceneAllPicturesAreBack` (99,9 bis 100 % der Bilder zurück) |
| 34 | Beginnt eine schwere Szene, stand das Bild 1,0 bis 1,65 s (auch in 0.80.5), weil die App es zu spät merkte | behoben (`LeadKeeper.slowerSince`): im Mittel 0,3 bis 0,85 s, Test `aHardSceneHoldsThePictureOnlyBriefly` |
| 35 | **Zeichnen dauerte zwei- bis dreieinhalbmal so lange wie nötig**, überall, wo die App selbst zeichnet (eigener Decoder, 1080i, Dolby Vision, HDR, Windows): Ein Shader für alle Arten von Bildern, und ohne eigenen Grafikchip rechnet der Prozessor darin für jeden Bildpunkt auch alle Sonderfälle aus | behoben (`GlPrograms`, `YuvVideo.sksl`): ein kurzer je Art von Bild. Bildpunkt für Bildpunkt gleich. Full HD 102 → 33 ms (Android), 1280×720 in NV12 211 → 57 ms (Windows, ein Kern). Tests `GlProgramsTest`, `YuvVideoTest`, auf dem Gerät `HalfPicturesTest` |
| 36 | Windows-Ton: einzelne Bilder 8 bis 15 ms zu spät, wenn der Prüfrechner kurz Kerne wegnahm. Jedes Bild kostete 19 ms Rechenzeit fürs Zeichnen | behoben mit Nr. 35 und 45; Messung mit 20 Filmen zu wiederholen |
| 37 | Prüfaufbau: Die Bremse des langsamen Geräts traf auch Grafikchip und Decoder, denn neue Fäden des Emulators erben sie. Ein Bild zu zeichnen dauerte 1,1 s, das erste bis 4 s (ungebremst 0,17 s). Daher `avi`-Spulen über 15 s und Gruppen ausblenden bis 755 ms | behoben (`ci/only-cores.py`); welche Fäden es waren, steht am Ende jedes `slow`-Laufs. Mit Nr. 35 neu zu messen |
| 38 | Gruppen, Länder, Kindersicherung, Playlist ein/aus: Ein zweiter schneller Druck hieß noch einmal „aus“, wenn die Seite nicht nachkam | behoben (`GroupBook.toggle`, `PlaylistSwitch`; Windows `toggleGroup`, `togglePlaylist`), Tests `everyPressSwitchesWhatIsTrueNow`, `PlaylistSwitchTest`, `pressingTwiceLeavesItOn` |
| 39 | Playlist ausgeschaltet, während sie hinter einer anderen wartete: Sie lud trotzdem, Sendungen standen doppelt im TV-Guide. Gleich wieder eingeschaltet, blieb sie ohne Programm. Windows lud beim Einschalten gar nichts (Programm bis 8 h später) | behoben (`PlaylistRepository.Order`, `Sync.switchedOn`), Tests `switchedOffInTheQueueItDoesNotLoad`, `switchingOffStopsLoadingAndOnBringsEverything` |
| 40 | Gerätetests: `dna_engine` rot (134 Bilder aus dem Decoder, 93 gezeigt) auf `40ab0ac` und `1eb8c4a` | dieselbe Ursache wie Nr. 32, mit dem Fix neu zu prüfen. Rote Abschnitte des Rundgangs legen jetzt jede Bild-Entscheidung ins Ergebnis |
| 41 | Kurzes Stocken galt als zu langsamer Decoder: Die App sprang voreilig zum Schlüsselbild, obwohl die Zeit gereicht hätte (`bild1` bis `bild3`, wohl auch `dna_engine` 43 statt 63 Bilder) | behoben (`LateSkip.hasTime`, `LeadKeeper.slowerSince`, `95a8d9a`), Test `aStumblingDecoderGoesOn` mit festen Mindestzahlen |
| 42 | **Spulen, Umschalten: 8 bis 11 s kein Bild** (`dna_timeshift`, belegt: `SeekWhileBusyTest` rot in 53161714044, grün mit der Behebung in 53161848985). Der alte Bild-Faden gab seinen Decoder noch frei, der neue Strom hielt ihn für seinen eigenen und legte keinen an | behoben (`PictureThread` je Strom, `4e9138d`), Test `SeekWhileBusyTest`. Windows war richtig |
| 43 | Windows, Java Sound: Der Ausgang meldet seine Stelle zeitweise 10 ms zu weit vorn, auf einem von drei Rechnern bis zu jedes siebte Mal, bis 1,5 s lang | behoben (`SoundPosition`, `ca312ca`), an sieben Messreihen nachgerechnet: 99,7 % der Zeit auf 3 ms genau |
| 44 | Prüfaufbau: `MemoryCleanupTest` selten rot, das Objekt lag nicht immer im alten Speicher | behoben (`7ae7d36`) |
| 45 | **Windows: Arbeiten andere Programme voll, kam das Bild bis 78 ms zu spät.** Zeichnen und Ton hatten denselben Vorrang wie alles andere | behoben (`Precedence`, `fd88bf7`): unter Last höchstens 2,9 ms (Windows-Ton 53164651435) |
| 46 | **HE-AAC lag mit dem eigenen Decoder und unter Windows immer 20 bis 30 ms hinter dem Bild.** FFmpeg zieht die Verzögerung der oberen Hälfte des Klangs nicht ab, Androids Decoder schon | behoben (`dnaaudio.c`, `DesktopEngine`): höchstens 0,5 ms, Test `aac_test.c`, `everySoundLiesWhereItBelongs` |
| 47 | **MKV-Filme, deren Ton umgerechnet wurde: Ton 5 bis 23 ms zu spät, auf allen Geräten.** Der Anlauf des Encoders (`CodecDelay`) wurde nicht abgezogen | behoben (`MkvDemuxer`): höchstens 0,6 ms; Opus 1,03 ms, so weit liegt schon die Testdatei daneben |
| 48 | MP3 und MP2: Androids Decoder lässt am Anfang 529 Werte weg, der Ton läge 11 ms voraus (aus Androids Quelltext, nicht am Gerät gemessen) | behoben: immer der eigene Decoder |
| 49 | **Kommt der Ton-Decoder des Geräts nicht nach, standen Bild und Ton 1,4 bis 1,9 s**, der Wechsel kam nach 3 bis 6 s oder nie | behoben: Der eigene übernimmt an derselben Stelle, solange noch Ton bereitliegt (`AudioDecoderWatch`, `ownDecoderTakesOver`), Gerätetest `SoundPlaceTest` |
| 50 | Langsames Gerät: Der Ton lief los, ehe die Seite mit dem Bild da war. Das erste Bild kam dann bis 1,1 s zu spät | behoben (`surfaceDue`), Gerätetest `LateSurfaceTest` Auf `723752e` noch drei von 36 Anläufen, 3 statt 11 Bilder: Jede Seite meldet ihre Fläche an, kurz bevor es sie gibt, und dazwischen galt das als „ohne Bild“. Jetzt bleibt sie angemeldet (`detachSurface(due)`), Tests `theSoundWaitsForASurfaceThatIsAnnounced`, `theSoundWaitsForTheNextSurface` |
| 51 | Stockte ein langsamer Decoder, bekam er für immer ein Bild mehr auf Vorrat, von fünf bis neun. Bei jedem Sprung kamen die alle zu spät | behoben (`LeadKeeper.enough`), Test `stumblingIsNoReasonForMorePicturesInside` |
| 52 | Prüfaufbau: Was der Decoder schafft, galt nach dem letzten von zwanzig Werten, und das Tempo schwankt in fünf Sekunden zwischen 40 und 70 % | behoben: Mittel über die Messung, in beide Richtungen; die Grenze von 60 % bleibt |
| 53 | Zu langsamer Decoder: Für die nächste Bildgruppe wurde zu wenig Vorlauf geholt, weil das Bild nicht mitzählte, an dem er auch ohne freien Platz arbeitet | behoben (`LateSkip.worksOn`): im Nachbau bis 4 % mehr Bilder, das Bild steht ein Fünftel kürzer |
| 54 | **Langsamer Decoder des Geräts: Nach dem Start fehlte oft die ganze erste Sekunde** (`bild2`, `bild3`, wohl auch Rundgang `dna_engine`: 44 statt 64 Bilder). Uhr und Ton liefen mit dem ersten Bild los, der Decoder hatte keins auf Vorrat und kam nie hinein | behoben (`PictureLead`): Der Ton beginnt mit 150 ms Stille, bis dahin arbeitet der Decoder vor. Im Nachbau 44 von 50 Bildern der ersten Sekunde statt 20, mit dem Strom des Gerätetests 45 statt 5. Tests `theFirstSecondRunsToo`, `PictureLeadTest`, auf dem Gerät „erste Sekunde“ in `SlowPictureTest` |
| 55 | **Kam kein Bild (Decoder defekt, keine Bildfläche), blieb auch der Ton 16 s still statt 4**: Die Wartezeit galt für jedes Tonpaket neu (`keys` rot) | behoben: einmal je Strom (`awaitsPictureSinceMs`), Test `withoutASurfaceTheSoundComesAlone` (Grenze von 15 auf 10 s gesenkt) |
| 56 | **Übernimmt der eigene Ton-Decoder mitten im Film (MKV), sprang der Ton an der Nahtstelle um bis zu ⅓ ms, hörbar als Knacken**: MKV nennt nur ganze Millisekunden (`keys` rot) | behoben (`SoundSeam`): Die Nahtstelle wird am Ton selbst gefunden, auf den Abtastwert genau. Tests `SoundSeamTest`, `theOwnDecoderTakesOverWithoutAGap` nach 0, 700, 1510 und 3000 ms |
| 57 | **Windows ohne Grafikkarte** (Fernzugriff, virtueller Rechner, fehlender Treiber): einzelne Bilder bis 15 ms zu spät, weil Windows die nachgebildete Grafik manchmal nur einen Kern nutzen lässt (4 von 42 Filmen; der Verdacht „schlafende Kerne“ ist widerlegt, 53176545650) | behoben (`ReadyPicture`, `ScreenColours`): Die App rechnet das Bild vorher fertig, gezeichnet wird nur noch eine Kopie (37 → 0,3 ms). Auch HDR und Dolby Vision, auf eine halbe Farbstufe genau. Tests `ReadyPictureTest`, `withoutAGraphicsCardPicturesComeReady`, `dolbyVisionComesReadyInTheSameColours`. Messung mit 20 Filmen zu wiederholen |
| 58 | Prüfaufbau: Die Bild-Entscheidungen eines roten Rundgangs standen abgeschnitten im Protokoll | behoben (`ci/run-slow-device.sh`) |
| 59 | Nr. 54 reichte nicht (`3fbcb90`: `bild1` bis `bild3` rot, erste Sekunde): Mit kaltem Decoder sind 150 ms Stille zu kurz | behoben (`6ed8a1f`): Die Stille dauert, bis er wirklich 80 ms vorausliegt (`PictureLead.moreUs`, `leads`), auch bei Filmen ohne Ton und nach einem Zeitsprung. Auf dem Testgerät noch zu bestätigen. Beim Durchreichen (Dolby, DTS) lässt sich keine Stille schreiben, dort gibt es keinen Anlauf |
| 60 | **Ton über 13 s lang mit einem Drittel der echten Zeit, das Bild lief mit** (`bild3`): Der Ton-Decoder des Geräts wurde nicht abgelöst, weil nur das vergebliche Warten auf einen freien Eingang zählte | behoben (`b96e183`, `DeviceSoundDecoder`, `TimeSpent`): Jeder Aufruf zählt. Test `TimeSpentTest`; `SlowPictureTest` verlangt jetzt auch, dass die Uhr mit 95 % läuft. Auf dem Testgerät bestätigt (53192892454, 53192894539: `bild1` bis `bild3`, die Uhr lief überall mit mindestens 99 %) |
| 61 | Die Ton-Schleife war 9860 Befehlseinheiten lang, ab 10.000 übersetzt Android eine Methode nie | behoben (`SoundThread`, mehrere Methoden), `ci/check-apk.py` prüft alle eigenen Methoden. Die längste ist jetzt `PlayerActivity$startAhead$3` mit 9384 |
| 62 | Windows: Java lässt Methoden über 8000 Byte für immer unübersetzt, `PlayerScreen` hat 13.575 und läuft auf dem Faden, der die Bilder zeichnet | behoben (`-XX:-DontCompileHugeMethods`), Test `JavaSettingsTest`. Im Versuch 17-mal schneller, in der App nicht einzeln gemessen |
| 63 | Prüfaufbau: **Das langsame Testgerät maß eine App ohne vorübersetzten Code.** Android lässt ihn bei `debuggable` liegen, trotz „cmd package compile“ | `ci/like-installed.py` nimmt diese Angabe heraus; `TvRunner` meldet, ob der Code gilt, sonst ist der Lauf rot. Auf `be638c0` galt er noch nicht: Die `.idsig` von `apksigner` ließ adb stückweise installieren, behoben in `493a5a8`, **bestätigt** (53197585051: „Der vorübersetzte Code gilt“ in allen drei Teilen). Mit den Werten davor nur vorsichtig vergleichen |
| 64 | Windows-Ton: einzelne Bilder bis 17 ms zu spät (11,1 und 12,9 ms auf einem Klick), obwohl pünktlich übergeben | **Ursache belegt** (Mitschrift von Windows, 53195985430): Zu jeder vollen Minute gibt die Uhr der Taskleiste etwas aus, auch ausgeblendet. Der Bildschirm des Prüfrechners hat keinen Bildwechsel, Windows setzt ihn je Takt nur einmal zusammen und nimmt das Bild der App dann erst danach. Alle neun Fälle auf dem freien Rechner lagen auf einer vollen Minute. Von der App aus nicht zu verhindern; **ob es auf einem echten Bildschirm auch ein Bild je Minute trifft, ist nicht gemessen**. Die Messung legt die Filme jetzt zwischen die vollen Minuten (`awayFromTheMinute`), die Grenze von 10 ms bleibt. Mit 30 Filmen zu bestätigen. In der Messung außerdem behoben: falsche Zählung, kopierte Liste der Meldungen, ein mitgezählter 24. Klick. `DwmEnableMMCSS` ist wieder ausgebaut, eine Wirkung war nicht zu sehen. **Dieselbe Ursache, zweiter Fall** (53201995250, Film 4): Startmenü und Suche von Windows weckten den Bildschirmaufbau 5,5 ms vor dem Bild, ohne dass sie jemand geöffnet hatte. Dazu klingelt der Wecker, auf den das Bild dann wartet, im Mittel 7,8 und höchstens 15,6 ms zu spät. Eine durchgehend feine Uhr (`timeBeginPeriod`) ändert daran nichts (16 Filme im Wechsel), sie ist wieder draußen. Vor der Messung beendet `ci/windows-ruhe.ps1` jetzt Taskleiste, Startmenü, Suche und die Wartung von Windows. 30 Filme: 53203910613 |
| 65 | **Langsames Gerät, erste Sekunde: 6 bis 10 statt 18 Bilder** (53197585051, auch mit vorübersetztem Code). Der Ton begann mit 80 ms Vorlauf, genau dann stand der Decoder 90 bis 170 ms still, und bis sein Tempo feststand, waren zehn Bilder in ihm, alle zu spät | eingebaut (`b119712`): Waren seine letzten Bilder langsamer fertig, als sie zu sehen sind, dauert die Stille, bis er 140 ms vorausliegt (`PictureLead.SLOW_LEAD_US`). Nachbildung bei Tempo 62 %: 20 bis 21 statt 7 bis 16 Bilder. Test `aStumbleWithTheFirstSoundDoesNotCostTheFirstSecond`. Auf dem Gerät nicht genug, siehe Nr. 67 |
| 66 | Prüfaufbau: `device` rot, „Kurzbericht erkennt die Übersetzung nicht“ (53192892454) | behoben (`b551f36`): Der Test-Starter nutzte eine Kotlin-Funktion, die R8 aus der ausgelieferten Fassung entfernt. `LoadedCode` kommt ohne aus. Bestätigung: `device` in 53200878312 |
| 67 | **Langsames Gerät, erste Sekunde, zweite Runde: 3 bis 26 statt 13 bis 23 verlangter Bilder** (`bild` auf `618dba0`, 53205954610). Nr. 65 reichte nicht. Der Decoder nahm elf Bilder, bevor das erste fertig war; bis sein Tempo feststand, ging alles hinein; und die drei, vier schweren Bilder nach dem ersten Ton galten als sein Tempo, also Sprung, obwohl er aufholte | eingebaut (`723752e`): `OpeningFeed` (höchstens fünf ungelesene), Entbehrliches fällt schon vorher weg (`LeadKeeper.startsSlowly`), `UsualCosts` merkt sich das Tempo bis zum nächsten Sender, die ersten 13 zählen nicht (`warmUp`), Stille bis 170 ms Vorlauf, höchstens 1,5 s. Nachgestellt mit 40 auf dem Gerät gemessenen Anläufen: im Mittel 34, 33, 30 statt 22, 18, 9 Bilder; 1 von 1200 Läufen unter der Grenze. Auf dem Gerät (53216061528) reichte es noch nicht, siehe Nr. 71 bis 74. Tests `theFirstSecondRunsWithTheMeasuredStarts`, `catchingUpAfterAHardStartIsNoReasonToJump`, `OpeningFeedTest`, `UsualCostsTest`. |
| 68 | Unter 80 % Tempo lagen auf den wenigen Plätzen der Bildfläche entbehrliche Bilder, der Vorlauf reichte halb so weit (`bild3`, `dna_engine`: 72 statt 103 Bilder) | eingebaut (`723752e`, `LeadKeeper.crowds`), Test `theScreenIsFilledWithPicturesThatCount`. Der Gewinn ist im Nachbau mäßig (4 Plätze, Tempo 60 %: 126 statt 122 von 250; 8 Plätze: 130 statt 119). Ob das auf dem Gerät reicht, zeigt erst der Lauf |
| 69 | Prüfaufbau: `keys` zweimal rot, „Nach dem Spulen kommt kein Bild“ (Sender 2 nach über 5 s) | behoben: Der Sender im Test war eine Datei von 90 s. Auf einem schnellen Rechner las die Aufzeichnung sie in unter 3 s aus und begann von vorn, das ist für `SenderCheck` zu Recht ein Ersatzfilm. Am Rechner nachgestellt: 3 von 3 Läufen mit denselben Zahlen (erste Daten nach 2,0 s, Schlüsselbild nach 6,4 s), mit `dauer.ts` 6 von 6 sofort |
| 70 | **„Live“ nach dem Zurückspulen: bis zu 2,6 s schwarz bei einem Schlüsselbild alle 4 s**, bei selteneren entsprechend länger. Der Sprung ging immer auf die Stelle von vor einer Sekunde, und dort lag oft keins. Auch in 0.80.5, gefunden beim Nachstellen von Nr. 69 | behoben (`KeyPictures`, `LiveTimeshift.startAt`): Er beginnt am letzten Schlüsselbild in der Aufzeichnung, höchstens 10 s zurück. Gemessen im Mittel 5 statt 1167 ms, höchstens 23 statt 2627. Tests `KeyPicturesTest`, `liveDoesNotWaitForTheNextKeyPicture`. Windows hat keinen Zwischenspeicher |
| 71 | **Eigener Decoder auf langsamen Geräten: Gleich nach dem Umschalten kamen die Bilder bis 118 ms hinter dem Ton, dann stand das Bild eine Viertelsekunde** (`bild1` bis `bild3`, 53216061528). Der Ton begann, sobald 80 ms dekodiert waren. Gezeichnet war da erst eins, und dass die Anzeige nicht nachkommt, stand erst nach acht gezeigten Bildern fest | eingebaut: Bis der Decoder vorgearbeitet hat, zeichnet die Anzeige bis zu drei Bilder zur Probe, ohne sie zu zeigen (`DisplayPace.rehearses`). Ist sie zu langsam, beginnt der Ton mit so viel Stille, wie sie braucht (`runUpUs`), auch bei Sendern ohne Ton und auf dem Weg über die Grafik (1080i, Dolby Vision). Was trotzdem zu spät fertig wird, geht nicht auf den Schirm (`misses`). Nachgestellt mit 21 auf dem Gerät gemessenen Anläufen: 0 statt 270 Bilder zu spät, in der ersten Sekunde zusammen 404 statt rund 150 pünktliche. Test `theFirstPicturesAreInTimeToo` |
| 72 | **Eigener Decoder, auch auf schnellen Geräten: Das zweite Bild nach dem Öffnen war bei 50 Hz immer 10 bis 20 ms zu spät.** 20 ms nach dem Ton ist es dran, der Weg auf den Schirm braucht allein 25 | eingebaut: Es ist von der Probe schon fertig gezeichnet und muss nur noch auf den Schirm (`GlYuvRenderer.holds`). Tests `aFastDisplayIsInTimeFromTheSecondPicture`, Gerätetest `aRehearsedPictureIsNotSeenBeforeItsTurn` |
| 73 | Anzeige: Das Warten auf einen freien Platz der Bildfläche zählte als Zeichnen (32 ms fertig, 50 gezählt), zwei lange Bilder ließen fünfzehn weitere ausfallen. Und brauchte sie nur wenig länger, als ein Bild zu sehen ist (22 statt 20 ms), fiel sie mit jedem weiter zurück | eingebaut (`HandoverWait`, `HandoverTime.usualUs`, `DisplayPace.skips`), Tests `waitingForTheScreenIsNotDrawing`, `theUsualTimeIgnoresHiccupsButNotAChange`, `anEvenPaceOnASurfaceWithThreePlaces`, `aDisplayThatWasDisturbedRecovers` |
| 74 | Ein schneller Decoder, der in der ersten Sekunde ein paarmal stockte, galt als zu langsam, und es fielen Bilder weg: Sein Warten zählte als eine ganze Bilddauer Arbeit (1 ms, gemessen bis 40). Sehr wahrscheinlich die Ursache eines selten roten Windows-Tests (`theSoundWaitsUntilTheFirstPictureIsSeen`), direkt mitgeschnitten ist das nicht | behoben (`LeadKeeper.measured`, `newlyUs`, `knownSlow`), Test `WaitingDecoderTest` |
| 75 | **Selbst gezeichnete Bilder waren immer so groß wie der Bildschirm** (eigener Decoder, 1080i, Dolby Vision, HDR), auch bei einem kleinen Sender: bei 1280×720 gut doppelt so viele Bildpunkte wie nötig, bei 720×576 fünfmal so viele. Deshalb schaffte die Anzeige auf den `bild`-Geräten nur 35 bis 45 % der Bilder, obwohl der eigene Decoder alle schaffte | eingebaut (`PaintSize`, nativ `dnawindow_jni.c`): gezeichnet wird höchstens so groß, wie der Film ist, vergrößern tut die Anzeige des Geräts, wie beim Decoder des Geräts auch. Tests `PaintSizeTest`, auf dem Gerät `HalfPicturesTest` (`…PaintsASmallFilmSmall`). Wie viel es bringt, zeigt der nächste `bild`-Lauf. Auch auf dem Fire TV weniger Arbeit für die Grafik, dort noch nicht gemessen. Windows: Dort vergrößert die Grafikkarte beim Zeichnen, eine Anzeige, die es umsonst tut, bietet skiko nicht |
| 76 | **Ein zu langsamer Decoder blieb, auch wenn der andere alles geschafft hätte.** Auf `bild3` zeigte der des Geräts 68 bis 84 von 250 Bildern (9f50764), auf 91bcc1f 65 bis 111, der eigene im selben Lauf 107 bis 118. (Die frühere Angabe, mehr als 79 seien mit vier Plätzen nicht möglich, war falsch.) Unter Windows war es mit einer langsamen Grafikkarte genauso. | Kommt er dauernd nicht nach (vier Sprünge in 8 s, oder 6 s lang unter drei Vierteln der Bilder), darf der andere es vier Sekunden lang zeigen: Wer mehr Bilder zeigt, ohne dass der Ton öfter aussetzt, bleibt, und das gilt eine Woche lang für alle Sender dieser Art (`DecoderContest`, `ContestResults`). Geht der eigene kaputt, kommt der des Geräts zurück, statt dass der Sender endet. Windows wechselt ohne Lücke am Schlüsselbild. Nicht bei 10 Bit und Dolby Vision auf dem Fernseher (der eigene zeigt dort kein HDR) und nicht im Tunneling. Tests: `DecoderContestTest`, `BetterDecoderTest` (Gerät, in `keys`), `DesktopEngineTest` (drei), `SlowPictureTest` „gewählter“. Auf dem Gerät noch nicht bestätigt. |
| 77 | **Die Tonausgabe läuft auf einem überlasteten Gerät beim Öffnen nicht im Takt**, erst mit 0,3- bis 0,6-facher, dann bis zu 1,2 s lang mit 1,3- bis 1,8-facher Geschwindigkeit, und Android wirft dabei Ton weg (`pcm_write was late`). Die Uhr folgt ihr, der Decoder müsste fast doppelt so schnell sein: 10 statt 21 Bilder in der ersten Sekunde (`bild2`, 9f50764, Runde 6). | Die Stille am Anfang geht weiter, bis die Ausgabe 0,3 s im Takt lief (0,6 s, wenn sie noch aufzuholen hat), zusammen höchstens 2 s (`OutputPace`, `PictureLead.moreUs`). Läuft sie von Anfang an im Takt, wartet niemand. An den Mitschriften nachgerechnet: `bild1` im Mittel 0,1 s später, `bild2` 0,7 s, `bild3` 1,1 s; der Takt danach ist auf `bild1` und `bild2` immer richtig, auf `bild3` in 10 von 12 Fällen. |
| 78 | Die Stream-Info unter Windows nannte immer den Prozessor, auch wenn die Grafikkarte dekodierte: gefragt wurde vor dem ersten Bild. | Gilt jetzt nach jedem Bild (`DesktopEngineTest`). |
| 79 | **Ein Decoder, den das Zeigen aufhält, sprang ständig zum nächsten Schlüsselbild und stand dann vor vollen Plätzen** (`bild1` bis `bild3`, Full HD mit 50 Bildern/s, fadbd8e). Die App rechnete jedes Bild gleich teuer. Gemessen kostet eins, das ungezeigt wegfällt, nur 16 bis 32 ms, ein gezeigtes 11 bis 26 mehr. Er galt deshalb für zu langsam zum Aufholen, sprang und lag danach 300 ms voraus; 10 bis 16 % der Zeit stand er. | `LeadKeeper` misst beides getrennt (`given`, `hiddenSpeed`, `hiddenCostUs`), und beim Aufholen zählt, was er ohne Zeigen schafft (`LateSkip.catchUpSpeed`, `hasTime`). Android (beide Decoder) und Windows. Im Nachbau je 5 s 144 statt 134, 87 statt 79, 104 statt 94, 101 statt 99, 81 statt 77 Bilder, und die schwachen Abschnitte sind fast weg (0 bis 3,3 statt 5 bis 12 %). Knapp zu langsam (24 ms je Bild): 170 statt 157, in den schwächsten 5 s 126 statt 75. Test `aDecoderHeldUpByShowingCatchesUpWithoutIt` |
| 80 | **Nach einem Hänger galt der Decoder sekundenlang für doppelt so teuer** („schwere Szene“, die keine war, 0,7- bis 1,9-mal je 5 s). | Verglichen wird höchstens mit der älteren Hälfte, ein einzelner Hänger zählt nicht als Tempo (`LeadKeeper.slowerSince`, `restart`). Test `aHangIsNoHardScene`: 35 statt 68 ms bei wirklichen 30 |
| 81 | Das gemeldete Tempo war der Mittelwert über gezeigte und weggefallene Bilder: 49 bis 62 %, zeigen konnte er 43 bis 50. | `LeadKeeper.showingSpeed`. **Offen gesagt:** Der Gerätetest verlangt 60 % des gemeldeten Tempos. Die Formel ist dieselbe, aber weil das Tempo jetzt stimmt, verlangt sie weniger als vorher |
| 82 | Eigener Decoder auf sehr langsamen Geräten: In der ersten Sekunde 4 statt 11 Bilder (`bild3`). Für die ersten Bilder wird Speicher angelegt, und deren 173 ms galten für alle. | Diese Bilder zählen nicht (`HandoverTime.add(newMemory)`), Test `picturesThatNeedNewMemorySayNothing`. Windows legt nur beim ersten Bild an, und das längste zählt dort ohnehin nicht |
| 83 | Ein knapper Sieg im Vergleich der Decoder galt gleich eine Woche: Danach zeigte der eigene 21 statt 30 Bilder/s (`dna_engine`, `dna_hang`, fadbd8e). | Zeigte auch er nicht alle Bilder, muss er zweimal gewinnen (`ContestResults`, `e295e11`) |
| 84 | **Wechsel vom eigenen Decoder zurück zu dem des Geräts: Der wurde abgelehnt** und lief erst beim zweiten Versuch an, mit halbem Arbeitstakt (fadbd8e, `keys` und `device`, jedes Mal). Der Zeichen-Thread hielt die Bildfläche noch. | Vor dem Anlegen wird auch auf ihn gewartet (`softDrawing`). Gerätetest `theDecoderOfTheDeviceComesBackIfItIsBetter` |
| 85 | Windows-Ton selten rot: ein Bild 18 oder 19 ms neben dem Ton (53287333684, 53288317623), etwa einmal in 30 bis 60 Filmen. **Ursache belegt: die Messung selbst.** Sie sah jede Millisekunde nach, in welcher Methode der zeichnende Thread war. Java hält dafür jedes Mal alle Threads an, selten 19 bis 28 ms lang. Ein zweites Programm als Zeuge lief dabei durch. | Das Nachsehen ist ausgebaut, der Zeuge und das Protokoll der Halte von Java bleiben (`WindowsSoundTest`). Die App tut das unter Windows nie. Android liest den Stapel des Hauptfadens nur, wenn eine Aufgabe dort schon über 35 ms läuft (`UiPerformance`) |
| 86 | **Der Abstand der Bilder galt für 6 % zu groß** (20 ms für 21,3; kurz nach dem Öffnen 40 für 51). Sender schicken Bilder umsortiert, gerechnet wurde mit dem frühesten und spätesten. Jeder Decoder sah schneller aus, als er ist, einer mit 95 % für schnell genug (Gerätetest 02.01.) | behoben (`LeadKeeper.spacingUs`), Test `theSpacingDoesNotDependOnTheOrderOfThePictures` |
| 87 | Das gemeldete Tempo des Decoders ließ sein Stocken aus: 54, 61 und 79 % gemeldet, 49, 55 und 74 geschafft (`bild3` bis `bild1`) | behoben (`showingSpeed`), Test `hangsCountForTheSpeed`. **Das senkt das Soll in `SlowPictureTest` um 8 bis 10 %.** Dafür prüft er zusätzlich, dass im Mittel mindestens 70 % des Tempos zu sehen sind |
| 88 | Nach einer schweren Szene bekam ein Decoder mit 110 % noch 20 s lang nur jedes zweite Bild: Warten auf einen freien Platz zählte als Arbeit, solange es einzeln auftrat | behoben (`strokeWaited`) |
| 89 | Beim Aufholen sprang das Bild eine ganze Sekunde zu weit: Entbehrliche Bilder, die noch im Decoder steckten, drückten das gemessene Aufholtempo | behoben (`LateSkip.extras`, `mixed`). 86, 88 und 89 sind einzeln nötig: Ohne eins davon ist `SlowDecoderTest` rot |
| 90 | **Rundgang `dna_engine` rot in drei Läufen** (67 von 93, 66 von 102, 75 von 97 Bildern in 5 s, Full HD mit 50 Bildern/s). Wie viele fertige Bilder warten können, zeigt sich erst beim ersten Stillstand. Bis dahin sprang das Bild zu weit, und der Decoder stand zweimal fast eine halbe Sekunde | Die App merkt es sich je Decoder (`UsualPlaces`), Test `aDecoderKnownFromBeforeShowsMoreAfterOpening`: im Nachbau bei 50 bis 70 % Tempo 3 bis 7 % mehr Bilder, steht 20 bis 40 % kürzer, falsch gemerkt schadet es nicht. Beim allerersten Öffnen eines Decoders bleibt es beim Lernen. **Am Gerät noch zu bestätigen**: auf `c2be843` war `dna_engine` noch rot (58 von 115), `tour` auch (42 von 109). Seitdem kamen Nr. 95 bis 99 dazu |
| 91 | **Windows, frisch geöffnet: Ein Bildpaar fiel umsonst aus.** Die ersten Bilder dauern ein Vielfaches, und das galt als Tempo des Decoders. Android meldet den Anlauf, Windows tat es nie. `theFirstPicturesAreInTimeToo` war deshalb selten rot (1 von 25), unter Last fast immer (22 von 25). Nr. 86 machte es sichtbar: jedes Mal rot | behoben (`DesktopEngine`, `interrupt(starting = true)`): 115 Läufe ohne und mit Last, keiner rot |
| 92 | `SlowPictureTest` brach mit einem Formatfehler ab, bevor er sein Ergebnis nannte | behoben |
| 93 | `TextFieldTest.backAndEnterOnlyEndTheTyping` rot in einem von drei Läufen: Das letzte „Zurück“ nach Enter kam nicht an. **Ursache offen.** Vermutung: Die Bildschirmtastatur galt noch als offen und schluckte es | Der Test wiederholt den Fall jetzt fünfmal und nennt den Zustand der Tastatur, `run-random-keys.sh` schreibt das Protokoll des Geräts mit. Seitdem nicht wieder rot (`keys` in 53304268351 und 53304274739 grün). **Das ist kein Beleg, dass es behoben ist** |
| 94 | **Windows-Ton mit 30 Filmen, selten rot** (53290202633; 53317008708, 53317014551 und 53317020980 mit 13,9 bis 62,8 ms). **Ursache belegt:** Der Faden, der die Bilder zeichnet, stand in jedem vierten Film einmal 14 bis 150 ms. Vor jeder Aufgabe der Oberfläche ging Java den Aufrufstapel durch (`AccessController`) und brauchte dafür die eine Sperre (`ThreadCritical`), unter der es alle 5 s Speicher vom Übersetzen wegräumt. Selten rot war es nur, weil die Prüfung nur jedes 25. Bild ansah | `3fda7d3`: Java 25 für App und Prüfungen (ab 24 entfällt das Durchgehen), Test `nobodyWalksTheStackForEveryTask`, dazu prüft der Selbsttest der fertigen App ihre Java-Fassung. `WindowsSoundTest` hält jetzt jedes Bild gegen den Ton. **Noch zu bestätigen** (30 Filme, dreimal). **Offen:** welche Methode beim Übersetzen rund 300 MB braucht, die Messung nennt sie jetzt |
| 95 | **Erste Sekunde, `bild3`:** Der Ton begann, während die Tonausgabe noch aufholte, und lief danach bis 1,5-mal so schnell (11 bis 16 statt 20 Bilder). Gemessen wurde an der geglätteten Uhr, und die verdeckte es | `OutputPace` misst, was die Ausgabe wirklich geholt hat, auch über 600 ms; solange sie stockt, liegen 260 statt 100 ms Stille bereit. Tests mit den aufgezeichneten Zeiten. **Am Gerät noch zu bestätigen** |
| 96 | **Erste Sekunde, `bild1`, eigener Decoder:** Zwei Hänger in den ersten sieben Bildern galten als Tempo (47 statt 17 ms), das Bild sprang 0,6 s weit (7 statt 10 Bilder) | Bis 24 Bilder gemessen sind, zählt das bekannte Tempo mit (`LeadKeeper.withUsual`), Test `aStumbleAfterSwitchingIsNotItsTempo`. **Am Gerät noch zu bestätigen** |
| 97 | Beim Wechsel des Decoders gingen Bilder verloren, die der vorige angenommen und noch nicht gezeigt hatte: Das Bild stand bis zum nächsten Schlüsselbild | `TakenPictures` gibt sie dem nächsten, mit Test. **Am Gerät noch zu bestätigen** |
| 98 | Der Vergleich der Decoder maß deren Anlauf mit und löste den besseren wieder ab (`bild3`: 17 statt 15 Bilder je Sekunde) | Die erste Sekunde zählt nicht, der Gewinner bleibt, solange er mindestens so viel zeigt (`DecoderContest`), mit Test. **Am Gerät noch zu bestätigen** |
| 99 | Im Protokoll stand „kommt nicht nach (100 % Echtzeit)“, solange nichts gemessen war | „Tempo noch nicht gemessen“ |
| 100 | **Erste Sekunde, `bild2`, Decoder des Geräts, Runde 3:** 17 statt 19 Bilder. Direkt nach der Stille kam 487 ms lang kein Bild, obwohl der Rechner ruhig war; alle vier Plätze waren voll. Danach sprang das Bild zu weit | **Ursache offen** |

„Eingebaut“ heißt: verdrahtet, Unit-Tests grün. **Auf einem echten Fire TV ist von 0.81.0 noch nichts gelaufen.**

### Zu langsamer Decoder (Fehler 1 und 11): der letzte Stand

- Derselbe Fall am Windows-Player (Decoder 70 %, 250 Bilder, jedes wird gebraucht): 0.80.5 zeigte 104 Bilder, bis 615 ms zu spät. Jetzt 162, keins
  zu spät.
- Zu schwere 4K-Filme am Windows-Player (4 Kerne, rund 65 bis 70 % Tempo, 800 Bilder): H.264 348 bis 368 gezeigt, HEVC 351 bis 423, in drei Läufen
  keins über 10 ms zu spät (höchstens 8 ms). Auf `a7bacea` waren es 345 und 257, bis 330 ms zu spät.
- **Selbst eingebauter Fehler, nie veröffentlicht, in `ce7848a` noch enthalten:** Ein Decoder, der mitkommt, aber nur wenige fertige Bilder vorlegen kann,
  sah langsam aus, weil ihn der Bildschirm bremst. Jedes weggelassene Bild verstärkte das: Im Nachbau fiel bei 60 Bildern/s und drei Puffern jedes
  zweite weg, ebenso bei doppeltem Abspieltempo. Jetzt zählt `LeadKeeper` Warten auf freien Platz nicht als Arbeitszeit und merkt sich, wie viele Bilder
  der Decoder überhaupt vorlegen kann (`most`; eigener Decoder und Windows nennen ihre Plätze mit `room`).
- Festgehalten in `SlowDecoderTest` (über 100 nachgebaute Fälle: 25/50/60 Bilder/s, 2 bis 6 Puffer, Tempo 1/1,05/2, Umschalten mittendrin, Uhr neu
  gestellt): Wer mitkommt, verliert kein Bild. Wer zu langsam ist, zeigt im laufenden Betrieb keins über 10 ms zu spät.
- **Decoder mit Threads** (eigener, Windows): Bei T Threads dauert ein Bild T-mal so lange, wie sein Tempo sagt, und nach einem Sprung beginnt er von
  vorn. `LeadKeeper.parallel` rechnet das ein und zählt die Bilder des Anlaufs nicht mit. Im Nachbau mit 4, 8 und 16 Threads kommt keins zu spät, solange
  ein Bild unter 1 s braucht.
- **Nach einem Sprung** wird ein Decoder geleert, statt das Alte bis zum Schlüsselbild zu Ende zu rechnen, wenn es ohnehin zu spät käme
  (`discards`, `restLate`, `recheck`; alle drei Player). Was er vorher fertig bekommt, wird noch gezeigt.
- Die Vorhersage schwang sich auf (bis −470 ms), weil sie ihren eigenen Fehler doppelt zählte; behoben. Ein Rückstand wächst nicht mehr ohne Grenze.
- Ausnahme im Nachbau: Sender mit Schlüsselbildern nur alle 10 s (dort lieber späte Bilder als 8 s Stillstand).

### Die Bausteine (`app/src/main/java/de/ayutv/player/dna/engine/`, je mit Test)

- `LeadKeeper` sagt vor dem Dekodieren voraus, ob ein Bild zu spät käme; `SparePictures` erkennt entbehrliche Bilder (H.264, HEVC, MPEG-2);
  `LateSkip` verbindet beides, für den Decoder des Geräts, den eigenen und Windows. Ersetzt `HurryPacer`. Reicht Auslassen nicht, endet
  die Bildgruppe früher, und es geht beim nächsten Schlüsselbild pünktlich weiter.
- `SoundTrust` (Fehler 3), `SoundTimes` (2), `SteadyClock` und `FrameGrid` (5), `OutputLatency` (6), `awaitPictureLead` in `DnaEngineCore` (7).
- `HandoverTime` (14), `FieldTimes` (16), `InterlaceFlow` (Abstand der Bilder, für das zweite Halbbild).
- `LateWatch.lingers`: Ohne entbehrliche Bilder hält der Ton einmal kurz an, wenn das Bild 3 s lang im Mittel 10 ms zurückliegt.

### Seit `91eee9b` dazugekommen (jeweils mit Test)

- **Wenige Puffer, am echten Windows-Player nachgestellt** (`1866a0e`): alter Code 936 von 1200 Bildern, neuer 1200 von 1200.
- **Untertitel eines anderen Films** (`e5f5326`): Ein knapper Treffer am Ton gilt nur vorläufig und wird nicht gemerkt (`SpeechSync.marginal`).
- **Sender öffnen bei zu langsamem Decoder** (`0d8b17d`): Elf Bilder auf Vorrat ließen das erste Schlüsselbild verpassen. `LeadKeeper.enough` bremst
  unter 80 % Tempo. Im Nachbau kommt das 11. Bild nach höchstens 1,18 s statt 2,18 s. Auf dem Emulator noch zu bestätigen (`keys`).
- **Windows-Lauf rot durch „429“ von Maven Central** (`38aeffe`): Beide Projekte laden zuerst von Google und dessen Spiegel.
- **Windows vergleicht mehrere Untertitel-Dateien am Ton** (`24448b7`, `SoundCompare`), wie das Fire TV. Geprüft ist die Auswahl, nicht der ganze Weg
  mit echter Suche.
- **Einzelne Bilder bis 32 ms zu spät kurz nach dem Start** (`a7bacea`): jetzt höchstens 7 ms in 450 nachgestellten Läufen.

- **„Auflösung nicht erkannt“ im Rundgang** (91eee9b): `SenderCheck` merkte sich Filme über Abschnitte hinweg. Der Rundgang vergisst sie jetzt vor jedem.
- Die Protokolle der langen Läufe liegen auch am Lauf selbst (`device-results`, `slow-results-…`): `ci-results` gehört immer nur dem letzten.

### To-do, in dieser Reihenfolge

0. **Zuerst:** Nr. 94 bestätigen, Ursache von Nr. 100 finden und beheben, Nr. 93 beobachten. Nr. 79 bis 90 und 95 bis 98 auf den Geräten bestätigen (`bild`, `tour`, `keys`, gewöhnlicher Build). Gestartet auf
   `969cdab`: `bild`, `tour`, `keys` und gewöhnlich (53316868383, 53316874990, 53316881269, 53316888028), dazu Windows-Ton mit 30 Filmen auf `3fda7d3` (53319242352, 53319248155 und einer mehr).
   **Ab `3fda7d3` braucht der Windows-Teil Java 25** (`apt-get install openjdk-25-jdk`), die Fire-TV-App weiter 17.
1. **CI auf dem neuesten Stand auswerten:** Build gewöhnlich, dazu `langsam=true` mit `alle`, `vorrat` und `filmton`; Windows und Windows-Ton laufen beim
   Hochladen von selbst. Was rot ist, sofort an der Ursache beheben (Regel des Nutzers in `CLAUDE.md`).
2. **Darin nachsehen:** `dna_engine` zeigt mindestens 60 % des Decoder-Tempos; `HalfPicturesTest` und „Avitest Halbbilder in 4:2:2“ grün; keine Fehler
   des Decoders nach „geleert“; `aNarrowMatchDoesNotKeepTheWrongFile` kommt über „knapp“ zu „versatz“; Sender gehen schneller auf als auf `ce7848a`
   (2,8 s); „Bild: im Mittel …“ mit `ce7848a` vergleichen (dort rund 50 verworfene Bilder je 5 s trotz 130 ms Vorsprung).
3. Erst wenn alles grün ist, dem Nutzer einen Test auf seinem Fire TV anbieten und dann nach der Veröffentlichung fragen.

### Was dabei offen gesagt werden muss

- Der Vergleich der Decoder kostet beim ersten Sender einer Art, bei dem der erste nicht nachkommt, einmal rund 10 bis 15 s schlechteres Bild, auf dem Fernseher dazu je Wechsel ein kurzes Stocken.
- War das Ergebnis des Vergleichs knapp, wiederholt er sich beim zweiten Sender dieser Art.
- Kommt die Tonausgabe eines überlasteten Geräts auch nach 3 s nicht in den Takt, geht es trotzdem los (bis dahin ist es still): Ton, den Android dann wegwirft, kann die App nicht zurückholen.
- Ein Bild erscheint nur zum Bildwechsel des Fernsehers: bis 10 ms (50 Hz) bzw. 8 ms (60 Hz) sind dadurch immer möglich.
- Der Bildschirm der Windows-CI ist virtuell. Das Zielen auf den Bildwechsel ist nur im Nachbau belegt (`PictureDelayTest`).
- Steht das Gerät selbst kurz, sind einzelne Bilder zu spät; danach ist das Bild wieder beim Ton.
- Schafft ein Decoder weniger, als die unentbehrlichen Bilder brauchen (etwa unter 55 bis 60 %), hilft nur der Sprung zum Schlüsselbild.
- Viele Threads und sehr wenig Tempo (16 Threads unter etwa 38 %: ein Bild braucht über 1 s): Dann steht das Bild bis 5 s, und einzelne kommen zu spät.
- Ist der Decoder zu langsam, liegen bis zu 0,5 s fertige Bilder schon auf der Bildfläche. Nach „Pause“ laufen sie noch durch; zurückholen lässt Android sie nicht.
- Beginnt auf einem zu langsamen Decoder eine schwere Szene, steht das Bild im Mittel 0,3 bis 0,85 s, selten bis 1,7 s.
- Braucht ein Gerät für ein einziges Bild länger als das Bild dauert, zeigt es nur so viele, wie es zeichnen kann. Die sind dann pünktlich.
- H.264 ohne IDR-Bilder kann nicht nahtlos springen: Der eigene Decoder leert sich dort weiter vor jedem Sprung.
- Kommen Schlüsselbilder nur alle 4 bis 10 s, steht ein überforderter Decoder höchstens 3 s, danach sind Bilder zu spät.
- Ein schneller Decoder mit schwerem Anfang verliert beim allerersten Öffnen nach dem Start der App etwa sechs Bilder der ersten Sekunde. Danach kennt ihn die App.
- `SlowPictureTest` misst die erste Sekunde seit `723752e` in echter Zeit. Vorher endete sie, sobald eine Sekunde Ton gespielt war, und die Tonkarte des Emulators holt anfangs auf
  (nach 0,2 bis 0,9 s). Die Grenze von 60 % ist unverändert.
- Wie viele fertige Bilder ein Decoder vorlegen kann, lernt die App erst beim ersten Stillstand und merkt es sich, bis sie beendet wird.
- Was Fernseher oder Soundbar selbst verzögern, meldet Android nicht immer. Dasselbe gilt für Bildschirme am PC.

## Die Punkte der vorigen Übergaben

1. **Live-Vorrat lief selten leer** (53034021740, vorrat3): Die Tonausgabe des Emulators lief 2,1 s voraus, der Sender hat 2 s Vorlauf. Seither in 18
   Läufen mit 216 Runden nicht wieder vorgekommen. `LiveSupplyTest` durfte eine solche Runde wiederholen; diese Ausnahme ist gestrichen, jedes Leerlaufen ist rot.
2. **Große Playlists: erledigt und belegt** (53033503781, `slow (liste)`).
3. **„Nur verschlüsselt: An“ 9 s bis zum Bild** (beide `keys`-Läufe): Fehler des Tests. Alle drei Sender zeigen denselben Film, `SenderCheck` hielt ihn
   für einen Ersatzfilm. Der Test vergisst das jetzt vor jedem Öffnen; „An“ und „Aus“ sind seither beide grün.
4. **Update-Hinweis:** Ein Fix vom 03.12. (Zweig `claude/epic-mendel-ihik6m`) kam nie nach `main`. Nachgeholt für Fire TV, Handy und Windows: alle 30 Minuten
   nachsehen, vor dem Laden noch einmal, der Hinweis verschwindet dabei nicht.

5. **Playlist im falschen Moment geändert** (gefunden durch einen selten roten `SyncTest`): Unter Windows konnte eine gelöschte Playlist samt Inhalt
   zurückkommen; auf allen Geräten ging ein Umbenennen oder Ausschalten verloren, wenn das Laden gerade seinen Stand eintrug. Jetzt unteilbar.

Offene Pull Requests gibt es nicht. Der Zweig `cool-feynman` (DNA-OS) ist ein eigenes Vorhaben und gehört nicht hierher.

## Prüfungen

- **Windows**: Auf `fe471c9` grün (53171936547, 53171936563): Java Sound höchstens 1,8 ms, WASAPI 2,8 ms,
  Bildschirm 2,7 ms, unter voller Last 3,0 ms.
- **Geräte** auf `fe471c9`: `device` und Sicherheit überall grün. Rot waren `keys` (Nr. 55 und 56, in allen drei Läufen), `bild2` und `bild3` (Nr. 54,
  53171934375) und `dna_engine` im Rundgang des langsamen Geräts (wohl Nr. 54, 53171936991). Auf dem letzten Stand alles noch einmal ganz: gewöhnlich, `alle`,
  `vorrat`, `filmton`.
- **Maßstab der Bild-Prüfungen:** Ein zu langsamer Decoder kann je Sekunde höchstens `min(50, 1000/k, 1000/n, 5/(1 − I/n))` Bilder zeigen (k = Zeit je Bild, n = je
  nötigem Bild, I = Abstand der nötigen; die beiden letzten nur, wenn n > I). Die 60 % von `SlowPictureTest` und `dna_engine` zählen nur das Tempo und verlangen in
  manchen Läufen fast alles, was geht. Erst die echten Verluste beheben, dann prüfen, ob der Maßstab zu berichtigen ist.
- Auf einem Gerät messen Ton und Übergabe `SoundPlaceTest` (`AyuTonlage` im Protokoll), den Start ohne Bildfläche `LateSurfaceTest` (`AyuFlaeche`).
- `LateSkip.notes` schreibt jede Entscheidung mit ihrer Zeit mit; `SlowPictureTest` legt sie ins Protokoll (`slow (bild1–3)`). `Z` = eigener Decoder hat gezeichnet,
  `Y` = Umrechnen auf der Grafik. Damit lässt sich ein Gerätelauf am Rechner nachrechnen.
- `windows-ton.yml` misst Bild und Ton unter Windows am wirklichen Ausgang: virtuelle Tonkarte (`ci/windows-tonkarte.ps1`), Aufnahme dessen, was
  Windows ausgibt, und der Bildschirm über Desktop Duplication (`WindowsSoundTest`).
- Lokal bauen: `ANDROID_HOME=/opt/android-sdk ./gradlew …` (JDK 17); Windows ist ein eigener Bau (`-p desktop`) und braucht JDK 25
  (`apt-get install openjdk-17-jdk-headless openjdk-25-jdk`).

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
