package de.ayutv.data.reminders

/**
 * Von Hand gelöschte Erinnerungen. Spiele gefolgter Vereine und Treffer des Stichwort-Alarms trägt die App nach jedem Laden des TV-Guides
 * von selbst ein. Bis 0.75.4 stand eine gelöschte dann wieder da.
 */
object Declined {
    /** Ohne den Sender: Dieselbe Sendung soll auch auf einem anderen nicht wiederkommen. */
    fun mark(start: Long, title: String): String = "$start\t$title"

    /** Vorbei ist vorbei: nur merken, was noch kommt. */
    fun upcoming(marks: Set<String>, now: Long = System.currentTimeMillis()): Set<String> =
        marks.filterTo(LinkedHashSet()) { (it.substringBefore('\t').toLongOrNull() ?: 0L) > now }
}
