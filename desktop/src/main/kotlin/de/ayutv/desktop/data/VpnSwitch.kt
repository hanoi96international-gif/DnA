package de.ayutv.desktop.data

import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.VpnGuard
import de.ayutv.data.security.writeSealed
import de.ayutv.desktop.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.net.InetAddress

/**
 * Notschalter für das VPN auf dem PC, wie auf dem Fire TV ([VpnGuard]): Fällt es aus, sendet DnA-TV nichts mehr, statt offen mit der
 * eigenen Adresse weiterzumachen. Bis 0.75.4 fehlte er unter Windows.
 *
 * Jede Verbindung geht mit der Adresse des VPN hinaus ([source]). Fällt es genau beim Verbinden aus, gibt es diese Adresse nicht mehr, und
 * Windows schickt nichts über das WLAN.
 */
object VpnSwitch : AppProxy.Gate {
    enum class Event { NONE, CHANGED, BACK }

    @Volatile private var guard = VpnGuard.OFF
    @Volatile private var known = false
    /** „Dieses Mal ohne VPN“. */
    @Volatile private var waived = false
    /** Gibt es diese Datei, lief auf dem PC schon einmal ein VPN. */
    @Volatile private var memory: File? = null

    /** Das laufende VPN (Name des Adapters), null ohne. */
    val running: StateFlow<String?> get() = _running
    private val _running = MutableStateFlow<String?>(null)
    /** Die Sperre greift gerade: Hinweis für die Oberfläche. */
    val blocking: StateFlow<Boolean> get() = _blocking
    private val _blocking = MutableStateFlow(false)

    @Volatile private var looked = false
    private var since = 0L
    private var wasBlocked = false
    @Volatile private var goneAt = 0L

    override val required: Boolean get() = !waived && when (guard) {
        VpnGuard.ON -> true
        VpnGuard.AUTO -> known
        VpnGuard.OFF -> false
    }

    /** Die ersten Sekunden mit einem VPN, das die App noch nicht kennt: Pflicht ist es noch nicht, aber was hinausgeht, bleibt darin. */
    override val holds: Boolean get() = required || guard == VpnGuard.AUTO && isUp()

    /** Einstellung übernehmen, bevor irgendetwas hinausgeht, und bei jeder Änderung. */
    fun configure(next: VpnGuard, file: File) {
        if (memory != file) {
            memory = file
            known = file.isFile
        } else if (next == VpnGuard.AUTO && guard != VpnGuard.AUTO) {
            // Von Hand zurück auf „Automatisch“: neu lernen. Sonst bliebe die Sperre, obwohl hier längst kein VPN mehr läuft.
            remember(isUp())
        }
        if (next != guard) waived = false
        guard = next
        AppProxy.gate = this
        if (!required) _blocking.value = false
    }

    /** Auf Wunsch trotzdem weiter, solange das VPN aus ist. Läuft es wieder oder startet DnA-TV neu, gilt die Sperre von selbst wieder. */
    fun waive() {
        waived = true
        _blocking.value = false
        Log.info("VPN: auf Wunsch dieses Mal ohne")
    }

    /** Nachsehen, jede Sekunde. [Event.BACK]: Nach einer Sperre geht es wieder hinaus. */
    @Synchronized
    fun look(now: Long = System.nanoTime() / 1_000_000): Event {
        val vpn = VpnPath.vpn()
        val changed = looked && vpn != _running.value
        if (!looked || changed) {
            since = now
            if (vpn == null) goneAt = now
            if (looked || vpn != null) Log.info(if (vpn != null) "VPN läuft: $vpn" else if (required) "VPN weg, Verbindungen gesperrt" else "VPN weg")
        }
        looked = true
        _running.value = vpn
        if (vpn != null) {
            waived = false
            // Nicht von einem, das nur kurz aufblitzt.
            if (guard == VpnGuard.AUTO && !known && now - since >= LEARN_MS) {
                remember(true)
                Log.info("VPN erkannt, ab jetzt nur noch mit VPN")
            }
        }
        val blocked = required && vpn == null
        // Beim Start des PCs und bei einem kurzen Aussetzer nicht gleich melden.
        _blocking.value = blocked && now - since >= NOTICE_MS
        return when {
            wasBlocked && !blocked -> Event.BACK
            changed -> Event.CHANGED
            else -> Event.NONE
        }.also { wasBlocked = blocked }
    }

    private fun remember(value: Boolean) {
        known = value
        runCatching { memory?.let { if (value) it.writeSealed("1") else it.delete() } }.onFailure { Log.warn("VPN merken: ${it.message}") }
    }

    override fun isUp(): Boolean = VpnPath.vpn() != null

    /** Ist es schon länger weg, wartet niemand darauf: Sonst stünde jede Anfrage erst einmal still. */
    override fun awaitUp(timeoutMs: Long): Boolean {
        val end = System.nanoTime() / 1_000_000 + timeoutMs
        while (true) {
            if (isUp()) return true
            val now = System.nanoTime() / 1_000_000
            if (now >= end || looked && _running.value == null && now - goneAt > PATIENCE_MS) return false
            Thread.sleep(200)
        }
    }

    override fun covers(local: InetAddress?): Boolean = VpnPath.carries(local)
    override fun source(target: InetAddress): InetAddress? = VpnPath.source(target)
    override val problem: String get() = PROBLEM

    /** Nur für Tests. */
    internal fun reset() {
        guard = VpnGuard.OFF
        known = false
        waived = false
        memory = null
        looked = false
        wasBlocked = false
        _running.value = null
        _blocking.value = false
        if (AppProxy.gate === this) AppProxy.gate = null
    }

    const val PROBLEM = "Dein VPN ist aus. Bis es wieder läuft, sendet DnA-TV nichts."
    internal const val LEARN_MS = 10_000L
    internal const val NOTICE_MS = 5_000L
    private const val PATIENCE_MS = 10_000L
}
