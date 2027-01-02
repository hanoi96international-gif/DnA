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

    /** Gerätetest `bild3`, 02.01.: wann (ms) das Bild so weit war, und wie viel die Ausgabe wann geholt hatte. */
    private val bild3 = listOf(
            1563L to
                "240:22 312:110 512:154 547:221 590:243 762:243 800:309 846:309 891:354 935:398 1001:464 1038:509 1073:575 1113:597 1155:663 1196:686 1257:730 1295:752 " +
                "1336:774 1378:840 1420:929 1467:973 1511:1018 1563:1084 1620:1150 1661:1217 1701:1283 1741:1305 1782:1394 1862:1527 1903:1615 1943:1681 2012:1770 " +
                "2061:1859 2101:1947 2169:2036 2210:2102 2255:2191 2307:2235 2347:2301 2396:2368 2437:2434 2478:2522 2518:2589 2558:2655 2598:2744 2639:2832 2680:2899 " +
                "2719:2965 2760:3054 2801:3120 2857:3209 2917:3275 2963:3319 3003:3363 3044:3408 3090:3452 3132:3474 3176:3518 3216:3563 3262:3629 3302:3651 3345:3695 " +
                "3380:3695 3420:3740 3466:3806 3502:3873 3546:3917 3582:3939 3627:3983 3667:4027",
            1208L to
                "183:44 225:110 265:132 443:177 479:243 523:265 575:331 613:398 649:464 692:553 728:575 772:641 817:686 863:752 903:774 941:840 977:885 1017:973 " +
                "1057:1018 1093:1062 1174:1062 1224:1128 1307:1239 1370:1350 1410:1438 1452:1482 1513:1593 1570:1659 1605:1726 1649:1792 1691:1881 1728:1947 1771:2036 " +
                "1810:2102 1854:2168 1891:2235 1937:2279 1981:2301 2023:2345 2068:2412 2109:2434 2166:2434 2206:2500 2253:2611 2294:2655 2334:2700 2374:2744 2415:2788 " +
                "2455:2810 2495:2854 2538:2899 2577:2943 2617:2987 2658:3032 2698:3054 2738:3098 2779:3142 2819:3186 2861:3231 2898:3253 2943:3297 2982:3341 3023:3386 " +
                "3066:3430 3139:3496 3182:3541 3219:3563 3260:3629 3313:3673 3351:3718 3386:3740 3422:3784 3477:3850 3532:3850 3606:3961 3646:4005 3687:4050",
            1393L to
                "0:44 49:110 242:132 279:154 319:177 354:199 554:243 589:309 628:331 663:398 709:464 749:464 794:509 834:553 878:619 946:663 1004:796 1040:840 1079:885 " +
                "1123:929 1165:973 1202:1018 1289:1128 1334:1195 1373:1239 1435:1350 1477:1416 1531:1527 1606:1593 1649:1659 1708:1704 1757:1792 1831:1903 1879:1969 " +
                "1917:2058 1960:2146 2004:2191 2053:2257 2126:2323 2171:2412 2210:2478 2254:2545 2291:2567 2334:2589 2374:2655 2415:2700 2456:2788 2523:2921 2589:3009 " +
                "2640:3076 2680:3098 2724:3120 2765:3186 2805:3231 2846:3275 2886:3319 2927:3363 2969:3408 3013:3452 3053:3474 3109:3541 3154:3585 3204:3629 3242:3673 " +
                "3281:3718 3322:3740 3364:3784 3406:3828 3446:3873 3505:3939 3548:3961 3589:4005 3635:4072 3670:4094",
    )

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

    /**
     * Sie holt noch auf, als das Bild längst so weit ist. Beurteilt wurde die geglättete Uhr statt der Ausgabe selbst: Der Ton begann mittendrin und lief die erste Sekunde 1,4- bis
     * 1,6-mal so schnell, und zu sehen waren 11 bis 16 Bilder statt 30.
     */
    @Test
    fun theSoundWaitsUntilTheOutputHasCaughtUp() {
        for ((readyMs, text) in bild3) {
            val readings = readings(text)
            val before = paceAfter(readings, readyMs)
            assertTrue("damals $before", before > 1.35)
            // Länger als das bleibt es nicht still, auch wenn sie dann noch nicht fertig ist.
            val latest = readings.first { (_, played) -> played * 1_000 + PictureLead.UNEVEN_KEEP_US >= PictureLead.UNEVEN_MOST_US }.first
            val at = minOf(begins(readings, readyMs), latest)
            assertEquals("ab $at statt $readyMs ms, damals $before", 1.1, paceAfter(readings, at), 0.15)
        }
    }

    /** Jede braucht einen Moment, bis sie losläuft. Läuft sie dann im Takt, wartet niemand länger auf sie. */
    @Test
    fun theStartOfTheOutputIsNotUneven() {
        for (startMs in listOf(0, 60, 180, 300)) {
            val pace = OutputPace()
            for (ms in 0..1_000 step 5) {
                val playedMs = maxOf(0, ms - startMs)
                // Erst wenn sich lange gar nichts tut, bleibt es still, bis sie läuft.
                assertEquals("nach $ms ms, los nach $startMs", playedMs > 0 || ms < 200, pace.steady(ms * 1_000L, playedMs * 1_000L))
            }
        }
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
