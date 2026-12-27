# DnA-TV

Schneller, moderner IPTV-Player für **Fire TV** und Android TV. Gebaut mit Kotlin, Jetpack Compose for TV und einer eigenen Wiedergabe-Engine (DNA Engine).

DnA-TV ist ein reiner Player. Sender, Filme und Serien kommen aus deinem eigenen Zugang (M3U oder Xtream Codes).

## Was DnA-TV besser machen will

| Problem bei anderen Playern | DnA-TV |
|---|---|
| 4K ruckelt oder startet langsam | Hardware-Decoder mit Fallback, Pufferprofile (Schnell, Ausgewogen, Stabil 4K), optionaler Tunneling-Modus, schonende Anpassung der Bildwiederholrate (50 Hz / 23,976 Hz) |
| Langsames Umschalten | Der TS-Stream startet ohne auf einen Keyframe zu warten, Verbindungen bleiben offen, das letzte Bild bleibt beim Zappen stehen. Die Umschaltzeit wird gemessen und im Stream-Info angezeigt |
| Lange Gruppenlisten mit Ländern, die man nie schaut | Gruppen pro Playlist ausblenden. Die Auswahl bleibt auch nach dem Aktualisieren erhalten |
| Große Playlists machen die App träge | Streaming-Parser für M3U, XMLTV und Xtream. Nichts wird komplett in den Speicher geladen. Der Import läuft in einer Transaktion im Hintergrund |
| Premium-Abo für Grundfunktionen | Alles ist frei: mehrere Playlists, Favoriten, EPG, Suche, Weiter schauen |
| Suche nur nach Sendernamen | Eine Suche über Sender, laufende und kommende Sendungen, Filme und Serien |
| Keine Empfehlungen | Die Startseite zeigt „Weiter schauen“, „Zuletzt gesehen“, Favoriten mit aktuellem Programm und „Mehr aus …“ für deine meistgeschauten Gruppen. Alles wird lokal berechnet, ohne Cloud |

## Funktionen (Version 0.80)

- **Quellen:** M3U/M3U8 (URL, gzip), XMLTV-EPG (auch `.xml.gz`), Xtream Codes API (Live, Filme, Serien, EPG)
- **TV-Guide automatisch:** Ohne Eintrag kommt das EPG vom Anbieter (Xtream `xmltv.php`, bei einer M3U die Adressen aus `url-tvg`). Eigene EPG-Adressen (mehrere mit Komma) gehen vor; jede weitere Quelle füllt Sender, für die noch nichts da ist, und ersetzt ein Programm nur, wenn ihres nachweislich besser passt (richtiger Sender, eigenes Land, richtige Sportart). „Sendepause“ zwischen zwei Spieltagen bleibt also stehen. Was dann noch fehlt, ergänzt DnA-TV aus freien EPG-Quellen (abschaltbar unter *Einstellungen → Anzeige*, höchstens einmal am Tag geladen, nur für Länder, in denen noch Sender ohne Programm sind). Sendernamen werden auch mit Länder-Vorsatz und Formatzusatz (SD, HD, Full HD, 4K, UHD, RAW) erkannt, Zeitversatz-Sender zeigen das Programm des Hauptsenders passend verschoben. *Einstellungen → Playlists* zeigt je Quelle, wie viele Sender sie abdeckt, und welche ohne Programm sind.
- **Gruppen ein- und ausblenden:** pro Playlist, getrennt für Live TV, Filme und Serien (*Einstellungen → Playlist → Gruppen*), mit Filter und „Alle ein/aus“. Schneller geht es mit langem Druck auf OK auf einer Gruppe in der Liste. Ausgeblendete Gruppen verschwinden überall: in Listen, TV-Guide, Suche, Startseite und beim Zappen. Sie bleiben auch nach dem Aktualisieren ausgeblendet.
- **Live TV:** Gruppen, Senderliste mit aktuellem Programm und Fortschritt, Detailspalte mit den nächsten Sendungen, Favoriten (OK lange drücken)
- **TV-Guide:** EPG-Raster pro Gruppe, 2-Stunden-Fenster, das sich mit links/rechts verschieben lässt, 7 Tage im Voraus, mit Sendungsbildern, „🔴 LIVE“-Kennzeichen und Spielpaarungen bei Sportübertragungen
- **Sport:** alle Spiele und Live-Übertragungen über alle Sender, nach „Jetzt live“, „Heute“, „Morgen“ (Filter: Fußball, Meine Vereine). Die Tabellen der Bundesliga, 2. und 3. Liga haben eine eigene, hervorgehobene Zeile „📊 Tabellen“ (gefolgte Vereine markiert); Spielstände zeigt die App nicht. OK halten auf einem Spiel = Verein folgen: Vor jedem seiner Spiele kommt eine Erinnerung mit dem Sender
- **Doppelte Sender zusammengefasst:** SD-, HD-, Full-HD- und 4K-Fassung desselben Senders erscheinen einmal in der besten Fassung; fällt sie aus, schaltet der Player automatisch auf die nächste
- **Länderauswahl:** nach dem ersten Laden (und unter *Einstellungen → Playlists → Länder auswählen*) Länder mit einem Klick ein- und ausblenden, z. B. „Nur Deutschland, Österreich, Schweiz“
- **Player:** Hoch/Runter schaltet um, OK oder links öffnet die Senderliste, rechts zeigt das Stream-Info (Auflösung, fps, Codec, Decoder, verworfene Frames, Leitung, Startzeit), Zifferntasten wählen direkt einen Sender, die „Letzter Sender“-Taste bzw. die blaue Taste springt zurück, Menü-Taste setzt einen Favoriten. Erkennt 4K, HDR10, HLG und Dolby Vision
- **Untertitel (Filme & Serien), optional:** standardmäßig aus, im Film mit der Menütaste ☰ einschalten (oder in den Einstellungen „automatisch einschalten“). In **41 Sprachen**:
  1. eingebettete Spur des Films,
  2. echte Untertitel von [OpenSubtitles](https://www.opensubtitles.com) in der Wunschsprache (per Datei-Hash zeitgenau, sonst nach Titel/Jahr). Passen sie zeitlich nicht (andere Fassung, 25 statt 23,976 fps), richtet DnA-TV sie **automatisch aus** (und verfeinert laufend; Stand im Untertitel-Menü unter „Ausrichtung“): an eingebetteten Untertiteln, an einer per Datei-Hash genau passenden Datei in einer anderen Sprache oder, wenn es beides nicht gibt, **am gesprochenen Ton**. Dafür erkennt ein kleines neuronales Netz auf dem Gerät, wann gesprochen wird (auch unter Musik und Geräuschen; der Ton verlässt das Gerät nicht), meist nach 2–5 Minuten, bei Filmen mit wenig Dialog später; auch bei gekürzten Fassungen und nach einem Schnitt. Hat der Film eigene Untertitel (in irgendeiner Sprache), geht das **sofort**: MKV und MP4 nennen im Verzeichnis der Datei die Zeiten aller Einblendungen, damit steht die Lage für den ganzen Film meist in unter einer Sekunde nach dem Laden fest, auch mit fehlenden Szenen. Die Ausrichtung wird gespeichert und gilt beim nächsten Ansehen sofort. Untertitel eines anderen Films werden erkannt und ersetzt. Bei der Auswahl zählen Bildrate und Länge des Films, bei Serien Staffel und Folge,
  3. gibt es keine: **Übersetzung direkt auf dem Fire TV** (OPUS-MT, ohne Konto, ohne Zeichengrenze, nach dem ersten Laden offline) einer eingebetteten Spur oder einer geladenen Datei – vorausschauend, damit die Zeilen fertig sind, bevor sie erscheinen. Optional DeepL/LibreTranslate,
  4. eingebettete Spuren lassen sich auch **live übersetzen** (jede Zeile beim Erscheinen).
  Alles Geladene und Übersetzte wird gespeichert; mehrere Sprachen hängen gleichzeitig am Film.
- **Ton- und Untertitelmenü (☰-Taste):** Audiospuren mit Sprache und Format (Dolby Atmos, Dolby Digital Plus, DTS, 5.1), Untertitelspuren, Online-Suche. Bei Live TV zusätzlich Favorit setzen.
- **Stabilität:** Ein Watchdog erkennt eingefrorene Streams (Dauer-Puffern, stehendes Bild) und verbindet automatisch neu. Stürzt der Decoder bei aktivem Tunneling ab, wird Tunneling für diesen Stream abgeschaltet und neu gestartet. Kurzer Lese-Timeout (12 s), damit tote Verbindungen schnell auffallen. Bei Fehlern gibt es bis zu drei Wiederholungen, HLS ohne Endung wird automatisch erkannt.
- **Proxy nur für DnA-TV – Proxy 1, Proxy 2 oder beide:** *Einstellungen → Netz & Daten → Proxy* (oder per Handy): **Aus, Nur Proxy 1, Nur Proxy 2 oder Proxy 1 + Proxy 2**, je Proxy HTTP, HTTPS oder SOCKS5, für alle Verbindungen oder nur ausgewählte Playlists. Bei *Proxy 1 + Proxy 2* läuft jede Verbindung DnA-TV → Proxy 1 → Proxy 2 → Anbieter: Der Anbieter sieht nur die IP von Proxy 2, deine eigene IP kennt allein Proxy 1. Beide Proxys müssen Tunnel erlauben (SOCKS5 immer, HTTP-Proxys meist). HTTP und SOCKS5 verschlüsseln nichts, bei http-Adressen kann jeder auf dem Weg mitlesen; die Art **HTTPS** verschlüsselt den Weg zum Proxy (muss der Proxy-Anbieter unterstützen). Fällt ein Proxy aus, spielt nichts heimlich direkt weiter; die Meldung nennt, welcher Proxy scheiterte. Die **Stream-Info** zeigt den Weg Glied für Glied („über Proxy 1 (SOCKS5 · Land · IP) → Proxy 2 (HTTP · Land · IP) → Anbieter“). „Proxy testen“ zeigt die IP direkt, über Proxy 1 allein und über die ganze Kette (Proxy 2 allein nie – er soll deine IP nicht sehen); der **Proxy-Speedtest** misst nacheinander direkt, Proxy 1 und Proxy 1 → Proxy 2 und sagt, welcher Proxy bremst. Ebenso in der Windows-App.
- **Fernseher aus, Stream aus:** Meldet das Gerät „HDMI getrennt“ oder „Bildschirm aus“, hält Live TV an und läuft beim Einschalten weiter. Nach 4 Stunden Live TV ohne Tastendruck fragt DnA-TV nach („Schaust du noch?“) und beendet die Wiedergabe ohne Antwort nach 5 Minuten – so läuft kein Sender die Nacht durch und belegt die Verbindung beim Anbieter.
- **Filme und Serien:** Kategorien, Poster-Raster, Staffeln und Episoden (Xtream), Fortsetzen an der letzten Position
- **Automatische Aktualisierung:** Playlists alle 12 Stunden, EPG alle 8 Stunden
- **Catch-up und Timeshift:** vergangene Sendungen aus dem Archiv des Anbieters (Xtream `tv_archive`, M3U `catchup`), laufende Sendung von Anfang, Live anhalten und zeitversetzt weiterschauen
- **Aufnahmen und Downloads:** Sendungen aus dem TV-Guide aufnehmen, Filme herunterladen; läuft im Hintergrund weiter, auch wenn die App zu ist. Das geht auch bei HLS, verschlüsselt oder mit dem Ton in eigenen Teilen. Bricht der Sender kurz ab, ist in der Aufnahme danach nichts doppelt
- **Repariert sich selbst:** Wird die Datenbank beschädigt (Stecker gezogen, Speicherfehler), legt DnA-TV sie beim nächsten Start neu an. Playlists, Favoriten, eigene Gruppen und Verlauf kommen aus einer zweiten, verschlüsselten Fassung zurück, Sender, Filme und TV-Guide werden neu geladen. Ist der Speicher des Geräts voll, läuft das Bild weiter, und die App räumt auf.
- **Erinnerungen:** an Sendungen und an Spiele gefolgter Vereine, mit Umschalten auf Knopfdruck
- **Profile und Kindersicherung:** eigene Favoriten und Verlauf je Profil, Gruppen mit PIN sperren
- **Updates in der App** und **Abgleich mit Handy und Windows** (Favoriten, Weiter schauen, eigene und ausgeblendete Gruppen): Jedes Gerät hat so eine Kopie; gehen die eigenen Gruppen auf einem verloren, bringt der nächste Abgleich sie zurück. Wer denselben Zugang noch einmal eingibt (auch per Handy), aktualisiert den vorhandenen statt einen zweiten anzulegen. Installiert wird mit dem Installer des Geräts: Er zeigt den Fortschritt und danach „Öffnen“. Die neue Fassung macht sich nebenbei schnell, während sie schon läuft; ganz flüssig sind die Menüs ab dem nächsten Verlassen und Öffnen.
- **Konferenz und Multiview:** zweiter Sender als kleines Bild oder nebeneinander gleich groß (☰ → „Nebeneinander“), ⏩ tauscht, der Ton folgt dem Hauptbild
- **Reiter „Apps“:** Streaming- und Musik-Apps mit einem Klick: Fire TV startet die Fire-TV-App, das Handy die Handy-App (nicht installiert: Appstore), Windows die Webseite im Standard-Browser. Zurück bzw. Browser schließen führt wieder zu DnA-TV. OK halten: Reihenfolge, ausblenden
- **Eigene Sendernummern:** OK lange auf einem Sender → „Sendernummer festlegen“. Die Zifferntasten im Bild nutzen sie (Fire TV und Windows).
- **Sport immer in bester Qualität:** Aus dem Bereich Sport startet immer die beste Fassung (4K vor Full HD vor HD), auch wenn sonst Full HD bevorzugt wird.
- **Designs:** 10 Designs mit eigenen Hintergründen, Akzentfarbe frei wählbar. Hintergründe werden einmal vorberechnet und kosten beim Scrollen nichts.
- **Playlist umbenennen:** *Einstellungen → Playlists → Umbenennen* (Windows: Menü der Playlist). Der Name bleibt beim Aktualisieren erhalten.
- **Speicher aufräumen:** Der Knopf leert jetzt wirklich: Bilder-Zwischenspeicher, installierte Updates, Zeitversatz-Reste, unbenutzte Übersetzungsmodelle (7 Tage) und verdichtet die Datenbank.
- **Bild-Check:** Hinweis, wenn der Fire TV dauerhaft HDR ausgibt, der Sender aber normales Bild (SDR) sendet (blasses Bild), oder wenn ein HLG-Sender auf einem Fernseher ohne HLG läuft.
- **Bild-Probe:** Alle 5 Sekunden sieht der Player winzig nach, was der Decoder wirklich in die Bildfläche schreibt. Ist es nur eine lila oder grüne Fläche, während der Decoder weiter Bilder liefert, legt er ihn einmal neu an. Im Kurzbericht steht, ob das Bild im Gerät in Ordnung war – zeigt der Fernseher trotzdem nur eine Farbfläche, liegt es zwischen Fire TV und Fernseher (HDMI, Farbformat). HDMI-Trennungen und Moduswechsel, die nicht von der App kommen, stehen ebenfalls im Protokoll.
- **Dolby Vision:** Die Engine erkennt Dolby Vision am RPU im Bild. Profil 5 (ohne normales Grundbild – mit einem gewöhnlichen HEVC-Decoder grün und lila) geht an den Dolby-Vision-Decoder des Geräts. Fehlt er, rechnet die App die Farben selbst um: aus den Angaben, die in jedem Bild stehen, auf der Grafik des Geräts und passend für normale Bildschirme. Handys mit HDR-Bildschirm zeigen es als echtes HDR, sobald im HDR-Testbild (*Einstellungen → Netz & Daten → Prüfen & Testen*) die Ausgabe gewählt ist, die dort richtig aussieht. Umgerechnet wird auf Fire TV, Handy und Windows; auf dem Handy springt notfalls der eigene Decoder ein. Nur wenn ein Gerät beides nicht kann, sagt der Player es. Bei Profil 7 und 8 bekommt der HEVC-Decoder nur das Grundbild, ohne Dolby-Vision-Daten und Erweiterungsebene.
- **Bildwiederholrate schonend anpassen:** Jeder Wechsel lässt den Fernseher HDMI neu aushandeln, und manche Fernseher vertragen das nicht. Standard ist deshalb **Fest 50 Hz**: Die App stellt den Fernseher beim Öffnen auf 50 Hz und spielt dann alles damit ab – Sender und Filme (mit 24 Bildern/s: siehe **Filme flüssig bei 50 Hz**). Solange die App zu sehen ist, verlangt jedes ihrer Fenster 50 Hz, nie die gerade laufende Rate. Springt der Fernseher trotzdem auf 59,94 Hz (etwa weil HDMI neu verhandelt), stellt Android ihn meist gleich selbst zurück; sonst stößt die App es nach 3 Sekunden an. Springt er immer wieder, werden die Abstände größer (15 s, 1, 3, dann alle 10 Minuten), aufgegeben wird nicht. Nach „HDMI wieder da“ liest sie die Modi des Fernsehers neu, denn ihre Nummern können sich ändern. Der Kurzbericht nennt, wie oft und wie lange der Fernseher nicht mit 50 Hz lief. Beim Öffnen und Schließen des Players bleiben die Menüs so lange dahinter sichtbar, bis die neue Seite wirklich steht: Vorher war kurz kein Fenster zuständig, und der Fernseher konnte für eine halbe Sekunde auf 59,94 Hz springen. Noch schonender: am Fire TV unter *Einstellungen → Display & Audio → Display → Videoauflösung* eine Auflösung mit 50 Hz wählen, dann schaltet gar nichts mehr um. Weitere Stufen: **An (schonend)** – Live-TV höchstens einmal auf 50 Hz (erst wenn ein Sender 8 s läuft, nie beim Zappen), Filme einmal beim Start auf ihre Rate; **Nur Filme und Serien**; **Aus**. Für diese Stufen gilt: nie zwei Wechsel innerhalb einer Minute, höchstens 4 in 30 Minuten; einen nicht angenommenen Modus verlangt die App bis zum Neustart nicht mehr; springt der Fernseher von selbst zurück, stellt sie ihn nach 5 Sekunden wieder um, bei erneutem Springen in größeren Abständen und höchstens viermal hintereinander; nach jeder HDMI-Unterbrechung 3 Minuten Ruhe. Damit das System die Rate nicht beim Seitenwechsel selbst zurückstellt, verlangt jedes Fenster sie auch als Bildwiederholrate, und auf dem Fernseher öffnet der Player ohne Fensteranimation (Android 11 lässt den gewünschten Modus sonst so lange außer Acht). Öffnet oder schließt der Player, während der Fernseher noch umschaltet, wird die Umstellung zu Ende geführt. **Schutz:** Ist der Fernseher kurz nach einem Wechsel 10 s bis 10 min nicht erreichbar (Absturz, Neustart), schaltet DnA-TV die Anpassung aus – dauerhaft, bis sie von Hand wieder eingeschaltet wird (bei „Fest 50 Hz“ erst beim zweiten Mal). HDMI wird dafür im Player und in den Menüs beobachtet. Im Kurzbericht steht, wie oft umgeschaltet wurde – von der App und ohne sie – und ob der Schutz griff.
- **Flüssige Menüs auf dem Fire TV Stick:** Kacheln, Senderliste, Einstellungen und Seitenleiste zeichnen je Tastendruck nur noch ein paar Bilder statt rund neun. Sie sehen gleich aus, der kleine Grafikchip des Sticks hat aber viel weniger zu tun. Schnellere Geräte behalten die weichen Übergänge. In der Senderliste ändert eine Taste nur die Markierung; die Infospalte rechts folgt, sobald die Auswahl kurz ruht. Titel und Spielpaarungen entstehen vorab im Hintergrund – der Vergleich mit dem Spielplan hielt die Bedienung sonst bei jeder Sport-Sendung kurz an. Schafft das Gerät das Gleiten der Listen nicht ohne Auslassen (die App misst es), springen sie gleich an ihren Platz. Der Kurzbericht nennt, wie viele Bilder dabei ausgelassen wurden.
- **Filme flüssig bei 50 Hz:** Kinofilme haben 24 Bilder/s, das geht in 50 Hz nicht auf: Etwa jedes zwölfte Bild stand länger als die anderen, Schwenks ruckelten leicht. Jetzt laufen solche Filme mit 25 Bildern/s, also 4 % schneller wie im Fernsehen und auf DVD, bei gleicher Tonhöhe; jedes Bild steht gleich lang. Das geht nur mit dekodiertem Ton in Stereo – wer eine Surround-Anlage hat und lieber Dolby 5.1 durchreicht, schaltet es unter *Einstellungen → Wiedergabe* aus. Sender und Filme mit 25 oder 50 Bildern/s ändern sich nicht.
- **Sender in Blöcken:** Manche Anbieter schicken Live-TV in Blöcken von rund 10 Sekunden, dazwischen kommt nichts. Früher trennte die App nach 6 Sekunden Stille, holte alles noch einmal und trennte wieder, mehrmals je Minute. Jetzt merkt sie sich die übliche Pause des Senders und wartet sie ab, solange der Vorrat reicht; auch bei 4K, wo schon der erste Block lange lädt. Bleibt ein Sender wirklich hängen, verbindet sie weiter rechtzeitig neu. Dafür merkt sie sich, wie lange das Neuverbinden dauert: Gibt der Anbieter die alte Verbindung nur langsam frei, beginnt sie beim nächsten Mal früher, solange noch genug Vorrat da ist.
- **Ton setzt aus:** Fehlt im Sender kurz der Ton, läuft das Bild weiter, und der Ton steigt danach an der richtigen Stelle wieder ein. Verstummt nur eine Tonspur, springt eine andere ein, bis sie zurück ist. Kleine Lücken füllt der Player mit Stille, damit Bild und Ton zusammenbleiben.
- **Ton an Soundbar und Receiver:** Hängt die Verbindung kurz, etwa weil der Fernseher umschaltet, versucht DnA-TV es später wieder. Früher blieb der Receiver bis zum Neustart der App außen vor.
- **Sender, die gerade nicht kommen:** Beendet der Anbieter einen Sender immer gleich wieder, fragt die App in größeren Abständen nach und bietet eine andere Fassung desselben Senders an.
- **HLS mit getrenntem Ton:** Sender und Mediatheken, deren Ton in einer eigenen Liste steht, haben jetzt Ton, in deiner Sprache, wenn es sie gibt. HLS-Filme spielen ihren Anfang nicht mehr doppelt.
- **AVI-Filme:** Eigener Leser für AVI (auch über 2 GB, ohne oder mit beschädigtem Verzeichnis) und eigene Decoder für die alten Formate darin: XviD, DivX 3 bis 6, WMV, MPEG-1/-2, MJPEG, H.263; Ton MP3, AC3, DTS, AAC, PCM. Spulen, Ton-Abgleich und Untertitel gehen wie bei MKV. Dieselben Formate laufen auch, wenn sie in MKV stecken.
- **Hängender Bild-Decoder (grünes Bild):** Jedes Anlegen und Freigeben des Decoders wird überwacht. Hängt er, legt die App nie einen zweiten daneben an (das machte die ganze Bildausgabe grün), sondern startet sich neu und öffnet denselben Sender oder Film wieder. Hängt er innerhalb von zwei Stunden noch einmal, bleibt er bis zum nächsten Neustart des Geräts gesperrt und DnA-TV dekodiert bis Full HD selbst. Verlässt man die App, während er hängt, beendet sie sich ganz, damit Android ihn abräumt.
- **Seitenverhältnis:** SD-Sender (720×576) und Filme mit breiten Bildpunkten werden nicht mehr gestaucht; wechselt ein Sender zwischen 4:3 und 16:9, zieht das Bild mit.
- **Saubere Einstiege:** Nach dem Start oder einem Sprung zum Schlüsselbild werden die Vorlauf-Bilder verworfen, die sich auf Bilder vor dem Einstieg beziehen (offene Bildgruppe). So kommen keine grünen oder grauen Blöcke mehr. Die Bildrate eines Films wird über verschiedene Zeitstempel gemessen: Doppelt gelieferte Bilder machen aus 24 fps keine 48 mehr, und der Fernseher schaltet richtig auf 24 Hz.
- **Rücksicht auf Decoder und Anbieter:** Scheitert der Bild-Decoder mehrmals kurz hintereinander, pausiert der Player 5, 10, dann 20 s, statt ihn im Sekundentakt neu anzulegen. Lehnt der Anbieter ab (HTTP 460, 407, 509 … – Verbindungslimit), wartet der Player 1,5 bis 10 s, bis die vorige Verbindung bei ihm zu ist.
- **Abstürze des Geräts sichtbar:** Während der Wiedergabe schreibt der Player alle 10 s ein kleines Lebenszeichen: was läuft, welcher Decoder, die letzten Zeilen der Engine. Startet der Fire TV mitten in der Wiedergabe neu (Absturz oder Strom weg), zeigt die App das beim nächsten Start und schreibt es in den Kurzbericht. Dass Android den Übersetzer im Hintergrund wegen Speichermangel beendet, ist Aufräumen und gilt nicht mehr als Absturz.
- **TV-Guide prüft sich am Sender:** SAT-Sender schicken im Strom mit, wie sie heißen und was gerade läuft. Der Player liest das mit (Stream-Info: „Im Strom: … · läuft: …“) und vergleicht es mit dem TV-Guide. Zeigt der TV-Guide etwas anderes, aber genau ein anderer Eintrag derselben Senderreihe (andere Nummer oder Fassung) diese Sendung, ordnet er den Sender dort zu – sofort, und auf Dauer erst, wenn eine zweite Sendung dasselbe zeigt (passt später wieder der eigene Eintrag, gilt der). Von Hand zugeordnete Sender bleiben, wie sie sind. Ohne TV-Guide steht in der Infoleiste, was laut Sender läuft. Geben Anbieter mehreren Sendern einer Reihe dieselbe Kennung, bekommt jeder sein eigenes Programm statt das des ersten; eine Zuordnung von Hand gilt für alle Fassungen des Senders und auch über Sendernummern hinweg.
- **Andere Fassung, wenn die Quelle stockt:** Stockt das Bild mehrmals, weil der Anbieter keine Daten oder nach dem Neuverbinden nur schon Gesendetes schickt, bietet der Player die beste andere Fassung desselben Senders an (OK schaltet um, Zurück blendet aus).
- **Schneller zurück aus dem Player:** Zurück hält Ton und Bild sofort an, statt sie über den ganzen Seitenwechsel weiterlaufen zu lassen. Die Startseite behält ihre Bilder im Speicher, auch wenn das System während eines Films knapp wird. Fire-TV-Empfehlungen gehen nur noch neu hinaus, wenn sich etwas geändert hat, und die Übersetzer werden erst vorbereitet, wenn die Menüs eine halbe Minute ruhig sind – nicht mehr in den ersten Sekunden auf der Startseite.
- **Filme zuverlässiger (0.73):** Ungünstig gepackte Filme (Bild und Ton weit auseinander) hielten das Einlesen an und blieben schwarz – jetzt wird weitergelesen, bis beides da ist. Beschädigte Stellen in MKV werden übersprungen statt den Film zu beenden, abgebrochene Verbindungen gelten nicht mehr als Filmende, und den Film zu verlassen, während er noch verbindet, blockiert die Oberfläche nicht mehr. Fehlt eine Datei beim Anbieter oder enthält sie kein Bild, steht das so da.
- **Untertitel finden schneller zusammen (0.73):** Passen zwei Dateien aus dem Internet gleich gut zum Ton, wird die bessere genommen – vorher blockierten sie sich gegenseitig.
- **4K-Filme starten beim ersten Mal (0.71):** Der 4K-Decoder des Fire TV ist nur einmal da. Gibt der vorige Stream oder Player ihn noch frei, wartet die Engine kurz darauf (höchstens 1,5 s) und versucht es bei Bedarf nach 0,6 s noch einmal, statt abzubrechen. Auch die erste Anfrage eines Films ist jetzt geduldig: Lehnt der Anbieter ab, weil die vorige Verbindung noch offen ist, wird gewartet und neu gefragt.
- **Noch sparsamer (0.71):** Keine Spielstände mehr – auch keine minütlichen Abfragen im Hintergrund, im Ruhebildschirm oder beim Schauen. Die Spielpläne für die Paarung hinter „Live: BL“ kommen höchstens stündlich und nur, wenn Sport läuft oder bald kommt. Der Apps-Reiter fragt das System nicht mehr alle 5 Sekunden, sondern beim Zurückkommen und wenn eine App installiert oder entfernt wird. Die Bild-Probe im Player prüft nach der ersten Minute nur noch alle 30 Sekunden, solange das Bild in Ordnung ist. Der Hintergrund-Abgleich weckt die App alle 8 statt 6 Stunden, und der Verlauf für den Fehlerbericht ist auf 300 Einträge begrenzt.
- **Sparsamer Abgleich (0.70):** Der regelmäßige Abgleich schreibt nur, was sich geändert hat. Ist die Senderliste des Anbieters gleich geblieben, bleibt die Datenbank unangetastet – ohne Neueintragen, ohne erneuten Sender-Check im Hintergrund. Filme und Serien kommen höchstens einmal am Tag und werden ebenfalls nur bei Änderungen neu eingetragen. Der TV-Guide wird nicht neu eingelesen, solange Quellen, Senderliste, Zuordnungen und Einstellungen gleich sind. Freie EPG-Quellen ohne einen einzigen Treffer machen 7 Tage Pause (sofort vorbei, wenn sich die Sender ändern), ihre Dateien werden nicht aufgehoben. „Aktualisieren“ von Hand lädt und schreibt weiterhin alles.
- **Zeitversatz erst beim Anhalten (wählbar):** Unter *Einstellungen → Anzeige → Zwischenspeichern* lässt sich einstellen, dass Live-TV direkt läuft und erst ab der Pause auf dem Gerät gespeichert wird – schont Speicher und Gerät, gerade auf dem Fire TV. Zurück bei Live endet die Aufzeichnung wieder. Weiterhin nur eine Verbindung zum Anbieter. Standard bleibt „Immer“ (Zurückspulen jederzeit).
- **Untertitel der nächsten Folge:** In den letzten 2,5 Minuten einer Folge sucht der Player schon die Untertitel der nächsten. Beim Start ist die Trefferliste dann fertig, nur der Datei-Hash wird noch geprüft.
- **Mini-Vorschau:** In Live TV läuft der ausgewählte Sender nach kurzer Zeit stumm in der Detailspalte (abschaltbar unter *Einstellungen → Anzeige*)

### Sicherheit und Privatsphäre

**Auf dem Gerät**

- Datenbank, Einstellungen, Zugangsdaten, Verlauf, Untertitel und Protokolle liegen mit AES-256 verschlüsselt im Speicher (Datenbank mit SQLCipher). Den Schlüssel hält der Android Keystore, auf Geräten mit Sicherheits-Chip dieser; er verlässt das Gerät nicht. Unter Windows schützt ihn das Benutzerkonto (DPAPI). Antwortet dieser Schutz beim Start noch nicht, wartet die App, statt leer aufzugehen. Was frühere Versionen lesbar abgelegt haben, wird beim ersten Start übernommen und lesbar gelöscht.
- **Spuren löschen beim Schließen** (*Einstellungen → Netz & Daten*, ab Werk an): Protokolle, Berichte, Suchverlauf, Zwischenspeicher und die Empfehlungen auf dem Startbildschirm des Fire TV verschwinden jedes Mal. „Weiter schauen“, Favoriten und Playlists bleiben, verschlüsselt. Einen Kurzbericht deshalb vor dem Schließen holen.
- Berichte und Systemprotokoll enthalten keine IP-Adressen, Server, Namen oder Passwörter. In der Übersicht der letzten Apps ist kein Bild der App zu sehen. Die Tastatur wird angewiesen, sich nichts zu merken, und Passwort-Manager und Inhaltserfassung des Geräts sehen die Felder der App nicht.
- Eine Sicherungsdatei gibt es nur mit Passwort.

**Auf der Leitung**

- **Notschalter für das VPN:** Lief auf dem Gerät einmal ein VPN (etwa NordVPN oder CyberGhost), sendet DnA-TV nur noch mit VPN. Fällt es aus, hält das Bild an, statt mit der eigenen Adresse weiterzulaufen, auch wenn gerade eine Anfrage unterwegs ist oder die VPN-App den Server wechselt, und auch mit Proxy dahinter. Nach Servernamen fragt die App dann ebenfalls nur durch das VPN, nie beim Router. Ist es wieder da, geht es ohne Tastendruck weiter, auch bei Aufnahmen und Downloads. Verbindet sich eine VPN-App zu hastig neu, zeigt Android manchmal weiter „VPN“, leitet aber alles daran vorbei: Auch dann sendet DnA-TV nichts und sagt, was zu tun ist. Ein VPN im Router erkennt die App nicht; dort den Notschalter des Routers nutzen. „Dieses Mal ohne VPN“ gilt nur, bis das VPN wieder läuft oder die App neu startet. Unter Windows gilt dasselbe: Ein VPN erkennt die App dort am Netzwerkadapter (WireGuard, NordVPN, OpenVPN und andere) oder daran, dass Windows selbst es aufgebaut hat, und nennt es in den Einstellungen. Es muss alle Verbindungen des PCs übernehmen.
- **Anbieter verschlüsselt:** Bietet der Anbieter HTTPS an, nimmt DnA-TV es von selbst, auch wenn die Adresse mit `http://` eingetragen ist, und merkt sich sein Zertifikat. Bietet er es nicht, kann die App es nicht erzwingen; dann schützt nur ein VPN, und zwar bis zum VPN-Server. „Nur verschlüsselt“ sperrt solche Verbindungen, außer es läuft ein VPN. Auch dann ist aber lesbar, was hinter dem VPN-Server bis zum Anbieter geht. Mit „Durchgehend“ sendet die App auch das nicht: Kann der Server eines Senders kein HTTPS, spielt er dann nicht. Die Einstellungen zeigen je Playlist, bis wohin Listen und Videos verschlüsselt sind; OK darauf prüft neu, mit Geduld auch über langsame Wege (zwei Proxys, VPN) und an selteneren HTTPS-Ports. Kommen die Videos von einem anderen Server des Anbieters, der kein HTTPS kann, sucht die App an zuletzt gesehenen und einigen weiteren Sendern nach einem ganz verschlüsselten Weg: über den Hauptserver, über einen anderen Server des Anbieters mit HTTPS oder, mit „Nur verschlüsselt“, als HLS. Findet sie einen, spielt sie von da an so. Gibt es keinen, steht das da, auch wie viele der geprüften Sender ganz verschlüsselt kommen und wer mitlesen kann.
- **Eigener VPN-Tunnel (WireGuard)** nur für DnA-TV, für Geräte ohne VPN-App, und verschlüsselte Namensauflösung.
- **Im Heimnetz:** Abgleich, Fernbedienung und Berichte zwischen Fire TV, Handy und Windows sind verschlüsselt und nur mit dem Code vom Fernseher möglich (beide Geräte brauchen 0.75). Ein Fernseher oder Chromecast bekommt beim Übertragen nur eine zufällige Adresse des Handys, nie die des Anbieters oder Zugangsdaten. Handy oder PC müssen dabei an bleiben.
- **Updates:** Nur Dateien mit passender Prüfsumme und dem aktuellen Schlüssel von DnA-TV.

**Grenzen, die keine App aufheben kann:** Der Anbieter kennt das Konto und sieht, was darüber läuft. Der VPN-Betreiber kennt die eigene Adresse. Wer ein entsperrtes oder gerootetes Gerät in der Hand hat, sieht, was die App anzeigt. Aufnahmen unter Windows sind normale Videodateien.

### Eigene Wiedergabe-Engine (DNA Engine)

- **Live-TV mit eigenem Player:** liest MPEG-TS selbst, startet schnell und erkennt Lücken im Datenstrom, ohne hängen zu bleiben.
- **4K und HDR auch auf schwächeren Decodern:** zuerst der Hardware-Decoder des Geräts (mehrere Einrichtungen, die funktionierende wird gemerkt); schafft er 4K HDR10 (HEVC 10 Bit) nicht, dekodiert DnA-TV selbst (FFmpeg, alle Kerne) und zeigt HDR10 auf Bildschirmen ohne HDR passend an.
- **Halbbilder flüssig:** 1080i-Sendungen (50 Halbbilder je Sekunde) werden auf der Grafikkarte zu 50 Vollbildern umgerechnet.
- **Ton:** Dolby Digital und Dolby Digital Plus werden an Soundbar oder Receiver durchgereicht, sonst im Gerät dekodiert; hängt ein Weg, wechselt DnA-TV automatisch auf den nächsten.
- **Auf den Fernseher:** Übertragung an LG-Fernseher (webOS), DLNA-Fernseher und Fernseher mit DnA-TV; beim Umschalten prüft das Handy, ob der Fernseher folgt.
- **Untertitel automatisch passend:** Untertitel aus dem Internet werden an den eigenen Untertiteln des Films (sofort beim Laden) oder am Ton ausgerichtet, die Übereinstimmung wird in Prozent angezeigt. Eine Datei zu einem anderen Film fällt gleich auf und wird ersetzt; Spuren, die nur Schilder oder Lieder zeigen, zählen nicht als Vorlage. Hat der Film selbst Untertitel in der gewünschten Sprache, nennt sie aber nicht, erkennt die App sie an den ersten Zeilen und zeigt sie direkt. Passt keine Datei, wird übersetzt.

### Weitere Verbesserungen

- **4K und Stabilität:** asynchrone Ansteuerung der Hardware-Decoder (mehr Reserven bei 4K, automatischer Rückfall bei Problemen), Speicher-Obergrenze für den Puffer (kein Absturz nach langem 4K-Schauen auf Sticks mit wenig RAM), Watchdog, Tunneling-Rückfall, Erkennung von HDR10/HLG/Dolby Vision.
- **Alle Tonformate, auch ohne AV-Receiver:** eingebaute FFmpeg-Tondecoder (in der CI gebaut) für DTS, Dolby TrueHD, Dolby Digital (Plus), FLAC, ALAC, Opus, Vorbis, MP3. Was das Gerät selbst kann oder an den Receiver durchreicht, bleibt beim Gerät. Meldet eine Soundbar Formate, die sie nicht abspielt, schaltet DnA-TV automatisch auf Dekodierung im Gerät um (auch fest einstellbar). Die Stream-Info zeigt den aktiven Ton-Decoder.
- **Weitere Absicherungen:** Bildwiederholrate wird beim Zappen nicht mehr zurückgesetzt (kein doppeltes Schwarzbild), Hinweis bei nicht abspielbarer Tonspur statt stiller Wiedergabe, Empfehlung für den 4K-Puffer bei schwankender Leitung.
- **TV-Guide optional:** Das Programm-Raster lässt sich in den Einstellungen ausblenden. Die Programmdaten bleiben für „Jetzt läuft“, Fortschritt, Suche und Empfehlungen aktiv.
- **Weitere:** EPG-Zeitverschiebung (−12 bis +12 Std.), gemessene Bildrate für TS-Streams ohne Angabe (damit greift die 50-Hz-Anpassung auch bei Live-TV), verständliche Fehlermeldungen („Dieses Gerät kann HEVC 10 Bit in 4K nicht abspielen“), Textfelder öffnen die Tastatur erst nach OK.

## Automatisch geprüft bei jedem Build

Jeder Push läuft durch einen Rundgang auf einem Android-TV-Emulator (API 30, wie Fire OS 8), mit selbst erzeugten Testinhalten (1080p50 TS, 4K HEVC 10 Bit, HLS, MKV mit Untertiteln) und einem simulierten Xtream-Anbieter. Letzte Messwerte:

| Prüfung | Ergebnis |
|---|---|
| Umschalten (Zappen) | ca. 0,35–0,45 s |
| Start 1080p50-TS / HLS | ca. 0,45–0,9 s / ca. 0,45–0,5 s |
| Import großer Anbieter: 3.000 Sender + 34.600 EPG-Einträge (gzip) | 4,1 s |
| „Jetzt läuft“ für 3.000 Sender | 68 ms |
| Xtream: Login, falsches Passwort, Live/Filme/Serien, Episoden | ✓ |
| Film: Untertitel standardmäßig aus, einschaltbar, Spulen | ✓ |
| Release-APK: Kaltstart / Abstürze | ca. 0,5 s / 0 |

Screenshots, Logs und Ruckler-Statistik liegen nach jedem Lauf im Branch `ci-results`.

## Installation auf dem Fire TV Stick

1. Auf dem Fire TV unter *Einstellungen → Mein Fire TV → Entwickleroptionen* „Apps unbekannter Herkunft“ für die App **Downloader** erlauben.
2. Die Datei `DnA-TV.apk` aus dem neuesten [Release](../../releases/latest) nehmen. Jede neue Version erscheint als eigenes Release.
3. In Downloader die APK-URL eingeben und installieren. War vorher „NovaTV“ installiert, diese alte App deinstallieren (anderer Paketname, sie wird nicht ersetzt).
   Alternativ per ADB: `adb connect <IP-des-Sticks>` und danach `adb install DnA-TV.apk`.

## DnA-TV für Windows

Im selben [Release](../../releases/latest) liegt die Windows-App (Windows 10/11, 64 Bit). Alles zum Abspielen ist mit drin:

- `DnA-TV-Windows-Setup.exe` oder `DnA-TV-Windows.msi`: Installation ohne Administratorrechte, mit Startmenü-Eintrag.
- `DnA-TV-Windows-portable.zip`: entpacken und `DnA-TV.exe` starten, ohne Installation.

Menü, Einstellungen, Dialoge und das ☰-Menü im Bild sehen aus wie auf dem Fire TV und heißen dort auch so.

Einrichten: *Einstellungen → Playlists → Vom Fire TV übernehmen* holt Playlists, Favoriten, eigene Gruppen und Reihenfolgen direkt vom Fire TV (Adresse aus „Einrichtung per Handy“). Alternativ eine Playlist von Hand anlegen.

Untertitel (Taste L oder „💬 DE laden“ im Player) kommen von OpenSubtitles oder per DeepL übersetzt. Hat der Film eigene Untertitel, richten sie sich wie auf dem Fire TV sofort an ihnen aus, und eine Datei zu einem anderen Film wird gleich gegen die nächste getauscht; sonst geht es nach rund 1,5 Minuten Gespräch am Ton (auch bei anderer Bildrate). Die Ausrichtung wird je Film gemerkt. Unter *Einstellungen → Untertitel & Übersetzung* lassen sie sich bei Filmen und Sendern (Videotext, DVB) automatisch einschalten. Gibt es sie nicht in der gewünschten Sprache, übersetzt DnA-TV sie wie auf dem Fire TV beim Schauen, auch Untertitel, die als Bild gesendet werden: mit DeepL oder ohne Anmeldung auf dem PC (*☰ → Untertitel*).

**Fire-TV-Fernbedienung am PC:** In Windows unter *Einstellungen → Bluetooth und Geräte → Gerät hinzufügen* koppeln (auf der Fernbedienung Home 10 Sekunden halten). DnA-TV erkennt sie selbst und belegt sie wie auf dem Fire TV: Steuerkreuz und OK (lange = Menü), Zurück, Home (Startseite), ☰ Menü, ⏯, ⏪/⏩ (gehalten schneller). Im Live-TV schaltet ▲/▼ um, OK öffnet die Senderliste, ◀ springt zum letzten Sender, ▶ zeigt Programm- und Stream-Info, ☰ Ton, Untertitel und Favorit. Solange DnA-TV vorn ist, öffnen Home und Zurück nicht den Browser und ⏯ pausiert keine andere Musik-App. *Einstellungen → Bedienung → Fernbedienung, Maus und Tastatur* zeigt, welche Taste ankommt.

Außerdem wie auf dem Fire TV: Startseite mit „Weiter schauen“, „Zuletzt gesehen“, Favoriten und „Mehr aus …“, doppelte Sender zusammengefasst (mit automatischem Ausweichen auf die nächste Fassung), Gruppen und Länder ein- und ausblenden (Live, Filme, Serien), Watchdog für eingefrorene Streams, Stream-Info, Pufferprofile, Zifferntasten, Playlists alle 12 und TV-Guide alle 8 Stunden automatisch neu, Catch-up (⏪ im TV-Guide und im Bild), Live anhalten und zeitversetzt weiter, Aufnahmen, Erinnerungen (auch „Verein folgen“ und Stichwort-Alarm), Tabellen der drei Bundesligen, Mindestqualität der Sender, freie Wahl der TV-Guide-Quelle, Abgleich des TV-Guides mit dem, was der Sender selbst sendet, Zuordnung von Hand (Rechtsklick auf den Sender oder ☰ im Bild → „TV-Guide zuordnen“), Profile, Kindersicherung, Updates in der App und Abgleich von Favoriten, Verlauf, eigenen und ausgeblendeten Gruppen mit dem Fire TV (*Einstellungen → Netz & Daten → Abgleich mit dem Fire TV*).

**4K und HDR:** Das Bild kommt von der DNA Engine so, wie die Hardware-Dekodierung es liefert (NV12, bei HDR und 10-Bit-HEVC P010 mit voller 10-Bit-Genauigkeit, also ohne Farbstufen in Verläufen), und wird auf der Grafikkarte umgerechnet. Falls eine Grafikkarte damit Probleme hat: *Einstellungen → Wiedergabe → Technik → Videoweg → Kompatibel*. HDR10 und HLG werden für normale Bildschirme angepasst statt blass gezeigt (*Einstellungen → Wiedergabe → Technik → HDR-Anpassung*, auch im ☰-Menü); unverändertes HDR an einen HDR-Monitor gibt die App nicht aus. SD-Sender erscheinen im richtigen Seitenverhältnis. Bei Problemen: *Einstellungen → Netz & Daten → Fehlerbericht*.

**Multiview:** im Player ☰ → „Multiview“: bis zu vier Sender im 2×2-Raster, Steuerkreuz wählt das Feld, OK holt den Ton dorthin (noch einmal OK: Vollbild), Sender ± zappt im Feld. In der Senderliste läuft der ausgewählte Sender nach kurzer Zeit stumm als **Mini-Vorschau** (abschaltbar). Die Installer werden signiert, sobald ein Code-Signing-Zertifikat als Secret hinterlegt ist (`WINDOWS_SIGN_CERT`, `WINDOWS_SIGN_PASSWORD`).

**Vollbild und Fenster:** F11, Alt+Enter oder ein Doppelklick ins Bild schalten um, Esc führt zurück zum Fenster, genau wie es vorher war (auch maximiert). Das Vollbild liegt auf dem Monitor, auf dem das Fenster steht; Alt+Tab und ein zweiter Monitor gehen weiter. Bewegt man die Maus, stehen oben rechts Knöpfe zum Minimieren, Verkleinern und Schließen. Größe und Platz des Fensters merkt sich die App. *Einstellungen → Bedienung → Fenster & Vollbild → „Videos im Vollbild öffnen“* gilt nur für das laufende Video. Solange ein Video läuft, schaltet Windows den Bildschirm nicht ab.

**TV-Modus (optional, für einen Mini-PC am Fernseher):** *Einstellungen → Bedienung → Fenster & Vollbild → TV-Modus*: DnA-TV startet mit Windows direkt im Vollbild, der Mauszeiger verschwindet, PC schlafen legen oder ausschalten aus der App. Standard bleibt die normale Fensterbedienung.

Bedienung mit Maus (Rechtsklick = Menü, Doppelklick = Vollbild, Mausrad = Lautstärke), Tastatur (Pfeile, Enter, Esc/Rücktaste, Kontextmenü-Taste, Leertaste, F11; Vollbild wird gemerkt) und Handy (*Einstellungen → Netz & Daten → Handy als Fernbedienung*: Adresse im Handy-Browser öffnen).

Gebaut wird sie aus `desktop/` (Kotlin + Compose Desktop, Wiedergabe über die DNA Engine mit FFmpeg) mit denselben Lesern für M3U, Xtream, TV-Guide und Sicherung wie die Fire-TV-App: `./gradlew -p desktop run` bzw. `./gradlew -p desktop packageMsi`.

## Untertitel und Übersetzung einrichten (optional, kostenlos)

Übersetzen funktioniert ohne jede Einrichtung: Pro Sprachrichtung lädt DnA-TV einmalig ein Übersetzungsmodell (ca. 110 MB, [OPUS-MT](https://github.com/Helsinki-NLP/Opus-MT), Universität Helsinki, CC BY 4.0) und übersetzt danach auf dem Gerät.

Für **Untertitel aus dem Internet** (fast jeder Film, viele Sprachen, auch KI-übersetzte) einmalig OpenSubtitles verbinden:

1. In DnA-TV *Einstellungen → Untertitel → Einrichtung per Handy*: QR-Code mit dem Handy scannen (gleiches WLAN).
2. Auf der Seite stehen die Links: kostenloses Konto auf [opensubtitles.com](https://www.opensubtitles.com), unter [opensubtitles.com/consumers](https://www.opensubtitles.com/consumers) einen API-Key anlegen, Key, Benutzername und Passwort einfügen, *Speichern und prüfen*.
3. Optional ebenso einen DeepL-API-Key ([deepl.com/pro-api](https://www.deepl.com/pro-api), 500.000 Zeichen/Monat frei). Ist das Kontingent leer, übersetzt wieder das Gerät.

## Tipps für flüssiges 4K

1. *Einstellungen → Puffer* auf **Stabil (4K)** stellen.
2. Ruckelt es weiter: **Tunneling-Modus** einschalten.
3. Ruckeln bei Kameraschwenks (z. B. Fußball): **Bildwiederholrate anpassen** einschalten.
4. Mit der rechten Pfeiltaste im Player das Stream-Info öffnen. Steigt „Verworfene Frames“ stark an, schafft der Decoder den Stream nicht. Liegt „Leitung“ unter der Video-Bitrate, ist das Netz der Engpass (LAN-Adapter statt WLAN hilft).

## Entwicklung

```bash
./gradlew testDebugUnitTest      # Parser-Tests (M3U, XMLTV, Xtream)
./gradlew assembleRelease        # optimierte APK (mit Debug-Schlüssel signiert, zum Sideloaden)
```

Voraussetzungen: JDK 17 und Android SDK (compileSdk 37). Unterstützt werden Fire OS 6 und neuer (minSdk 24), also alle Fire TV Sticks ab 2018.

Technikstand (Oktober 2026): Kotlin 2.4, AGP 9.4 (mit eingebautem Kotlin), Gradle 9.8, compileSdk 37, Media3 1.11.1 (nur gemeinsame Typen und Untertitel-Anzeige, die Wiedergabe macht die DNA Engine), Compose 1.12, Compose for TV Material 1.1, Room 2.8, Coil 3, OkHttp 5. Die GitHub-Action baut bei jedem Push automatisch beide APKs.
Spracherkennung für die Untertitel: Gewichte von [Silero VAD](https://github.com/snakers4/silero-vad) (MIT-Lizenz, liegt der App bei), selbst gerechnet in `player/SpeechNet.kt`.
Verschlüsselung: [SQLCipher](https://www.zetetic.net/sqlcipher/) (BSD-Lizenz, © Zetetic LLC) für die Datenbank, der VPN-Tunnel ist [WireGuard für Android](https://git.zx2c4.com/wireguard-android/) (Apache-Lizenz 2.0). „WireGuard“ ist eine eingetragene Marke von Jason A. Donenfeld.
Ein Tag `v*` (z. B. `v0.1.0`) erstellt ein Release mit der APK.

### Aufbau

```
app/src/main/java/de/ayutv/
├── data/parse/   Streaming-Parser (M3U, XMLTV, Xtream-JSON), ohne Android-Abhängigkeiten und getestet
├── data/db/      Room-Datenbank (Sender, EPG, Filme, Serien, Favoriten, Verlauf)
├── data/repo/    Synchronisierung (PlaylistRepository) und Abfragen (ContentRepository)
├── player/       DNA Engine (player/dna/engine), Bildwiederholraten-Anpassung, Player-Activity und Overlays
└── ui/           Compose-for-TV-Oberfläche: Start, Live TV, TV-Guide, Filme, Serien, Suche, Einstellungen
```

## Geplant

- Multiview mit mehr als zwei Sendern auf dem Fire TV (die meisten Sticks haben nur zwei Video-Decoder)
