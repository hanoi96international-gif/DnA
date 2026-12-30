package de.ayutv.data.net

import de.ayutv.data.AppSettings
import de.ayutv.data.net.ProviderTls.State
import de.ayutv.data.net.ProviderTls.Status
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Das Schutzschild schaltet alles ein, was keinen Sender sperrt, und sagt offen, was lesbar bleibt. */
class ShieldTest {
    private val closed = Shield.Way("Zuhause", Status(State.ENCRYPTED), playsOn = true)
    private val open = Shield.Way("Anbieter", Status(State.LISTS_ONLY, "kann kein HTTPS"), playsOn = false)
    private val nothing = AppSettings(
        secureDns = false, vpnGuard = VpnGuard.OFF, wipeOnClose = false,
        proxyMode = ProxyMode.SELECTED, proxyScope = ProxyMode.SELECTED, proxyStreams = false, proxySubtitles = false,
    )

    private val vpn = ProviderTls.pathEncrypted
    @Before fun start() = AppProxy.configure(ProxyConfig(), emptySet())
    @After fun stop() { ProviderTls.pathEncrypted = vpn }

    @Test
    fun oneButtonSwitchesEverythingOn() {
        val parts = Shield.parts(nothing.shield, listOf(closed))
        assertEquals("1 von 6", Shield.label(parts))
        val full = nothing.withShield(Shield.raised(nothing.shield, parts)!!)
        assertEquals(OnlyEncrypted.ON, full.encryption)
        assertTrue(full.secureDns && full.wipeOnClose && full.proxyStreams && full.proxySubtitles)
        assertEquals(VpnGuard.AUTO, full.vpnGuard)
        assertEquals(ProxyMode.ALL, full.proxyMode)
        assertEquals(ProxyMode.ALL, full.proxyScope)
        val after = Shield.parts(full.shield, listOf(closed))
        assertEquals("Vollständig", Shield.label(after))
        assertNull(Shield.raised(full.shield, after))
        // Alles andere bleibt, wie es war.
        assertEquals(nothing, full.copy(
            onlyEncrypted = false, secureDns = false, vpnGuard = VpnGuard.OFF, wipeOnClose = false,
            proxyMode = ProxyMode.SELECTED, proxyScope = ProxyMode.SELECTED, proxyStreams = false, proxySubtitles = false,
        ))
    }

    /** Können die Server mit den Videos kein HTTPS, sperrte „Nur verschlüsselt“ die Sender: Das macht die Taste nie, und „vollständig“ heißt es auch nicht. */
    @Test
    fun noChannelIsBlockedAndTheGapIsNamed() {
        val parts = Shield.parts(nothing.shield, listOf(closed, open))
        val full = nothing.withShield(Shield.raised(nothing.shield, parts)!!)
        assertEquals(OnlyEncrypted.OFF, full.encryption)
        val after = Shield.parts(full.shield, listOf(closed, open))
        assertEquals("6 von 7", Shield.label(after))
        assertTrue(after.first().text, "„Anbieter“" in after.first().text)
        val way = after.last()
        assertFalse(way.good)
        assertTrue(way.text, "lesbar" in way.text)
        assertNull("das kann die App nicht einschalten", way.fix)
    }

    /** Ohne Proxy gibt es dazu keine Zeile, und die Taste schaltet auch keinen ein. */
    @Test
    fun withoutProxyNothingIsClaimed() {
        val off = nothing.copy(proxyMode = ProxyMode.OFF)
        val parts = Shield.parts(off.shield, emptyList())
        assertTrue(parts.none { "Proxy" in it.title })
        val full = off.withShield(Shield.raised(off.shield, parts)!!)
        assertEquals(ProxyMode.OFF, full.proxyMode)
        assertEquals(ProxyMode.SELECTED, full.proxyScope)
    }

    /** Trägt ein VPN alles, sperrt „Nur verschlüsselt“ nichts, auch wenn der Anbieter kein HTTPS kann. */
    @Test
    fun withVpnItCanBeForced() {
        val url = "http://anbieter.example/get.php"
        ProviderTls.pathEncrypted = { false }
        assertFalse(Shield.way("A", url, emptyList()).playsOn)
        ProviderTls.pathEncrypted = { true }
        val way = Shield.way("A", url, emptyList())
        assertTrue(way.playsOn)
        assertEquals(OnlyEncrypted.ON, Shield.raised(nothing.shield, Shield.parts(nothing.shield, listOf(way)))!!.encryption)
    }
}
