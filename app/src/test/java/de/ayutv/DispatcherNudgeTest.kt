package de.ayutv

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Stellt den Zustand her, in dem die Bibliothek einen Auftrag liegen lässt (alle Arbeiter schlafen, einer wartet), und prüft, dass der
 * Anstoß ihn nachholt. Greift dafür in das Innere von kotlinx.coroutines 1.11: Schlägt der Test nach einer neuen Fassung mit
 * NoSuchField/NoSuchMethod fehl, ist es 1.12 oder neuer – dann gehört [DispatcherNudge] entfernt.
 */
class DispatcherNudgeTest {
    private val type = Class.forName("kotlinx.coroutines.scheduling.CoroutineScheduler")
    private val scheduler = type.getConstructor(Int::class.java, Int::class.java, Long::class.java, String::class.java)
        .newInstance(4, 16, TimeUnit.SECONDS.toNanos(60), "Test") as Executor

    @After fun close() = (scheduler as java.io.Closeable).close()

    private fun field(owner: Any, name: String): Any = owner.javaClass.getField(name).get(owner)!!

    /** Ein Auftrag, wie ihn die Bibliothek selbst einreiht, aber ohne einen Arbeiter zu wecken. */
    private fun task(block: Runnable): Any {
        val context = Class.forName("kotlinx.coroutines.scheduling.TasksKt").getField("NonBlockingContext").get(null)
        return type.methods.first { it.name == "createTask" }.invoke(scheduler, block, context)
    }

    /** Alle Arbeiter anlegen und schlafen lassen. */
    private fun warmUp(): List<Thread> {
        repeat(20) {
            val started = CountDownLatch(4)
            repeat(4) { scheduler.execute { started.countDown(); started.await(1, TimeUnit.SECONDS) } }
            started.await(2, TimeUnit.SECONDS)
        }
        val workers = field(scheduler, "workers")
        val get = workers.javaClass.getMethod("get", Int::class.java)
        val all = (1..16).mapNotNull { get.invoke(workers, it) as Thread? }
        // Schlafend: zweimal hintereinander wartet jeder.
        var calm = 0
        val end = System.nanoTime() + 5_000_000_000L
        while (calm < 5 && System.nanoTime() < end) {
            Thread.sleep(20)
            calm = if (all.all { it.state == Thread.State.TIMED_WAITING || it.state == Thread.State.WAITING }) calm + 1 else 0
        }
        assertEquals("Arbeiter schlafen nicht", 5, calm)
        return all
    }

    @Test fun holtEinenVergessenenAuftragAusDerGemeinsamenSchlange() {
        warmUp()
        repeat(20) {
            val done = CountDownLatch(1)
            val queue = field(scheduler, "globalCpuQueue")
            queue.javaClass.methods.first { it.name == "addLast" }.invoke(queue, task { done.countDown() })
            if (it == 0) assertFalse("Ohne Anstoß dürfte er nicht laufen", done.await(400, TimeUnit.MILLISECONDS))
            DispatcherNudge.nudge(scheduler)
            assertTrue("Auch nach dem Anstoß nicht gelaufen", done.await(2, TimeUnit.SECONDS))
            Thread.sleep(5)
        }
    }

    @Test fun holtEinenVergessenenAuftragAusDerSchlangeEinesArbeiters() {
        val workers = warmUp()
        assertTrue(workers.size >= 2)
        for ((i, worker) in workers.withIndex()) {
            val done = CountDownLatch(1)
            val queue = field(worker, "localQueue")
            queue.javaClass.methods.first { it.name == "add" }.invoke(queue, task { done.countDown() }, false)
            if (i == 0) assertFalse("Ohne Anstoß dürfte er nicht laufen", done.await(400, TimeUnit.MILLISECONDS))
            // Höchstens ein paar Anstöße: Der Besitzer selbst übersieht ihn, ein anderer nimmt ihn mit.
            val rounds = (1..5).firstOrNull { DispatcherNudge.nudge(scheduler); done.await(300, TimeUnit.MILLISECONDS) }
            assertTrue("Auftrag bei Arbeiter $i blieb liegen", rounds != null)
        }
    }

    @Test fun holtAuchDenAuftragDesArbeitersDerAlsErsterGewecktWird() {
        warmUp()
        repeat(12) {
            // Wer zuletzt gearbeitet hat, wird als Erster wieder geweckt. Liegt der Auftrag gerade bei ihm, muss der Anstoß einen anderen wecken.
            var last: Thread? = null
            val ran = CountDownLatch(1)
            scheduler.execute { last = Thread.currentThread(); ran.countDown() }
            assertTrue(ran.await(2, TimeUnit.SECONDS))
            Thread.sleep(10)
            val done = CountDownLatch(1)
            val queue = field(last!!, "localQueue")
            queue.javaClass.methods.first { it.name == "add" }.invoke(queue, task { done.countDown() }, false)
            Thread.sleep(5)
            DispatcherNudge.nudge(scheduler)
            assertTrue("Runde $it: Auftrag blieb nach dem Anstoß liegen", done.await(500, TimeUnit.MILLISECONDS))
        }
    }
}
