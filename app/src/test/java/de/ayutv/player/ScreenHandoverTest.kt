package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Seitenwechsel Menüs ↔ Player: In jedem Augenblick muss ein gezeichnetes Fenster der App sichtbar sein (sonst 59,94 Hz). */
class ScreenHandoverTest {
    /**
     * Android 11 vereinfacht nach den Quellen (EnsureActivitiesVisibleHelper, WindowState.isDisplayedLw): Hinter einer
     * undurchsichtigen Activity ist nichts sichtbar, und nur ein gezeichnetes Fenster verlangt eine Bildwiederholrate.
     */
    private inner class Device(
        var opaque: Boolean,
        val menuDrawMs: Long = 250L,
        val canConvert: Boolean = true,
        /** So lange braucht der Hinweis, der den Wunsch hält ([RateHolder]); null: Das Gerät zeigt ihn nicht. */
        val holdMs: Long? = 650L,
    ) : ScreenHandover.Screen {
        var now = 0L
        private val tasks = ArrayList<Pair<Long, () -> Unit>>()
        var playerOpen = true
        var playerDrawn = false
        private var menusDrawn = true
        private var menusShown = true
        var gapMs = 0L
        var closed = 0
        val handover = ScreenHandover(this)
        val menusReady get() = menusShown && menusDrawn

        override fun seeThrough(on: Boolean): Boolean {
            if (!canConvert || opaque == !on) return false
            opaque = !on
            update()
            return true
        }

        override fun after(ms: Long, block: () -> Unit) { tasks += (now + ms) to block }

        private var menusCallback: (() -> Unit)? = null
        private var heldUntil = 0L
        val held get() = now <= heldUntil
        var menusUncoveredAt = -1L

        override fun hold(ready: () -> Unit): Boolean {
            after(holdMs ?: return false) { heldUntil = now - holdMs + 3_500; ready() }
            return true
        }

        override fun menusNextPicture(drawn: () -> Unit) { menusCallback = drawn }

        override fun showMenus() {
            assertEquals("höchstens einmal", -1L, menusUncoveredAt)
            assertTrue("Ausblenden erst, wenn die Menüs dahinter stehen", menusReady)
            menusUncoveredAt = now
        }

        fun update() {
            val shown = !playerOpen || !opaque
            if (shown && !menusShown) after(menuDrawMs) { if (menusShown) { menusDrawn = true; menusCallback?.also { menusCallback = null }?.invoke() } }
            if (!shown) menusDrawn = false
            menusShown = shown
        }

        fun run(ms: Long) = repeat(ms.toInt()) {
            now++
            val due = tasks.filter { it.first <= now }
            tasks.removeAll(due.toSet())
            due.forEach { it.second() }
            if (!(playerOpen && playerDrawn) && !menusReady) gapMs++
        }

        /** [shownAfterMs]: So viel später als gezeichnet zeigt Android den Player; null: Die Meldung darüber bleibt aus. */
        fun open(drawAfterMs: Long = 600L, shownAfterMs: Long? = 0L) {
            update()
            after(drawAfterMs) { handover.drawn(); after(ScreenHandover.GIVE_UP_MS, handover::waitedLongEnough) }
            after(drawAfterMs + (shownAfterMs ?: 0L)) { playerDrawn = true; if (shownAfterMs != null) handover.entered() }
        }

        var closedAt = -1L
        var heldWhenClosing = false

        fun leave(menusBehind: Boolean = true) =
            handover.leave(menusBehind) { closed++; closedAt = now; heldWhenClosing = held; playerOpen = false; update() }
    }

    /** So war es bis 0.74.4: Beim Öffnen und beim Schließen fehlt ein Fenster, das etwas verlangt. */
    @Test
    fun opaquePlayerLeavesGaps() {
        val d = Device(opaque = true, canConvert = false)
        d.open()
        d.run(2_000)
        assertTrue("Lücke beim Öffnen: ${d.gapMs} ms", d.gapMs in 550..650)
        d.gapMs = 0
        d.leave()
        d.run(2_000)
        assertTrue("Lücke beim Schließen: ${d.gapMs} ms", d.gapMs in 200..300)
        assertEquals(1, d.closed)
    }

    @Test
    fun seeThroughPlayerLeavesNone() {
        val d = Device(opaque = false)
        d.open()
        d.run(3_000)
        assertTrue("Die Menüs müssen anhalten, sobald der Player steht", d.opaque)
        assertFalse(d.handover.leaving)
        d.leave()
        assertTrue(d.handover.leaving)
        assertEquals("Schließt erst, wenn die Menüs stehen", 0, d.closed)
        d.run(3_000)
        assertEquals(1, d.closed)
        assertEquals(0, d.gapMs)
        assertTrue("Der Wunsch muss über das Schließen hinweg gehalten werden", d.heldWhenClosing)
        assertEquals("Die Menüs sind zu sehen, sobald sie stehen", 3_000L + 250 + ScreenHandover.COMMIT_MS, d.menusUncoveredAt)
    }

    /** Gerät beschäftigt: Android zeigt den Player erst lange nach seinem ersten Bild. So lange müssen die Menüs sichtbar bleiben. */
    @Test
    fun menusStayUntilThePlayerIsReallyShown() {
        val d = Device(opaque = false)
        d.open(shownAfterMs = 3_000)
        d.run(3_500)
        assertFalse(d.opaque)
        d.run(3_000)
        assertTrue(d.opaque)
        assertEquals(0, d.gapMs)
    }

    /** Bleibt die Meldung von Android aus, halten die Menüs trotzdem an. */
    @Test
    fun menusPauseWithoutTheReport() {
        val d = Device(opaque = false)
        d.open(shownAfterMs = null)
        d.run(600 + ScreenHandover.GIVE_UP_MS + ScreenHandover.SETTLE_MS - 100)
        assertFalse(d.opaque)
        d.run(200)
        assertTrue(d.opaque)
        assertEquals(0, d.gapMs)
    }

    /** Zeigt das Gerät den Hinweis nicht, wartet der Player nicht darauf; erscheint er nur nicht, dann höchstens kurz. */
    @Test
    fun closesWithoutTheHolder() {
        val refused = Device(opaque = false, holdMs = null)
        val missing = Device(opaque = false, holdMs = 60_000L)
        for (d in listOf(refused, missing)) {
            d.open()
            d.run(3_000)
            d.leave()
            d.run(3_000)
            assertEquals(1, d.closed)
            assertEquals(0, d.gapMs)
        }
        val menusAt = 3_000L + 250 + ScreenHandover.COMMIT_MS
        assertEquals(menusAt, refused.closedAt)
        assertEquals(menusAt + ScreenHandover.HOLD_WAIT_MS, missing.closedAt)
    }

    /** Schnell wieder zurück, noch bevor der Player ein Bild hatte: Die Menüs sind noch sichtbar, er macht ihnen sofort Platz. */
    @Test
    fun leftBeforeTheFirstPicture() {
        val d = Device(opaque = false)
        d.open()
        d.run(300)
        d.leave()
        assertEquals(300L, d.menusUncoveredAt)
        d.run(3_000)
        assertFalse("Nicht nachträglich undurchsichtig machen", d.opaque)
        assertEquals(1, d.closed)
        assertTrue(d.heldWhenClosing)
        assertEquals(0, d.gapMs)
    }

    /** Die Menüs brauchen lange für ihr erstes Bild (Gerät beschäftigt): Der Player wartet, und der Wunsch wird von neuem gehalten. */
    @Test
    fun slowMenus() {
        for (menuDrawMs in listOf(1_300L, 2_400L, 3_000L, 5_000L)) {
            val d = Device(opaque = false, menuDrawMs = menuDrawMs)
            d.open()
            d.run(3_000)
            d.leave()
            d.run(10_000)
            assertEquals(1, d.closed)
            assertEquals("Menüs nach $menuDrawMs ms", 0, d.gapMs)
            assertTrue("Menüs nach $menuDrawMs ms: Wunsch beim Schließen nicht gehalten", d.heldWhenClosing)
        }
    }

    /** Nächste Folge: Der neue Player öffnet erst, wenn die Menüs stehen. Er liegt durchsichtig über ihnen, bis er selbst zeichnet. */
    @Test
    fun nextPlayerOpensOverTheMenus() {
        val d = Device(opaque = false)
        d.open()
        d.run(3_000)
        val readyWhenOpening = ArrayList<Boolean>()
        d.handover.leave(menusBehind = true) { readyWhenOpening += d.menusReady; d.playerOpen = false; d.update() }
        assertTrue("Der nächste Player wartet auf die Menüs", readyWhenOpening.isEmpty())
        d.run(3_000)
        assertEquals(listOf(true), readyWhenOpening)
        assertEquals(0, d.gapMs)
    }

    /** Zeichnen die Menüs nicht (Gerät beschäftigt), bleibt niemand im Player hängen. Mehrfaches Verlassen schließt einmal. */
    @Test
    fun closesEvenIfTheMenusNeverDraw() {
        val d = Device(opaque = false, menuDrawMs = 60_000)
        d.open()
        d.run(3_000)
        repeat(3) { d.leave() }
        d.run(ScreenHandover.MAX_WAIT_MS - 100)
        assertEquals(0, d.closed)
        d.run(200)
        assertEquals(1, d.closed)
        d.run(70_000)
        assertEquals(1, d.closed)
    }

    /** Ohne Menüs dahinter (Aufruf von der Startseite des Fire TV): gleich undurchsichtig, sofort zu. */
    @Test
    fun withoutMenusAsBefore() {
        val d = Device(opaque = false)
        d.handover.nothingBehind()
        assertTrue(d.opaque)
        d.open()
        d.run(2_000)
        d.leave(menusBehind = false)
        assertEquals(1, d.closed)
    }
}
