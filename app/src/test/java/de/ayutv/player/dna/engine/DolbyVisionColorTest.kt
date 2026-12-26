package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Dolby Vision Profil 5 gegen eine unabhängige Rechnung: Die Farbfelder liefen als HEVC-Strom mit RPU durch FFmpeg mit libplacebo
 * (Ausgabe BT.2020/PQ, 16 Bit). Einmal ohne Kurven, einmal mit acht Abschnitten für die Helligkeit und MMR 3. Ordnung für die Farbe.
 */
class DolbyVisionColorTest {
    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private val start = byteArrayOf(0, 0, 0, 1)
    private val slice = byteArrayOf(0x02, 0x01, 0x11, 0x22, 0x33)
    private fun picture(rpu: String) = start + slice + start + bytes(rpu)

    /** Verglichen wird das Licht: höchstens 1 % der hellsten Farbe des Feldes daneben (die Referenz rechnet nur mit 16-Bit-Fließkomma). */
    private fun compare(rpu: String, table: String) {
        val color = DvColorReader().read(picture(rpu))
        assertNotNull(color)
        table.trim().lines().forEach { line ->
            val n = line.trim().split(Regex("\\s+")).map { it.toInt() }
            val light = color!!.linear(n[0] / 1023f, n[1] / 1023f, n[2] / 1023f).map { it.coerceAtLeast(0f) * 10_000 }
            val wanted = (3..5).map { DvColor.pqToLight(n[it] / 65535f) * 10_000 }
            for (i in 0..2) assertTrue("$line: $light statt $wanted Nits", abs(light[i] - wanted[i]) <= wanted.max() * 0.01f + 0.01f)
        }
    }

    @Test
    fun colorsMatchReferenceWithoutCurves() = compare(FLAT, FLAT_COLORS)

    @Test
    fun colorsMatchReferenceWithCurves() = compare(CURVES, CURVES_COLORS)

    @Test
    fun greyStaysGrey() {
        // Der Fehler auf dem Handy: Aus Grau wurde Grün und Lila.
        val color = DvColorReader().read(picture(FLAT))!!
        for (code in listOf(200, 400, 594, 700)) {
            val l = color.linear(code / 1023f, 512 / 1023f, 512 / 1023f)
            assertTrue("$code: ${l.toList()}", l.max() / l.min() < 1.02f)
        }
    }

    @Test
    fun peakComesFromTheScene() {
        assertEquals(1000f, DvColorReader().read(picture(FLAT))!!.peakNits, 5f)
    }

    @Test
    fun pictureWithoutRpuKeepsTheLastColors() {
        val reader = DvColorReader()
        assertNull(reader.read(start + slice))
        assertNull(reader.read(ByteArray(0)))
        // Kaputtes RPU: kein Absturz, es gelten die letzten Farben.
        assertNull(reader.read(start + slice + start + bytes(CURVES).copyOf(40)))
    }

    @Test
    fun defaultColorsAreTheUsualOnes() {
        val read = DvColorReader().read(picture(FLAT))!!
        val given = DvColor.DEFAULT
        for (i in 0 until 9) {
            assertEquals(read.ycc[i], given.ycc[i], 1e-6f)
            assertEquals(read.rgb[i], given.rgb[i], 1e-6f)
        }
        assertTrue(read.luma.contentEquals(given.luma) && read.chroma.contentEquals(given.chroma))
    }

    private companion object {
        const val FLAT =
            "7c01190809004061b6506f003ff801ffc00fffd0000008000006800000400000340000030200000301a2000031f06912000fc5b04432000010bea570" +
            "00000300008000000300800000042b9fea3fea3fea342b9fea3fea3fea342b9ffff000000300000300000300064200f80e1510300800603a58008050" +
            "0000030000030000030120c07d0000200000030005301c004004000209007fc000450b010000030019ee7a3280"

        /** y u v (10 Bit) → R G B (BT.2020/PQ, 16 Bit). */
        const val FLAT_COLORS = """
            153 512 512  9824 9792 9776
            81 647 603  9808 0 0
            114 407 605  959 9832 0
            73 465 396  0 576 9808
            130 487 626  9840 9808 0
            139 435 488  457 9848 9808
            115 639 465  9848 327 9824
            123 536 537  9160 7720 6728
            450 512 512  28848 28816 28800
            290 804 765  28816 0 0
            366 289 736  4140 28832 0
            268 355 245  0 1687 28800
            399 449 772  28864 28848 0
            422 361 465  4220 28832 28816
            372 787 417  28832 0 28832
            390 560 563  27488 24656 22640
            594 512 512  38079 38047 38015
            408 846 827  38047 0 1601
            497 257 778  7680 37983 1572
            382 308 199  0 5440 38015
            534 437 815  38015 38015 2560
            563 343 460  6244 38079 38015
            506 828 405  38047 0 38047
            527 566 570  36575 33375 31104
            769 512 512  49279 49247 49215
            563 872 885  49247 4054 1898
            664 235 812  12760 49247 3620
            534 263 163  4308 5508 49247
            703 427 849  49247 49215 0
            736 333 457  10632 49247 49215
            675 856 398  49247 0 49247
            698 569 575  47711 44351 41823
            628 638 518  43967 37599 40255
            256 329 464  0 18576 18144
            344 325 327  0 21264 29984
            767 574 403  49503 45631 54271
            363 706 674  30736 19968 15592
            656 467 509  40031 42751 42015
            536 332 534  12592 37439 32720
            246 667 333  17776 0 24192
            248 507 684  19216 17520 5516
            195 607 410  13816 7032 17360
            190 439 345  5836 8744 19552
            721 456 379  41311 44671 52127
            51 332 395  0 3016 8132
            350 553 708  27456 23376 11536
            689 406 557  39743 46431 41599
            711 348 656  39551 49567 37471
            335 627 439  23680 17328 25088
            499 514 350  29728 28080 39327
            595 644 505  41759 35103 38783
            329 695 460  24992 15136 23920
            681 478 460  41215 43455 45919
            310 331 420  0 21328 23632
            215 332 529  0 16704 12392
            368 317 371  0 24256 29536
"""

        const val CURVES =
            "7c01190809004061b6506e2000100402008020080200ff801ffc00fffa80000040007765f6cba9fffdee40101965811369ffe066407b6e63fedba9ff" +
            "139342107be0ddeae9fcf36d44e4825f46a3ba7e5e175218683799b6369f5dcad4b4a0fddd0ddaa7da76f12b9e927770ec95028f5d07ae15d9999b00" +
            "000300fccccd428f5c4147ae3f851ecfeb852466666c0000041eb853fae1490ccccd028f5d028f5d0ccccd00000301051eb9028f5cfd70a44147ae2a" +
            "0a3d720f5c2a00000303b33335f9999a851eb8828f5c7f0a3d9fd70a48000008ccccd83d70a7f5c29219999a051eba051eba0000030219999a0a3d72" +
            "051eb9fae148828f5cd1000018f834890007e2d822190000085f52b800000300004000000300400000030215cff51ff51ff51a15cff51ff51ff51a15" +
            "cffff8000003000003000003000321007c070a88300800603a580080500000030000030000030120c07d0000200000030005301c004004000209007f" +
            "c000450b0100000300923bfc1a80"

        const val CURVES_COLORS = """
            153 512 512  8776 10304 10648
            81 647 603  9400 2608 1308
            114 407 605  0 10160 2394
            73 465 396  0 0 10448
            130 487 626  8880 10296 2310
            139 435 488  0 10200 10680
            115 639 465  9392 2476 10536
            123 536 537  8280 8192 7508
            450 512 512  29504 30752 30944
            290 804 765  29808 6096 1277
            366 289 736  0 30192 6512
            268 355 245  0 8052 29664
            399 449 772  29904 30560 4052
            422 361 465  0 30480 30832
            372 787 417  29792 8968 30608
            390 560 563  28096 26352 24480
            594 512 512  39327 40479 40607
            408 846 827  39903 0 0
            497 257 778  16512 39967 6188
            382 308 199  0 14720 39231
            534 437 815  39999 40319 0
            563 343 460  0 40255 40511
            506 828 405  39743 11680 40447
            527 566 570  37887 35711 33471
            769 512 512  50559 51551 51583
            563 872 885  51967 0 0
            664 235 812  30160 51551 0
            534 263 163  0 23328 50911
            703 427 849  51743 51679 0
            736 333 457  0 51487 51647
            675 856 398  51359 0 51871
            698 569 575  49375 46847 44319
            628 638 518  45663 40159 42879
            256 329 464  0 19312 19408
            344 325 327  0 22512 31424
            767 574 403  50847 47999 56639
            363 706 674  31760 21648 16992
            656 467 509  41215 45215 44639
            536 332 534  0 39551 35135
            246 667 333  17888 0 25216
            248 507 684  19152 18480 6756
            195 607 410  13496 7912 18288
            190 439 345  0 9288 20384
            721 456 379  42143 47103 54559
            51 332 395  0 2526 8824
            350 553 708  28176 24896 12856
            689 406 557  40767 48799 44127
            711 348 656  41087 51903 39711
            335 627 439  24064 18800 26688
            499 514 350  30480 30320 41567
            595 644 505  43423 37631 41375
            329 695 460  25536 16656 25488
            681 478 460  42335 45919 48543
            310 331 420  0 22336 25088
            215 332 529  0 17264 13552
            368 317 371  0 25584 31184
"""
    }
}
