package de.ayutv.data.parse

/**
 * Was der Sender-Strom über die Zuordnung zum TV-Guide verraten hat ([StreamGuideCheck.Move]), je Sender. Bis 0.74.8 galt schon ein
 * einziger Treffer für immer, für alle Fassungen des Senders und wie von Hand zugeordnet: Stand im TV-Guide an einem Tag etwas
 * Falsches, hing der Sender danach dauerhaft am Programm eines anderen. Jetzt müssen zwei verschiedene Sendungen auf denselben
 * Eintrag zeigen, eine Sendung, die zum eigenen Eintrag passt, hebt alles wieder auf, und ohne Bestätigung verfällt es.
 */
data class StreamEvidence(val storage: String, val count: Int, val title: String, val at: Long) {
    /** Zuordnung für die nächsten Ladevorgänge? */
    fun holds(now: Long): Boolean = count >= ENOUGH && now - at in 0..KEEP_MS

    fun encode(): String = listOf(storage, count.toString(), at.toString(), title).joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') }

    companion object {
        const val ENOUGH = 2
        const val KEEP_MS = 21 * 24 * 3_600_000L

        fun decode(text: String?): StreamEvidence? {
            val p = text?.split('\t', limit = 4)?.takeIf { it.size == 4 } ?: return null
            return StreamEvidence(p[0].ifEmpty { return null }, p[1].toIntOrNull() ?: return null, p[3], p[2].toLongOrNull() ?: return null)
        }

        /** Im Strom läuft [title], im TV-Guide steht das unter [storage]. Dieselbe Sendung noch einmal zählt nicht doppelt. */
        fun add(old: StreamEvidence?, storage: String, title: String, now: Long): StreamEvidence = when {
            old == null || old.storage != storage || now - old.at !in 0..KEEP_MS -> StreamEvidence(storage, 1, title, now)
            old.title == title -> old.copy(at = now)
            else -> StreamEvidence(storage, old.count + 1, title, now)
        }

        /** Der Eintrag [storage], unter dem der Sender gerade steht, passt zum Strom: bestätigt ihn oder widerlegt einen anderen. */
        fun confirm(old: StreamEvidence?, storage: String?, now: Long): StreamEvidence? =
            old?.takeIf { it.storage == storage }?.copy(at = now)
    }
}
