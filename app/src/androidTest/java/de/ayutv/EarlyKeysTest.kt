package de.ayutv

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.player.PlayerActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tasten gleich nach dem Start eines Senders, mit 3000 Sendern: Die Senderliste lädt noch, wenn das Bild schon läuft. ▲ gilt trotzdem
 * (Rundgang 25.12.: Tastendruck verfiel), und in der geöffneten Senderliste ist der laufende Sender markiert.
 */
@RunWith(AndroidJUnit4::class)
class EarlyKeysTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private var playlist = 0L
    private lateinit var list: List<ChannelEntity>

    @Before
    fun setUp() = runBlocking {
        // Bedient wird mit der Fernbedienung. Ein frisch gestartetes Testgerät gilt bis zur ersten Taste als Touch-Gerät: Dort markiert
        // Android nichts, und die Liste wird hier ohne Taste geöffnet (Lauf 25.12.: „berührmodus=true“).
        inst.setInTouchMode(false)
        val base = "http://10.0.2.2:8000"
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
        playlist = app.container.playlists.add(
            PlaylistEntity(name = "Groß", type = PlaylistType.M3U, url = "$base/playlist_big.m3u", epgUrl = "$base/epg_big.xml.gz")
        )
        app.container.playlists.sync(playlist)
        list = app.container.content.zapList(null, false, merge = app.container.settings.current().mergeVariants)
        assertTrue("nur ${list.size} Sender", list.size >= 3000)
    }

    @After
    fun tearDown() = runBlocking { app.container.playlists.delete(playlist) }

    private fun waitFor(ms: Long, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (check()) return true
            Thread.sleep(100)
        }
        return check()
    }

    private fun <T> ActivityScenario<PlayerActivity>.read(block: (PlayerActivity) -> T): T {
        var value: Result<T>? = null
        onActivity { value = Result.success(block(it)) }
        return value!!.getOrThrow()
    }

    /** Sobald der Sender anläuft (vorher nimmt der Player keine Taste an): auf dem Hauptthread nachsehen, sonst ist die Liste schon da. */
    private fun ActivityScenario<PlayerActivity>.asSoonAsStarted(press: (PlayerActivity) -> Unit): Boolean? {
        var listMissing: Boolean? = null
        onActivity { a ->
            val handler = Handler(Looper.getMainLooper())
            handler.post(object : Runnable {
                override fun run() {
                    if (a.current == null && !a.isFinishing) { handler.postDelayed(this, 2); return }
                    listMissing = a.channels.isEmpty()
                    press(a)
                }
            })
        }
        waitFor(20_000) { listMissing != null }
        return listMissing
    }

    @Test
    fun zapBeforeTheListIsLoaded() {
        val first = list.size / 2
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, list[first].key, null)).use { scenario ->
            val early = scenario.asSoonAsStarted { it.remoteZap(+1) }
            val zapped = waitFor(20_000) { scenario.read { it.current?.key } == list[first + 1].key }
            Log.i(TAG, "umschalten: liste_lud_noch=$early umgeschaltet=$zapped jetzt=${scenario.read { it.current?.name }} erwartet=${list[first + 1].name}")
            assertTrue("Tastendruck vor dem Laden der Senderliste verfallen", zapped)
        }
    }

    /** Liste öffnen (gleich beim Anlaufen oder wenn alles läuft): Der laufende Sender ist markiert, ▲ führt zum Sender davor. */
    private fun openList(name: String, early: Boolean) {
        val last = list.last()
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, last.key, null)).use { scenario ->
            if (!early) {
                assertTrue("Senderliste lädt nicht", waitFor(20_000) { scenario.read { it.channels.isNotEmpty() && it.current != null } })
                Thread.sleep(4_000)
            }
            val opened = System.currentTimeMillis()
            val missing = scenario.asSoonAsStarted { it.openChannelList() }
            waitFor(20_000) { scenario.read { it.channels.isNotEmpty() } }
            var focused = ""
            val marked = waitFor(8_000) { number(last) in inst.focusedText().also { focused = it } }
            val ms = System.currentTimeMillis() - opened
            val state = scenario.read { a ->
                "offen=${a.overlay} fensterfokus=${a.hasWindowFocus()} berührmodus=${a.window.decorView.isInTouchMode} ansicht=${a.currentFocus?.javaClass?.simpleName}"
            }
            Log.i(TAG, "$name: lud_noch=$missing markiert=$marked nach $ms ms, fokus=$focused erwartet=${last.name} $state")
            assertTrue("$name: Laufender Sender nicht markiert ($focused, $state)", marked)
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
            val before = list[list.size - 2]
            val moved = waitFor(4_000) { number(before) in inst.focusedText().also { focused = it } }
            Log.i(TAG, "$name: nach ▲ fokus=$focused erwartet=${before.name}")
            assertTrue("$name: ▲ führt zu „$focused“ statt „${before.name}“", moved)
        }
    }

    /** „Sender 2999 HD“ steht in der Zeile als Name und Kennzeichen: nur die Nummer vergleichen. */
    private fun number(channel: ChannelEntity) = Regex("\\d{4}").find(channel.name)!!.value

    @Test fun openedListMarksTheChannel() = openList("liste", early = false)

    @Test fun listOpenedAtTheStartMarksTheChannel() = openList("liste-früh", early = true)

    private companion object {
        const val TAG = "AyuFrueh"
    }
}
