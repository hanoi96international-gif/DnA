package de.ayutv.player

/**
 * „Fest 50 Hz“: wann die App den Fernseher von neuem auf die feste Rate stellt. Eigene Regeln neben [FrameRatePolicy], denn
 * hier gilt: Die App verlangt **immer** die feste Rate, nie die, in der der Fernseher gerade läuft.
 *
 * Bis 0.74.3 (Kurzbericht 24.12.) hielt sie nach einem Rücksprung selbst an 59,94 Hz fest: beim Warten auf den nächsten Versuch,
 * nach dem letzten Versuch für den ganzen Abend, und bei der Rückkehr in die App auch dann, wenn Android schon von allein
 * zurückstellte. So bleibt der Wunsch bestehen, und Android stellt den Fernseher meist selbst zurück. Tut es das nicht, verlangt
 * die App den Modus von neuem ([Step.Again]): beim ersten Mal nach [WAITS]`[0]`, springt er gleich wieder, in größeren Abständen
 * – aber sie gibt nie auf. Dass der Fernseher nicht im Sekundentakt HDMI neu aushandelt, dafür sorgen die Abstände:
 * Ein Fernseher ist an zu häufigem Umschalten schon mehrfach abgestürzt (Rückmeldung 17.12.).
 *
 * Ohne Android-Klassen, damit sich die Regeln prüfen lassen ([FixedRateGuardTest]); Zeiten in ms (elapsedRealtime).
 */
class FixedRateGuard {
    sealed interface Step {
        /** Der Fernseher läuft mit der festen Rate. */
        data object Fine : Step

        /** Verlangt, der Fernseher ist noch unterwegs: um [atMs] nachsehen. */
        data class Underway(val atMs: Long) : Step

        /** Falsche Rate: um [atMs] von neuem verlangen, wenn er bis dahin nicht von allein zurück ist. */
        data class Wait(val atMs: Long) : Step

        /** Jetzt von neuem verlangen. */
        data object Again : Step

        /** Der Fernseher bietet die Rate in der jetzigen Auflösung nicht an. */
        data object Impossible : Step

        /** Kein Fenster der App ist vorn: nur den Wunsch hinterlegen. */
        data object Hidden : Step
    }

    /**
     * Was die Fenster der App verlangen ([demand], immer die feste Rate, sofern der Fernseher sie kann) und was sonst zu tun ist.
     * [fresh] = die App verlangt diesen Modus gerade zum ersten Mal.
     */
    data class Plan(val demand: FrameRatePolicy.Mode, val step: Step, val fresh: Boolean = false)

    /** Modus, den die App verlangt (0 = noch keinen, oder sie war im Hintergrund). */
    var demandedModeId = 0
        private set

    /**
     * Der Fernseher läuft in [current] und bietet [modes] an, die App soll mit [fps] laufen. [front] = eines ihrer Fenster ist
     * vorn. Bei [Step.Again] danach [noteAgain] aufrufen.
     */
    fun plan(current: FrameRatePolicy.Mode, modes: List<FrameRatePolicy.Mode>, fps: Float, front: Boolean, now: Long): Plan {
        if (FrameRatePolicy.fits(current.refreshRate, fps)) {
            demandedModeId = current.id
            return Plan(current, if (front) check(onTarget = true, now = now) else Step.Hidden)
        }
        val target = FrameRatePolicy.pickMode(modes, current, fps) ?: return Plan(current, Step.Impossible)
        if (!front) return Plan(target, Step.Hidden)
        val fresh = demandedModeId != target.id
        if (fresh) {
            check(onTarget = false, now = now)
            demandedModeId = target.id
            demandedAt = now
        }
        return Plan(target, check(onTarget = false, now = now), fresh)
    }

    private var demandedAt = 0L
    private var offSince = 0L
    private var heldSince = 0L
    /** Beginn des laufenden Rücksprungs, für den Bericht (die erste Umstellung nach dem Öffnen zählt nicht). */
    private var leftSince = 0L
    private var hdmiLostAt = 0L
    private var hdmiBackAt = 0L
    private var hdmiSettleMs = 0L
    private val recent = ArrayDeque<Long>()

    /** So oft hintereinander neu verlangt, ohne dass der Fernseher die Rate danach [HELD_MS] lang hielt. */
    var tries = 0
        private set

    /** So oft hintereinander verlangt, ohne dass der Fernseher überhaupt umschaltete. */
    var misses = 0
        private set

    /** Der Fernseher lief schon einmal mit der festen Rate. */
    var reachedOnce = false
        private set

    private var lefts = 0
    private var agains = 0
    private var offTotalMs = 0L
    private var offLongestMs = 0L

    /** Der Fernseher nimmt die Rate gerade nicht an: weiter versuchen, aber die Wiedergabe dafür nicht mehr anhalten. */
    val quiet: Boolean get() = misses >= QUIET_MISSES

    /** Der Fernseher läuft jetzt mit der festen Rate ([onTarget]) oder nicht: Was ist zu tun? */
    private fun check(onTarget: Boolean, now: Long): Step {
        if (onTarget) {
            closeLeft(now)
            offSince = 0L
            misses = 0
            reachedOnce = true
            if (heldSince == 0L) heldSince = now
            return Step.Fine
        }
        if (offSince == 0L) {
            offSince = now
            if (heldSince != 0L) {
                lefts++
                leftSince = now
                // Hielt er die Rate eine Weile, war nicht das Umstellen der Auslöser: Die Zählung fängt von vorn an.
                if (now - heldSince >= HELD_MS) tries = 0
            }
            heldSince = 0L
        }
        // Getrennt: Umstellen ginge ins Leere. Nur eine Weile – manche Geräte melden auch eine fehlende Soundbar als „getrennt“.
        if (hdmiLostAt != 0L && now - hdmiLostAt < HDMI_DOWN_MAX_MS) return Step.Wait(minOf(now + HDMI_CHECK_MS, hdmiLostAt + HDMI_DOWN_MAX_MS))
        if (demandedAt != 0L && now < demandedAt + UNDERWAY_MS) return Step.Underway(demandedAt + UNDERWAY_MS)
        var at = maxOf(offSince, demandedAt) + WAITS[tries.coerceAtMost(WAITS.lastIndex)]
        if (hdmiBackAt != 0L) at = maxOf(at, hdmiBackAt + hdmiSettleMs)
        while (recent.isNotEmpty() && now - recent.first() >= WINDOW_MS) recent.removeFirst()
        if (recent.size >= MANY) at = maxOf(at, recent.last() + CROWDED_GAP_MS)
        return if (at > now) Step.Wait(at) else Step.Again
    }

    /** Von neuem verlangt, weil der Fernseher von selbst nicht zurückkam. */
    fun noteAgain(now: Long) {
        demandedAt = now
        tries++
        misses++
        agains++
        recent.addLast(now)
    }

    /** App nicht mehr vorn: Das System darf umschalten, die Zeit zählt nicht. */
    fun noteHidden(now: Long) {
        // Android meldet das erst 700 ms, nachdem die Startseite vorn ist – da hat der Fernseher schon umgeschaltet. Das ist kein
        // Verlassen der festen Rate; im Kurzbericht vom 25.12. standen so zwei, die keine waren.
        if (leftSince != 0L && now - leftSince <= LEAVING_MS) {
            lefts--
            leftSince = 0L
        }
        closeLeft(now)
        offSince = 0L
        heldSince = 0L
        demandedAt = 0L
        demandedModeId = 0
        tries = 0
    }

    /** HDMI getrennt oder wieder da: Der Fernseher handelt neu aus, danach kurz warten. */
    fun noteHdmi(plugged: Boolean, now: Long) {
        if (!plugged) {
            if (hdmiLostAt == 0L) hdmiLostAt = now
            return
        }
        if (hdmiLostAt == 0L) return
        val gone = now - hdmiLostAt
        hdmiLostAt = 0L
        hdmiBackAt = now
        // Länger weg: Fernseher oder Receiver starten womöglich gerade erst. Der Wunsch steht trotzdem schon.
        hdmiSettleMs = if (gone >= HDMI_LONG_MS) HDMI_LONG_SETTLE_MS else HDMI_SETTLE_MS
        // War das Zucken keine Folge der letzten Umstellung, fängt die Zählung von vorn an.
        if (demandedAt == 0L || now - demandedAt >= HELD_MS) tries = 0
    }

    /** Von Hand neu eingeschaltet. */
    fun reset() {
        tries = 0
        misses = 0
        offSince = 0L
        demandedAt = 0L
        demandedModeId = 0
        recent.clear()
    }

    private fun closeLeft(now: Long) {
        if (leftSince == 0L) return
        val ms = now - leftSince
        offTotalMs += ms
        if (ms > offLongestMs) offLongestMs = ms
        leftSince = 0L
    }

    /** Kurz für den Bericht: wie oft und wie lange der Fernseher nicht mit der festen Rate lief. */
    fun summary(now: Long): String {
        val running = if (leftSince != 0L) now - leftSince else 0L
        return when {
            lefts == 0 && !reachedOnce && misses > 0 -> "Fernseher hat die feste Rate noch nicht angenommen ($misses Versuche)"
            lefts == 0 -> "feste Rate nie verlassen"
            else -> "feste Rate $lefts× verlassen (zusammen ${seconds(offTotalMs + running)}, längstens " +
                "${seconds(maxOf(offLongestMs, running))}), $agains× neu verlangt" + if (running > 0) ", gerade falsch" else ""
        }
    }

    private fun seconds(ms: Long) = if (ms < 120_000) "${(ms + 500) / 1000} s" else "${(ms + 30_000) / 60_000} min"

    companion object {
        /**
         * So lange nach dem Rücksprung (oder dem letzten Versuch) verlangt die App die Rate von neuem. Das erste Mal schnell; springt
         * er gleich wieder, immer später. Der letzte Wert gilt für alle weiteren Versuche: aufgegeben wird nie.
         */
        val WAITS = listOf(3_000L, 15_000L, 60_000L, 3 * 60_000L, 10 * 60_000L)
        /** So lange nach dem Verlangen darf der Fernseher noch unterwegs sein (üblich 1–3 s). */
        const val UNDERWAY_MS = 6_000L
        /** Hielt er die Rate so lange, zählen frühere Rücksprünge nicht mehr. */
        const val HELD_MS = 60_000L
        /** Ab so vielen erneuten Umstellungen in [WINDOW_MS] nur noch alle [CROWDED_GAP_MS] eine. */
        const val MANY = 10
        const val WINDOW_MS = 30 * 60_000L
        const val CROWDED_GAP_MS = 3 * 60_000L
        /** Ab so vielen Umstellungen ohne jede Wirkung hält die App die Wiedergabe dafür nicht mehr an. */
        const val QUIET_MISSES = 2
        /** So kurz vor [noteHidden] verlassen: Da war die App schon nicht mehr vorn. */
        const val LEAVING_MS = 1_500L
        /** Solange HDMI getrennt ist: so oft nachsehen, höchstens so lange nach der Trennung. */
        const val HDMI_CHECK_MS = 10_000L
        const val HDMI_DOWN_MAX_MS = 2 * 60_000L
        /** Nach „HDMI wieder da“ so lange nichts Neues verlangen; war es länger weg, mehr. */
        const val HDMI_SETTLE_MS = 5_000L
        const val HDMI_LONG_MS = 10_000L
        const val HDMI_LONG_SETTLE_MS = 30_000L
    }
}
