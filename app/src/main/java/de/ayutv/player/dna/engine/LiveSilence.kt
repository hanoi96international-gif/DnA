package de.ayutv.player.dna.engine

/**
 * Hängt die Verbindung zum Sender, oder wartet er nur auf das nächste Paket?
 *
 * Früher galt jede Verbindung nach 6 s ohne Daten als hängend. Manche Anbieter liefern Live-TV aber in Abschnitten von rund
 * 10 s: ein Schwall, dann 7–9 s nichts, dann der nächste. Die App trennte jedes Mal kurz davor, holte alles noch einmal und
 * trennte wieder – 168-mal in 30 Minuten (Kurzbericht 23.12., 22:37), obwohl der Vorrat reichte.
 *
 * - Solange unbekannt ist, wie der Sender liefert, wird bis [maxMs] gewartet, wenn der Vorrat zum Neuverbinden reicht.
 * - Kam nach einer Pause von selbst wieder etwas, ist die übliche Länge der Pausen bekannt: Gewartet wird etwas länger.
 * - Lief der Strom lange ohne Pause, ist Stille verdächtig: wie früher nach [baseMs] neu verbinden. Passiert das gleich noch
 *   einmal, war es wohl nur der erste Schwall, der so lange lud (4K: 100 MB und mehr) – dann einmal abwarten.
 */
class LiveSilence(
    private val baseMs: Long = 6_000,
    /** Länger wird nie gewartet. */
    private val maxMs: Long = 15_000,
    /** So viel Vorrat braucht es, um noch rechtzeitig neu zu verbinden (gemessen über den Proxy: gut 5 s bis zum nächsten Bild). */
    private val enoughMs: Long = 6_000,
    /** Mehr Vorrat wird dafür nie verlangt, auch wenn das Neuverbinden länger dauerte (siehe [reconnected]). */
    private val enoughAtMostMs: Long = 14_000,
    /** Ab dieser Länge ist eine Lücke eine Pause. */
    private val pauseMs: Long = 2_500,
    /** So lange ohne Pause: Der Sender liefert fortlaufend. */
    private val steadyMs: Long = 10_000,
    /** So lange lädt kein erster Schwall: Der Sender liefert wirklich fortlaufend. */
    private val surelySteadyMs: Long = 60_000,
    /** Zuschlag auf die längste der letzten Pausen (dazu ein Viertel). */
    private val slackMs: Long = 1_500,
    /** So lange dauerte zuletzt das Neuverbinden, auch bei anderen Sendern (0 = unbekannt), siehe [reconnected]. */
    private var reconnectMs: Long = 0,
) {
    private var hasData = false
    private var lastDataAt = 0L
    /** Seit wann ohne Pause Daten kommen. */
    private var flowingSince = 0L
    /** Die letzten Pausen, nach denen es von selbst weiterging – auch aus früheren Verbindungen zum selben Sender. */
    private val pauses = ArrayDeque<Long>()
    /** In dieser Verbindung kam schon eine Pause vor. */
    private var paused = false
    /** Abbrüche in Folge, ohne zu wissen, ob nach der Pause noch etwas gekommen wäre. */
    private var blindCuts = 0

    /** Neue Verbindung: Der Sender hat geantwortet, Daten kamen noch keine. */
    @Synchronized fun connected(now: Long) {
        hasData = false
        paused = false
        lastDataAt = now
        flowingSince = now
    }

    /** Daten angekommen. Liefert die Länge der Pause davor (0 = keine). */
    @Synchronized fun data(now: Long): Long {
        val gap = now - lastDataAt
        val pause = if (hasData && gap >= pauseMs) gap else 0
        if (pause > 0) {
            // Die erste Pause nach dem Verbinden ist zufällig kurz (verbunden wurde mitten in einem Abschnitt): Sie sagt nur, dass
            // Pausen mindestens so lang sind.
            if (paused || pause > (pauses.maxOrNull() ?: Long.MAX_VALUE)) {
                pauses.addLast(pause)
                while (pauses.size > REMEMBERED) pauses.removeFirst()
                blindCuts = 0
            }
            paused = true
        }
        if (!hasData || pause > 0) flowingSince = now
        if (now - flowingSince >= surelySteadyMs) blindCuts = 0
        hasData = true
        lastDataAt = now
        return pause
    }

    /** So lange ohne Daten ist in Ordnung, bei [reserveMs] Vorrat (unbekannt = 0). */
    @Synchronized fun limitMs(reserveMs: Long): Long {
        if (!hasData) return baseMs
        pauses.maxOrNull()?.let { return (it * 5 / 4 + slackMs).coerceIn(baseMs, maxMs) }
        val enough = reserveMs >= neededMs()
        if (lastDataAt - flowingSince >= steadyMs) return if (blindCuts >= if (enough) 1 else 2) maxMs else baseMs
        // Zweimal blind getrennt: einmal abwarten, auch wenn der Vorrat knapp ist – sonst fände die App nie heraus, dass der
        // Sender in Abschnitten liefert.
        return if (enough || blindCuts >= 2) maxMs else baseMs
    }

    /**
     * Vom Abriss bis zu den nächsten Daten vergingen [tookMs]. Gibt der Anbieter die alte Verbindung nur langsam frei, lehnt er die
     * neue erst ab, und 6 s Vorrat reichen nicht: Kurzbericht 24.12. (11:53), Sky Sport – zwei Ablehnungen, 8 s Standbild. Dann
     * beginnt das Neuverbinden beim nächsten Mal früher. Ging es wieder schnell, sinkt die Reserve nach und nach. Liefert den Wert,
     * mit dem der nächste Sender beginnt.
     */
    @Synchronized fun reconnected(tookMs: Long): Long {
        reconnectMs = maxOf(tookMs, reconnectMs / 2)
        return reconnectMs
    }

    private fun neededMs(): Long = (reconnectMs + slackMs).coerceIn(enoughMs, enoughAtMostMs)

    /** Wie lange schon nichts mehr kommt. */
    @Synchronized fun silentMs(now: Long): Long = now - lastDataAt

    /** Hängt die Verbindung? */
    @Synchronized fun hanging(now: Long, reserveMs: Long): Boolean = silentMs(now) >= limitMs(reserveMs)

    /** Frühestens in so vielen ms kann [hanging] wahr werden (0 = jederzeit). */
    @Synchronized fun earliestMs(now: Long): Long = (baseMs - silentMs(now)).coerceAtLeast(0)

    /** Wegen Stille getrennt. */
    @Synchronized fun cut(now: Long) {
        if (!hasData || pauses.isNotEmpty()) return
        blindCuts = if (silentMs(now) >= maxMs) 0 else blindCuts + 1
    }

    private companion object {
        const val REMEMBERED = 5
    }
}
