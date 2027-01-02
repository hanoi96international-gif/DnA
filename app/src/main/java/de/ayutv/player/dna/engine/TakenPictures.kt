package de.ayutv.player.dna.engine

/**
 * Was der Bild-Decoder aus dem Vorrat nahm, ab dem ersten Schlüsselbild, das noch vor der Uhr liegt. Löst ihn im laufenden Strom ein anderer ab, bekommt der das zurück: Der alte
 * hatte es nur schon angenommen, zu sehen war davon nichts.
 *
 * Rundgang 02.01. (`tour`, c2be843): Der alte ließ den Rest der Bildgruppe aus, nahm das Schlüsselbild bei 4,0 s und wurde im selben Moment abgelöst, bei 3,34 s. Der neue wartete auf
 * das nächste, und das Bild stand 1,7 s statt 0,7. Der Anlass für den Wechsel ist meist so ein Sprung: Es ging fast jedes Mal eine ganze Bildgruppe verloren.
 *
 * Gemerkt war erst nur die letzte Gruppe. Springt der alte gleich noch einmal, sind zwei Schlüsselbilder unterwegs, und das nähere war weg: Der neue fing erst nach 1133 ms an statt
 * nach 133 (`keys` 02.01., 969cdab).
 *
 * Nicht synchronisiert: nur unter der Sperre des Vorrats.
 */
internal class TakenPictures {
    private val since = ArrayDeque<Sample>()
    private var bytes = 0L

    /** Der Decoder nimmt [sample]. [clockUs]: Was davor liegt, braucht niemand mehr ([ALL] = die Uhr steht noch). */
    fun took(sample: Sample, clockUs: Long) {
        // Der Decoder konnte sie nicht annehmen, und sie kam gleich zurück in den Vorrat.
        if (since.lastOrNull() === sample) return
        if (!sample.keyframe && since.isEmpty()) return
        since.addLast(sample)
        bytes += sample.data.size
        forgetPast(clockUs)
        while (bytes > MOST_BYTES) forgetGroup()
    }

    /** Liegt ein Schlüsselbild hinter der Uhr, ist seine Gruppe vorbei. */
    private fun forgetPast(clockUs: Long) {
        while (since.isNotEmpty() && since.first().timeUs <= clockUs) forgetGroup()
    }

    private fun forgetGroup() {
        do bytes -= since.removeFirst().data.size while (since.isNotEmpty() && !since.first().keyframe)
    }

    /** Ein neuer Decoder fängt an: alles ab dem ersten Schlüsselbild, das noch kommt, in der Reihenfolge des Stroms. Leer = es ist schon vorbei. */
    fun giveBack(clockUs: Long): List<Sample> {
        forgetPast(clockUs)
        return since.toList().also { forget() }
    }

    fun forget() {
        since.clear()
        bytes = 0
    }

    internal companion object {
        const val ALL = Long.MIN_VALUE
        /** So viel liegt höchstens doppelt im Speicher: 4K mit 40 Mbit/s 1,6 s lang. */
        const val MOST_BYTES = 8L * 1024 * 1024
    }
}
