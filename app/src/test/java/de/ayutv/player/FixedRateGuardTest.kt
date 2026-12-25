package de.ayutv.player

import de.ayutv.player.FixedRateGuard.Step
import de.ayutv.player.FrameRatePolicy.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** „Fest 50 Hz“ muss halten: Regeln aus [FixedRateGuard], durchgespielt an einem nachgebauten Fernseher. */
class FixedRateGuardTest {
    private val hz5994 = Mode(1, 3840, 2160, 59.94f)
    private val hz50 = Mode(2, 3840, 2160, 50f)
    private val hz24 = Mode(3, 3840, 2160, 24f)
    private val fullHd5994 = Mode(4, 1920, 1080, 59.94f)
    private val fullHd50 = Mode(5, 1920, 1080, 50f)

    /**
     * Android 11 und Fernseher, vereinfacht nach den Android-Quellen: Der Wunsch der App gilt, solange es seinen Modus gibt, sonst der
     * Standard. Nur ein **geänderter** Wunsch erreicht den Fernseher; springt er von selbst, bleibt er dort.
     */
    private inner class Tv(var modes: List<Mode> = listOf(hz5994, hz50, hz24, fullHd5994, fullHd50)) {
        var now = 1_000_000L
        var mode = hz5994
        var takesChanges = true
        val guard = FixedRateGuard()
        var switches = 0
        var agains = 0
        /** Zeit, in der ein Fenster der App etwas anderes als 50 Hz verlangte. */
        var wrongDemandMs = 0L
        var offMs = 0L
        private var wanted = hz5994.id
        private var demand = 0
        private var arrival = 0L
        private var checkAt = 0L
        private var releaseAt = 0L
        private var target: Mode? = null
        private var seen: Mode? = null
        private var front = false

        private fun demand(id: Int) {
            demand = id
            apply()
        }

        private fun apply() {
            val next = if (front && modes.any { it.id == demand }) demand else hz5994.id.takeIf { id -> modes.any { it.id == id } } ?: modes.first().id
            if (next == wanted) return
            wanted = next
            if (takesChanges) arrival = now + 1_500
        }

        fun open() {
            front = true
            apply()
            keep()
        }

        fun leave() {
            front = false
            guard.noteHidden(now)
            checkAt = 0L
            apply()
        }

        /** Von selbst zurückgesprungen (HDMI neu verhandelt): Der Wunsch der App hat sich nicht geändert. */
        fun jump(to: Mode = hz5994) {
            mode = to
            arrival = 0L
        }

        /** HDMI neu verbunden, dieselben Modi mit neuen Nummern: Den alten Wunsch gibt es nicht mehr. */
        fun renumber() {
            modes = modes.map { it.copy(id = it.id + 10) }
            mode = modes.first()
            wanted = mode.id
            seen = null
        }

        private fun keep() {
            if (releaseAt != 0L) return
            checkAt = 0L
            val plan = guard.plan(mode, modes, 50f, front, now)
            demand(plan.demand.id)
            if (plan.fresh) switches++
            checkAt = when (val step = plan.step) {
                is Step.Underway -> step.atMs
                is Step.Wait -> step.atMs
                Step.Again -> {
                    agains++
                    guard.noteAgain(now)
                    target = plan.demand
                    demand(mode.id)
                    releaseAt = now + 300
                    0L
                }
                else -> now + 30_000
            }
        }

        fun run(ms: Long, each: (Tv) -> Unit = {}) {
            val end = now + ms
            while (now < end) {
                now += 100
                each(this)
                if (arrival != 0L && now >= arrival) {
                    arrival = 0L
                    mode = modes.first { it.id == wanted }
                }
                if (releaseAt != 0L && now >= releaseAt) {
                    releaseAt = 0L
                    demand(target!!.id)
                    keep()
                }
                if (seen != mode) {
                    seen = mode
                    if (front) keep()
                }
                if (front && checkAt != 0L && now >= checkAt) keep()
                val rate = modes.firstOrNull { it.id == demand }?.refreshRate ?: 0f
                if (front && !FrameRatePolicy.fits(rate, 50f)) wrongDemandMs += 100
                if (front && !FrameRatePolicy.fits(mode.refreshRate, 50f)) offMs += 100
            }
        }
    }

    private fun Tv.on50() = FrameRatePolicy.fits(mode.refreshRate, 50f)

    /** Startseite des Geräts: Der Fernseher schaltet sofort um, die App erfährt erst 700 ms später, dass sie nicht mehr vorn ist. */
    @Test
    fun leavingTheAppIsNotCounted() {
        val tv = Tv()
        tv.open()
        tv.run(90_000)
        repeat(2) {
            tv.jump()
            tv.run(700)
            tv.leave()
            tv.run(20_000)
            tv.open()
            tv.run(60_000)
            assertTrue(tv.on50())
        }
        assertEquals("feste Rate nie verlassen", tv.guard.summary(tv.now))
        // Wirklich verlassen zählt weiter.
        tv.jump()
        tv.run(60_000)
        assertTrue(tv.guard.summary(tv.now), tv.guard.summary(tv.now).startsWith("feste Rate 1× verlassen"))
    }

    @Test
    fun openingTheAppSwitchesOnce() {
        val tv = Tv()
        tv.open()
        tv.run(3_000)
        assertTrue(tv.on50())
        tv.run(4 * 3_600_000L)
        assertEquals(1, tv.switches)
        assertEquals(0, tv.agains)
        assertEquals("kein Fenster verlangt je etwas anderes", 0L, tv.wrongDemandMs)
        assertEquals("feste Rate nie verlassen", tv.guard.summary(tv.now))
    }

    /**
     * Kurzbericht 24.12., 02:35: Der Fernseher sprang zweimal auf 59,94 Hz und blieb beim zweiten Mal dort („kein weiterer Versuch“).
     * Die App verlangte dabei selbst 59,94 Hz.
     */
    @Test
    fun jumpIsCorrectedWithinSeconds() {
        val tv = Tv()
        tv.open()
        tv.run(20_000)
        tv.offMs = 0
        tv.jump()
        tv.run(400)
        tv.jump(hz50) // Beim ersten Mal kam er von allein zurück.
        tv.run(40_000)
        assertEquals("von allein zurück: nicht eingreifen", 0, tv.agains)
        tv.offMs = 0
        tv.jump()
        tv.run(10_000)
        assertTrue(tv.on50())
        assertEquals(1, tv.agains)
        assertTrue("${tv.offMs} ms daneben", tv.offMs <= 5_500)
        assertTrue("nur beim Anstoß kurz etwas anderes: ${tv.wrongDemandMs} ms", tv.wrongDemandMs <= 400)
        assertTrue(tv.guard.summary(tv.now), tv.guard.summary(tv.now).startsWith("feste Rate 2× verlassen"))
    }

    /** Vier Rücksprünge in einer Viertelstunde, dazwischen hielt er minutenlang (Kurzbericht 24.12., 01:56): jeder kostet nur Sekunden. */
    @Test
    fun everyLateJumpIsCorrectedWithinSeconds() {
        val tv = Tv()
        tv.open()
        tv.run(90_000)
        repeat(4) {
            tv.offMs = 0
            tv.jump()
            tv.run(200_000)
            assertTrue("Rücksprung ${it + 1}: ${tv.offMs} ms", tv.offMs <= 5_500)
        }
        assertEquals(4, tv.agains)
    }

    /** Springt er jedes Mal gleich wieder: größere Abstände (HDMI nicht im Sekundentakt), aber nie aufgeben. */
    @Test
    fun bouncingTvIsNeverGivenUp() {
        val tv = Tv()
        tv.open()
        tv.run(5_000)
        var since = 0L
        tv.run(3 * 3_600_000L) {
            if (!it.on50()) since = it.now else if (it.now - since >= 5_000) it.jump()
        }
        assertTrue("schonend: ${tv.agains} in 3 h", tv.agains in 15..25)
        assertTrue("verlangt weiter nur 50 Hz", tv.wrongDemandMs <= tv.agains * 400L)
        // Jetzt hält er wieder: nach spätestens zehn Minuten richtig, und dann bleibt es dabei.
        tv.run(FixedRateGuard.WAITS.last() + 10_000)
        assertTrue(tv.on50())
        val before = tv.agains
        tv.run(3_600_000L)
        assertEquals(before, tv.agains)
    }

    /** Hält er immer gut eine Minute und springt dann: anfangs jedes Mal sofort, nach zehn in einer halben Stunde seltener. */
    @Test
    fun frequentJumpsAreLimited() {
        val tv = Tv()
        tv.open()
        var since = 0L
        tv.run(2 * 3_600_000L) {
            if (!it.on50()) since = it.now else if (it.now - since >= 70_000) it.jump()
        }
        assertTrue("${tv.agains} in 2 h", tv.agains in 30..60)
        assertTrue("meist trotzdem 50 Hz oder kurz davor: ${tv.offMs}", tv.offMs < 80 * 60_000L)
    }

    /**
     * Zurück aus der Fire-TV-Startseite: Das Fenster verlangt noch 50 Hz, Android stellt schon um. Bis 0.74.3 las die App die 59,94 Hz,
     * verlangte sie selbst und brach die Umstellung damit für eine Minute ab.
     */
    @Test
    fun returningToTheAppDoesNotFightTheSystem() {
        val tv = Tv()
        tv.open()
        tv.run(20_000)
        tv.leave()
        tv.run(10_000)
        assertFalse("Startseite: das System bestimmt", tv.on50())
        tv.offMs = 0
        tv.wrongDemandMs = 0
        tv.open()
        tv.run(30_000)
        assertTrue(tv.on50())
        assertTrue("${tv.offMs} ms", tv.offMs <= 1_600)
        assertEquals(0L, tv.wrongDemandMs)
        assertEquals(0, tv.agains)
        assertEquals("kein Rücksprung des Fernsehers", "feste Rate nie verlassen", tv.guard.summary(tv.now))
    }

    /** Nach „HDMI wieder da“ haben dieselben Modi andere Nummern: Den alten Wunsch beachtet Android nicht, es gälte der Standard. */
    @Test
    fun newModeNumbersAreDemandedRightAway() {
        val tv = Tv()
        tv.open()
        tv.run(90_000)
        tv.offMs = 0
        tv.renumber()
        tv.run(5_000)
        assertTrue(tv.on50())
        assertTrue("${tv.offMs} ms", tv.offMs <= 2_000)
        assertEquals("neu verlangt, kein zweiter Anstoß nötig", 0, tv.agains)
    }

    /** Der Fire TV schaltet nie um (Einstellung aus): weiter versuchen, aber selten und ohne die Wiedergabe jedes Mal anzuhalten. */
    @Test
    fun tvThatNeverSwitches() {
        val tv = Tv()
        tv.takesChanges = false
        tv.open()
        tv.run(3_600_000L)
        assertFalse(tv.on50())
        assertTrue("${tv.agains}", tv.agains in 5..12)
        assertTrue(tv.guard.quiet)
        assertFalse(tv.guard.reachedOnce)
        assertTrue(tv.guard.summary(tv.now), tv.guard.summary(tv.now).contains("noch nicht angenommen"))
        // Jemand schaltet die Einstellung ein: spätestens beim nächsten Versuch klappt es.
        tv.takesChanges = true
        tv.run(FixedRateGuard.WAITS.last() + 5_000)
        assertTrue(tv.on50())
        assertFalse(tv.guard.quiet)
    }

    /** HDMI getrennt: nichts anstoßen, bis der Fernseher wieder da ist und sich gefangen hat. */
    @Test
    fun waitsWhileHdmiIsGone() {
        val tv = Tv()
        tv.open()
        tv.run(90_000)
        tv.guard.noteHdmi(plugged = false, now = tv.now)
        tv.jump()
        tv.run(20_000)
        assertEquals(0, tv.agains)
        tv.guard.noteHdmi(plugged = true, now = tv.now)
        tv.run(29_000)
        assertEquals("länger weg: 30 s warten", 0, tv.agains)
        tv.run(15_000)
        assertEquals(1, tv.agains)
        assertTrue(tv.on50())
    }

    /** Meldet ein Gerät „getrennt“ und nie „wieder da“ (Fernseher mit eingebautem Fire TV, Soundbar fehlt): nicht für immer warten. */
    @Test
    fun missingReconnectDoesNotBlockForever() {
        val tv = Tv()
        tv.open()
        tv.run(90_000)
        tv.guard.noteHdmi(plugged = false, now = tv.now)
        tv.run(10 * 60_000L)
        tv.jump()
        tv.run(10_000)
        assertTrue(tv.on50())
    }

    @Test
    fun keepsTheResolution() {
        val guard = FixedRateGuard()
        val modes = listOf(hz5994, hz50, fullHd5994, fullHd50)
        assertEquals(fullHd50, guard.plan(fullHd5994, modes, 50f, front = true, now = 1_000).demand)
        assertEquals(hz50, guard.plan(hz5994, modes, 50f, front = true, now = 2_000).demand)
        // Kein 50 Hz in dieser Auflösung: beim laufenden Modus bleiben.
        val none = guard.plan(hz5994, listOf(hz5994, fullHd50), 50f, front = true, now = 3_000)
        assertEquals(hz5994, none.demand)
        assertEquals(Step.Impossible, none.step)
    }

    /** Ein Fenster, das noch nicht zu sehen ist (Player öffnet), verlangt trotzdem schon 50 Hz. */
    @Test
    fun hiddenWindowAlreadyDemandsTheRate() {
        val plan = FixedRateGuard().plan(hz5994, listOf(hz5994, hz50), 50f, front = false, now = 1_000)
        assertEquals(hz50, plan.demand)
        assertEquals(Step.Hidden, plan.step)
        assertFalse(plan.fresh)
    }
}
