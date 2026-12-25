package de.ayutv.data.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Wann sich die App nach einem Update übersetzt und wann ihr alter Prozess endet. */
class SelfCompileTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var visible = false
    @Volatile private var filmOpen = false
    private val translated = AtomicInteger()
    private val ended = CountDownLatch(1)
    private val started = CountDownLatch(1)
    private val finish = CountDownLatch(1)

    @Before fun fresh() = SelfCompile.reset()

    @After fun close() {
        finish.countDown()
        scope.cancel()
        SelfCompile.reset()
    }

    private fun compile(quietMs: Long = 60_000, works: Boolean = true) = SelfCompile(
        scope, quiet = { !visible }, canEnd = { !filmOpen }, end = { ended.countDown() }, quietMs = quietMs, soonMs = 50,
    ) {
        translated.incrementAndGet()
        started.countDown()
        finish.await(5, TimeUnit.SECONDS)
        works
    }

    private fun hasEnded(ms: Long) = ended.await(ms, TimeUnit.MILLISECONDS)

    @Test fun nachDemUpdateSofortUndOhneWarten() {
        val c = compile()
        c.onHidden()
        c.onUpdated()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        finish.countDown()
        // Niemand hat sie inzwischen geöffnet: Der nächste Start benutzt schon den schnellen Code.
        assertTrue(hasEnded(2_000))
    }

    @Test fun offenBleibtSieOffenUndWechseltErstNachDemVerlassen() {
        val c = compile()
        c.onHidden()
        c.onUpdated()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        visible = true
        c.onVisible()
        finish.countDown()
        assertFalse("Beim Benutzen beendet", hasEnded(400))
        assertTrue(SelfCompile.fresh)
        visible = false
        c.onHidden()
        assertTrue("Nach dem Verlassen nicht gewechselt", hasEnded(2_000))
        assertEquals(1, translated.get())
    }

    @Test fun beiAngehaltenemFilmEndetSieNicht() {
        filmOpen = true
        finish.countDown()
        val c = compile()
        c.onUpdated()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertFalse(hasEnded(400))
        filmOpen = false
        c.onHidden()
        assertTrue(hasEnded(2_000))
    }

    @Test fun ohneMeldungDesUpdatesErstInRuheUndNurEinmalZugleich() {
        finish.countDown()
        val c = compile(quietMs = 100)
        visible = true
        c.onHidden()
        assertFalse("Während jemand zusieht", started.await(400, TimeUnit.MILLISECONDS))
        visible = false
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertTrue(hasEnded(2_000))
        assertEquals(1, translated.get())
    }

    @Test fun lehntDasGeraetAbLaeuftSieWeiter() {
        finish.countDown()
        val c = compile(works = false)
        c.onUpdated()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertFalse(hasEnded(400))
        assertFalse(SelfCompile.fresh)
    }
}
