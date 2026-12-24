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
    private inner class Device(var opaque: Boolean, val menuDrawMs: Long = 250L, val canConvert: Boolean = true) : ScreenHandover.Screen {
        var now = 0L
        private val tasks = ArrayList<Pair<Long, () -> Unit>>()
        var playerOpen = true
        var playerDrawn = false
        private var menusDrawn = true
        private var menusShown = true
        var gapMs = 0L
        var closed = 0
        val handover = ScreenHandover(this)

        override fun seeThrough(on: Boolean): Boolean {
            if (!canConvert || opaque == !on) return false
            opaque = !on
            update()
            return true
        }

        override fun after(ms: Long, block: () -> Unit) { tasks += (now + ms) to block }

        fun update() {
            val shown = !playerOpen || !opaque
            if (shown && !menusShown) after(menuDrawMs) { if (menusShown) { menusDrawn = true; handover.menusDrawn() } }
            if (!shown) menusDrawn = false
            menusShown = shown
        }

        fun run(ms: Long) = repeat(ms.toInt()) {
            now++
            val due = tasks.filter { it.first <= now }
            tasks.removeAll(due.toSet())
            due.forEach { it.second() }
            if (!(playerOpen && playerDrawn) && !(menusShown && menusDrawn)) gapMs++
        }

        fun open(drawAfterMs: Long = 600L) {
            update()
            after(drawAfterMs) { playerDrawn = true; handover.drawn() }
        }

        fun leave(menusBehind: Boolean = true) = handover.leave(menusBehind) { closed++; playerOpen = false; update() }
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
    }

    /** Schnell wieder zurück, noch bevor der Player ein Bild hatte: Die Menüs sind noch sichtbar, er schließt sofort. */
    @Test
    fun leftBeforeTheFirstPicture() {
        val d = Device(opaque = false)
        d.open()
        d.run(300)
        d.leave()
        assertEquals(1, d.closed)
        d.run(3_000)
        assertFalse("Nicht nachträglich undurchsichtig machen", d.opaque)
        assertEquals(1, d.closed)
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

    /** Ohne Menüs dahinter (Aufruf von der Startseite des Fire TV, Player über Player): gleich undurchsichtig, sofort zu. */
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
