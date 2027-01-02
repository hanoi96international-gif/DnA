package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Erst wenn die Tonausgabe im Takt läuft, kommt der erste Ton ([OutputPace]). */
class OutputPaceTest {
    /** Gerätetest 02.01.: wann (ms) und wie viel bis dahin gespielt war. */
    private val bild2 =
            "0:0 51:22 183:22 242:132 389:177 554:287 607:354 651:420 736:531 786:619 849:730 932:907 972:973 1013:1040 " +
            "1094:1195 1138:1261 1211:1372 1255:1438 1305:1505 1354:1593 1412:1704 1461:1792 1511:1837 1567:1903 1608:1947 1652:1991 1703:2036 1759:2080 " +
            "1799:2124 1839:2169 1880:2213 1920:2257 1960:2301 2013:2346 2060:2390 2101:2434 2141:2478 2182:2523 2222:2545 2262:2589 2303:2633 2343:2678 " +
            "2383:2722 2423:2766 2464:2788 2516:2832 2576:2899"
    private val bild1 =
            "0:0 51:0 104:88 157:110 227:110 268:221 311:265 361:331 411:398 465:442 525:509 591:553 631:597 672:641 " +
            "712:686 752:730 792:774 875:840 953:929 997:951 1050:1018 1098:1062 1147:1106 1193:1172 1247:1217 1297:1283 1374:1350 1440:1416 " +
            "1489:1460 1534:1504 1575:1549 1633:1571 1674:1615 1714:1659 1754:1726 1795:1770 1835:1814 1875:1859 1915:1903 1955:1925 1996:1969 2036:2013 " +
            "2076:2058 2116:2102 2169:2146 2212:2191 2253:2235 2321:2301 2361:2345 2401:2390 2441:2412 2481:2456 2522:2500 2564:2545"

    private fun readings(text: String) = text.split(' ').map { it.split(':').let { (at, played) -> at.toLong() to played.toLong() } }

    /** Ab wann (ms) der Ton käme, wenn das Bild nach [readyMs] so weit ist. */
    private fun begins(readings: List<Pair<Long, Long>>, readyMs: Long): Long {
        val pace = OutputPace()
        return readings.first { (at, played) -> pace.steady(at * 1_000, played * 1_000) && at >= readyMs }.first
    }

    private fun paceAfter(readings: List<Pair<Long, Long>>, fromMs: Long): Double {
        val part = readings.filter { it.first in fromMs..fromMs + 1_000 }
        return (part.last().second - part.first().second).toDouble() / (part.last().first - part.first().first)
    }

    /** Erst mit einem Drittel der echten Zeit, dann mit 170 %: Der Ton begann mittendrin, und von 50 Bildern waren 10 zu sehen. */
    @Test
    fun anUnevenOutputIsWaitedFor() {
        val readings = readings(bild2)
        assertTrue("damals ${paceAfter(readings, 807)}", paceAfter(readings, 807) > 1.3)
        val at = begins(readings, readyMs = 807)
        assertEquals("ab $at ms", 1.0, paceAfter(readings, at), 0.1)
        assertTrue("erst nach $at ms", at < 2057)
    }

    /** Nur am Anfang kurz gestockt, und als das Bild so weit war, längst wieder im Takt: Niemand wartet lange. */
    @Test
    fun aShortStumbleHardlyDelays() {
        val at = begins(readings(bild1), readyMs = 509)
        assertTrue("$at ms", at <= 959)
    }

    /** Eine Tonkarte im Takt, auch wenn sie ihre Stelle nur in groben Stücken meldet: Es kommt nichts dazu. */
    @Test
    fun anEvenOutputStartsAtOnce() {
        for (piece in listOf(1L, 5L, 22L, 40L)) for (speed in listOf(0.99, 1.0, 1.01)) for (offset in 0L until piece step 3) {
            val pace = OutputPace()
            for (at in 0L..3_000 step 5) assertTrue("Stücke von $piece ms, nach $at ms", pace.steady(at * 1_000, ((at * speed).toLong() + offset) / piece * piece * 1_000))
        }
    }

    @Test
    fun afterAPauseItStartsAnew() {
        val pace = OutputPace()
        for (at in 0L..500 step 5) pace.steady(at * 1_000, at * 300)
        assertTrue(!pace.steady(505_000, 150_000))
        pace.reset()
        assertTrue(pace.steady(900_000, 150_000))
    }
}
