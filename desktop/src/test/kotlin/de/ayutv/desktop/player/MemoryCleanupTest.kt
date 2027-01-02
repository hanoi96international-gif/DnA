package de.ayutv.desktop.player

import com.sun.management.GarbageCollectionNotificationInfo
import java.lang.management.ManagementFactory
import java.lang.ref.Cleaner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.management.NotificationEmitter
import javax.management.NotificationListener
import javax.management.openmbean.CompositeData
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Die Zeichenbibliothek lässt alle 30 s den Speicher aufräumen, solange Bilder laufen (Skiko, FrameWatcher). Die Wiedergabe darf davon nicht stehen bleiben, und
 * ihre Grafikobjekte müssen trotzdem frei werden. Die Tests laufen mit denselben Einstellungen wie die App (build.gradle.kts).
 */
class MemoryCleanupTest {
    /** Wie lange alles stand (ms, ganze), jedes Mal. Was nebenher lief, meldet Java als „Cycles“ bzw. „Concurrent“. */
    private val stops = CopyOnWriteArrayList<Pair<String, Long>>()
    private val listener = NotificationListener { n, _ ->
        if (n.type == GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION) GarbageCollectionNotificationInfo.from(n.userData as CompositeData).let {
            if ("Cycles" !in it.gcName) stops += "${it.gcName}, ${it.gcAction}" to it.gcInfo.duration
        }
    }
    private val beans = ManagementFactory.getGarbageCollectorMXBeans().filterIsInstance<NotificationEmitter>().onEach { it.addNotificationListener(listener, null, null) }

    @Volatile private var sink: Any? = null
    /** Wie Listen mit Sendern und Filmen: viele kleine Objekte, die aufeinander zeigen. */
    private var lists: Any? = null

    @AfterTest
    fun tearDown() = beans.forEach { it.removeNotificationListener(listener) }

    /** Objekte, die schon eine Weile leben, findet erst das gründliche Aufräumen. */
    private fun growOld() = repeat(5) {
        repeat(20_000) { sink = ByteArray(10_000) }
        System.gc()
    }

    @Test
    fun cleaningUpDoesNotStopThePicture() {
        lists = List(150_000) { n -> List(6) { "Sender $n/$it" } }
        // Wie ein älteres Grafikobjekt.
        val freed = CountDownLatch(1)
        var old: Any? = ByteArray(64)
        Cleaner.create().register(old!!) { freed.countDown() }
        growOld()
        @Suppress("UNUSED_VALUE")
        old = null
        stops.clear()
        repeat(10) {
            // Zwischen zwei Mal Aufräumen ändert sich viel, wie in der App.
            lists = (lists as List<*>).mapIndexed { n, it -> if (n % 5 == 0) List(6) { "Film $n/$it" } else it }
            System.gc()
        }
        assertTrue(freed.await(10, TimeUnit.SECONDS), "Das Objekt blieb liegen.")
        // Die Meldungen kommen auf einem eigenen Faden.
        Thread.sleep(300)
        val sorted = stops.map { it.second }.sorted()
        println("Aufgeräumt: ${sorted.size} Halte, der längste $sorted")
        assertTrue(sorted.isNotEmpty(), "Java meldet keine Halte.")
        // Ein Bild kommt alle 20 ms, und sein Ton wartet höchstens 10. Einer von zehn darf länger sein: Auf einem Prüfrechner mit anderen Programmen kommt das vor.
        assertTrue(sorted[sorted.size * 9 / 10] <= 1, "Beim Aufräumen stand alles: $stops")
    }
}
