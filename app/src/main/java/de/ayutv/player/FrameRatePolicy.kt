package de.ayutv.player

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Schonende Anpassung der Bildwiederholrate: entscheidet, OB und WANN der Fernseher umschalten darf.
 *
 * Jeder Wechsel lässt den Fernseher HDMI neu aushandeln. Rückmeldung 17.12.: Mit der bisherigen Anpassung (sofort bei
 * jedem Sender, bei einer Schätzung, nach jedem Rückfall erneut) ist ein Fernseher mehrfach abgestürzt. Deshalb gilt jetzt:
 *
 * - **Live-TV hat eine feste Rate** (die „Live-Rate“, in Deutschland 50 Hz). Der Fernseher schaltet höchstens einmal
 *   dorthin und bleibt dann – auch bei Sendern mit 59,94/60 Bildern. Kein Hin und Her zwischen 50 und 60 Hz beim Zappen.
 * - **Erst wenn der Sender läuft**: Live wird frühestens [LIVE_STAY_MS] nach dem letzten Senderwechsel umgeschaltet, nie
 *   beim Durchzappen und nie auf Verdacht.
 * - **Filme und Serien**: einmal beim Start auf die Rate des Films, höchstens [MAX_PER_FILM]-mal je Film (eine Korrektur).
 * - **Nah genug ist gut genug**: 59,94 Bilder auf 60 Hz, 23,976 auf 24 Hz, 25 auf 50 Hz – kein Wechsel.
 * - **Nie schnell hintereinander**: mindestens [MIN_GAP_MS] zwischen zwei Wechseln, höchstens [MAX_SWITCHES] in
 *   [WINDOW_MS] (Menüs mitgezählt).
 * - **Der Fernseher hat das letzte Wort**: Nimmt er einen Modus nicht an, wird er bis zum Neustart der App nicht mehr
 *   verlangt. Schaltet er von selbst zurück, gibt es höchstens einen weiteren Versuch, frühestens nach [FALLBACK_WAIT_MS].
 * - **Schutz**: Ist der Fernseher kurz nach einem Wechsel länger als [TROUBLE_GONE_MS] weg (HDMI getrennt – Absturz,
 *   Neustart), schaltet die App bis zum nächsten Start gar nicht mehr um. Nach jeder HDMI-Unterbrechung ist [QUIET_MS] Ruhe.
 *
 * Ohne Android-Klassen, damit sich die Regeln prüfen lassen ([FrameRatePolicyTest]); Zeiten in ms (elapsedRealtime).
 */
class FrameRatePolicy {
    enum class Family { PAL, NTSC, FILM }

    data class Mode(val id: Int, val width: Int, val height: Int, val refreshRate: Float)

    sealed interface Decision {
        val note: String

        /** Jetzt auf [modeId] umschalten. */
        data class Switch(val modeId: Int, override val note: String) : Decision

        /** Nicht umschalten, der Fernseher bleibt, wie er ist. */
        data class Stay(override val note: String) : Decision

        /**
         * Noch nicht: um [atMs] neu prüfen. Bis dahin den laufenden Modus verlangen – oder [holdModeId] (nicht 0), wenn der
         * Fernseher gerade dorthin unterwegs ist: Den alten zu verlangen bräche die Umstellung ab.
         */
        data class Later(val atMs: Long, override val note: String, val holdModeId: Int = 0) : Decision
    }

    private val switches = ArrayDeque<Long>()

    /** Zeitpunkt des letzten Wechsels, den die App verlangt hat (Player oder Menüs). */
    var lastSwitchAt = NEVER
        private set

    /** Modus, auf den die App zuletzt umgeschaltet hat (0 = Standard des Geräts). */
    var lastModeId = 0
        private set

    /** Wechsel seit dem Start der App (für den Kurzbericht). */
    var switchCount = 0
        private set

    /** Nicht leer: Schutz aktiv, die App schaltet bis zum Neustart nicht mehr um (Grund für Bericht und Hinweis). */
    var protection = ""
        private set

    /**
     * Verlangter Modus, in dem der Fernseher noch nicht angekommen ist (0 = kein Wechsel unterwegs). Player und Menüs haben
     * jeweils ihr eigenes Fenster: Öffnet das eine, während das andere umschaltet, läuft noch der alte Modus. Das galt als
     * Rückfall des Fernsehers, und die App hielt die 59,94 Hz fest (Kurzbericht 23.12., 17:58).
     */
    private var pendingModeId = 0
    private var reachedModeId = 0
    private var fallbackSeenAt = 0L
    private var fallbackRetried = false
    private val refused = HashSet<Int>()
    private var quietUntil = 0L
    private var hdmiLostAt = 0L
    private var hdmiSuspicious = false

    private var contentStartAt = NEVER
    private var contentLive = false
    private var contentSwitches = 0

    /** Neuer Sender oder Film beginnt. */
    fun onContentStart(live: Boolean, now: Long) {
        contentStartAt = now
        contentLive = live
        contentSwitches = 0
    }

    /**
     * Soll der Fernseher für [fps] umschalten? [home] = Live-Rate (Familie, auf die Live-TV fest eingestellt wird).
     * [current] = laufender Modus, [modes] = alle Modi des Fernsehers.
     */
    fun decide(fps: Float, live: Boolean, current: Mode, modes: List<Mode>, home: Family, now: Long): Decision {
        if (protection.isNotEmpty()) return Decision.Stay("Schutz aktiv ($protection) – keine Wechsel bis zum Neustart der App")
        // Läuft der Fernseher in einem Modus, den er früher nicht angenommen hat, kann er ihn offenbar doch.
        refused.remove(current.id)
        observe(current.id)
        if (underway(now)) return underwayDecision()
        val family = familyOf(fps) ?: return Decision.Stay("Bildrate ${fmt(fps)} fps unbekannt – kein Wechsel")
        if (fits(current.refreshRate, fps)) {
            return Decision.Stay("passt: ${fmt(fps)} fps auf ${fmt(current.refreshRate)} Hz")
        }
        val currentFamily = familyOf(current.refreshRate)
        val wanted = if (live && family != home) {
            // Sender mit anderer Rate als die Live-Rate: Der Fernseher bleibt, solange er auf 50 oder 60 Hz läuft.
            if (currentFamily == Family.PAL || currentFamily == Family.NTSC) {
                return Decision.Stay("Live bleibt bei ${fmt(current.refreshRate)} Hz (Sender ${fmt(fps)} fps) – kein Wechsel zwischen 50 und 60 Hz")
            }
            // Fernseher steht noch auf der Rate eines Films: gleich auf die Live-Rate, nicht auf die des Senders.
            homeFps(home)
        } else fps
        val target = pickMode(modes, current, wanted)
            ?: return Decision.Stay("kein passender Modus für ${fmt(wanted)} fps (Fernseher bietet " +
                modes.filter { it.width == current.width && it.height == current.height }.map { fmt(it.refreshRate) }.distinct().joinToString("/") + " Hz)")
        if (target.id == current.id) return Decision.Stay("passt: ${fmt(fps)} fps auf ${fmt(current.refreshRate)} Hz")
        if (target.id in refused) {
            return Decision.Stay("Fernseher hat ${fmt(target.refreshRate)} Hz nicht angenommen – bis zum Neustart der App kein neuer Versuch")
        }
        // Der Fernseher war schon im Zielmodus und ist von selbst zurück (HDMI neu verhandelt, Gerät, Fernseher).
        val fallback = target.id == reachedModeId && lastModeId == reachedModeId
        if (fallback && fallbackRetried) {
            return Decision.Stay("Fernseher ist von selbst auf ${fmt(current.refreshRate)} Hz zurück – kein weiterer Versuch")
        }
        if (!live && contentSwitches >= MAX_PER_FILM) return Decision.Stay("für diesen Film schon umgeschaltet – kein weiterer Wechsel")
        if (fallback && fallbackSeenAt == 0L) fallbackSeenAt = now

        var at = now
        var why = ""
        fun notBefore(time: Long, reason: String) {
            if (time > at) {
                at = time
                why = reason
            }
        }
        if (live) notBefore(contentStartAt + LIVE_STAY_MS, "wartet, bis der Sender eine Weile läuft")
        notBefore(lastSwitchAt + MIN_GAP_MS, "Abstand zum letzten Wechsel")
        notBefore(quietUntil, "Fernseher war kurz getrennt – Ruhepause")
        if (hdmiDown(now)) notBefore(now + HDMI_RETRY_MS, "HDMI getrennt")
        if (fallback) notBefore(fallbackSeenAt + FALLBACK_WAIT_MS, "Fernseher ist von selbst zurückgeschaltet – ein Versuch später")
        trim(now)
        if (switches.size >= MAX_SWITCHES) notBefore(switches.first() + WINDOW_MS, "schon $MAX_SWITCHES Wechsel in ${WINDOW_MS / 60_000} min")
        if (at > now) return Decision.Later(at, why)
        return Decision.Switch(target.id, "${fmt(current.refreshRate)} → ${fmt(target.refreshRate)} Hz für ${fmt(fps)} fps" +
            if (fallback) " (zweiter Versuch nach Rückfall)" else "")
    }

    /**
     * Menüs zurück auf [wanted] (Rate des letzten Senders), etwa nach einem Film mit 24 Hz. Nicht sofort: Wer gleich den
     * nächsten Film oder die nächste Folge startet, spart zwei Wechsel. [returnedAt] = Rückkehr in die Menüs.
     */
    fun decideMenu(current: Mode, wanted: Int, now: Long, returnedAt: Long): Decision {
        if (protection.isNotEmpty()) return Decision.Stay("Schutz aktiv – Menüs bleiben bei ${fmt(current.refreshRate)} Hz")
        refused.remove(current.id)
        observe(current.id)
        if (wanted == pendingModeId && underway(now)) return underwayDecision()
        if (wanted != 0 && wanted in refused) return Decision.Stay("Modus der Menüs nicht angenommen")
        // Fernseher ist von selbst aus dem Modus gesprungen, während die App vorne war: höchstens ein weiterer Versuch.
        val fallback = wanted != 0 && wanted == reachedModeId && lastModeId == reachedModeId
        if (fallback && fallbackRetried) return Decision.Stay("Fernseher ist von selbst auf ${fmt(current.refreshRate)} Hz zurück – kein weiterer Versuch")
        if (fallback && fallbackSeenAt == 0L) fallbackSeenAt = now
        var at = now
        var why = ""
        fun notBefore(time: Long, reason: String) {
            if (time > at) {
                at = time
                why = reason
            }
        }
        // Nach einem Film (Rate unter 47 Hz): eine Weile dabei bleiben.
        if (current.refreshRate < 47f) notBefore(returnedAt + MENU_HOLD_MS, "Menüs bleiben kurz bei der Rate des Films")
        if (fallback) notBefore(fallbackSeenAt + FALLBACK_WAIT_MS, "Fernseher ist von selbst zurückgeschaltet – ein Versuch später")
        notBefore(lastSwitchAt + MIN_GAP_MS, "Abstand zum letzten Wechsel")
        notBefore(quietUntil, "Fernseher war kurz getrennt – Ruhepause")
        if (hdmiDown(now)) notBefore(now + HDMI_RETRY_MS, "HDMI getrennt")
        trim(now)
        if (switches.size >= MAX_SWITCHES) notBefore(switches.first() + WINDOW_MS, "schon $MAX_SWITCHES Wechsel in ${WINDOW_MS / 60_000} min")
        if (at > now) return Decision.Later(at, why)
        return Decision.Switch(wanted, "Menüs zurück")
    }

    private fun underway(now: Long) = pendingModeId != 0 && now - lastSwitchAt < UNDERWAY_MS

    private fun underwayDecision() = Decision.Later(lastSwitchAt + UNDERWAY_MS, "Fernseher schaltet gerade um", pendingModeId)

    /** Der Fernseher läuft jetzt in [modeId]: Ist er damit im verlangten Modus angekommen? */
    fun observe(modeId: Int) {
        if (pendingModeId != 0 && modeId == pendingModeId) noteReached(modeId)
    }

    /** Die App verlangt jetzt [modeId] (0 = Standard des Geräts); [player] = für den laufenden Sender/Film. */
    fun noteSwitch(modeId: Int, now: Long, player: Boolean) {
        trim(now)
        switches.addLast(now)
        lastSwitchAt = now
        switchCount++
        if (modeId != 0 && modeId == reachedModeId && fallbackSeenAt != 0L) {
            fallbackRetried = true
            fallbackSeenAt = 0L
        }
        lastModeId = modeId
        pendingModeId = modeId
        if (player) contentSwitches++
    }

    /**
     * Die App ist im Hintergrund: Ab jetzt bestimmt das System den Modus (Fire-TV-Startseite meist 60 Hz). Kommt die App
     * zurück, ist das kein Rückfall des Fernsehers, sondern ein gewöhnlicher Wechsel.
     */
    fun noteBackground() {
        lastModeId = 0
        pendingModeId = 0
        foreground = false
    }

    fun noteForeground() {
        foreground = true
    }

    private var foreground = true
    private var demandedModeId = 0
    /** So oft verließ der Fernseher den verlangten Modus, ohne dass die App es wollte, und wann zuletzt (Uhrzeit). */
    private var leftCount = 0
    private var leftAt = ""

    /** Modus, den das Fenster der App gerade verlangt (0 = keine Vorgabe). */
    fun noteDemanded(modeId: Int) {
        demandedModeId = modeId
    }

    /** Der Fernseher läuft jetzt in [modeId]: Hat er damit den verlangten Modus verlassen? */
    fun leftDemanded(modeId: Int): Boolean = foreground && demandedModeId != 0 && modeId != demandedModeId

    /** Verlassen um [at] zählen – außer die App ist inzwischen im Hintergrund (dann durfte das System umschalten). */
    fun noteLeft(at: String): Boolean {
        if (!foreground) return false
        leftCount++
        leftAt = at
        return true
    }

    /** Der Fernseher läuft im verlangten Modus. */
    fun noteReached(modeId: Int) {
        reachedModeId = modeId
        pendingModeId = 0
        refused.remove(modeId)
    }

    /** Der Fernseher hat [modeId] nicht eingestellt: bis zum Neustart nicht mehr verlangen. true = zum ersten Mal. */
    fun noteRefused(modeId: Int): Boolean {
        if (modeId == pendingModeId) pendingModeId = 0
        return refused.add(modeId)
    }

    /**
     * HDMI getrennt oder wieder da ([switching] = die App schaltet gerade um). Liefert den Grund, wenn deswegen jetzt der
     * Schutz greift (sonst null).
     */
    fun onHdmi(plugged: Boolean, switching: Boolean, now: Long): String? {
        if (!plugged) {
            if (hdmiLostAt == 0L) {
                hdmiLostAt = now
                hdmiSuspicious = switching || now - lastSwitchAt < SUSPECT_MS
            }
            return null
        }
        if (hdmiLostAt == 0L) return null
        val gone = now - hdmiLostAt
        val suspicious = hdmiSuspicious
        hdmiLostAt = 0L
        hdmiSuspicious = false
        // Ein kurzes Zucken gehört bei manchen Fernsehern zum Wechsel dazu; alles darüber: erst einmal Ruhe.
        if (gone >= HDMI_BLIP_MS) quietUntil = now + QUIET_MS
        // Sehr lange weg (Stunden): eher ausgeschaltet als abgestürzt – kein Schutz, nur Ruhe.
        if (suspicious && gone in TROUBLE_GONE_MS..TROUBLE_MAX_MS && protection.isEmpty()) {
            protection = "Fernseher ${gone / 1000} s nach einem Wechsel nicht erreichbar"
            return protection
        }
        return null
    }

    /** Von Hand neu versuchen (Einstellung umgestellt): Sperren und Schutz aufheben, Verlauf bleibt. */
    fun resetLocks() {
        refused.clear()
        protection = ""
        fallbackRetried = false
        fallbackSeenAt = 0L
        quietUntil = 0L
    }

    /** Kurz für den Bericht. */
    fun summary(): String = buildString {
        append("$switchCount Wechsel seit dem Start")
        append(if (leftCount == 0) ", keiner ohne die App" else ", dazu $leftCount ohne die App (zuletzt $leftAt)")
        if (refused.isNotEmpty()) append(", ${refused.size} Modus/Modi nicht angenommen")
        if (fallbackRetried) append(", Rückfall schon einmal neu versucht")
        if (protection.isNotEmpty()) append(", Schutz aktiv: $protection")
    }

    /**
     * HDMI gerade getrennt. Nur eine Weile: Ein Fernseher mit eingebautem Fire TV meldet auch eine fehlende Soundbar als
     * „getrennt“, und das „wieder da“ kann im Player fehlen, wenn er inzwischen zu ist – dann nicht für immer warten.
     */
    private fun hdmiDown(now: Long) = hdmiLostAt != 0L && now - hdmiLostAt < HDMI_DOWN_MAX_MS

    private fun trim(now: Long) {
        while (switches.isNotEmpty() && now - switches.first() >= WINDOW_MS) switches.removeFirst()
    }

    companion object {
        /** Live: so lange muss ein Sender laufen (ohne weiteren Senderwechsel), bevor umgeschaltet wird. */
        const val LIVE_STAY_MS = 8_000L
        /** Mindestabstand zwischen zwei Wechseln, damit der Fernseher HDMI in Ruhe fertig aushandeln kann. */
        const val MIN_GAP_MS = 60_000L
        /** So lange nach einem Wechsel darf der Fernseher noch unterwegs sein (üblich 1–3 s, dazu ein träger Start der App). */
        const val UNDERWAY_MS = 10_000L
        /** Höchstens so viele Wechsel ... */
        const val MAX_SWITCHES = 4
        /** ... in dieser Zeit. */
        const val WINDOW_MS = 30 * 60_000L
        /** Je Film: erster Wechsel plus eine Korrektur (gemerkte Rate stimmte nicht). */
        const val MAX_PER_FILM = 2
        /** Schaltet der Fernseher von selbst zurück: frühestens so viel später ein (einziger) neuer Versuch. */
        const val FALLBACK_WAIT_MS = 5 * 60_000L
        /** Nach einer HDMI-Unterbrechung (Fernseher aus/an, Neustart) so lange nicht umschalten. */
        const val QUIET_MS = 3 * 60_000L
        /** Kürzere HDMI-Unterbrechungen zählen nicht (gehören bei manchen Fernsehern zum Wechsel). */
        const val HDMI_BLIP_MS = 3_000L
        /** HDMI weg innerhalb dieser Zeit nach einem Wechsel: verdächtig. */
        const val SUSPECT_MS = 30_000L
        /** Verdächtige Unterbrechung so lang oder länger: Fernseher hatte Probleme → Schutz. */
        const val TROUBLE_GONE_MS = 10_000L
        /** Länger weg: ausgeschaltet, nicht abgestürzt. */
        const val TROUBLE_MAX_MS = 10 * 60_000L
        /** Solange HDMI getrennt ist: so oft neu prüfen ... */
        const val HDMI_RETRY_MS = 30_000L
        /** ... höchstens so lange nach der Trennung. */
        const val HDMI_DOWN_MAX_MS = 2 * 60_000L
        /** Menüs nach einem Film so lange in dessen Rate lassen. */
        const val MENU_HOLD_MS = 30_000L
        private const val NEVER = -365L * 24 * 3_600_000

        /** Zulässige Abweichung, damit eine Rate als „passend“ gilt (60 Hz für 59,94 Bilder: 0,1 %). */
        private const val TOLERANCE = 0.0021f

        /** [hz] zeigt [fps] gleichmäßig: jedes Bild gleich oft (ganzzahliges Vielfaches, ±0,2 %). */
        fun fits(hz: Float, fps: Float): Boolean {
            if (hz <= 0f || fps <= 0f) return false
            val ratio = hz / fps
            val k = ratio.roundToInt()
            return k >= 1 && abs(ratio - k) / k < TOLERANCE
        }

        /** 25/50 → PAL, 29,97/30/59,94/60 → NTSC, 23,976/24/48 → FILM; sonst null. Gilt für Bild- wie Bildwiederholraten. */
        fun familyOf(rate: Float): Family? {
            if (rate < 20f) return null
            return when {
                fits(rate, 25f) -> Family.PAL
                fits(rate, 30f) || fits(rate, 29.97f) -> Family.NTSC
                fits(rate, 24f) || fits(rate, 23.976f) -> Family.FILM
                else -> null
            }
        }

        fun homeFps(home: Family): Float = when (home) {
            Family.PAL -> 50f
            Family.NTSC -> 59.94f
            Family.FILM -> 50f
        }

        /**
         * Passender Modus für [frameRate], bei gleicher Auflösung (kein Umschalten zwischen 4K und 1080p).
         * 25/30 fps bevorzugt mit 50/60 Hz, Filme (23,976/24) genau. Je Ziel der nächstliegende Modus, damit 23,976 und
         * 24 Hz nicht verwechselt werden; fehlt die genaue Rate, tut es eine fast gleiche (60 statt 59,94 Hz).
         */
        fun pickMode(modes: List<Mode>, current: Mode, frameRate: Float): Mode? {
            if (frameRate <= 0f) return null
            val sameSize = modes.filter { it.width == current.width && it.height == current.height }
            val targets = if (frameRate in 24.5f..30.5f) listOf(frameRate * 2, frameRate) else listOf(frameRate, frameRate * 2)
            for (target in targets) {
                sameSize.filter { abs(it.refreshRate - target) < 0.05f }.minByOrNull { abs(it.refreshRate - target) }?.let { return it }
            }
            for (target in targets) {
                sameSize.filter { abs(it.refreshRate - target) / target < TOLERANCE }.minByOrNull { abs(it.refreshRate - target) }?.let { return it }
            }
            return null
        }

        private fun fmt(rate: Float) = "%.2f".format(java.util.Locale.GERMANY, rate).removeSuffix(",00")
    }
}
