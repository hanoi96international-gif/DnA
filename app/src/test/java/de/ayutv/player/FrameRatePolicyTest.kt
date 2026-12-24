package de.ayutv.player

import de.ayutv.player.FrameRatePolicy.Companion.LIVE_STAY_MS
import de.ayutv.player.FrameRatePolicy.Companion.MIN_GAP_MS
import de.ayutv.player.FrameRatePolicy.Companion.pickMode
import de.ayutv.player.FrameRatePolicy.Decision
import de.ayutv.player.FrameRatePolicy.Family
import de.ayutv.player.FrameRatePolicy.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Schonende Anpassung der Bildwiederholrate: typische Modi eines 4K-Fernsehers am Fire TV Stick 4K. */
class FrameRatePolicyTest {
    private val hz60 = Mode(1, 3840, 2160, 60f)
    private val hz5994 = Mode(2, 3840, 2160, 59.94f)
    private val hz50 = Mode(3, 3840, 2160, 50f)
    private val hz24 = Mode(4, 3840, 2160, 24f)
    private val hz23976 = Mode(5, 3840, 2160, 23.976f)
    private val hz25 = Mode(6, 3840, 2160, 25f)
    private val fullHd50 = Mode(7, 1920, 1080, 50f)
    private val modes = listOf(hz60, hz5994, hz50, hz24, hz23976, hz25, fullHd50)

    private val start = 1_000_000L

    // ---------------------------------------------------------------- Modus wählen

    @Test
    fun germanTv25fpsUses50Hz() = assertEquals(hz50, pickMode(modes, hz60, 25f))

    @Test
    fun germanTv50fpsUses50Hz() = assertEquals(hz50, pickMode(modes, hz60, 50f))

    @Test
    fun filmUsesExact23976() = assertEquals(hz23976, pickMode(modes, hz60, 23.976f))

    @Test
    fun film24UsesExact24() = assertEquals(hz24, pickMode(modes, hz60, 24f))

    @Test
    fun ntsc2997Uses5994() = assertEquals(hz5994, pickMode(modes, hz50, 29.97f))

    @Test
    fun nearlyEqualModeWhenExactIsMissing() = assertEquals(hz60, pickMode(listOf(hz60, hz50), hz50, 59.94f))

    @Test
    fun neverChangesResolution() = assertNull(pickMode(listOf(hz60, hz5994, hz24, fullHd50), hz60, 50f))

    @Test
    fun unknownFrameRate() = assertNull(pickMode(modes, hz60, 0f))

    @Test
    fun closeEnoughCounts() {
        assertTrue(FrameRatePolicy.fits(60f, 59.94f))
        assertTrue(FrameRatePolicy.fits(24f, 23.976f))
        assertTrue(FrameRatePolicy.fits(50f, 25f))
        assertFalse(FrameRatePolicy.fits(60f, 50f))
        assertFalse(FrameRatePolicy.fits(60f, 24f))
        assertFalse(FrameRatePolicy.fits(50f, 23.976f))
        assertEquals(Family.PAL, FrameRatePolicy.familyOf(25f))
        assertEquals(Family.NTSC, FrameRatePolicy.familyOf(59.94f))
        assertEquals(Family.FILM, FrameRatePolicy.familyOf(23.976f))
        assertNull(FrameRatePolicy.familyOf(0f))
    }

    // ---------------------------------------------------------------- Live

    @Test
    fun liveWaitsUntilTheChannelRuns() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = true, now = start)
        val early = policy.decide(50f, live = true, current = hz60, modes = modes, home = Family.PAL, now = start + 1_000)
        assertTrue(early is Decision.Later)
        assertEquals(start + LIVE_STAY_MS, (early as Decision.Later).atMs)
        val later = policy.decide(50f, live = true, current = hz60, modes = modes, home = Family.PAL, now = start + LIVE_STAY_MS)
        assertEquals(hz50.id, (later as Decision.Switch).modeId)
    }

    @Test
    fun zappingThroughChannelsNeverSwitches() {
        val policy = FrameRatePolicy()
        var now = start
        // Alle 2 s ein anderer Sender: Bis die Verweilzeit um ist, kommt schon der nächste.
        repeat(20) { i ->
            policy.onContentStart(live = true, now = now)
            val fps = if (i % 2 == 0) 50f else 59.94f
            val decision = policy.decide(fps, live = true, current = hz60, modes = modes, home = Family.PAL, now = now + 1_500)
            assertFalse(decision is Decision.Switch)
            now += 2_000
        }
        assertEquals(0, policy.switchCount)
    }

    @Test
    fun liveStaysAt50HzFor60HzChannels() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = true, now = start)
        val decision = policy.decide(59.94f, live = true, current = hz50, modes = modes, home = Family.PAL, now = start + 60_000)
        assertTrue(decision is Decision.Stay)
    }

    @Test
    fun liveStaysAt60HzForNtscChannelWhenTvIsThere() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = true, now = start)
        assertTrue(policy.decide(59.94f, live = true, current = hz60, modes = modes, home = Family.PAL, now = start + 60_000) is Decision.Stay)
    }

    @Test
    fun liveFromFilmModeGoesToLiveRate() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = true, now = start)
        // Fernseher steht noch auf 24 Hz (nach einem Film), Sender mit 59,94: auf die Live-Rate (50 Hz), nicht auf 60.
        val decision = policy.decide(59.94f, live = true, current = hz24, modes = modes, home = Family.PAL, now = start + 60_000)
        assertEquals(hz50.id, (decision as Decision.Switch).modeId)
    }

    @Test
    fun ntscHomeSwitchesTo5994() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = true, now = start)
        val decision = policy.decide(29.97f, live = true, current = hz50, modes = modes, home = Family.NTSC, now = start + 60_000)
        assertEquals(hz5994.id, (decision as Decision.Switch).modeId)
    }

    // ---------------------------------------------------------------- Filme

    @Test
    fun filmSwitchesRightAway() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = false, now = start)
        val decision = policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = start)
        assertEquals(hz23976.id, (decision as Decision.Switch).modeId)
    }

    @Test
    fun nearlyMatchingRateDoesNotSwitch() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = false, now = start)
        assertTrue(policy.decide(23.976f, live = false, current = hz24, modes = modes, home = Family.PAL, now = start) is Decision.Stay)
        assertTrue(policy.decide(25f, live = false, current = hz50, modes = modes, home = Family.PAL, now = start) is Decision.Stay)
    }

    @Test
    fun atMostTwoSwitchesPerFilm() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = false, now = start)
        policy.noteSwitch(hz23976.id, start, player = true)
        policy.noteSwitch(hz50.id, start + 2 * MIN_GAP_MS, player = true)
        val decision = policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = start + 10 * MIN_GAP_MS)
        assertTrue(decision is Decision.Stay)
    }

    // ---------------------------------------------------------------- nie schnell hintereinander

    @Test
    fun minimumGapBetweenSwitches() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.onContentStart(live = false, now = start + 5_000)
        val decision = policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = start + 5_000)
        assertEquals(start + MIN_GAP_MS, (decision as Decision.Later).atMs)
    }

    @Test
    fun budgetLimitsSwitches() {
        val policy = FrameRatePolicy()
        var now = start
        repeat(FrameRatePolicy.MAX_SWITCHES) {
            policy.noteSwitch(if (it % 2 == 0) hz23976.id else hz50.id, now, player = false)
            now += MIN_GAP_MS
        }
        policy.onContentStart(live = false, now = now)
        val decision = policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = now)
        assertEquals(start + FrameRatePolicy.WINDOW_MS, (decision as Decision.Later).atMs)
    }

    // ---------------------------------------------------------------- der Fernseher hat das letzte Wort

    @Test
    fun refusedModeIsNotRequestedAgain() {
        val policy = FrameRatePolicy()
        assertTrue(policy.noteRefused(hz50.id))
        assertFalse(policy.noteRefused(hz50.id))
        policy.onContentStart(live = true, now = start)
        assertTrue(policy.decide(50f, live = true, current = hz60, modes = modes, home = Family.PAL, now = start + 10 * MIN_GAP_MS) is Decision.Stay)
        // Läuft der Fernseher später doch darin, gilt der Modus wieder.
        policy.decide(50f, live = true, current = hz50, modes = modes, home = Family.PAL, now = start + 10 * MIN_GAP_MS)
        assertTrue(policy.decide(50f, live = true, current = hz60, modes = modes, home = Family.PAL, now = start + 10 * MIN_GAP_MS) is Decision.Switch)
    }

    /**
     * Foto 24.12.: „Fest 50 Hz“, der Fernseher sprang auf 59,94 Hz zurück. Die App verlangte dann selbst 5 Minuten lang 59,94 Hz
     * („ein Versuch später“); der Versuch klappte. Jetzt bleiben 50 Hz verlangt, und der Versuch kommt nach 5 Sekunden.
     */
    @Test
    fun fallbackIsCorrectedWithinSeconds() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteReached(hz50.id)
        val seen = start + 5 * MIN_GAP_MS
        fun decide(current: Mode, now: Long) = policy.decide(50f, live = false, current = current, modes = modes, home = Family.PAL, now = now)
        val waiting = decide(hz5994, seen) as Decision.Later
        assertEquals(seen + 5_000, waiting.atMs)
        assertEquals("50 Hz bleiben verlangt", hz50.id, waiting.holdModeId)
        assertEquals(hz50.id, (decide(hz5994, waiting.atMs) as Decision.Switch).modeId)
        policy.noteSwitch(hz50.id, waiting.atMs, player = true)
        assertTrue(decide(hz50, waiting.atMs + 3_000) is Decision.Stay)
        assertFalse(policy.bounces)
        assertTrue(policy.summary(), policy.summary().contains("nach Rücksprung 1× neu eingestellt"))
    }

    /** Kommt der Fernseher von allein zurück, stellt die App nichts um – und der nächste Rücksprung zählt wieder frisch. */
    @Test
    fun tvReturningByItselfNeedsNoSwitch() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteReached(hz50.id)
        val seen = start + 5 * MIN_GAP_MS
        fun decide(current: Mode, now: Long) = policy.decide(50f, live = false, current = current, modes = modes, home = Family.PAL, now = now)
        assertTrue(decide(hz5994, seen) is Decision.Later)
        assertTrue(decide(hz50, seen + 2_000) is Decision.Stay)
        val later = seen + 20 * 60_000L
        assertEquals(later + 5_000, (decide(hz5994, later) as Decision.Later).atMs)
        assertEquals(1, policy.switchCount)
    }

    /** Springt er jedes Mal wieder: immer größere Abstände, dann Schluss mit Hinweis – kein endloses Schwarzwerden. */
    @Test
    fun bouncingTvIsLeftAlone() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteReached(hz50.id)
        fun decide(current: Mode, now: Long) = policy.decide(50f, live = false, current = current, modes = modes, home = Family.PAL, now = now)
        var now = start + 30_000
        val waits = ArrayList<Long>()
        while (true) {
            val seen = now
            var decision = decide(hz5994, now)
            while (decision is Decision.Later) {
                now = decision.atMs
                decision = decide(hz5994, now)
            }
            if (decision !is Decision.Switch) break
            waits += now - seen
            policy.noteSwitch(hz50.id, now, player = true)
            policy.noteReached(hz50.id)
            now += 5_000
        }
        assertEquals(FrameRatePolicy.FALLBACK_WAITS.size, waits.size)
        assertEquals(5_000L, waits[0])
        assertTrue("$waits", waits.zipWithNext().all { (a, b) -> b > a })
        assertTrue(policy.bounces)
        assertEquals("nicht mehr verlangen", hz5994.id, policy.modeToHold(hz5994.id, now))
        // Von Hand neu eingeschaltet: wieder von vorn.
        policy.resetLocks()
        assertFalse(policy.bounces)
        assertTrue(decide(hz5994, now + MIN_GAP_MS) is Decision.Later)
    }

    /**
     * Kurzbericht 24.12., 01:56: vier Rücksprünge in einer Viertelstunde, dazwischen hielt der Fernseher die 50 Hz minutenlang.
     * Jeder davon wird in Sekunden berichtigt; erst bei [FrameRatePolicy.MAX_WITH_FALLBACKS] Wechseln ist Pause.
     */
    @Test
    fun everyLateFallbackIsCorrectedWithinSeconds() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteReached(hz50.id)
        fun decide(current: Mode, now: Long) = policy.decide(50f, live = false, current = current, modes = modes, home = Family.PAL, now = now)
        var now = start
        repeat(FrameRatePolicy.MAX_WITH_FALLBACKS - 1) {
            assertEquals(it >= FrameRatePolicy.RESTLESS, policy.restless(now))
            now += 90_000
            assertEquals(now + 5_000, (decide(hz5994, now) as Decision.Later).atMs)
            now += 5_000
            assertTrue(decide(hz5994, now) is Decision.Switch)
            policy.noteSwitch(hz50.id, now, player = true)
            policy.noteReached(hz50.id)
        }
        assertFalse(policy.bounces)
        now += 90_000
        val pause = decide(hz5994, now) as Decision.Later
        assertEquals(start + FrameRatePolicy.WINDOW_MS, pause.atMs)
        assertEquals("50 Hz bleiben verlangt", hz50.id, pause.holdModeId)
        // Ein Film mit anderer Rate darf trotz der Berichtigungen weiter umschalten, sobald insgesamt wieder Platz ist.
        assertTrue(policy.summary(), policy.summary().contains("nach Rücksprung 9× neu eingestellt"))
    }

    /** Bleibt ein Wechsel in einen Modus aus, in dem der Fernseher schon lief, ist das kein endgültiges Nein. */
    @Test
    fun knownModeIsNotGivenUpAfterOneMiss() {
        val policy = FrameRatePolicy()
        assertTrue("nie darin gelaufen", policy.noteRefused(hz24.id))
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteReached(hz50.id)
        fun decide(now: Long) = policy.decide(50f, live = false, current = hz5994, modes = modes, home = Family.PAL, now = now)
        var now = start + 10 * 60_000L
        assertTrue(decide(now) is Decision.Later)
        now += 5_000
        assertTrue(decide(now) is Decision.Switch)
        policy.noteSwitch(hz50.id, now, player = true)
        assertFalse(policy.noteRefused(hz50.id))
        val again = decide(now + 6_000) as Decision.Later
        assertEquals("Abstand zum letzten Wechsel", now + MIN_GAP_MS, again.atMs)
        assertEquals(hz50.id, again.holdModeId)
        assertFalse(policy.noteRefused(hz50.id))
        assertTrue("dreimal ausgeblieben", policy.noteRefused(hz50.id))
    }

    /** Ein neues Fenster (Player öffnet) verlangt weiter 50 Hz, auch wenn der Fernseher gerade zurückgesprungen ist. */
    @Test
    fun newWindowKeepsDemandingTheWantedMode() {
        val policy = FrameRatePolicy()
        assertEquals(hz5994.id, policy.modeToHold(hz5994.id, start))
        policy.noteSwitch(hz50.id, start, player = false)
        assertEquals("unterwegs", hz50.id, policy.modeToHold(hz5994.id, start + 2_000))
        policy.noteReached(hz50.id)
        assertEquals("zurückgesprungen", hz50.id, policy.modeToHold(hz5994.id, start + 10 * 60_000L))
        policy.noteBackground()
        assertEquals("App war im Hintergrund", hz5994.id, policy.modeToHold(hz5994.id, start + 11 * 60_000L))
    }

    // ---------------------------------------------------------------- Schutz

    @Test
    fun tvGoneAfterSwitchStopsAllSwitching() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = true)
        assertNull(policy.onHdmi(plugged = false, switching = false, now = start + 4_000))
        assertNotNull(policy.onHdmi(plugged = true, switching = false, now = start + 40_000))
        policy.onContentStart(live = false, now = start + 10 * 60_000L)
        assertTrue(policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = start + 10 * 60_000L) is Decision.Stay)
        // Von Hand in den Einstellungen neu eingeschaltet: wieder erlaubt.
        policy.resetLocks()
        assertTrue(policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = start + 10 * 60_000L) is Decision.Switch)
    }

    /** „Fest 50 Hz“: Einmal kurz nach dem Umstellen weg (jemand schaltet den Fernseher aus und ein) schaltet die Anpassung noch nicht ab. */
    @Test
    fun fixedRateNeedsTwoTroublesForProtection() {
        val policy = FrameRatePolicy()
        fun trouble(at: Long): String? {
            policy.noteSwitch(hz50.id, at, player = false)
            policy.onHdmi(plugged = false, switching = false, now = at + 4_000, strikes = 2)
            return policy.onHdmi(plugged = true, switching = false, now = at + 40_000, strikes = 2)
        }
        assertNull(trouble(start))
        assertEquals("", policy.protection)
        assertNotNull(trouble(start + 10 * 60_000L))
    }

    @Test
    fun shortBlipDuringSwitchIsNoTrouble() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = true)
        policy.onHdmi(plugged = false, switching = true, now = start + 500)
        assertNull(policy.onHdmi(plugged = true, switching = true, now = start + 2_000))
        assertEquals("", policy.protection)
    }

    @Test
    fun tvOffForHoursIsNoTrouble() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = true)
        policy.onHdmi(plugged = false, switching = false, now = start + 10_000)
        assertNull(policy.onHdmi(plugged = true, switching = false, now = start + 3 * 3_600_000L))
        assertEquals("", policy.protection)
    }

    @Test
    fun missingReconnectDoesNotBlockForever() {
        val policy = FrameRatePolicy()
        policy.onHdmi(plugged = false, switching = false, now = start)
        policy.onContentStart(live = false, now = start + 10_000)
        assertTrue(policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = start + 10_000) is Decision.Later)
        val muchLater = start + FrameRatePolicy.HDMI_DOWN_MAX_MS + 1
        policy.onContentStart(live = false, now = muchLater)
        assertTrue(policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = muchLater) is Decision.Switch)
    }

    @Test
    fun quietAfterHdmiReconnect() {
        val policy = FrameRatePolicy()
        // Fernseher aus und wieder an, lange nach dem letzten Wechsel: kein Schutz, aber erst einmal Ruhe.
        policy.onHdmi(plugged = false, switching = false, now = start)
        assertNull(policy.onHdmi(plugged = true, switching = false, now = start + 60_000))
        policy.onContentStart(live = false, now = start + 61_000)
        val decision = policy.decide(23.976f, live = false, current = hz50, modes = modes, home = Family.PAL, now = start + 61_000)
        assertEquals(start + 60_000 + FrameRatePolicy.QUIET_MS, (decision as Decision.Later).atMs)
    }

    // ---------------------------------------------------------------- Menüs

    @Test
    fun fixed50SwitchesOnceAtStartThenNeverForContent() {
        val policy = FrameRatePolicy()
        // App öffnet (Fire-TV-Startseite lief mit 60 Hz): Menüs einmal auf 50 Hz.
        val open = start
        assertTrue(policy.decideMenu(hz60, hz50.id, open, open) is Decision.Switch)
        policy.noteSwitch(hz50.id, open, player = false)
        policy.noteReached(hz50.id)
        // Player mit fester Rate: Fernseher steht schon auf 50 Hz.
        policy.onContentStart(live = false, now = open + 120_000)
        assertTrue(policy.decide(FrameRatePolicy.homeFps(Family.PAL), live = false, current = hz50, modes = modes, home = Family.PAL, now = open + 120_000) is Decision.Stay)
        assertEquals(1, policy.switchCount)
    }

    @Test
    fun returningFromHomeScreenIsNoFallback() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteReached(hz50.id)
        // App im Hintergrund, Startseite des Fire TV wieder mit 60 Hz; zurück in der App: gewöhnlicher Wechsel, kein Warten.
        policy.noteBackground()
        val back = start + 10 * 60_000L
        assertTrue(policy.decideMenu(hz60, hz50.id, back, back) is Decision.Switch)
    }

    @Test
    fun menusCorrectAFallbackWithinSeconds() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteReached(hz50.id)
        // Fernseher springt von selbst auf 60 Hz, während die App vorne ist.
        val seen = start + 10 * 60_000L
        val first = policy.decideMenu(hz60, hz50.id, seen, seen) as Decision.Later
        assertEquals(seen + FrameRatePolicy.FALLBACK_WAITS[0], first.atMs)
        assertEquals(hz50.id, first.holdModeId)
        assertTrue(policy.decideMenu(hz60, hz50.id, first.atMs, seen) is Decision.Switch)
    }

    @Test
    fun refusedMenuModeIsNotRequestedAgain() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteRefused(hz50.id)
        assertTrue(policy.decideMenu(hz60, hz50.id, start + 60 * 60_000L, start + 60 * 60_000L) is Decision.Stay)
    }

    @Test
    fun menusStayAtFilmRateForAWhile() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz23976.id, start, player = true)
        val back = start + 90 * 60_000L
        val now = policy.decideMenu(hz23976, hz50.id, back, back)
        assertEquals(back + FrameRatePolicy.MENU_HOLD_MS, (now as Decision.Later).atMs)
        assertTrue(policy.decideMenu(hz23976, hz50.id, back + FrameRatePolicy.MENU_HOLD_MS, back) is Decision.Switch)
    }

    // ---------------------------------------------------------------- Wechsel unterwegs: Menü ↔ Player

    /**
     * Kurzbericht 23.12., 17:58: Die Menüs stellen auf 50 Hz um, und der Player öffnet, bevor der Fernseher so weit ist. Er
     * sah noch 59,94 Hz, hielt daran fest und brach die Umstellung damit ab.
     */
    @Test
    fun playerOpenedDuringMenuSwitchKeepsTheNewMode() {
        val policy = FrameRatePolicy()
        assertTrue(policy.decideMenu(hz5994, hz50.id, start, start) is Decision.Switch)
        policy.noteSwitch(hz50.id, start, player = false)
        policy.onContentStart(live = false, now = start + 2_000)
        val opening = policy.decide(50f, live = false, current = hz5994, modes = modes, home = Family.PAL, now = start + 2_000)
        assertEquals("nicht zurück auf 59,94 Hz", hz50.id, (opening as Decision.Later).holdModeId)
        // Der Fernseher ist angekommen: fertig, kein weiterer Wechsel.
        assertTrue(policy.decide(50f, live = false, current = hz50, modes = modes, home = Family.PAL, now = opening.atMs) is Decision.Stay)
        assertEquals(1, policy.switchCount)
    }

    /** Dasselbe beim zweiten Versuch nach einem Rücksprung: Er ist noch unterwegs, nicht gescheitert. */
    @Test
    fun playerOpenedDuringRetryIsNotASecondFallback() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteReached(hz50.id)
        val seen = start + 60_000
        policy.decideMenu(hz5994, hz50.id, seen, seen)
        val retryAt = seen + FrameRatePolicy.FALLBACK_WAITS[0]
        assertTrue(policy.decideMenu(hz5994, hz50.id, retryAt, seen) is Decision.Switch)
        policy.noteSwitch(hz50.id, retryAt, player = false)
        val opening = policy.decide(50f, live = false, current = hz5994, modes = modes, home = Family.PAL, now = retryAt + 3_000)
        assertEquals(hz50.id, (opening as Decision.Later).holdModeId)
        // Springt er danach wirklich zurück: nächster Versuch, jetzt mit mehr Abstand.
        policy.noteReached(hz50.id)
        val again = policy.decide(50f, live = false, current = hz5994, modes = modes, home = Family.PAL, now = retryAt + 30_000)
        assertEquals(retryAt + 30_000 + FrameRatePolicy.FALLBACK_WAITS[1], (again as Decision.Later).atMs)
    }

    /** Umgekehrt: Der Player stellt um und wird gleich wieder geschlossen. */
    @Test
    fun menusOpenedDuringPlayerSwitchKeepTheNewMode() {
        val policy = FrameRatePolicy()
        policy.onContentStart(live = false, now = start)
        policy.noteSwitch(hz50.id, start, player = true)
        val back = policy.decideMenu(hz5994, hz50.id, start + 1_500, start + 1_500)
        assertEquals(hz50.id, (back as Decision.Later).holdModeId)
    }

    /** Kommt der Fernseher nicht an, gelten wieder die üblichen Regeln: jetzigen Modus halten, Mindestabstand, neuer Versuch. */
    @Test
    fun unfinishedSwitchDoesNotHoldForever() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.onContentStart(live = false, now = start + 2_000)
        val waiting = policy.decide(50f, live = false, current = hz5994, modes = modes, home = Family.PAL, now = start + 2_000) as Decision.Later
        val late = policy.decide(50f, live = false, current = hz5994, modes = modes, home = Family.PAL, now = waiting.atMs) as Decision.Later
        assertEquals(0, late.holdModeId)
        assertEquals(start + MIN_GAP_MS, late.atMs)
        assertTrue(policy.decide(50f, live = false, current = hz5994, modes = modes, home = Family.PAL, now = late.atMs) is Decision.Switch)
    }

    /** App verlassen, während umgeschaltet wird: Ab da bestimmt das System, nichts mehr festhalten. */
    @Test
    fun leavingTheAppEndsTheWait() {
        val policy = FrameRatePolicy()
        policy.noteSwitch(hz50.id, start, player = false)
        policy.noteBackground()
        val back = policy.decideMenu(hz5994, hz50.id, start + 5_000, start + 5_000)
        assertEquals(0, (back as Decision.Later).holdModeId)
    }

    // ---------------------------------------------------------------- Bericht: Modus verlassen, ohne dass die App es wollte

    /** Kurzbericht 23.12.: Beim Öffnen des Players sprang der Fernseher von den verlangten 50 auf 59,94 Hz. */
    @Test
    fun countsWhenTheTvLeavesTheDemandedMode() {
        val policy = FrameRatePolicy()
        assertFalse("ohne Vorgabe", policy.leftDemanded(hz5994.id))
        policy.noteDemanded(hz50.id)
        assertFalse("im verlangten Modus", policy.leftDemanded(hz50.id))
        assertTrue(policy.summary().contains("keiner ohne die App"))
        assertTrue(policy.leftDemanded(hz5994.id))
        assertTrue(policy.noteLeft("17:58"))
        assertTrue(policy.summary(), policy.summary().contains("dazu 1 ohne die App (zuletzt 17:58)"))
    }

    /** Startseite des Fire TV: Dort bestimmt das System den Modus, das zählt nicht – auch nicht, wenn es kurz davor geschah. */
    @Test
    fun leavingTheAppIsNotCounted() {
        val policy = FrameRatePolicy()
        policy.noteDemanded(hz50.id)
        assertTrue(policy.leftDemanded(hz5994.id))
        policy.noteBackground()
        assertFalse(policy.noteLeft("20:15"))
        assertFalse(policy.leftDemanded(hz5994.id))
        policy.noteForeground()
        assertTrue(policy.leftDemanded(hz5994.id))
        assertTrue(policy.summary().contains("keiner ohne die App"))
    }
}
