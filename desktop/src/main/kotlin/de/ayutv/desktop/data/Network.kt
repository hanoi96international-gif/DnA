package de.ayutv.desktop.data

import de.ayutv.data.Redaction
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.ProviderTls
import de.ayutv.data.net.ProviderTls.withProviderTls
import de.ayutv.data.net.ProxyConfig
import de.ayutv.data.net.ProxyHop
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyType
import de.ayutv.data.security.readSealedLines
import de.ayutv.data.security.writeSealed
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Netz für die ganze App: ein gemeinsamer OkHttp-Client mit dem Proxy der Fire-TV-App ([AppProxy]: alle Verbindungen
 * oder nur die ausgewählter Playlists, HTTP oder SOCKS5, auf Wunsch als Kette über zwei Proxys, Heimnetz nie über den
 * Proxy). Die DNA Engine nimmt
 * denselben Client, Streams laufen also denselben Weg.
 */
object Network {
    init {
        // SOCKS5 mit Anmeldung: Java holt die Zugangsdaten über den systemweiten Authenticator.
        java.net.Authenticator.setDefault(AppProxy.socksAuthenticator)
    }

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        // Ist ein VPN verlangt, geht jede Verbindung mit dessen Adresse hinaus oder gar nicht ([VpnSwitch]).
        .socketFactory(AppProxy.sockets)
        .proxySelector(AppProxy.selector)
        .proxyAuthenticator(AppProxy.authenticator)
        .addNetworkInterceptor(AppProxy.interceptor)
        // Verschlüsselt, wo es geht: Namensauflösung über HTTPS, bekannte Dienste nie per http://.
        .dns(de.ayutv.data.net.SecureDns)
        .addInterceptor(de.ayutv.data.net.HttpsUpgrade)
        // HTTPS auch zum IPTV-Anbieter, wo er es kann.
        .withProviderTls()
        .build()

    private var started = false

    /** Welche Server HTTPS können: verschlüsselt neben den anderen Daten der App. */
    internal class Learned(private val file: File) : ProviderTls.Memory {
        private val values = LinkedHashMap<String, String>()

        override fun all(): Map<String, String> = synchronized(values) {
            if (file.isFile) runCatching { file.readSealedLines() }.getOrDefault(emptyList()).forEach { values[it.substringBefore('\t')] = it.substringAfter('\t') }
            HashMap(values)
        }

        override fun put(key: String, value: String?) = synchronized(values) {
            if (value == null) values.remove(key) else values[key] = value
            runCatching { file.writeSealed(values.entries.joinToString("\n") { "${it.key}\t${it.value}" }, sync = false) }
            Unit
        }
    }

    /** Proxy-Einstellungen anwenden; bei „Nur ausgewählte Playlists“ deren Server (Playlist, TV-Guide, Streams). */
    fun apply(store: Store) {
        de.ayutv.data.net.SecureDns.enabled = store.user.value.secureDns || store.user.value.proxy.config().active
        val config = store.user.value.proxy.config()
        val hosts = if (config.mode == ProxyMode.SELECTED) buildSet {
            for (p in store.playlists.value.filter { it.id in config.playlists }) {
                AppProxy.hostOf(p.url)?.let(::add)
                AppProxy.hostOf(p.epgUrl)?.let(::add)
                store.content.value[p.id]?.let { c ->
                    c.channels.mapNotNullTo(this) { AppProxy.hostOf(it.url) }
                    c.movies.mapNotNullTo(this) { AppProxy.hostOf(it.url) }
                }
            }
        } else emptySet()
        if (!started) {
            started = true
            ProviderTls.pathEncrypted = { VpnPath.vpn() != null }
            ProviderTls.insideVpn = VpnPath::carries
            ProviderTls.start(http, Learned(File(store.dir, "verbindungen.txt")))
        }
        ProviderTls.throughout = store.user.value.encryptedThroughout
        ProviderTls.onlyEncrypted = store.user.value.onlyEncrypted
        // Vor [AppProxy.configure]: Bis dahin wartet jede Verbindung.
        VpnSwitch.configure(store.user.value.vpnGuard, File(store.dir, "vpn.txt"))
        AppProxy.onNewWay = { http.connectionPool.evictAll() }
        AppProxy.configure(config, hosts)
        hide(store, config)
        // Offene Verbindungen nicht weiterverwenden: Sie liefen über den bisherigen Weg.
        http.connectionPool.evictAll()
    }

    /** Im Protokoll heißen die eigenen Server „Anbieter 1“ und „Proxy 1“, und die Zugangsdaten stehen nirgends darin. */
    private fun hide(store: Store, config: ProxyConfig) {
        for (p in store.playlists.value) {
            Redaction.name(AppProxy.hostOf(p.epgUrl), "TV-Guide ${p.id}")
            Redaction.name(AppProxy.hostOf(p.url), "Anbieter ${p.id}")
        }
        for (hop in listOf(config.first, config.secondHop)) Redaction.name(hop.host, hop.name)
        val u = store.user.value
        Redaction.secrets = store.playlists.value.flatMap { listOfNotNull(it.username, it.password) } +
            listOf(config.user, config.password, config.second.user, config.second.password, u.openSubtitlesKey, u.openSubtitlesUser, u.openSubtitlesPassword, u.deeplKey)
    }
}

fun ProxySettings.config() = ProxyConfig(
    mode = runCatching { ProxyMode.valueOf(mode) }.getOrDefault(ProxyMode.OFF),
    type = runCatching { ProxyType.valueOf(type) }.getOrDefault(ProxyType.HTTP),
    host = host,
    port = port,
    user = user,
    password = password,
    playlists = playlists,
    route = runCatching { de.ayutv.data.net.ProxyRoute.valueOf(route) }.getOrDefault(de.ayutv.data.net.ProxyRoute.FIRST),
    second = ProxyHop(
        type = runCatching { ProxyType.valueOf(type2) }.getOrDefault(ProxyType.HTTP),
        host = host2.trim(),
        port = port2,
        user = user2.trim(),
        password = password2,
    ),
    subtitles = subtitles,
    evenOpen = evenOpen,
)
