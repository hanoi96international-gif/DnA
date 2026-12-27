package de.ayutv.desktop.data

import de.ayutv.data.parse.ChannelQuality

/** Stichwort-Alarm (wie auf dem Fire TV): Neue Sendungen mit einem gewählten Begriff im Titel bekommen von selbst eine Erinnerung. */
object KeywordAlarm {
    /** Kürzere Begriffe träfen fast alles. */
    const val MIN_LENGTH = 3
    private const val REPEAT = 1
    private const val DAY = 24 * 3_600_000L

    /** Eingabe „Krimi, Finale“ in Begriffe zerlegen. */
    fun words(text: String): Set<String> = text.split(',').map(String::trim).filter { it.length >= MIN_LENGTH }.distinctBy { it.lowercase() }.toSet()

    /** Kommende Sendungen mit einem der [words] im Titel oder Untertitel, keine Wiederholungen, je auf dem besten Sender, höchstens [perWord] je Begriff. */
    fun find(words: Set<String>, channels: List<Channel>, guide: Map<String, List<Programme>>, now: Long, days: Int = 7, perWord: Int = 20): List<Reminder> {
        val until = now + days * DAY
        val best = compareBy<Pair<Channel, Programme>> { ChannelQuality.score(it.first.key, it.first.name) }
        return words.map(String::trim).filter { it.length >= MIN_LENGTH }.flatMap { word ->
            channels.asSequence()
                .flatMap { c -> guide[c.key].orEmpty().asSequence().map { c to it } }
                .filter { (_, p) -> p.start > now && p.start < until && p.flags and REPEAT == 0 }
                .filter { (_, p) -> p.title.contains(word, ignoreCase = true) || p.subtitle?.contains(word, ignoreCase = true) == true }
                .groupBy { (_, p) -> p.start to p.title.lowercase() }
                .map { (_, same) -> same.minWith(best) }
                .sortedBy { it.second.start }
                .take(perWord)
                .map { (c, p) -> Reminder(c.key, c.name, p.display(), p.start) }
        }.distinctBy { it.channelKey to it.start }
    }
}
