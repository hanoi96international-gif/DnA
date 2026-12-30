package de.ayutv.desktop.data

import de.ayutv.data.net.OnlyEncrypted
import de.ayutv.data.net.Shield
import de.ayutv.data.net.VpnGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Das Schutzschild ändert unter Windows genau die Einstellungen, die es nennt. */
class ShieldTest {
    @Test
    fun oneButtonSwitchesEverythingOn() {
        val off = UserData(secureDns = false, vpnGuard = VpnGuard.OFF, wipeOnClose = false, proxy = ProxySettings(mode = "SELECTED", scope = "SELECTED", host = "p", subtitles = false))
        val full = off.withShield(Shield.raised(off.shield, Shield.parts(off.shield, emptyList()))!!)
        assertEquals(OnlyEncrypted.ON, full.encryption)
        assertTrue(full.secureDns && full.wipeOnClose && full.proxy.subtitles)
        assertEquals(VpnGuard.AUTO, full.vpnGuard)
        assertEquals("ALL", full.proxy.mode)
        assertEquals("ALL", full.proxy.scope)
        assertEquals("Vollständig", Shield.label(Shield.parts(full.shield, emptyList())))
        // Ohne Proxy bleibt an ihm alles, wie es war.
        val none = off.copy(proxy = off.proxy.copy(mode = "OFF"))
        assertEquals(none.proxy, none.withShield(Shield.raised(none.shield, Shield.parts(none.shield, emptyList()))!!).proxy)
    }
}
