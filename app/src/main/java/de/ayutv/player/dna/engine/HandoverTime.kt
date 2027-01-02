package de.ayutv.player.dna.engine

/**
 * So lange braucht ein fertig dekodiertes Bild noch, bis es zum Zeigen bereitliegt: umkopieren, umrechnen, zeichnen. Bis 0.80.5 rechnete das niemand
 * mit: Ein Bild galt als pünktlich und kam bei vollem Prozessor (4K) doch bis 14 ms nach seinem Ton.
 *
 * Gemeint ist nicht der Mittelwert, denn dann käme jedes zweite knappe Bild zu spät. Von den letzten sechzehn dauerten nur zwei länger.
 */
class HandoverTime {
    private val took = LongArray(KEPT)
    private val sorted = LongArray(KEPT)
    private var count = 0

    /** µs, 0 = noch nicht bekannt. */
    @Volatile var us = 0L
        private set

    /** So lange dauert es gewöhnlich (die mittlere Zeit); dauerten die letzten [NEWLY] alle länger, gleich die kürzeste davon. 0 = noch nicht bekannt. */
    @Volatile var usualUs = 0L
        private set
    private val newest = LongArray(NEWLY)
    private var fresh = 0

    /**
     * Immer vom selben Thread. [newMemory] = dafür musste erst Speicher angelegt werden. Das gilt für die ersten Bilder, bis genug davon im Umlauf sind, und dauert ein
     * Vielfaches: Auf dem gebremsten Testgerät hieß es danach, jedes Bild brauche noch 173 statt 30 ms. Alle galten als zu spät, und das Bild sprang eine ganze Sekunde weit
     * (Gerätetest 02.01., `bild3`: 4 von 50 Bildern in der ersten Sekunde). Diese zählen nicht, außer es werden nie weniger.
     */
    fun add(tookUs: Long, newMemory: Boolean = false) {
        if (newMemory && ++fresh <= KEPT) return
        took[count % KEPT] = tookUs
        count = if (count == 2 * KEPT - 1) KEPT else count + 1
        val n = minOf(count, KEPT)
        took.copyInto(sorted, 0, 0, n)
        sorted.sort(0, n)
        // Das allererste legt noch Speicher an und dauert ein Vielfaches.
        us = if (n < 3) 0L else sorted[n - 1 - maxOf(1, n / 8)]
        newest.copyInto(newest, 0, 1)
        newest[NEWLY - 1] = tookUs
        usualUs = if (n < 2) 0L else maxOf(sorted[(n - 1) / 2], newest.min())
    }

    private companion object {
        const val KEPT = 16
        const val NEWLY = 3
    }
}
