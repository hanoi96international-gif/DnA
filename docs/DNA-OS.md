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

**Entsperren:** Bootloader-Unlock ist per Software möglich (amonet-BootROM-Exploit, kein Löten/Aufschrauben),
TWRP-Recovery existiert. Von Amazon noch nicht gestopft, kann sich aber ändern. **Es gibt noch kein fertiges
Ersatz-System zum Flashen** — nur Quellcode-Ansätze (`jrobdog/lineage-karat`, einmal gebootet) und die
TWRP-Trees (`R0rt1z2`). Darum bauen wir es selbst.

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

Leitlinie: **So wenig Android wie möglich, so viel wie 4K braucht.** Alles, was DnA nicht nutzt (Play Store,
Setup-Assistent, Amazon-Dienste, Demo-Apps), kommt gar nicht erst mit hinein.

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
- [ ] **System-Updates von DnA** — DnA aktualisiert sich (und optional die Basis) selbst, statt Amazon-OTA.
- [ ] **Einfaller-Schutz** — keine Amazon-Reste, die DnA überlagern.

Diese Fassung baut als `app-dnaos.apk` (Gradle-Build-Typ `dnaos`). Sie wird später ins ROM eingebacken.
Fire-TV-Sideload (`release`) und Handy (`phone`) bleiben davon unberührt.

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

---

## 8. Stand jetzt

- Build-Typ `dnaos` angelegt (`app/build.gradle.kts`).
- `app/src/dnaos/AndroidManifest.xml` macht DnA zum Startbildschirm (nur in dieser Fassung).
- Nächster Schritt: Stufe 1 — Autostart nach Boot und die ersten Geräte-Einstellungsseiten in DnA.
