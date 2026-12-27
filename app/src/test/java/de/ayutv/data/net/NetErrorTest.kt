package de.ayutv.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class NetErrorTest {
    @Test
    fun technicalMessagesBecomePlainWords() {
        assertEquals("Der Server ist nicht erreichbar", NetError.tell(ConnectException("Failed to connect to line.anbieter-eins.tv/198.51.100.4:80")))
        assertEquals("Adresse nicht gefunden. Gibt es Internet, und stimmt sie?", NetError.tell(IOException("x", UnknownHostException("line.anbieter-eins.tv"))))
        assertEquals("Der Server antwortet nicht", NetError.tell(SocketTimeoutException("timeout")))
        assertEquals("Der Server antwortet nicht", NetError.tell(SocketTimeoutException("Read timed out")))
        assertEquals("Keine Internetverbindung", NetError.tell(ConnectException("connect failed: ENETUNREACH (Network is unreachable)")))
        assertEquals("Der Server hat die Verbindung getrennt", NetError.tell(SocketException("Connection reset")))
        assertEquals("Der Server hat die Verbindung getrennt", NetError.tell(IOException("unexpected end of stream on http://line.anbieter-eins.tv:80/...")))
        assertEquals("Unerwarteter Fehler (IllegalStateException)", NetError.tell(IllegalStateException()))
    }

    @Test
    fun ownMessagesStay() {
        assertEquals("HTTP 403", NetError.tell(IOException("HTTP 403")))
        val chain = ProxyChain.ChainException(1, ProxyChain.Reason.TIMEOUT, "Proxy 2 nicht erreichbar")
        assertEquals("Proxy 2 nicht erreichbar", NetError.tell(ConnectException("Failed to connect to /127.0.0.1:1080").apply { initCause(chain) }))
        assertFalse(NetError.tell(IOException("Kein Zugang zu http://line.anbieter-eins.tv:8080/get.php?username=ich&password=geheim")).contains("geheim"))
    }
}
