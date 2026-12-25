# DNA OS — eigenes Betriebssystem für den Fire TV Stick, ganz auf DnA zugeschnitten

> Ziel: Das Gerät startet direkt in DnA-TV. Keine Amazon-Oberfläche, keine Werbung, kein Amazon-Konto,
> keine Amazon-Updates. Nur DnA, maximal flüssig. **4K/HDR bleibt vollständig erhalten.**

Dieses Dokument ist der Bauplan. Es ist ehrlich über das, was geht, was riskant ist und wer welchen Teil macht.

---

## 1. Das Zielgerät

| | |
|---|---|
| Modell | **Fire TV Stick 4K Plus (2. Gen)** |
| Codename | `karat` (Familie karat/mantra) |
| Chip (SoC) | MediaTek **MT8696D** |
| CPU / GPU | 4× Cortex-A55 @ 1,7 GHz · IMG GE9215 @ 650 MHz |
| RAM | ~1,7 GB (knapp — jeder MB zählt) |
| Werk-System | Fire OS 8 (Android 11), Widevine L1 |

Der 4K Plus ist laut Entsperr-Projekt eine Neuauflage des 4K (2. Gen), **dieselbe Hardware**.

**Vorhandene Geräte (Stand 25.12.2026):**

- Ersatzstick — 4K Plus, **Fire OS 8.1.8.6 (RS8186/3977)**
- Hauptstick — 4K Plus, **ebenfalls Fire OS 8.1.8.6** (bestätigt 25.12.2026).

> **🔴 Beide Sticks auf 8.1.8.6 → Voll-OS-Weg auf vorhandener Hardware blockiert.** 8.1.8.6 patcht GhostLock;
> ohne Entsperren kein eigenes System. Wiederbelebbar nur mit einem Stick auf ≤ 8.1.8.5 (Glückssache beim Kauf)
> oder einem künftigen neuen Exploit (ungewiss).

**⚠️ Entsperr-Fenster — kritisch:** Der Einstiegs-Exploit **GhostLock** (CVE-2026-43499), über den die
amonet-Entsperrung bei `karat` läuft, funktioniert nach mehreren Quellen **nur bis Fire OS 8.1.8.5 (RS8185)**.
**Ab 8.1.8.6 (RS8186) gilt das Gerät als gepatcht** — ein Entsperr-Werkzeug nennt „8.1.8.6 and newer are
patched", die GhostLock-Unterstützung endet bei RS8185, erfolgreiche Unlocks zuletzt auf 8.1.8.5.

Folgen:
- Der **Ersatzstick (8.1.8.6)** lässt sich mit aktuellen öffentlichen Mitteln **aller Voraussicht nach nicht
  mehr entsperren**. (Herabstufen braucht selbst wieder die fehlende Lücke.) Am lebenden XDA-Thread gegenchecken.
- **Jeder Stick auf ≤ 8.1.8.5 muss sofort vom Updaten abgehalten werden** (WLAN/Strom trennen, später Router-Sperre),
  sonst springt er auf 8.1.8.6 und das Fenster schließt sich dauerhaft.
- Taugt kein Gerät mehr (beide ≥ 8.1.8.6), ist der Voll-OS-Weg bis zu einem neuen Exploit blockiert.

**Ersatz-System:** Es gibt noch kein fertiges zum Flashen — nur Quellcode-Ansätze (`jrobdog/lineage-karat`,
einmal gebootet) und die TWRP-Trees (`R0rt1z2`). Darum bauen wir es selbst (nur möglich, wenn ein Stick entsperrbar ist).

---

## 2. Warum 4K erhalten bleibt (die wichtigste Zusage)

4K hängt **nicht** an neuem Code, sondern an den Treibern des Chips. Der Plan:

1. **Gleicher Chip, gleicher Kernel, gleiche MediaTek-Codec-Treiber** wie Fire OS — nur die Amazon-Oberfläche
   darüber fällt weg.
2. Die proprietären Treiber-Dateien (**Blobs**, u. a. `c2.mtk.hevc.decoder` und die HDR/Dolby-Vision-HALs)
   ziehen wir aus **deinem eigenen** Fire OS, bevor es ersetzt wird. Genau so macht jeder LineageOS-Port
   Hardware-Decoding lauffähig.
3. DnA ist bereits auf genau diese Decoder ausgelegt (`DnaEngineCore`, `DecoderProbe`, 4K HDR10 + Dolby Vision).
4. **Rückfallnetz:** DnA hat einen eigenen FFmpeg-Software-Decoder für alles, was der Chip mal verweigert.

Risiko: Falls einzelne Blobs an eine Fire-OS-Android-Version gebunden sind, muss die passende Android-Basis
gewählt werden. Der einzige bisherige karat-Boot nutzte den **stock-Kernel** und hatte Bild + Wiedergabe über
HDMI. 4K-Decoding war dort "noch nicht bestätigt" — das ist der erste Punkt, den wir am Teststick messen.

---

## 3. Architektur — die Schichten von DNA OS

```
┌─────────────────────────────────────────────┐
│  DnA-TV  (einziger Startbildschirm + Player) │  ← unser Code (dieses Repo)
├─────────────────────────────────────────────┤
│  Minimales Android (Basis aus lineage-karat) │  ← zusammengebaut, entschlackt
│  nur: WLAN, BT, Audio, Display, Paket-Mgr    │
├─────────────────────────────────────────────┤
│  MediaTek-Treiber-Blobs (aus deinem Fire OS) │  ← für HW-4K/HDR unverzichtbar
│  + stock-Kernel                              │
├─────────────────────────────────────────────┤
│  entsperrter Bootloader (amonet) + TWRP      │
└─────────────────────────────────────────────┘
```

Leitlinie: **So wenig Android wie möglich, so viel wie 4K und Fremd-Apps brauchen.** Alles, was niemand nutzt
(Setup-Assistent, Amazon-Dienste, Demo-Apps), kommt gar nicht erst mit hinein. **Bewusst drin bleiben** dagegen:
der Paket-Installer, die Android-VPN-Unterstützung (`VpnService`) und die System-Dialoge (VPN-Zustimmung,
Berechtigungen) — damit Fremd-Apps wie VPNs laufen (siehe Abschnitt 4a). Volle Google-Play-Dienste sind
**nicht** nötig.

---

## 4. Was DnA als OS-Hülle können muss (Arbeit in diesem Repo)

Heute übernimmt Fire OS diese Dinge. In DNA OS muss DnA sie selbst können:

- [x] **Echter Startbildschirm** (`category.HOME`) — Build-Typ `dnaos`, siehe `app/src/dnaos/AndroidManifest.xml`.
- [ ] **Autostart & Standby-Rückkehr** — nach Boot und nach Aufwachen direkt DnA (BootReceiver gibt es bisher nur
      für Erinnerungen).
- [ ] **WLAN-Einrichtung in DnA** — Netz wählen, Passwort, Status (bisher macht das Fire OS).
- [ ] **Fernbedienung koppeln (Bluetooth)** — inkl. der bekannten Wiederverbind-Probleme nach Neustart.
- [ ] **Bild/Ton-Setup** — Auflösung, Bildwiederholrate, HDMI-CEC (DnA hat FrameRateMatcher schon).
- [ ] **Geräteeinstellungen** — Lautstärke-Overlay, Neustart/Ausschalten, Uhrzeit/Zeitzone, Sprache.
- [ ] **App-Installation & -Verwaltung** — APKs installieren, aktualisieren, entfernen aus DnA heraus (für VPNs,
      Mediatheken, Streaming-Apps). DnA hat `REQUEST_INSTALL_PACKAGES` und einen APK-Installer schon.
- [ ] **VPN-Unterstützung** — Android-`VpnService` + Zustimmungsdialog erreichbar halten; `tun` im (stock-)Kernel
      vorhanden. Siehe Abschnitt 4a.
- [ ] **Eingebauter verschlüsselter Tunnel** — WireGuard systemweit, Always-on + Kill-Switch, ohne Fremd-App.
      Siehe Abschnitt 4b. **(Gewählt: Schutz vor dem Internetanbieter.)**
- [ ] **System-Updates von DnA** — DnA aktualisiert sich (und optional die Basis) selbst, statt Amazon-OTA.
- [ ] **Einfaller-Schutz** — keine Amazon-Reste, die DnA überlagern.

Diese Fassung baut als `app-dnaos.apk` (Gradle-Build-Typ `dnaos`). Sie wird später ins ROM eingebacken.
Fire-TV-Sideload (`release`) und Handy (`phone`) bleiben davon unberührt.

---

## 4a. VPN und andere Fremd-Apps (NordVPN, CyberGhost …) — Pflicht

DNA OS ist **kein abgeschottetes Gerät**. Zusätzliche Apps, besonders **VPN-Dienste**, müssen installierbar und
voll nutzbar bleiben.

**Warum das problemlos geht:**

- NordVPN und CyberGhost sind gewöhnliche Android-Apps und nutzen Androids `VpnService`. Diese API ist Teil der
  Android-Basis und bleibt erhalten.
- Beide bieten ihre **APK direkt** an (NordVPN über die eigene Website, CyberGhost sideloadbar) — **volle
  Google-Play-Dienste sind nicht nötig.** Das hält das System schlank und erspart die Widevine-Zertifizierung.
- Der **stock-Kernel** (den wir für 4K ohnehin behalten) enthält das `tun`-Modul, das VPN-Tunnel brauchen.

**Was dafür im ROM drinbleiben muss:**

1. **Paket-Installer** + „Installation aus unbekannten Quellen" (als System-App kann DnA sogar still installieren).
2. **`VpnService` + der System-Zustimmungsdialog** (die kleine „VPN einrichten?"-Abfrage) + optional
   Always-on-VPN / Kill-Switch aus den Android-Einstellungen.
3. Erreichbare **System-Berechtigungs-Dialoge**, damit Fremd-Apps ihre Rechte anfragen können.

**Installationswege (von einfach nach komfortabel):**

- APK direkt über DnAs eigenen Installer aufspielen (NordVPN/CyberGhost von der Anbieter-Website).
- Optional ein schlanker Store wie **Aurora Store** (Play-Store-Inhalte ohne Google-Konto) oder **F-Droid**.

**Noch am Teststick zu prüfen:** Ob NordVPN/CyberGhost ohne Google-Play-Dienste rundum laufen (Tunnel ja;
Push-Hinweise evtl. nicht). Falls Play-Dienste gebraucht werden, kommt **microG** als schlanker Ersatz infrage
statt der vollen Google-Play-Dienste.

---

## 4b. DNA OS verschlüsselt selbst — eingebauter Tunnel (entschieden)

**Gewähltes Ziel:** Der **Internetanbieter (ISP)** soll nicht sehen, was gestreamt wird — der gesamte Verkehr
soll verschlüsselt sein. Ein reiner Proxy genügt dafür nicht (siehe unten). Darum bekommt DNA OS einen
**eingebauten, verschlüsselten Tunnel** — ohne separate VPN-App.

**Technik:** **WireGuard**, systemweit, mit **Always-on** und **Kill-Switch** (kein Verkehr ohne Tunnel).

- Der ISP sieht nur **eine verschlüsselte Verbindung zu einem Server**, nicht den Inhalt.
- Der Tunnel gilt fürs **ganze Gerät**, nicht nur für DnA — also auch für nachinstallierte Apps.
- Fällt der Tunnel aus, wird **alles blockiert**: nichts sickert ungeschützt zum Anbieter durch.

**Warum nicht der Proxy allein?** DnAs Proxy (Abschnitt unten) versteckt nur die **IP** und verschlüsselt die
Strecke **nicht** zusätzlich (nur das, was die Ziel-Adresse per https ohnehin mitbringt), und er deckt nur DnA
ab. Für „vor dem ISP verbergen" braucht es echte Verschlüsselung des gesamten Verkehrs → Tunnel.

**Der Haken, ehrlich:** Ein Tunnel braucht ein **Gegenüber (Server-Endpunkt)**. Die VPN-*App* fällt weg, aber
der Verkehr muss irgendwo verschlüsselt herauskommen. Optionen:

1. **Anbieter mit WireGuard** (Mullvad, Proton VPN, IVPN, NordVPN „NordLynx" …) → du bekommst eine
   `.conf`-Datei, die wir einmal importieren.
2. **Eigener Server** (günstiger VPS mit WireGuard) → volle Kontrolle, aber Rechenzentrums-IP (manche Dienste
   mögen das nicht) und die IP ist über dein VPS-Konto dir zuzuordnen.

**Zwei Bauwege (am Teststick entscheiden):**

- **Weg 1 (robust, wenig eigener Code):** offizielles WireGuard-Backend als System-Baustein + Androids
  eingebautes „Always-on-VPN / Verbindungen ohne VPN blockieren". DnA bekommt nur einen kleinen Bildschirm zum
  `.conf`-Import und Ein/Aus. Erprobt, am wenigsten fehleranfällig.
- **Weg 2 (am stärksten integriert):** WireGuard direkt in DnA als eigener `VpnService` — eine App macht alles.
  Mehr eigener Code (Lizenzen der WireGuard-Bibliothek vorher prüfen); nur, wenn Weg 1 nicht sauber genug ist.

**Kernel:** WireGuard ist ab Linux 5.6 eingebaut; der Fire-OS-Kernel ist älter (4.x). Dann nutzen wir die
Userspace-Variante (`wireguard-go`) — langsamer als der Kernel-Pfad, für einen TV-Stick aber ausreichend.

**4K-Hinweis:** Der ganze 4K-Verkehr läuft durch den Tunnel. WireGuard ist leicht, aber Tempo und Standort des
Endpunkts bestimmen, ob 4K flüssig bleibt — am Teststick messen.

---

## 5. Was nur auf DEINEM Rechner und am Stick läuft (ich leite an)

Diese Schritte brauchen ein echtes Gerät und einen Linux-Rechner — in der Cloud-Umgebung hier nicht möglich
(kein Stick angeschlossen, Netz gesperrt, ein Android-Build braucht ~400 GB Platz):

1. **Entsperren:** GhostLock (Temp-Root) → amonet-Unlock → TWRP. (Brick-Gefahr!)
2. **Blobs sichern:** aus deinem laufenden/gesicherten Fire OS die MediaTek-Treiber ziehen.
3. **ROM bauen:** Basis aus `lineage-karat`-Quellen + Blobs + unsere `app-dnaos.apk`, entschlackt.
4. **Flashen & testen:** per TWRP aufspielen, dann Punkt für Punkt messen (Boot, WLAN, 4K, HDR, Fernbedienung …).

> **Ein zweiter Stick zum Experimentieren ist Pflicht.** Schritt 1 und 3 können den 4K Plus dauerhaft
> unbrauchbar machen. Erst auf dem Teststick alles grün, dann erst dein Hauptgerät.

---

## 6. Fahrplan in Stufen

| Stufe | Inhalt | Wo |
|---|---|---|
| **0** | Build-Typ `dnaos` + Startbildschirm-Eintrag | ✅ dieses Repo |
| **1** | DnA zur OS-Hülle ausbauen (Autostart, WLAN, BT, Bild/Ton, Geräte-Menü) | dieses Repo |
| **2** | Entsperren + Blobs sichern am **Teststick** | dein Rechner + Teststick |
| **3** | Erstes DNA-OS-Image bauen & booten, 4K/HDR messen | dein Rechner + Teststick |
| **4** | Entschlacken & Feinschliff auf Flüssigkeit, Selbst-Update | beide |
| **5** | Auf den echten 4K Plus bringen | dein 4K Plus |

Wir können Stufe 1 komplett vorziehen, während du parallel einen Teststick besorgst — die OS-Hülle ist für
jeden weiteren Schritt die Voraussetzung und lässt sich schon auf deinem jetzigen (noch Fire-OS-)Stick
sideloaden und ausprobieren.

---

## 7. Risiken, ehrlich

- **Brick:** Entsperren und Flashen können das Gerät dauerhaft töten. Teststick benutzen.
- **DRM:** Nach dem Entsperren fällt Widevine meist von L1 auf L3 → Netflix/Prime evtl. nur noch SD/HD, kein 4K.
  **Betrifft DnA nicht** (DnA nutzt kein Widevine), wohl aber andere Apps, die du evtl. installierst.
- **Alexa/Sprachtaste:** fällt voraussichtlich weg.
- **Amonet-Patch:** Amazon könnte den Unlock in einem Update schließen — dann vorher entsperren.
- **Blob-Bindung:** Falls Treiber an eine bestimmte Android-Version gebunden sind, bestimmt das die Basis.
- **VPN ohne Google:** Der VPN-Tunnel von NordVPN/CyberGhost läuft ohne Google-Play-Dienste; einzelne
  Zusatzfunktionen (Push) evtl. nicht. Am Teststick prüfen, notfalls microG. Betrifft nur den Komfort, nicht den Schutz.
- **Tunnel-Endpunkt:** Der eingebaute WireGuard-Tunnel (Abschnitt 4b) braucht einen Server (Anbieter oder eigener
  VPS). Ohne Endpunkt kein Schutz vor dem ISP. Entscheidung steht noch aus.
- **4K durch den Tunnel:** Tempo/Standort des Endpunkts entscheiden, ob 4K flüssig bleibt — am Teststick messen.

---

## 8. Stand jetzt

- Build-Typ `dnaos` angelegt (`app/build.gradle.kts`).
- `app/src/dnaos/AndroidManifest.xml` macht DnA zum Startbildschirm (nur in dieser Fassung).
- Netzwerk-Entscheidung: eingebauter WireGuard-Tunnel gegen ISP-Einblick (Abschnitt 4b). Offen: der Server-Endpunkt.
- Gerät bestätigt: 4K Plus (`karat`). **Beide Sticks auf 8.1.8.6 → aktuell nicht entsperrbar** (GhostLock gepatcht).
- Voll-OS-Weg daher vorerst blockiert. Fundament (Stufe 0, Bauplan) bleibt bestehen für den Fall eines
  entsperrbaren Sticks (≤ 8.1.8.5) oder eines neuen Exploits.
- Praktikabel heute ohne Entsperren: ISP-Schutz über VPN-App + Always-on in Fire OS; DnA als normale App,
  optional Home-Umleitung + leichtes ADB-Entrümpeln. Erreicht die eigentlichen Ziele (Privatsphäre, DnA-first).
