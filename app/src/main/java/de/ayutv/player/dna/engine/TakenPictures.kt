package de.ayutv.player.dna.engine

/**
 * Was der Bild-Decoder seit dem letzten Schlüsselbild aus dem Vorrat nahm. Löst ihn im laufenden Strom ein anderer ab, bekommt der das zurück, solange das Schlüsselbild noch vor
 * der Uhr liegt: Der alte hatte es nur schon angenommen, zu sehen war davon nichts.
 *
 * Rundgang 02.01. (`tour`, c2be843): Der alte ließ den Rest der Bildgruppe aus, nahm das Schlüsselbild bei 4,0 s und wurde im selben Moment abgelöst, bei 3,34 s. Der neue wartete auf
 * das nächste, und das Bild stand 1,7 s statt 0,7. Der Anlass für den Wechsel ist meist so ein Sprung: Es ging fast jedes Mal eine ganze Bildgruppe verloren.
 *
 * Nicht synchronisiert: nur unter der Sperre des Vorrats.
 */
internal class TakenPictures {
    private val since = ArrayList<Sample>()
    private var bytes = 0L

    /** Der Decoder nimmt [sample]. [clockUs]: Was davor liegt, braucht niemand mehr ([ALL] = die Uhr steht noch). */
    fun took(sample: Sample, clockUs: Long) {
        // Der Decoder konnte sie nicht annehmen, und sie kam gleich zurück in den Vorrat.
        if (since.lastOrNull() === sample) return
        if (sample.keyframe) forget()
        else if (since.isEmpty()) return
        if (since.isNotEmpty() && (since.first().timeUs <= clockUs || bytes + sample.data.size > MOST_BYTES)) return forget()
        since += sample
        bytes += sample.data.size
    }

    /** Ein neuer Decoder fängt an: alles ab dem Schlüsselbild in der Reihenfolge des Stroms, leer = es ist schon vorbei. */
    fun giveBack(clockUs: Long): List<Sample> {
        val back = if (since.isNotEmpty() && since.first().timeUs > clockUs) ArrayList(since) else emptyList()
        forget()
        return back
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
