package de.ayutv.data.parse

/**
 * Mehrere Quellen kennen denselben Sender: Welcher TV-Guide gilt? Bis 0.74.8 durfte jede weitere Quelle einen Sport-Sender neu
 * zuordnen, sobald bei ihm die nächsten Stunden „Sendepause“ stand – ohne zu prüfen, ob ihr Programm besser ist. Die nummerierten
 * Fußball-Sender haben aber zwischen den Spieltagen wirklich Sendepause: Sie wanderten von Quelle zu Quelle und behielten das
 * Programm der letzten (anderes Land, veraltet), auch am nächsten Spieltag. Jetzt ersetzt ein Eintrag den bisherigen nur, wenn er
 * nachweislich besser passt ([better]).
 */
object GuideChoice {
    /** Was der Eintrag in den nächsten Tagen zeigt. */
    enum class Content {
        /** Sendungen einer anderen Sportart, als der Sendername verspricht. */
        WRONG,
        /** Nur Platzhalter („Sendepause“) oder gar nichts. */
        EMPTY,
        /** Echte Sendungen. */
        REAL,
    }

    /**
     * [fits]: Der Sendername passt zum Eintrag (nicht nur die Kennung des Anbieters, die auch zu einem anderen Sender gehören kann).
     * [home]: Eintrag aus dem Land des Senders (oder ohne Landesangabe).
     */
    data class Grade(val fits: Boolean, val home: Boolean, val content: Content) {
        /** Nichts zu verbessern: Keine weitere Quelle muss den Sender noch einmal ansehen. */
        val settled: Boolean get() = fits && home && content == Content.REAL
    }

    /** Ist [new] ein besserer TV-Guide als der bisherige [old]? Im Zweifel nein: Frühere Quellen sind die verlässlicheren. */
    fun better(new: Grade, old: Grade): Boolean = when {
        new.content == Content.WRONG || !new.fits -> false
        // Programm eines ganz anderen Senders: Alles, was zum Namen passt, ist richtiger.
        !old.fits -> true
        // Anderes Land: gleichnamige Sender zeigen dort oft etwas anderes. Heimisch schlägt fremd, aber nicht mit leerem Programm.
        new.home != old.home -> new.home && new.content >= old.content
        // Gleichwertig: nur echte Sendungen statt „Sendepause“ oder falscher Sportart.
        else -> new.content == Content.REAL && old.content != Content.REAL
    }

    /**
     * Ein Programm, das eine Fassung eines Sport-Senders gefunden hat: Kennung [storage], Note (null = rundum passend), Rang der
     * Quelle [source] (0 = erste) und echte Sendungen in den nächsten 24 Stunden.
     */
    data class Candidate(val storage: String, val grade: Grade?, val source: Int, val count: Int)

    /** Das Programm für alle Fassungen: das am besten passende, bei gleicher Note das der früheren Quelle, dann das vollständigste. */
    fun lead(candidates: List<Candidate>): String? = candidates.sortedWith(
        compareByDescending<Candidate> { it.grade?.fits ?: true }
            .thenByDescending { it.grade?.content ?: Content.REAL }
            .thenByDescending { it.grade?.home ?: true }
            .thenBy { it.source }
            .thenByDescending { it.count },
    ).firstOrNull()?.storage

    /** So weit voraus wird geprüft: Zwischen zwei Spieltagen liegen bei den nummerierten Sport-Sendern leere Tage. */
    const val WINDOW_MS = 72 * 3_600_000L

    /**
     * Note für [channelName] mit den Sendungen [items]. Nur bei Sport-Sendern zählt der Inhalt – bei allen anderen ist
     * „Sendepause“ (Kindersender nachts) nie ein Zeichen für einen falschen TV-Guide.
     */
    fun grade(channelName: String, fits: Boolean, home: Boolean, items: List<GuidePlausibility.Item>, now: Long): Grade =
        Grade(fits, home, if (GuidePlausibility.isSportChannel(channelName)) GuidePlausibility.content(channelName, items, now, now + WINDOW_MS) else Content.REAL)
}
