package de.ayutv.player.dna.engine

/**
 * Darf die Uhr der Tonausgabe folgen? Verglichen wird alle [windowUs], wie weit sie gegenüber der echten Zeit vorankam.
 *
 * Meldet sie ihre Stelle grundfalsch (beim Durchreichen kommt das vor) oder steht sie, läuft die Uhr besser ohne sie weiter. Bis 0.80.5
 * blieb es dabei bis zum nächsten Umschalten – auch wenn die Ausgabe nur kurz stand, etwa weil HDMI oder die Soundbar neu verhandelte: Der
 * Ton spielte danach einfach dort weiter, wo er aufgehört hatte, Sekunden hinter dem Bild, und nichts brachte beide wieder zusammen.
 * Jetzt wird weiter gemessen: Läuft sie wieder im Takt der Zeit, stimmt sie, und der Ton wird neu an das Bild angesetzt ([Verdict.BACK]).
 *
 * Ohne Android-Klassen, nicht synchronisiert, Zeiten in µs.
 */
internal class SoundTrust(private val windowUs: Long = WINDOW_US) {
    enum class Verdict {
        /** Noch nichts zu sagen, oder alles in Ordnung bzw. weiter unglaubwürdig. */
        SAME,
        /** Glaubwürdig, aber deutlich langsamer als die Zeit. */
        SLOW,
        /** Ab jetzt unglaubwürdig. */
        LOST,
        /** War unglaubwürdig und läuft wieder im Takt der Zeit. */
        BACK,
    }

    /** Folgt die Uhr der Tonausgabe? */
    var trusted = true
        private set

    /** Letzte glaubwürdige Stelle vor dem Verlust und die echte Zeit dazu: Von dort zählt die Uhr ohne Ton weiter. */
    var goodUs = 0L
        private set
    var goodRealUs = 0L
        private set

    private var fromUs = NONE
    private var fromRealUs = 0L

    /** Verhältnis der letzten Messung. */
    var ratio = 1.0
        private set

    /** Neue Tonausgabe. */
    fun reset() {
        trusted = true
        fromUs = NONE
    }

    /** Angehalten, weitergespielt, anderes Tempo: Die laufende Messung beginnt neu. */
    fun restart() {
        fromUs = NONE
    }

    /** Die Tonausgabe steht laut ihrer Meldung bei [soundUs], echte Zeit [realUs]. [believable] entscheidet über ein Verhältnis. */
    fun check(soundUs: Long, realUs: Long, speed: Float, believable: (Double) -> Boolean): Verdict {
        if (fromUs == NONE) {
            fromUs = soundUs
            fromRealUs = realUs
            return Verdict.SAME
        }
        val elapsed = realUs - fromRealUs
        if (elapsed < windowUs) return Verdict.SAME
        ratio = (soundUs - fromUs).toDouble() / (elapsed * speed)
        val verdict = when {
            trusted && believable(ratio) -> if (ratio < SLOW) Verdict.SLOW else Verdict.SAME
            trusted -> {
                trusted = false
                goodUs = fromUs
                goodRealUs = fromRealUs
                Verdict.LOST
            }
            ratio in STEADY -> {
                trusted = true
                Verdict.BACK
            }
            else -> Verdict.SAME
        }
        fromUs = soundUs
        fromRealUs = realUs
        return verdict
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        const val WINDOW_US = 4_000_000L
        /** Ab hier heißt es „der Ton läuft langsam“. */
        private const val SLOW = 0.9
        /** So genau läuft eine Tonausgabe, deren Meldung stimmt (falsche Einheiten: halb, doppelt, vierfach). */
        private val STEADY = 0.95..1.05
    }
}
