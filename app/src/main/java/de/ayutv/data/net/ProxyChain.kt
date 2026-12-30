package de.ayutv.data.net

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Proxy-Kette: DnA-TV → Proxy 1 → Proxy 2 → Anbieter. Der Anbieter sieht nur die IP von Proxy 2, Proxy 2 nur die von
 * Proxy 1; die eigene IP kennt allein Proxy 1. Fällt ein Glied aus, scheitert die Verbindung (nie heimlich kürzer oder
 * direkt), und die Meldung sagt, welcher Proxy und warum.
 *
 * Aufbau je Verbindung ([open]): TCP zu Proxy 1, dort Tunnel zu Proxy 2 (HTTP CONNECT oder SOCKS5), durch diesen Tunnel
 * bei Proxy 2 der Tunnel zum Ziel. Die Ziel-Adresse geht als Name an Proxy 2 (keine eigene Namensauflösung, das Gerät
 * fragt nur nach Proxy 1). Zu einem [ProxyType.HTTPS]-Proxy ist die Strecke mit TLS verschlüsselt, zu den anderen nicht: Bei
 * http-Adressen kann dann jeder dazwischen mitlesen, bei https nicht.
 *
 * OkHttp kann selbst keine Kette; es spricht deshalb einen SOCKS5-Eingang auf 127.0.0.1 an ([Relay]), der die Kette
 * aufbaut und die Daten durchreicht. Der Eingang verlangt eine zufällige Anmeldung, damit keine andere App auf dem Gerät
 * ihn als offenen Proxy benutzen kann; Java holt sie über den Authenticator der App ([credentialsFor]).
 */
object ProxyChain {
    const val CONNECT_TIMEOUT_MS = 10_000
    const val HANDSHAKE_TIMEOUT_MS = 10_000

    /** Grund eines Fehlers; [socksReply] = Antwort an den eigenen Eingang (Java macht daraus „SOCKS: …“). */
    enum class Reason(val socksReply: Int) {
        UNREACHABLE(4),
        LOGIN(1),
        DENIED(2),
        REFUSED(5),
        TIMEOUT(6),
        PROTOCOL(1),
    }

    /**
     * Aufbau gescheitert; [hop] = 1 für Proxy 1, 2 für Proxy 2. Die Meldung ist für den Nutzer gedacht. [beyond]: Alle Proxys haben
     * geantwortet, es geht nur um die Verbindung vom letzten zum Ziel.
     */
    class ChainException(val hop: Int, val reason: Reason, message: String, cause: Throwable? = null, val beyond: Boolean = false) : IOException(message, cause) {
        /** Der Server selbst lehnt ab oder schweigt: An den Proxys ist nichts. */
        val byTarget: Boolean get() = beyond && (reason == Reason.REFUSED || reason == Reason.TIMEOUT)
    }

    /**
     * Tunnel über [hops] (in dieser Reihenfolge) zu [host]:[port]. Die zurückgegebene Verbindung führt danach direkt
     * zum Ziel (TLS, HTTP … laufen darüber wie über eine normale Verbindung).
     */
    fun open(
        hops: List<ProxyHop>,
        host: String,
        port: Int,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        handshakeTimeoutMs: Int = HANDSHAKE_TIMEOUT_MS,
    ): Socket {
        require(hops.isNotEmpty()) { "keine Proxys" }
        val first = hops[0]
        var socket = connect(first, connectTimeoutMs)
        try {
            socket.soTimeout = handshakeTimeoutMs
            for (i in hops.indices) {
                if (hops[i].type == ProxyType.HTTPS) socket = encrypt(hops[i], i + 1, socket)
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val last = i == hops.lastIndex
                val nextHost = if (last) host else hops[i + 1].host.trim()
                val nextPort = if (last) port else hops[i + 1].port
                val nextLabel = if (!last) who(hops[i + 1], i + 2) else if (literal(host) != null) "Server ${host.trim('[', ']')}" else host
                handshake(hops[i], i + 1, input, output, nextHost, nextPort, nextLabel, last)
            }
            socket.soTimeout = 0
            return socket
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
    }

    /**
     * Welche Arten versteht der letzte Proxy auf seinem Port? Gefragt wird nur mit einem Gruß, ohne Anmeldung und ohne Ziel. So sagt die App bei
     * einer falschen Art gleich, welche passt. Leer: keine davon, oder er antwortet gar nicht.
     */
    internal fun kinds(hops: List<ProxyHop>, timeoutMs: Int = 3_000): List<ProxyType> {
        val hop = hops.last()
        fun ask(greet: (Socket) -> Boolean) = pool.submit(
            java.util.concurrent.Callable {
                runCatching {
                    val before = hops.dropLast(1)
                    (if (before.isEmpty()) connect(hop, timeoutMs) else open(before, hop.host.trim(), hop.port, timeoutMs, timeoutMs)).use { it.soTimeout = timeoutMs; greet(it) }
                }.getOrDefault(false)
            },
        )
        val socks = ask { s ->
            s.getOutputStream().apply { write(byteArrayOf(5, 2, 0, 2)); flush() }
            s.getInputStream().let { it.read() == 5 && it.read() in listOf(0, 2, 0xFF) }
        }
        val https = ask { s -> encrypt(hop, hops.size, s).close(); true }
        val http = ask { s ->
            s.getOutputStream().apply { write("OPTIONS * HTTP/1.1\r\nHost: ${hop.host.trim()}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); flush() }
            readHead(s.getInputStream()).startsWith("HTTP/")
        }
        val tls = https.get()
        // Mancher Server erklärt auf seinem HTTPS-Port auch ohne TLS noch, dass das der falsche ist.
        return listOfNotNull(ProxyType.SOCKS5.takeIf { socks.get() }, ProxyType.HTTPS.takeIf { tls }, ProxyType.HTTP.takeIf { http.get() && !tls })
    }

    /** Wo Proxys HTTPS anbieten, wenn nicht auf dem eingetragenen Port. */
    @Volatile internal var securePorts = listOf(443, 8443, 89, 3129)

    /** Ergebnis der Suche nach HTTPS bei dem Proxy [proxy] („Proxy 2“): als Satz, und auf welchem Port es ging (null: nirgends). */
    data class Door(val proxy: String, val text: String, val port: Int? = null)

    /**
     * Kann der letzte Proxy auch HTTPS? Gefragt wird der eingetragene Port und die üblichen, bis zu [target] und mit der eingetragenen Anmeldung. Die geht erst
     * hinaus, wenn das Zertifikat auf seinen Namen gilt.
     */
    internal fun secureDoor(hops: List<ProxyHop>, target: String, timeoutMs: Int = 5_000): Door {
        val hop = hops.last()
        val name = who(hop, hops.size)
        val ports = (listOf(hop.port) + securePorts).distinct()
        val answers = ports.map { port ->
            port to pool.submit(java.util.concurrent.Callable {
                runCatching { open(hops.dropLast(1) + hop.copy(type = ProxyType.HTTPS, port = port), target, 443, timeoutMs, timeoutMs).close() }.exceptionOrNull()
            })
        }.map { (port, answer) -> port to answer.get() }
        fun first(what: (Throwable?) -> Boolean) = answers.firstOrNull { what(it.second) }?.first
        val here = { port: Int -> if (port == hop.port) "auf diesem Port" else "auf Port $port" }
        first { it == null }?.let { return Door(name, "$name kann auch HTTPS (Port $it)", it) }
        first { it is ChainException && it.hop == hops.size && it.reason == Reason.LOGIN }
            ?.let { return Door(name, "$name spricht ${here(it)} HTTPS, nimmt dort aber deine Anmeldung nicht an") }
        first { e -> generateSequence(e) { it.cause }.any { it is java.security.cert.CertificateException || it.message == OTHER_NAME } }
            ?.let { return Door(name, "$name spricht ${here(it)} HTTPS, aber sein Zertifikat gilt nicht für „${hop.host.trim()}“: Trage den Namen ein, den dein Proxy-Anbieter nennt") }
        return Door(name, "$name bietet kein HTTPS an (gesucht auf Port ${ports.joinToString(", ")})")
    }

    /** Name eines Proxys in Meldungen: „Proxy 1“, „Proxy 2“ (bei „nur Proxy 2“ heißt das einzige Glied Proxy 2). */
    private fun who(hop: ProxyHop, index: Int): String = hop.name.ifEmpty { "Proxy $index" }

    private fun connect(hop: ProxyHop, timeoutMs: Int): Socket {
        val host = hop.host.trim()
        AppProxy.requireGate(host)
        val addresses = try {
            literal(host)?.let { listOf(InetAddress.getByAddress(host.trim('[', ']'), it)) } ?: SecureDns.lookup(host)
        } catch (e: IOException) {
            throw ChainException(1, Reason.UNREACHABLE, "${who(hop, 1)}: Adresse unbekannt ($host)", e)
        }
        var failure: IOException? = null
        for (address in addresses) {
            val socket = AppProxy.sockets.createSocket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(address, hop.port), timeoutMs)
                return socket
            } catch (e: IOException) {
                runCatching { socket.close() }
                failure = e
            }
        }
        val why = when (failure) {
            is SocketTimeoutException -> "keine Antwort"
            null -> "keine Adresse"
            else -> failure.message ?: failure.javaClass.simpleName
        }
        throw ChainException(1, if (failure is SocketTimeoutException) Reason.TIMEOUT else Reason.UNREACHABLE, "${who(hop, 1)} nicht erreichbar ($why)", failure)
    }

    /** TLS zum Proxy, mit gültigem Zertifikat auf seinen Namen (sonst könnte sich jeder dazwischen als Proxy ausgeben). */
    private fun encrypt(hop: ProxyHop, index: Int, socket: Socket): Socket = try {
        val host = hop.host.trim().trim('[', ']')
        val tls = tlsFactory.createSocket(socket, host, hop.port, true) as javax.net.ssl.SSLSocket
        tls.soTimeout = socket.soTimeout
        StrongTls.harden(tls)
        tls.startHandshake()
        if (!okhttp3.internal.tls.OkHostnameVerifier.verify(host, tls.session)) throw javax.net.ssl.SSLException(OTHER_NAME)
        tls
    } catch (e: SocketTimeoutException) {
        throw ChainException(index, Reason.TIMEOUT, "${who(hop, index)} antwortet nicht auf HTTPS (Art oder Port prüfen)", e)
    } catch (e: javax.net.ssl.SSLException) {
        throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)}: keine gesicherte Verbindung (Art, Port und den Namen statt der IP prüfen)", e)
    } catch (e: IOException) {
        throw ChainException(index, Reason.UNREACHABLE, "${who(hop, index)}: ${e.message ?: e.javaClass.simpleName}", e)
    }

    /** Für Tests austauschbar. */
    @Volatile internal var tlsFactory: javax.net.ssl.SSLSocketFactory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory

    /** [last]: Das nächste Glied ist schon das Ziel. */
    private fun handshake(hop: ProxyHop, index: Int, input: InputStream, output: OutputStream, host: String, port: Int, next: String, last: Boolean) {
        try {
            when (hop.type) {
                ProxyType.HTTP, ProxyType.HTTPS -> httpConnect(hop, index, input, output, host, port, next, last)
                ProxyType.SOCKS5 -> socks5(hop, index, input, output, host, port, next, last)
            }
        } catch (e: ChainException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw ChainException(index, Reason.TIMEOUT, "${who(hop, index)} antwortet nicht", e)
        } catch (e: EOFException) {
            throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)} hat die Verbindung getrennt (Art ${hop.type.label} richtig?)", e)
        } catch (e: IOException) {
            throw ChainException(index, Reason.UNREACHABLE, "${who(hop, index)}: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    // ------------------------------------------------------------------ HTTP CONNECT

    private fun httpConnect(hop: ProxyHop, index: Int, input: InputStream, output: OutputStream, host: String, port: Int, next: String, last: Boolean) {
        val authority = (if (':' in host && !host.startsWith("[")) "[$host]" else host) + ":" + port
        val request = buildString {
            append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
            append("Host: ").append(authority).append("\r\n")
            append("Proxy-Connection: Keep-Alive\r\n")
            if (hop.user.isNotEmpty()) append("Proxy-Authorization: ").append(okhttp3.Credentials.basic(hop.user, hop.password)).append("\r\n")
            append("\r\n")
        }
        output.write(request.toByteArray(Charsets.ISO_8859_1))
        output.flush()
        // Die Antwort kommt erst, wenn der Proxy das nächste Glied erreicht hat (oder nie, wenn er SOCKS5 spricht).
        val head = try {
            readHead(input)
        } catch (e: SocketTimeoutException) {
            throw ChainException(index, Reason.TIMEOUT, "${who(hop, index)} antwortet nicht ($next nicht erreichbar oder Art falsch?)", e)
        }
        val status = head.lineSequence().firstOrNull().orEmpty()
        if (!status.startsWith("HTTP/")) throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)} antwortet nicht wie ein HTTP-Proxy (Art prüfen)")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)} antwortet nicht wie ein HTTP-Proxy (Art prüfen)")
        if (code in 200..299) return
        val text = status.substringAfter(' ')
        throw when (code) {
            407 -> if (hop.user.isEmpty()) ChainException(index, Reason.LOGIN, "${who(hop, index)} verlangt eine Anmeldung (Benutzer und Passwort eintragen)")
            else ChainException(index, Reason.LOGIN, "${who(hop, index)} lehnt die Anmeldung ab (Benutzer oder Passwort falsch)")
            403, 405 -> ChainException(index, Reason.DENIED, "${who(hop, index)} lässt keinen Tunnel zu $next zu (HTTP $text)", beyond = last)
            502, 503, 504 -> ChainException(index, Reason.UNREACHABLE, "${who(hop, index)} erreicht $next nicht (HTTP $text)", beyond = last)
            else -> ChainException(index, Reason.PROTOCOL, "${who(hop, index)}: Tunnel zu $next abgelehnt (HTTP $text)", beyond = last)
        }
    }

    /** Kopf der Antwort Byte für Byte bis zur Leerzeile: Nichts dahinter darf verloren gehen (gehört dem Tunnel). */
    private fun readHead(input: InputStream): String {
        val bytes = java.io.ByteArrayOutputStream(256)
        var tail = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("Verbindung beendet")
            bytes.write(b)
            tail = (tail shl 8) or b
            if (tail == 0x0D0A0D0A) break
            if (bytes.size() > 16 * 1024) throw IOException("Antwort zu lang")
        }
        return bytes.toString("ISO-8859-1")
    }

    // ------------------------------------------------------------------ SOCKS5

    private fun socks5(hop: ProxyHop, index: Int, input: InputStream, output: OutputStream, host: String, port: Int, next: String, last: Boolean) {
        val login = hop.user.isNotEmpty()
        output.write(if (login) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
        output.flush()
        val data = DataInputStream(input)
        // Ein SOCKS5-Proxy antwortet auf die Begrüßung sofort; ein HTTP-Proxy wartet stumm auf eine Zeile.
        val version = try {
            data.readUnsignedByte()
        } catch (e: SocketTimeoutException) {
            throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)} antwortet nicht wie ein SOCKS5-Proxy (Art prüfen)", e)
        }
        if (version != 5) throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)} antwortet nicht wie ein SOCKS5-Proxy (Art prüfen)")
        when (data.readUnsignedByte()) {
            0 -> Unit
            2 -> {
                if (!login) throw ChainException(index, Reason.LOGIN, "${who(hop, index)} verlangt eine Anmeldung (Benutzer und Passwort eintragen)")
                val user = hop.user.toByteArray(Charsets.UTF_8)
                val password = hop.password.toByteArray(Charsets.UTF_8)
                if (user.size > 255 || password.size > 255) throw ChainException(index, Reason.LOGIN, "${who(hop, index)}: Benutzer oder Passwort zu lang")
                output.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(password.size.toByte()) + password)
                output.flush()
                data.readUnsignedByte()
                if (data.readUnsignedByte() != 0) throw ChainException(index, Reason.LOGIN, "${who(hop, index)} lehnt die Anmeldung ab (Benutzer oder Passwort falsch)")
            }
            0xFF -> throw ChainException(
                index, Reason.LOGIN,
                if (login) "${who(hop, index)} lehnt die Anmeldung ab (andere Anmeldeart verlangt)" else "${who(hop, index)} verlangt eine Anmeldung (Benutzer und Passwort eintragen)",
            )
            else -> throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)} antwortet nicht wie ein SOCKS5-Proxy (Art prüfen)")
        }
        output.write(byteArrayOf(5, 1, 0) + address(host, hop, index) + byteArrayOf((port shr 8).toByte(), port.toByte()))
        output.flush()
        val replyVersion = try {
            data.readUnsignedByte()
        } catch (e: SocketTimeoutException) {
            throw ChainException(index, Reason.TIMEOUT, "${who(hop, index)}: $next antwortet nicht", e, beyond = last)
        }
        if (replyVersion != 5) throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)} antwortet nicht wie ein SOCKS5-Proxy (Art prüfen)")
        val reply = data.readUnsignedByte()
        data.readUnsignedByte()
        // Gebundene Adresse überspringen (wird nicht gebraucht).
        val skip = when (data.readUnsignedByte()) {
            1 -> 4
            4 -> 16
            3 -> data.readUnsignedByte()
            else -> throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)} antwortet nicht wie ein SOCKS5-Proxy (Art prüfen)")
        }
        data.readFully(ByteArray(skip + 2))
        if (reply == 0) return
        throw when (reply) {
            2 -> ChainException(index, Reason.DENIED, "${who(hop, index)} sperrt $next (Regel des Proxys)", beyond = last)
            3, 4 -> ChainException(index, Reason.UNREACHABLE, "${who(hop, index)} erreicht $next nicht", beyond = last)
            5 -> ChainException(index, Reason.REFUSED, "${who(hop, index)}: $next lehnt die Verbindung ab", beyond = last)
            6 -> ChainException(index, Reason.TIMEOUT, "${who(hop, index)}: $next antwortet nicht", beyond = last)
            else -> ChainException(index, Reason.UNREACHABLE, "${who(hop, index)}: Verbindung zu $next gescheitert (SOCKS-Antwort $reply)", beyond = last)
        }
    }

    /** SOCKS5-Adresse: IPv4/IPv6 als Zahlen, sonst der Name (das Ziel löst der Proxy auf, nicht das Gerät). */
    private fun address(host: String, hop: ProxyHop, index: Int): ByteArray {
        literal(host)?.let { bytes -> return byteArrayOf(if (bytes.size == 4) 1 else 4) + bytes }
        val name = host.toByteArray(Charsets.ISO_8859_1)
        if (name.isEmpty() || name.size > 255) throw ChainException(index, Reason.PROTOCOL, "${who(hop, index)}: Adresse ungültig ($host)")
        return byteArrayOf(3, name.size.toByte()) + name
    }

    /** IP-Adresse als Zahlen, wenn [host] eine ist (ohne Namensauflösung); sonst null. */
    internal fun literal(host: String): ByteArray? {
        val h = host.trim().trim('[', ']')
        val parts = h.split('.')
        if (parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all(Char::isDigit) && p.toInt() <= 255 }) {
            return ByteArray(4) { parts[it].toInt().toByte() }
        }
        if (':' in h && h.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' } && h.none { it.isLetter() && it.lowercaseChar() !in 'a'..'f' }) {
            return runCatching { InetAddress.getByName(h).address }.getOrNull()?.takeIf { it.size == 16 }
        }
        return null
    }

    // ------------------------------------------------------------------ Eingang für OkHttp

    private val relays = ConcurrentHashMap<Int, Relay>()
    private val random = SecureRandom()
    private const val OTHER_NAME = "Zertifikat gilt für einen anderen Namen"
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "ProxyChain").apply { isDaemon = true } }

    /** Anmeldung am eigenen Eingang für Javas SOCKS-Client (über [AppProxy.socksAuthenticator]). */
    fun credentialsFor(host: String?, site: InetAddress?, port: Int): PasswordAuthentication? {
        val relay = relays[port] ?: return null
        val loopback = site?.isLoopbackAddress == true || host == "127.0.0.1" || host.equals("localhost", ignoreCase = true)
        if (!loopback) return null
        return PasswordAuthentication(relay.user, relay.password.toCharArray())
    }

    /** Ist [address] der Eingang einer Kette (für Fehlermeldungen)? */
    fun relayAt(address: java.net.SocketAddress?): Relay? {
        val a = address as? InetSocketAddress ?: return null
        return relays[a.port]?.takeIf { it.proxy.address() == a }
    }

    /**
     * SOCKS5-Eingang auf 127.0.0.1: nimmt Verbindungen der App an und baut je Verbindung die Kette über [hops] auf.
     * [onFailure] bekommt das Ziel („name:port“) und den Grund, wenn ein Glied der Kette scheitert.
     */
    class Relay(private val hops: () -> List<ProxyHop>, private val onFailure: (String, ChainException) -> Unit = { _, _ -> }) : Closeable {
        private val server = ServerSocket(0, 64, InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1)))
        val port: Int = server.localPort
        internal val user: String = token()
        internal val password: String = token()
        val proxy: Proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(server.inetAddress, port))

        /** Letzter Fehler beim Aufbau der Kette (welcher Proxy, was). */
        @Volatile var lastError: String? = null
            private set
        @Volatile var lastErrorAt: Long = 0
            private set

        val isOpen: Boolean get() = !server.isClosed

        /** Port der App an diesem Eingang → eigene Adresse, mit der die Verbindung zum ersten Proxy das Gerät verlässt. */
        private val outside = java.util.concurrent.ConcurrentHashMap<Int, InetAddress>()
        internal fun outside(port: Int): InetAddress? = outside[port]

        private val liveTunnels = java.util.concurrent.atomic.AtomicInteger()

        /** Verbindungen, die gerade durch die Kette laufen. */
        val tunnels: Int get() = liveTunnels.get()

        init {
            relays[port] = this
            Thread({ accept() }, "ProxyChain-$port").apply { isDaemon = true }.start()
        }

        override fun close() {
            relays.remove(port, this)
            runCatching { server.close() }
        }

        private fun accept() {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                pool.execute { serve(client) }
            }
        }

        private fun serve(client: Socket) {
            var upstream: Socket? = null
            try {
                client.tcpNoDelay = true
                client.soTimeout = HANDSHAKE_TIMEOUT_MS + CONNECT_TIMEOUT_MS
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                // Begrüßung: nur mit Anmeldung (Benutzer/Passwort).
                if (input.readUnsignedByte() != 5) return client.close()
                val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
                if (methods.none { it.toInt() == 2 }) {
                    output.write(byteArrayOf(5, 0xFF.toByte()))
                    return client.close()
                }
                output.write(byteArrayOf(5, 2))
                if (input.readUnsignedByte() != 1) return client.close()
                val user = ByteArray(input.readUnsignedByte()).also(input::readFully)
                val password = ByteArray(input.readUnsignedByte()).also(input::readFully)
                val ok = MessageDigest.isEqual(user, this.user.toByteArray()) and MessageDigest.isEqual(password, this.password.toByteArray())
                output.write(byteArrayOf(1, if (ok) 0 else 1))
                if (!ok) return client.close()
                // Anfrage: CONNECT zu Name oder IP.
                if (input.readUnsignedByte() != 5) return client.close()
                val command = input.readUnsignedByte()
                input.readUnsignedByte()
                val host = when (input.readUnsignedByte()) {
                    1 -> ByteArray(4).also(input::readFully).joinToString(".") { (it.toInt() and 0xFF).toString() }
                    3 -> String(ByteArray(input.readUnsignedByte()).also(input::readFully), Charsets.ISO_8859_1)
                    4 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress.orEmpty()
                    else -> return reply(client, 8)
                }
                val port = input.readUnsignedShort()
                if (command != 1) return reply(client, 7)
                val route = hops()
                if (route.isEmpty()) return reply(client, 2)
                upstream = try {
                    open(route, host, port)
                } catch (e: IOException) {
                    lastErrorAt = System.currentTimeMillis()
                    // Alles andere als ein Fehler der Kette: Das VPN ist weg. Den Grund hat schon genannt, wer gesperrt hat.
                    val chain = e as? ChainException
                    if (chain != null) {
                        lastError = chain.message
                        runCatching { onFailure("$host:$port", chain) }
                    }
                    return reply(client, (chain?.reason ?: Reason.UNREACHABLE).socksReply)
                }
                // Vor der Zusage: Danach fragt die App sofort, welchen Weg die Verbindung nimmt.
                upstream.localAddress?.let { outside[client.port] = it }
                liveTunnels.incrementAndGet()
                try {
                    reply(client, 0, close = false)
                    client.soTimeout = 0
                    pipe(client, upstream)
                } finally {
                    liveTunnels.decrementAndGet()
                    outside -= client.port
                }
            } catch (_: Exception) {
                // Abgebrochen oder unerwartet: beide Seiten zu, nie halb offen liegen lassen.
                runCatching { client.close() }
                runCatching { upstream?.close() }
            }
        }
    }

    private fun reply(client: Socket, code: Int, close: Boolean = true) {
        runCatching { client.getOutputStream().write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)) }
        if (close) runCatching { client.close() }
    }

    /**
     * Daten in beide Richtungen durchreichen. Endet das Ziel, bekommt die App das Ende mitgeteilt (sie liest den Rest
     * noch); schließt die App oder bricht eine Seite ab, ist die Verbindung zu Ende.
     */
    internal fun pipe(client: Socket, upstream: Socket) {
        fun closeBoth() {
            runCatching { client.close() }
            runCatching { upstream.close() }
        }
        pool.execute {
            copy(client, upstream)
            closeBoth()
        }
        if (copy(upstream, client)) {
            runCatching { client.shutdownOutput() }
        } else {
            closeBoth()
        }
    }

    /**
     * true = sauberes Ende des Datenstroms, false = Abbruch. Fällt das VPN genau jetzt aus, sind die Verbindungen schon zu, bevor hier das
     * erste Byte läuft: Dann scheitert bereits die Frage nach dem Datenstrom. Bis 0.75.1 beendete das die ganze App.
     */
    private fun copy(from: Socket, to: Socket): Boolean = try {
        val input = from.getInputStream()
        val output = to.getOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
        }
        true
    } catch (_: Exception) {
        false
    }

    private fun token(): String {
        val bytes = ByteArray(18)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
