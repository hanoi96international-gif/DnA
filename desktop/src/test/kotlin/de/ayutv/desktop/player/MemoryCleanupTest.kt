package de.ayutv.desktop.player

import java.lang.management.ManagementFactory
import java.lang.ref.Cleaner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Die Zeichenbibliothek lässt alle 30 s den Speicher aufräumen, solange Bilder laufen (Skiko, FrameWatcher). Die Wiedergabe darf davon nicht stehen bleiben, und
 * ihre Grafikobjekte müssen trotzdem frei werden. Die Tests laufen mit denselben Einstellungen wie die App (build.gradle.kts).
 */
class MemoryCleanupTest {
    /** So oft stand alles, bis der ganze Speicher durchsucht war. */
    private fun fullStops() = runs("G1 Old Generation")
    private fun runs(name: String) = ManagementFactory.getGarbageCollectorMXBeans().first { it.name == name }.collectionCount

    @Volatile private var sink: Any? = null

    /**
     * Danach liegt alles bisher Angelegte im alten Speicher: Spätestens nach [OLD_AFTER] Läufen zieht jedes Objekt dorthin um. Bis 0.81.0 zählte der Test
     * seinen Müll statt der Läufe. Waren es genau 15, lag das Objekt schon drüben und sein Beobachter noch nicht, und dann findet es erst das nächste Aufräumen
     * (nachgestellt: bei 15 Läufen in 10 von 10 Fällen, sonst nie). In der App folgt das 30 s später, hier war der Test selten rot.
     */
    private fun growOld() {
        val until = runs("G1 Young Generation") + OLD_AFTER + 2
        while (runs("G1 Young Generation") < until) repeat(200) { sink = ByteArray(10_000) }
    }

    @Test
    fun cleaningUpDoesNotStopThePicture() {
        // Wie ein älteres Grafikobjekt: schon aus dem jungen Speicher heraus, erst das gründliche Aufräumen findet es.
        val freed = CountDownLatch(1)
        var old: Any? = ByteArray(64)
        Cleaner.create().register(old!!) { freed.countDown() }
        growOld()
        val before = fullStops()
        @Suppress("UNUSED_VALUE")
        old = null
        System.gc()
        assertTrue(freed.await(10, TimeUnit.SECONDS), "Das Objekt blieb liegen.")
        assertEquals(before, fullStops(), "Beim Aufräumen stand alles.")
    }

    private companion object {
        /** So viele Läufe übersteht ein Objekt höchstens im jungen Speicher (-XX:MaxTenuringThreshold, mehr kennt Java nicht). */
        const val OLD_AFTER = 15
    }
}
