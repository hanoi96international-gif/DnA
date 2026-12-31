package de.ayutv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LoadAheadTest {
    private val loaded = Collections.synchronizedList(ArrayList<String>())

    /** Die nächste Quelle kommt an, während die jetzige noch eingelesen wird, und wird danach nicht noch einmal geholt. */
    @Test
    fun theNextOneArrivesWhileTheCurrentIsBeingRead() {
        val arrived = CountDownLatch(1)
        val ahead = LoadAhead { url -> loaded += url; if (url == "zwei") arrived.countDown(); "Datei $url" }
        assertEquals("Datei eins", ahead.take("eins"))
        ahead.begin("zwei")
        // Hier liest der Aufrufer „eins“ ein.
        assertTrue("„zwei“ wartet, bis „eins“ fertig ist", arrived.await(5, TimeUnit.SECONDS))
        assertEquals("Datei zwei", ahead.take("zwei"))
        assertEquals("Datei drei", ahead.take("drei"))
        assertEquals(listOf("eins", "zwei", "drei"), loaded)
    }

    /** Ein Fehler kommt dort an, wo die Quelle gebraucht wird, und zwar derselbe: Daran hängt, ob sie eine Pause bekommt. */
    @Test
    fun failuresAreReportedWhenTheSourceIsNeeded() {
        val refused = IOException("HTTP 404")
        val ahead = LoadAhead<String> { url -> if (url == "weg") throw refused else url }
        ahead.begin("weg")
        assertEquals("andere", ahead.take("andere"))
        assertEquals(refused, assertThrows(IOException::class.java) { ahead.take("weg") })
        // Danach ist wieder Platz für das Nächste.
        ahead.begin("gut")
        assertEquals("gut", ahead.take("gut"))
    }

    @Test
    fun onlyOneAtATime() {
        val go = CountDownLatch(1)
        val ahead = LoadAhead { url -> loaded += url; if (url == "zwei") go.await(5, TimeUnit.SECONDS); url }
        ahead.begin("zwei")
        ahead.begin("drei")
        go.countDown()
        assertEquals("zwei", ahead.take("zwei"))
        assertEquals(listOf("zwei"), loaded)
    }

    /** Abgebrochen oder nicht gebraucht: Danach läuft nichts weiter, sonst schrieben zwei in dieselbe Datei. */
    @Test
    fun closingEndsWhatNobodyNeeds() {
        val began = CountDownLatch(1)
        val connection = CountDownLatch(1)
        var over = false
        val ahead = LoadAhead(abort = connection::countDown) { url ->
            began.countDown()
            // Wie das Lesen aus einer Verbindung, das nur ihr Kappen beendet.
            while (true) try { if (connection.await(5, TimeUnit.SECONDS)) break } catch (_: InterruptedException) {}
            over = true
            url
        }
        ahead.begin("zwei")
        assertTrue(began.await(5, TimeUnit.SECONDS))
        ahead.close()
        assertTrue("lädt weiter", over)
        ahead.close()
        assertFalse(connection.count > 0)
    }
}
