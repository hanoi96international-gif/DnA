package de.ayutv;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/**
 * Läuft die App mit dem Code, den Android vorher übersetzt hat? Bis 0.80.5 nie, auch nicht nach „cmd package compile“: Für Apps, die „debuggable“ sind, lässt Android
 * ihn liegen. Die Messungen auf dem gebremsten Gerät trafen deshalb eine langsamere App als die der Nutzer. ci/run-slow-device.sh besteht auf dieser Auskunft.
 *
 * In Java, weil {@link TvRunner} das auch in der ausgelieferten Fassung fragt: Was die App von Kotlin nicht selbst braucht, ist darin nicht mehr enthalten. Mit
 * „useLines“ stürzte dort jeder Test schon beim Start ab (Build 53192892454).
 */
final class LoadedCode {
    /** Übersetzter Code, der auszuführen ist. */
    final boolean runs;
    /** Alles, was Android davon geladen hat, für das Protokoll. */
    final String lines;

    private LoadedCode(boolean runs, String lines) {
        this.runs = runs;
        this.lines = lines;
    }

    static LoadedCode of(String packageName) {
        StringBuilder found = new StringBuilder();
        boolean runs = false;
        try (BufferedReader maps = new BufferedReader(new FileReader("/proc/self/maps"))) {
            for (String line = maps.readLine(); line != null; line = maps.readLine()) {
                if (!line.contains("/" + packageName + "-") || !line.endsWith(".odex")) continue;
                // Adressen, Rechte, …
                runs |= line.substring(line.indexOf(' ') + 1).startsWith("r-x");
                found.append(found.length() == 0 ? "" : ", ").append(line);
            }
        } catch (IOException e) {
            found.append(e);
        }
        return new LoadedCode(runs, found.length() == 0 ? "nichts" : found.toString());
    }
}
