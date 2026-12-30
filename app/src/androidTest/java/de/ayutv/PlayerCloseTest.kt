package de.ayutv

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.player.PlayerActivity
import de.ayutv.player.VodRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Zurück aus dem Player: Die App steht dabei nie. Bis 0.75.0 blieb sie auf Android 11 selten 4–5 s stehen, wenn sich am Fenster des
 * Players noch etwas änderte, während die Menüs dahinter erst zeichneten (PlayerActivity.holdLastPicture). Hier kommt genau das jedes
 * Mal vor: Die Menüs zeigen ihr erstes Bild erst, nachdem der Player etliche Male neue Angaben und Bilder verlangt hat.
 */
@RunWith(AndroidJUnit4::class)
class PlayerCloseTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val main = Handler(Looper.getMainLooper())
    private var playlist = 0L

    @Before
    fun setUp() = runBlocking {
        inst.setInTouchMode(false)
        CrashReport.takePending(app)
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true, onlineSubtitles = false) }
        // Die Adressen gibt es nicht (Netz für Beispiele): Für das Schließen zählt nur die Bildfläche, und die ist auch ohne Bild da.
        playlist = app.container.playlists.add(PlaylistEntity(name = "Klein", type = PlaylistType.M3U, url = "http://203.0.113.50/liste.m3u", epgUrl = null))
    }

    @After
    fun tearDown() = runBlocking {
        PlayerActivity.handoverForTest = false
        app.container.playlists.delete(playlist)
        app.container.db.history().clear()
    }

    private fun waitFor(ms: Long, every: Long = 50, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (check()) return true
            Thread.sleep(every)
        }
        return check()
    }

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        inst.runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private val front get() = app.container.foreground?.get()

    @Test
    fun closingNeverBlocksTheApp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var menus: MainActivity
            scenario.onActivity { menus = it }
            assertTrue("Menüs kommen nicht nach vorn", waitFor(60_000) { onMain { front === menus && menus.hasWindowFocus() } })
            for (behind in listOf(false, true, false)) {
                // Einmal sind die Menüs hinter dem schließenden Player schon zu sehen, wie auf dem Fernseher (ScreenHandover).
                PlayerActivity.handoverForTest = behind
                onMain { front!!.startActivity(PlayerActivity.vodIntent(app, VodRequest("test:vod:zu", HistoryKind.VOD, "Testfilm (2020)", null, null, "http://203.0.113.50/film.mkv"))) }
                assertTrue("Player öffnet nicht", waitFor(60_000) { onMain { (front as? PlayerActivity)?.let { it.hasWindowFocus() && it.window.decorView.picture()?.holder?.surface?.isValid == true } == true } })
                val player = onMain { front as PlayerActivity }
                Thread.sleep(1_500)
                // Ohne Vorgabe an den Fernseher schließt der Player auch dort sofort, erst danach zeichnen die Menüs.
                if (!behind) onMain { player.window.attributes = player.window.attributes.apply { preferredDisplayModeId = 0; preferredRefreshRate = 0f } }
                val busy = Busy(player, menus)
                onMain { app.registerActivityLifecycleCallbacks(busy); player.finish() }
                val stall = Stall()
                val back = waitFor(20_000) { front === menus && onMain { menus.hasWindowFocus() } }
                val longest = stall.end()
                onMain { app.unregisterActivityLifecycleCallbacks(busy) }
                Log.i(TAG, "Menüs dahinter=$behind: zurück=$back, ${busy.pictures} Bilder nach dem Anhalten verlangt, App stand höchstens $longest ms")
                assertTrue("Menüs kommen nach dem Player nicht wieder", back)
                assertTrue("App stand $longest ms", longest < BLOCKED_MS)
                // Sind die Menüs schon zu sehen, ist der Player gleich weg.
                assertTrue("Prüfung greift nicht: nur ${busy.pictures} Bilder verlangt", behind || busy.pictures >= PICTURES)
                assertTrue("Player schließt nicht", waitFor(15_000) { player.isDestroyed })
            }
        }
    }

    /**
     * Der eigene Decoder (FFmpeg) zeichnet in einem eigenen Thread. Verlässt man einen Film, während gerade sein erstes Bild kommt, darf
     * er nach dem Verschwinden der Bildfläche nichts mehr zeichnen: Am 30.12. war genau das die letzte Meldung („swapBuffers: EGL_BAD_SURFACE“)
     * vor einem Neustart des ganzen Emulators. Jede Runde wird etwas später verlassen, vom Anlegen des Decoders bis in den laufenden Film.
     */
    @Test
    fun ownDecoderLetsGoOfThePicture() {
        val before = lostPictures()
        val late = java.util.concurrent.ConcurrentLinkedQueue<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var menus: MainActivity
            scenario.onActivity { menus = it }
            assertTrue("Menüs kommen nicht nach vorn", waitFor(60_000) { onMain { front === menus && menus.hasWindowFocus() } })
            for (round in 0 until ROUNDS) {
                PlayerActivity.handoverForTest = round % 2 == 1
                onMain { front!!.startActivity(PlayerActivity.vodIntent(app, VodRequest("test:vod:eigen$round", HistoryKind.VOD, "Eigener Decoder $round", null, null, FILM))) }
                assertTrue("Der eigene Decoder startet nicht (Runde $round)", waitFor(60_000, 5) { drawer() != null })
                Thread.sleep(round * STEP_MS)
                val player = onMain { front as PlayerActivity }
                val surface = onMain { player.window.decorView.picture() }
                assertTrue("Keine Bildfläche (Runde $round)", surface != null)
                var destroyed = false
                onMain {
                    // Nach dem Player angemeldet, also nach ihm an der Reihe: Ist er fertig, darf niemand mehr zeichnen.
                    surface!!.holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = Unit
                        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                        override fun surfaceDestroyed(h: SurfaceHolder) {
                            destroyed = true
                            val at = drawer()?.stackTrace.orEmpty().map { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                            if (at.any { it.startsWith("GlYuvRenderer.") || it.endsWith("SoftVideo.show") }) late += "Runde $round: ${at.take(8).joinToString(" < ")}"
                        }
                    })
                    player.finish()
                }
                val stall = Stall()
                val back = waitFor(20_000) { front === menus && onMain { menus.hasWindowFocus() } }
                val closed = waitFor(15_000) { player.isDestroyed }
                val longest = stall.end()
                Log.i(TAG, "Eigener Decoder, Runde $round: verlassen nach ${round * STEP_MS} ms, zurück=$back, Bildfläche weg=${onMain { destroyed }}, App stand höchstens $longest ms")
                assertTrue("Menüs kommen nach dem Player nicht wieder (Runde $round)", back)
                assertTrue("Player schließt nicht (Runde $round)", closed)
                assertTrue("Prüfung greift nicht: Bildfläche blieb da (Runde $round)", waitFor(5_000) { onMain { destroyed } })
                assertTrue("App stand $longest ms (Runde $round)", longest < BLOCKED_MS)
            }
        }
        Thread.sleep(500)
        val lost = lostPictures() - before
        assertTrue("Zeichnet noch, obwohl die Bildfläche weg ist: ${late.joinToString(" | ")}", late.isEmpty())
        assertTrue("$lost Bilder in eine verschwundene Bildfläche gezeichnet", lost <= 0)
    }

    private fun drawer(): Thread? = Thread.getAllStackTraces().keys.firstOrNull { it.name == "dna-soft-present" }

    /** So oft hat die Grafik in dieser App schon ein Bild ohne Bildfläche abgelehnt. */
    private fun lostPictures(): Int = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "brief", "*:E")).inputStream.bufferedReader()
        .useLines { lines -> lines.count { "EGL_BAD_SURFACE" in it } }

    private fun View.picture(): SurfaceView? = when (this) {
        is SurfaceView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).picture() }
        else -> null
    }

    /** Ab dem Anhalten des Players: Seine Fensterangaben ändern sich ständig und verlangen neue Bilder, erst nach [PICTURES] zeichnen die Menüs. */
    private inner class Busy(private val player: PlayerActivity, private val menus: MainActivity) : Application.ActivityLifecycleCallbacks {
        var pictures = 0

        override fun onActivityPaused(activity: Activity) {
            if (activity !== player || !player.isFinishing) return
            val until = System.nanoTime() + SLOW_MS * 1_000_000
            main.post(object : Runnable {
                override fun run() {
                    if (player.isDestroyed || pictures >= PICTURES || System.nanoTime() > until) return
                    player.window.attributes = player.window.attributes.apply { screenBrightness = 0.5f + pictures % 10 * 0.01f }
                    player.window.decorView.invalidate()
                    pictures++
                    main.postDelayed(this, 20)
                }
            })
            // So lange bleibt der Player zu sehen, wie auf einem beschäftigten Stick.
            menus.window.decorView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (pictures < PICTURES && System.nanoTime() < until) return false
                    menus.window.decorView.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
            })
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    /** Misst, wie lange der Hauptthread am Stück nicht drankommt, und zeigt, woran er dann wartet. */
    private inner class Stall {
        @Volatile private var over = false
        @Volatile private var longest = 0L
        private val watcher = Thread {
            while (!over) {
                val from = System.nanoTime()
                val answered = java.util.concurrent.CountDownLatch(1)
                main.post { answered.countDown() }
                var told = false
                while (!answered.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (told || System.nanoTime() - from < 1_500_000_000L) continue
                    told = true
                    Log.i(TAG, "wartet: " + Looper.getMainLooper().thread.stackTrace.take(8).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" })
                }
                longest = maxOf(longest, (System.nanoTime() - from) / 1_000_000)
                Thread.sleep(20)
            }
        }.apply { start() }

        fun end(): Long {
            over = true
            watcher.join()
            return longest
        }
    }

    private companion object {
        const val TAG = "AyuSchluss"
        const val PICTURES = 8
        const val SLOW_MS = 8_000L

        /** AVI mit XviD: Das dekodiert die App immer selbst. */
        const val FILM = "http://10.0.2.2:8000/movie/test/test/3001.avi"
        const val ROUNDS = 14
        const val STEP_MS = 40L

        /** Der Zeichen-Faden wartet 4 s auf ein freies Bild, bevor er aufgibt. */
        const val BLOCKED_MS = 3_000L
    }
}
