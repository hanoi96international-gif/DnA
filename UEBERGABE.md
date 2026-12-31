# Übergabe und To-do (Stand 31.12.2026, 21:25 Uhr MEZ, pausiert)

Veröffentlicht ist **0.80.5**. In Arbeit ist **0.81.0** (versionCode 220) auf dem Zweig `claude/intelligent-clarke-lwja2w`, alles eingecheckt und
hochgeladen. **0.81.0 ist nicht veröffentlicht.** Zusammenführen und veröffentlichen nur, wenn der Nutzer es für diese Version ausdrücklich sagt.
Es gelten die Regeln in `CLAUDE.md`.

## Fertig in 0.81.0

- **„Nur verschlüsselt: An“** öffnet Sender wie „Aus“ (`ProviderTls`). Unter Windows gemessen: acht Sender, jeder von einem anderen Video-Server, je
  etwa 0,2 s; nur der allererste braucht einmal etwa 1,5 s mehr. Gilt auch für einen Anbieter ganz ohne HTTPS
  (`desktop/…/ui/ChannelStartTest`).
- **Sender öffnen:** Schweigt der Video-Server, nimmt die App die andere Fassung des Senders und nennt den Grund im Bild. Aufnahmen ebenso.
- **Playlist löschen** bricht das Laden wirklich ab, auch mitten im Herunterladen (`LoadCalls`), auf Fire TV, Handy und Windows.
- **Große Playlists:** Gruppen, Länder, Synchronisieren und TV-Guide beschleunigt. Der letzte Beleg vom gebremsten Gerät fehlt noch (siehe 2).
- **Senderstart:** Der Startschub des Anbieters wird nicht mehr übersprungen (`LiveTimeshift.startOffset`).

## Offen, in dieser Reihenfolge

1. **Live-Vorrat läuft auf dem gebremsten Gerät selten leer – Ursache nicht gefunden.**
   Lauf 53022863432 (Stand 9e20541): vorrat1, 2 und 4 grün, vorrat3 rot. Eine von zwölf Runden, „Wackelige Leitung“, 92 %, einmal angehalten.
   - Belegt: Bis zum Stillstand kamen 24256 KB vom Anbieter, und genau so viel wurde weitergegeben und zerlegt. Es ging also nichts verloren, und die
     Behebung des Startschubs greift. Der Testserver liefert in Echtzeit (nachgerechnet: höchstens ±0,15 s Abweichung).
   - Belegt: Auch in grünen Runden sinkt der Vorrat manchmal um 1 bis 2 s, obwohl die Verbindung steht.
   - Vermutung, nicht belegt: Die Wiedergabe-Uhr läuft oder springt der Echtzeit um etwa 2 s voraus. Offen ist, ob das die App macht
     (`DnaEngineCore`, `AudioClock`/`Clock`) oder die Tonausgabe des Emulators.
   - Nächster Schritt: In die Statuszeile alle 5 s zusätzlich schreiben, wie weit die Uhr gegenüber der echten Zeit lief und wie viel Ton im Vorrat
     liegt. Dann `langsam_teil=vorrat` neu starten. Die Grenze im Test nicht lockern.
2. **Große Playlists:** Der Beleg fehlt weiter. Lauf 53027474335 (`liste`, Stand 79b8771) brach schon beim Bauen ab, kein Gerätetest lief. Ursache ist
   der neue Testhelfer `DrawnWithout` (`app/src/androidTest/…/Screen.kt`): Er braucht `SemanticsProperties` und `SemanticsConfigurationKt` von
   Compose, und die hat R8 aus der App entfernt (`check-apk.py`: „3 Lücken“). Die App selbst ist nicht betroffen. Den Helfer ohne diese Klassen
   schreiben, dann `langsam_teil=liste` neu starten. Der Lauf davor war rot, weil der Test beim Umschalten einer Gruppe das Speichern mitzählte.
3. **„An“ auf dem Fire TV:** In den Gerätetests kommt das Bild erst nach 9 bis 13 s (zuletzt 13,4 / 8,9 / 9,2 s auf 9e20541). Ob das an der App oder am
   langsamen Emulator liegt, ist offen. Der Vergleich „An“ gegen „Aus“ (`ChannelStartTest.onlyEncryptedOpensChannelsByItself`, Auftrag `keys`) lief
   wegen 2. noch nie und kommt mit dem nächsten Lauf.
4. Erledigt: `device`, `keys`, `security`, `phone` und `arm32` in 53022863432 (Stand 9e20541) sind grün, ebenso der Windows-Lauf 53027695383 (d331e7d).
5. Ist alles grün: den Nutzer fragen, ob 0.81.0 veröffentlicht werden soll. Vor dem Zusammenführen diese Datei löschen.

## Danach

- Nach dem Update den nächsten Kurzbericht des Nutzers auswerten.
- Media3 auf 1.11.2 (nicht Teil von 0.81.0).
- Eigener verschlüsselter Proxy 2 auf einem kleinen gemieteten Server: Angebot steht, Entscheidung des Nutzers. Nicht ungefragt bauen.

## Was nicht geht

Kann der Video-Server des Anbieters kein HTTPS, ist das Stück zwischen ihm und dem Proxy nicht verschlüsselbar. Das kann keine App ändern.
