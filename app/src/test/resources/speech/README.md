Testdaten für die Ausrichtung am Ton, aus den freien Filmen der Blender Foundation:

- „Tears of Steel“ – (CC) Blender Foundation | mango.blender.org, CC BY 3.0
- „Sintel“ – (CC) Blender Foundation | durian.blender.org, CC BY 3.0

`*.voice`: Wahrscheinlichkeit für Sprache je 100 ms (0–255), berechnet mit `SpeechNet`. `*.cues`: Beginn und Ende der
englischen Untertitelzeilen (ms, ohne Text). `snippet.s16`: 6 s Ton aus „Tears of Steel“ (16 kHz, mono, 16 Bit),
`snippet.expected`: dazu die Werte des Originalmodells (Silero VAD, gerechnet mit ONNX Runtime), je 512 Proben einer.

`gesprochen.voice`, `gesprochen_*.cues`: die ersten fünf Minuten des Testfilms aus `ci/make-spoken.py` (Stimme: espeak-ng) und drei seiner
Untertitel-Dateien: `versatz` gehört dazu, `falsch` und `knapp` nicht.
