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
    private fun fullStops() = ManagementFactory.getGarbageCollectorMXBeans().first { it.name == "G1 Old Generation" }.collectionCount

    @Test
    fun cleaningUpDoesNotStopThePicture() {
        // Wie ein älteres Grafikobjekt: schon aus dem jungen Speicher heraus, erst das gründliche Aufräumen findet es.
        val freed = CountDownLatch(1)
        var old: Any? = ByteArray(64)
        Cleaner.create().register(old!!) { freed.countDown() }
        repeat(20) { Array(200) { ByteArray(1_000_000) }.size }
        val before = fullStops()
        @Suppress("UNUSED_VALUE")
        old = null
        System.gc()
        assertTrue(freed.await(10, TimeUnit.SECONDS), "Das Objekt blieb liegen.")
        assertEquals(before, fullStops(), "Beim Aufräumen stand alles.")
    }
}
