package de.ayutv.desktop.data

import de.ayutv.data.parse.ChannelVariants
import de.ayutv.data.parse.EpgMatcher
import de.ayutv.data.parse.StreamEvidence
import de.ayutv.data.parse.StreamGuideCheck

/**
 * TV-Guide mit dem abgleichen, was der Sender selbst schickt (SAT-Sender nennen die laufende Sendung im Strom), wie auf dem Fire TV
 * ([StreamGuideCheck], [StreamEvidence]). Hier liegt der TV-Guide nach Sendern statt nach Kennungen: Ein Programm heißt nach dem
 * ersten Sender, der es genau so hat.
 */
object StreamGuide {
    /**
     * [note] für die Stream-Info. [moves]: Sender → Sender, dessen Programm er ab jetzt zeigt. [evidence]: neuer Stand des Gelernten
     * für den geprüften Sender (null = nichts mehr gelernt).
     */
    class Outcome(val note: String, val moves: Map<String, String>, val evidence: StreamEvidence?)

    /**
     * [guide]: TV-Guide wie geladen, seine Zeiten gelten nach [shiftMs]. [sources]: Sender, die schon das Programm eines anderen zeigen;
     * [byHand] davon die von Hand gewählten, sie bleiben. [startMs]: Beginn der Sendung laut Strom (0 = unbekannt).
     */
    fun check(
        channel: Channel, title: String, startMs: Long, channels: List<Channel>, guide: Map<String, List<Programme>>, sources: Map<String, String>,
        byHand: Boolean, old: StreamEvidence?, now: Long, shiftMs: Long = 0,
    ): Outcome {
        fun shownBy(key: String): List<Programme>? = sources[key]?.let { guide[it] } ?: guide[key]
        val family = EpgMatcher.familyOf(EpgMatcher.coreOf(channel.name))
        val related = channels.filter { it.playlistId == channel.playlistId && (it.key == channel.key || EpgMatcher.familyOf(EpgMatcher.coreOf(it.name)) == family) }
        // Dasselbe Programm bei mehreren Fassungen zählt einmal. Was schon gelernt ist, behält seinen Namen.
        val ids = LinkedHashMap<List<Programme>, String>()
        old?.storage?.let { key -> guide[key]?.let { ids[it] = key } }
        related.sortedBy { it.key }.forEach { c -> guide[c.key]?.let { ids.getOrPut(it) { c.key } } }
        val names = HashMap<String, MutableList<String>>()
        related.forEach { c -> guide[c.key]?.let { names.getOrPut(ids.getValue(it)) { ArrayList(1) } += c.name } }

        val at = now - shiftMs
        val own = shownBy(channel.key)
        val ownId = own?.let { ids[it] }
        // Großzügiges Fenster für das eigene Programm: Sender wechseln nicht auf die Sekunde mit dem TV-Guide.
        val from = maxOf(minOf(now, startMs.takeIf { it > 0 } ?: now) - 10 * MINUTE, now - 180 * MINUTE) - shiftMs
        fun entry(id: String, p: Programme) = StreamGuideCheck.Entry(id, p.title, p.subtitle)
        val airing = ids.mapNotNull { (list, id) -> list.firstOrNull { it.start <= at && it.stop > at }?.let { entry(id, it) } }
        val running = own?.firstOrNull { it.start <= at && it.stop > at }?.title
        val result = StreamGuideCheck.check(
            channel.name, title, own.orEmpty().filter { it.stop > from && it.start < at + 10 * MINUTE }.map { entry(ownId.orEmpty(), it) }, airing, ownId,
        ) { names[it].orEmpty() }
        return when (result) {
            StreamGuideCheck.Fits -> Outcome("TV-Guide passt", emptyMap(), StreamEvidence.confirm(old, ownId, now))
            StreamGuideCheck.Unclear -> Outcome(if (running == null) "TV-Guide ohne Sendung" else "TV-Guide: „$running“", emptyMap(), old)
            is StreamGuideCheck.Move -> {
                if (byHand) return Outcome("TV-Guide von Hand zugeordnet, laut Sender wäre es „${names[result.storage]?.firstOrNull() ?: "ein anderer"}“", emptyMap(), old)
                // Dieser Sender und seine Fassungen mit demselben (falschen) Programm.
                val variant = ChannelVariants.key(channel.name)
                val moved = related.filter { it.key == channel.key || variant != null && ChannelVariants.key(it.name) == variant && shownBy(it.key) == own }
                Outcome("TV-Guide angepasst", moved.associate { it.key to result.storage }, StreamEvidence.add(old, result.storage, title, now))
            }
        }
    }

    private const val MINUTE = 60_000L
}
