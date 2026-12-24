package de.ayutv.data.parse

import de.ayutv.data.db.ProgrammeEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Fertige Texte einer Sendung für Listen, Kacheln und Vorschau. */
class ProgrammeLabel(
    /** Titel mit „LIVE“-Kennzeichen, bei Sport mit der Partie vorn. */
    val headline: String,
    /** Derselbe Titel ohne Kennzeichen. */
    val plain: String,
    /** Beide Vereine, wenn die Zeile eine Paarung nennt (für die Wappen), sonst null. */
    val teams: List<String>?,
    /** Paarung der Sendung (auch aus Beschreibung oder Spielplan). */
    val pairing: String?,
    val description: String?,
)

/**
 * Texte der Sendungen, im Hintergrund vorbereitet und gemerkt.
 *
 * Titel und Partie einer Sport-Sendung zu bestimmen heißt: ein Dutzend reguläre Ausdrücke und der Vergleich mit dem Spielplan. Das
 * lief beim Blättern im Hauptthread, für jede neu sichtbare Zeile – auf dem Stick bis zu 0,2 s je Sendung (Kurzbericht 24.12., 11:53:
 * „Teams.words“ 227 und 210 ms). Die Oberfläche liest jetzt nur noch fertige Texte.
 */
object ProgrammeLabels {
    private const val KEEP = 1_000

    private val ready = object : LinkedHashMap<ProgrammeEntity, ProgrammeLabel>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<ProgrammeEntity, ProgrammeLabel>) = size > KEEP
    }
    /** Zählt hoch, wenn sich der Spielplan ändert: Was vorher begonnen wurde, wird nicht mehr gemerkt. */
    private var round = 0

    /** Schon fertig? Kostet nichts, darf in den Hauptthread. */
    fun cached(p: ProgrammeEntity): ProgrammeLabel? = synchronized(ready) { ready[p] }

    /** Texte bestimmen und merken (dauert – nicht im Hauptthread). */
    fun of(p: ProgrammeEntity): ProgrammeLabel {
        cached(p)?.let { return it }
        val from = synchronized(ready) { round }
        val label = compute(p)
        synchronized(ready) { if (round == from) ready[p] = label }
        return label
    }

    /** Diese Sendungen im Hintergrund vorbereiten, eine nach der anderen (die Bedienung behält ihre Kerne). */
    suspend fun prepare(programmes: Collection<ProgrammeEntity>) = withContext(Dispatchers.Default) {
        for (p in programmes) {
            of(p)
            yield()
        }
    }

    /** Neuer Spielplan: Partien neu bestimmen. */
    fun clear() = synchronized(ready) {
        round++
        ready.clear()
    }

    private fun compute(p: ProgrammeEntity): ProgrammeLabel {
        val headline = p.headline()
        val teams = ProgrammeText.pairing(headline.substringBefore(" ("), null)?.let { Teams.ofPairing(it) }?.takeIf { it.size == 2 }
        // Gleich hier nachsehen, ob es Länder sind: Die Zeile fragt sonst beim Aufbau danach (Flagge statt Wappen).
        teams?.forEach { de.ayutv.data.sport.NationalTeams.code(it) }
        return ProgrammeLabel(
            headline = (if (p.isLive()) "🔴 LIVE  " else "") + headline,
            plain = headline,
            teams = teams,
            pairing = p.pairing() ?: runCatching { ProgrammeText.scheduleHint?.invoke(p.title, p.subtitle, p.description, p.start, p.stop) }.getOrNull(),
            description = ProgrammeText.description(p.description),
        )
    }
}
