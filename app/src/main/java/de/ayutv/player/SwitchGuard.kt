package de.ayutv.player

/**
 * Schont den Fernseher: Jeder Wechsel der Bildwiederholrate lässt HDMI neu verhandeln (1–3 s schwarz, manche Fernseher
 * zeigen dabei kurz Streifen). Viele Wechsel kurz hintereinander verkraftet nicht jeder Fernseher – Kurzbericht 13.12.:
 * 66 Wechsel in gut zwei Stunden, immer wieder kurz Streifen im Bild, am Tag davor hing der Fernseher zweimal und ging erst
 * nach mehrmaligem Aus- und Einschalten und einigen Minuten Warten wieder.
 *
 * - Zappen: Liegt der letzte Wechsel weniger als [recentMs] zurück, schaltet ein neuer erst, wenn derselbe Modus [settleMs]
 *   lang gewünscht bleibt (man ist auf dem Sender geblieben) und seit dem letzten Wechsel [minGapMs] vergangen sind. Wer
 *   weiterzappt, löst keinen Wechsel aus; so lange läuft das Bild in der bisherigen Rate.
 * - Bremse: höchstens [maxSwitches] Wechsel in [windowMs], auch die, die das System selbst auslöst (App verlassen). Danach
 *   bleibt der Modus, bis der älteste Wechsel aus dem Zeitraum fällt.
 *
 * Ohne Android: Die Zeiten (ms, monoton) kommen von außen, damit es sich prüfen lässt.
 */
class SwitchGuard(
    private val recentMs: Long = RECENT_MS,
    private val settleMs: Long = SETTLE_MS,
    private val minGapMs: Long = MIN_GAP_MS,
    private val maxSwitches: Int = MAX_SWITCHES,
    private val windowMs: Long = WINDOW_MS,
) {
    sealed class Decision {
        /** Jetzt umschalten. */
        object Now : Decision()

        /** Man zappt: in [inMs] erneut fragen, falls derselbe Modus dann noch gewünscht ist. [first]: erstmals für diesen Wunsch. */
        data class Later(val inMs: Long, val first: Boolean) : Decision()

        /** Bremse: schon [count] Wechsel in [windowMinutes] min, frühestens in [inMs] wieder. [first]: erstmals in dieser Phase. */
        data class Braked(val inMs: Long, val count: Int, val windowMinutes: Int, val first: Boolean) : Decision()
    }

    /** Zeitpunkte der Wechsel im Zeitraum [windowMs], älteste zuerst. */
    private val times = ArrayDeque<Long>()

    /** Modus, auf den gerade gewartet wird (0 = keiner), seit wann, und ob er schon als aufgeschoben gezählt ist. */
    private var wanted = 0
    private var wantedSince = 0L
    private var wantedCounted = false

    /** Zuletzt von der App angeforderter Wechsel: Meldet die Anzeige ihn kurz danach, zählt er nicht doppelt. */
    private var requestedAt = 0L
    private var requestedMode = 0
    private var requestOpen = false

    /** Die laufende Bremsphase ist schon gezählt (und gemeldet). */
    private var brakeCounted = false

    /** Von der App angeforderte Wechsel. */
    var requested = 0
        private set

    /** Wechsel ohne Anforderung der App (System oder Fernseher, z. B. beim Verlassen der App). */
    var unrequested = 0
        private set

    /** Beim Zappen aufgeschobene Wechsel (je Wunsch einmal gezählt). */
    var deferred = 0
        private set

    /** So oft hat die Bremse gegriffen (je Phase einmal gezählt). */
    var braked = 0
        private set

    /** Darf jetzt auf [modeId] umgeschaltet werden? Jede Frage nach einem anderen Modus startet dessen Wartezeit neu. */
    @Synchronized
    fun decide(modeId: Int, nowMs: Long): Decision {
        prune(nowMs)
        if (modeId != wanted) {
            wanted = modeId
            wantedSince = nowMs
            wantedCounted = false
        }
        if (times.size >= maxSwitches) {
            val first = !brakeCounted
            if (first) {
                braked++
                brakeCounted = true
            }
            return Decision.Braked((times.first() + windowMs - nowMs).coerceAtLeast(1L), times.size, (windowMs / 60_000L).toInt(), first)
        }
        val last = times.lastOrNull()
        if (last == null || nowMs - last >= recentMs) return Decision.Now
        val at = maxOf(wantedSince + settleMs, last + minGapMs)
        if (nowMs >= at) return Decision.Now
        val first = !wantedCounted
        if (first) {
            deferred++
            wantedCounted = true
        }
        return Decision.Later(at - nowMs, first)
    }

    /** Die App fordert jetzt den Modus [modeId] an (0 = unbekannt). */
    @Synchronized
    fun requested(nowMs: Long, modeId: Int = 0) {
        prune(nowMs)
        times.addLast(nowMs)
        requested++
        requestedAt = nowMs
        requestedMode = modeId
        requestOpen = true
        wanted = 0
    }

    /** Ist der Wechsel auf [modeId] gerade angefordert und noch nicht gemeldet? Dann nicht erneut fragen. */
    @Synchronized
    fun underway(modeId: Int, nowMs: Long): Boolean =
        requestOpen && modeId != 0 && modeId == requestedMode && nowMs - requestedAt in 0..REQUEST_SEEN_MS

    /**
     * Der angeforderte Wechsel kam nicht rechtzeitig (Fernseher lehnt ab oder ist langsam): nicht mehr als laufend werten,
     * damit ein zweiter Versuch möglich bleibt. Meldet die Anzeige ihn doch noch, zählt er als weiterer Wechsel (lieber einer
     * zu viel als zu wenig).
     */
    @Synchronized
    fun unanswered() {
        requestOpen = false
    }

    /** Die Anzeige meldet einen neuen Modus, gleich wer ihn ausgelöst hat. */
    @Synchronized
    fun observed(nowMs: Long) {
        prune(nowMs)
        val ownRequest = requestOpen && nowMs - requestedAt in 0..REQUEST_SEEN_MS
        requestOpen = false
        if (ownRequest) return
        times.addLast(nowMs)
        unrequested++
    }

    /** Der Fernseher läuft schon im gewünschten Modus (oder es wird keiner mehr gewünscht): Kein Wechsel wartet. */
    @Synchronized
    fun satisfied() {
        wanted = 0
        wantedCounted = false
    }

    /** Wechsel in den letzten [windowMs]. */
    @Synchronized
    fun recent(nowMs: Long): Int {
        prune(nowMs)
        return times.size
    }

    /** Für den Kurzbericht; null, solange nichts umgeschaltet oder aufgeschoben wurde. */
    @Synchronized
    fun summary(nowMs: Long): String? {
        prune(nowMs)
        if (requested == 0 && unrequested == 0 && deferred == 0 && braked == 0) return null
        val minutes = windowMs / 60_000L
        return listOfNotNull(
            "von der App $requested×",
            unrequested.takeIf { it > 0 }?.let { "ohne Anforderung der App (System, Fernseher, Fensterwechsel) $it×" },
            deferred.takeIf { it > 0 }?.let { "beim Zappen aufgeschoben $it×" },
            braked.takeIf { it > 0 }?.let { "Schutz griff $it× (höchstens $maxSwitches Wechsel in $minutes min)" },
            "in den letzten $minutes min ${times.size}",
        ).joinToString(", ")
    }

    private fun prune(nowMs: Long) {
        while (times.isNotEmpty() && nowMs - times.first() >= windowMs) times.removeFirst()
        if (times.size < maxSwitches) brakeCounted = false
    }

    companion object {
        /** So lange nach einem Wechsel gilt ein neuer Wunsch als Zappen. */
        const val RECENT_MS = 60_000L

        /** So lange muss derselbe Modus beim Zappen gewünscht bleiben (man bleibt auf dem Sender). */
        const val SETTLE_MS = 8_000L

        /** Mindestabstand zwischen zwei Wechseln beim Zappen. */
        const val MIN_GAP_MS = 20_000L

        /** Höchstens so viele Wechsel in [WINDOW_MS]. */
        const val MAX_SWITCHES = 6
        const val WINDOW_MS = 10 * 60_000L

        /** So lange nach einer Anforderung gehört die gemeldete Änderung zu ihr (ein Wechsel dauert höchstens etwa 5 s). */
        const val REQUEST_SEEN_MS = 8_000L
    }
}
