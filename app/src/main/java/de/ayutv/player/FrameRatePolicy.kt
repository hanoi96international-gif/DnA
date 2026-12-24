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
 *   [WINDOW_MS] (Menüs mitgezählt), mit Rücksprüngen des Fernsehers höchstens [MAX_WITH_FALLBACKS].
 * - **Der Fernseher hat das letzte Wort**: Nimmt er einen Modus nicht an, wird er bis zum Neustart der App nicht mehr
 *   verlangt. Springt er von selbst zurück, bleibt der gewünschte Modus verlangt, und die App stellt ihn nach wenigen
 *   Sekunden erneut ein. Springt er gleich darauf wieder (innerhalb von [FALLBACK_HELD_MS]), wartet sie immer länger
 *   ([FALLBACK_WAITS]) und hört schließlich auf. Hielt er den Modus eine Weile, ist der nächste Rücksprung ein neuer.
 * - **Schutz**: Ist der Fernseher kurz nach einem Wechsel länger als [TROUBLE_GONE_MS] weg (HDMI getrennt – Absturz,
 *   Neustart), schaltet die App bis zum nächsten Start gar nicht mehr um. Nach jeder HDMI-Unterbrechung ist [QUIET_MS] Ruhe.
 *
 * Für „Fest 50 Hz“ gelten eigene Regeln ([FixedRateGuard]); von hier kommen dann nur der Verlauf und der Schutz.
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
    /** Davon: erneut eingestellt, weil der Fernseher von selbst zurückgesprungen war. */
    private val corrections = ArrayDeque<Long>()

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
    /** Von selbst zurückgesprungen (Zeitpunkt, 0 = steht richtig) und wie viele Versuche es deswegen schon gab. */
    private var fallbackSeenAt = 0L
    private var fallbackTries = 0
    private val refused = HashSet<Int>()
    private var quietUntil = 0L
    private var hdmiLostAt = 0L
    private var hdmiSuspicious = false
    /** So oft war der Fernseher kurz nach einem Wechsel lange weg. */
    private var troubles = 0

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
        val retryAt = if (fallback) fallbackRetryAt(now) ?: return bouncing(current) else now
        if (!live && !fallback && contentSwitches >= MAX_PER_FILM) return Decision.Stay("für diesen Film schon umgeschaltet – kein weiterer Wechsel")

        var at = now
        var why = ""
        fun notBefore(time: Long, reason: String) {
            if (time > at) {
                at = time
                why = reason
            }
        }
        if (live) notBefore(contentStartAt + LIVE_STAY_MS, "wartet, bis der Sender eine Weile läuft")
        notBefore(lastSwitchAt + gapMs(fallback), "Abstand zum letzten Wechsel")
        notBefore(quietUntil, "Fernseher war kurz getrennt – Ruhepause")
        if (hdmiDown(now)) notBefore(now + HDMI_RETRY_MS, "HDMI getrennt")
        if (fallback) notBefore(retryAt, fallbackNote(current))
        fullUntil(fallback, now)?.let { notBefore(it, "schon ${switches.size} Wechsel in ${WINDOW_MS / 60_000} min") }
        if (at > now) return Decision.Later(at, why, if (fallback) target.id else 0)
        return Decision.Switch(target.id, "${fmt(current.refreshRate)} → ${fmt(target.refreshRate)} Hz für ${fmt(fps)} fps" +
            if (fallback) " (Fernseher war zurückgesprungen, Versuch ${fallbackTries + 1})" else "")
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
        // Fernseher ist von selbst aus dem Modus gesprungen, während die App vorne war.
        val fallback = wanted != 0 && wanted == reachedModeId && lastModeId == reachedModeId
        val retryAt = if (fallback) fallbackRetryAt(now) ?: return bouncing(current) else now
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
        if (fallback) notBefore(retryAt, fallbackNote(current))
        notBefore(lastSwitchAt + gapMs(fallback), "Abstand zum letzten Wechsel")
        notBefore(quietUntil, "Fernseher war kurz getrennt – Ruhepause")
        if (hdmiDown(now)) notBefore(now + HDMI_RETRY_MS, "HDMI getrennt")
        fullUntil(fallback, now)?.let { notBefore(it, "schon ${switches.size} Wechsel in ${WINDOW_MS / 60_000} min") }
        if (at > now) return Decision.Later(at, why, if (fallback) wanted else 0)
        return Decision.Switch(wanted, "Menüs zurück")
    }

    /** Zurückgesprungen: Wann ist der nächste Versuch fällig? null = der Fernseher springt jedes Mal wieder, keiner mehr. */
    private fun fallbackRetryAt(now: Long): Long? {
        if (fallbackSeenAt == 0L) {
            fallbackSeenAt = now
            // Hielt er den Modus eine Weile, war nicht das Umstellen der Auslöser: Die Zählung fängt von vorn an.
            if (now - lastSwitchAt >= FALLBACK_HELD_MS) {
                fallbackTries = 0
                bounces = false
            }
        }
        return FALLBACK_WAITS.getOrNull(fallbackTries)?.let { fallbackSeenAt + it }
    }

    private fun fallbackNote(current: Mode) = "Fernseher ist auf ${fmt(current.refreshRate)} Hz zurückgesprungen – die App stellt gleich wieder um"

    private fun bouncing(current: Mode): Decision.Stay {
        bounces = true
        return Decision.Stay("Fernseher springt immer wieder auf ${fmt(current.refreshRate)} Hz zurück – kein weiterer Versuch")
    }

    private var correctionCount = 0

    /** Alle Versuche verbraucht: Der Fernseher springt jedes Mal zurück (für den Hinweis, wie es ohne die App geht). */
    var bounces = false
        private set

    /** Der Fernseher springt oft zurück, auch wenn er sich wieder umstellen lässt (für denselben Hinweis). */
    fun restless(now: Long): Boolean {
        trim(now)
        return corrections.size >= RESTLESS
    }

    /** Zu viele Wechsel in kurzer Zeit: Wann ist der nächste erlaubt? null = jetzt. */
    private fun fullUntil(fallback: Boolean, now: Long): Long? {
        trim(now)
        return when {
            switches.size >= MAX_WITH_FALLBACKS -> switches.first() + WINDOW_MS
            !fallback && switches.size - corrections.size >= MAX_SWITCHES -> switches.first { it !in corrections } + WINDOW_MS
            else -> null
        }
    }

    private fun gapMs(fallback: Boolean) = if (fallback && fallbackTries == 0) FIRST_RETRY_GAP_MS else MIN_GAP_MS

    private fun underway(now: Long) = pendingModeId != 0 && now - lastSwitchAt < UNDERWAY_MS

    private fun underwayDecision() = Decision.Later(lastSwitchAt + UNDERWAY_MS, "Fernseher schaltet gerade um", pendingModeId)

    /** Der Fernseher läuft jetzt in [modeId]: Ist er damit im verlangten Modus angekommen? */
    fun observe(modeId: Int) {
        if (pendingModeId != 0 && modeId == pendingModeId) noteReached(modeId)
        // Steht (wieder) richtig, auch ohne Zutun der App: kein Rückfall mehr.
        if (modeId == reachedModeId) fallbackSeenAt = 0L
    }

    /** Die App verlangt jetzt [modeId] (0 = Standard des Geräts); [player] = für den laufenden Sender/Film. */
    fun noteSwitch(modeId: Int, now: Long, player: Boolean) {
        trim(now)
        switches.addLast(now)
        lastSwitchAt = now
        switchCount++
        val retry = modeId != 0 && modeId == reachedModeId && fallbackSeenAt != 0L
        if (retry) {
            fallbackTries++
            fallbackSeenAt = 0L
            corrections.addLast(now)
            correctionCount++
        }
        lastModeId = modeId
        pendingModeId = modeId
        if (player && !retry) contentSwitches++
    }

    /**
     * Die App ist im Hintergrund: Ab jetzt bestimmt das System den Modus (Fire-TV-Startseite meist 60 Hz). Kommt die App
     * zurück, ist das kein Rückfall des Fernsehers, sondern ein gewöhnlicher Wechsel.
     */
    fun noteBackground() {
        lastModeId = 0
        pendingModeId = 0
        fallbackSeenAt = 0L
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

    /** Die App ist vorn und der Fernseher läuft nicht in dem Modus, den ihr Fenster verlangt. */
    fun isOff(modeId: Int): Boolean = leftDemanded(modeId) && !(pendingModeId != 0 && demandedModeId == pendingModeId)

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

    /**
     * Welchen Modus ein neues Fenster der App verlangt, solange nichts anderes entschieden ist: den, auf den die App zuletzt
     * umgestellt hat – auch wenn der Fernseher gerade noch unterwegs oder zurückgesprungen ist –, sonst den laufenden [current].
     */
    fun modeToHold(current: Int, now: Long): Int = when {
        lastModeId == 0 || lastModeId in refused || bounces || protection.isNotEmpty() -> current
        underway(now) || lastModeId == reachedModeId -> lastModeId
        else -> current
    }

    /** Der Fernseher läuft im verlangten Modus. */
    fun noteReached(modeId: Int) {
        reachedModeId = modeId
        pendingModeId = 0
        missed = 0
        refused.remove(modeId)
    }

    /**
     * Der Fernseher hat [modeId] nicht eingestellt: bis zum Neustart nicht mehr verlangen. true = ab jetzt gesperrt. Lief er
     * darin schon einmal, kann er ihn: Dann wird erst nach [MISSES] vergeblichen Versuchen hintereinander gesperrt.
     */
    fun noteRefused(modeId: Int): Boolean {
        if (modeId == pendingModeId) pendingModeId = 0
        if (modeId != 0 && modeId == reachedModeId && ++missed < MISSES) return false
        return refused.add(modeId)
    }

    private var missed = 0

    /**
     * HDMI getrennt oder wieder da ([switching] = die App schaltet gerade um). Liefert den Grund, wenn deswegen jetzt der
     * Schutz greift (sonst null) – beim [strikes]. Mal: Bei „Fest 50 Hz“ nicht schon beim ersten, denn dann liefe der Fernseher
     * danach dauerhaft mit der falschen Rate, vielleicht nur, weil jemand ihn kurz nach dem Umstellen aus- und eingeschaltet hat.
     */
    fun onHdmi(plugged: Boolean, switching: Boolean, now: Long, strikes: Int = 1): String? {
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
        if (suspicious && gone in TROUBLE_GONE_MS..TROUBLE_MAX_MS && protection.isEmpty() && ++troubles >= strikes) {
            protection = "Fernseher ${gone / 1000} s nach einem Wechsel nicht erreichbar"
            return protection
        }
        return null
    }

    /** Von Hand neu versuchen (Einstellung umgestellt): Sperren und Schutz aufheben, Verlauf bleibt. */
    fun resetLocks() {
        refused.clear()
        protection = ""
        troubles = 0
        fallbackTries = 0
        fallbackSeenAt = 0L
        bounces = false
        quietUntil = 0L
    }

    /** Kurz für den Bericht. */
    fun summary(): String = buildString {
        append("$switchCount Wechsel seit dem Start")
        append(if (leftCount == 0) ", keiner ohne die App" else ", dazu $leftCount ohne die App (zuletzt $leftAt)")
        if (refused.isNotEmpty()) append(", ${refused.size} Modus/Modi nicht angenommen")
        if (correctionCount > 0) append(", nach Rücksprung $correctionCount× neu eingestellt")
        if (bounces) append(" – springt immer wieder zurück")
        if (protection.isNotEmpty()) append(", Schutz aktiv: $protection")
    }

    /**
     * HDMI gerade getrennt. Nur eine Weile: Ein Fernseher mit eingebautem Fire TV meldet auch eine fehlende Soundbar als
     * „getrennt“, und das „wieder da“ kann im Player fehlen, wenn er inzwischen zu ist – dann nicht für immer warten.
     */
    private fun hdmiDown(now: Long) = hdmiLostAt != 0L && now - hdmiLostAt < HDMI_DOWN_MAX_MS

    private fun trim(now: Long) {
        while (switches.isNotEmpty() && now - switches.first() >= WINDOW_MS) switches.removeFirst()
        while (corrections.isNotEmpty() && now - corrections.first() >= WINDOW_MS) corrections.removeFirst()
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
        /**
         * Springt der Fernseher von selbst zurück: so lange danach stellt die App wieder um (1., 2., … Versuch). Bis 0.74.3 gab
         * es einen einzigen Versuch nach 5 Minuten, und bis dahin verlangte die App selbst die falsche Rate (Foto 24.12.:
         * Bundesliga mit 59,94 Hz trotz „Fest 50 Hz“). Die paar Sekunden vorweg: Oft kommt der Fernseher allein zurück.
         */
        val FALLBACK_WAITS = listOf(5_000L, 30_000L, 3 * 60_000L, 15 * 60_000L)
        /**
         * Hielt der Fernseher den Modus nach dem Umstellen so lange, zählen frühere Rücksprünge nicht mehr. Kurzbericht 24.12.,
         * 01:56: vier Rücksprünge in einer Viertelstunde, dazwischen lief er minutenlang richtig.
         */
        const val FALLBACK_HELD_MS = 60_000L
        /** Mit dem Zurückstellen nach Rücksprüngen höchstens so viele Wechsel in [WINDOW_MS]. */
        const val MAX_WITH_FALLBACKS = 10
        /** So oft hintereinander darf ein Modus ausbleiben, in dem der Fernseher schon lief. */
        const val MISSES = 3
        /** Ab so vielen Rücksprüngen in [WINDOW_MS] lohnt der Hinweis, die Rate am Fire TV selbst einzustellen. */
        const val RESTLESS = 3
        /** Erster Versuch nach einem Rücksprung: so viel Abstand zum letzten Wechsel (HDMI muss fertig sein). */
        const val FIRST_RETRY_GAP_MS = 20_000L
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
