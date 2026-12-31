package de.ayutv.player.dna.engine

import de.ayutv.player.dna.engine.SupplyTrace.Load
import de.ayutv.player.dna.engine.SupplyTrace.Mark
import org.junit.Assert.assertEquals
import org.junit.Test

class SupplyTraceTest {
    private fun mark(atMs: Long, received: Long, served: Long, parsed: Long, room: Long = 0, cpu: Long = 0, loads: Map<Int, Load>? = null) =
        Mark(atMs, received * 1024, served * 1024, parsed * 1024, room, cpu, loads)

    /** Der Anbieter schickt genug, es kommt nur nicht beim Player an, weil der Faden keinen Kern bekommt. */
    @Test
    fun namesTheStageWhereTheDataGotStuck() {
        val before = mark(1_000, 0, 0, 0, loads = mapOf(1 to Load("dna-net", 100, 200), 2 to Load("Jit thread pool", 500, 0), 9 to Load("alt", 9_000, 0)))
        val after = mark(
            7_000, 6_000, 1_200, 1_100, cpu = 9_000,
            loads = mapOf(1 to Load("dna-net", 300, 5_200), 2 to Load("Jit thread pool", 4_500, 100), 3 to Load("dna-ts-client", 200, 100), 4 to Load("dna-video", 100, 0)),
        )
        assertEquals(
            "Nachschub in 6,0 s: vom Anbieter 6000 KB, aus der Aufzeichnung 1200 KB, zerlegt 1100 KB; gerechnet (auf einen Kern gewartet): " +
                "Weitergeben 0,2 s (0,1 s), Zerlegen 0,2 s (5,0 s), App zusammen 9,0 s, davon Jit thread pool 4,0 s",
            SupplyTrace.describe(before, after),
        )
    }

    /** Erster Aussetzer ohne Aufzeichnung: Der Anbieter schickt zu wenig. Was andere Fäden schon vor dem Sender rechneten, zählt nicht. */
    @Test
    fun worksWithoutAnEarlierLook() {
        val after = mark(3_000, 300, 0, 300, room = 400, cpu = 500, loads = mapOf(1 to Load("dna-net", 100, 0), 2 to Load("Jit thread pool", 90_000, 0)))
        assertEquals(
            "Nachschub in 3,0 s: vom Anbieter 300 KB, zerlegt 300 KB, Vorrat voll 0,4 s; gerechnet (auf einen Kern gewartet): Zerlegen 0,1 s (0,0 s), App zusammen 0,5 s",
            SupplyTrace.describe(mark(0, 0, 0, 0), after),
        )
    }
}
