package de.ayutv.data.setup

import de.ayutv.data.security.Hkdf
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/**
 * Verschlüsselte Verbindung im Heimnetz: Handy-App, Windows und jeder Browser mit dem Fernseher (Fernbedienung, Einrichten,
 * Abgleich, Bericht, „Auf Fernseher abspielen“).
 *
 * Die PIN geht nie über das Netz, auch nicht als Prüfsumme: Beide Seiten beweisen einander mit SRP-6a (RFC 5054, 3072 Bit), dass
 * sie sie kennen. Wer das WLAN mitschneidet, kann sie auch hinterher nicht durchprobieren – mit dem früheren Verfahren (Schlüssel
 * aus der sechsstelligen PIN berechnet) ging das in Minuten. Jede Verbindung bekommt eigene, zufällige Schlüssel (AES-256-CTR mit
 * HMAC-SHA256); alte Mitschnitte bleiben unlesbar, auch wenn PIN oder Gerät später in fremde Hände kommen. Jede Nachricht zählt
 * mit: Wiederholte oder vertauschte werden abgewiesen.
 *
 * Browser dürfen auf http-Seiten keine eingebaute Verschlüsselung benutzen. Darum steht dieselbe Rechnung noch einmal als Skript
 * in [LinkPage].
 *
 * Ablauf (je ein POST): `/l1` „Name.A“ → „Kennung.Salz.B“, `/l2` „Kennung.M1“ → „M2“, danach `/l` mit [Frame]s.
 */
object LocalLink {
    const val HELLO = "/l1"
    const val PROOF = "/l2"
    const val DATA = "/l"

    /** Name beim ersten Verbinden mit der PIN; gekoppelte Geräte nennen ihren eigenen (siehe [Devices]). */
    const val PIN = "pin"

    const val WRONG = 401
    /** Diese Verbindung kennt der Fernseher nicht mehr (neu gestartet): einmal neu verbinden. */
    const val EXPIRED = 410
    /** Dieses Gerät ist nicht (mehr) gekoppelt. */
    const val UNKNOWN = 409
    /** Antwort auf Anfragen älterer Versionen: Deren Verschlüsselung ließ sich knacken. */
    const val OLD = 426

    class WrongSecret : IOException("Falsche PIN")
    class NotPaired : IOException("Nicht mehr gekoppelt – bitte die PIN vom Fernseher neu eingeben")

    private val random = SecureRandom()
    internal val N = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
        "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
        "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
        "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
        "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
        "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
        "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
        "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
        16,
    )
    private val G = BigInteger.valueOf(5)
    private const val SIZE = 384

    private fun sha(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").apply { parts.forEach(::update) }.digest()
    private fun pad(n: BigInteger): ByteArray = n.toByteArray().let { raw ->
        val from = if (raw.size > SIZE) raw.size - SIZE else 0
        ByteArray(SIZE).also { raw.copyInto(it, SIZE - (raw.size - from), from) }
    }
    private val K = BigInteger(1, sha(pad(N), pad(G)))
    private fun x(salt: ByteArray, name: String, secret: ByteArray) = BigInteger(1, sha(salt, sha(name.toByteArray(), byteArrayOf(':'.code.toByte()), secret)))
    private fun exponent() = BigInteger(1, ByteArray(32).also(random::nextBytes))
    private fun encode(bytes: ByteArray) = CODE.encode(bytes)
    private fun decode(text: String) = CODE.decode(text)
    private val CODE = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    /** Gemeinsames Geheimnis beider Seiten und alles, was daraus folgt. */
    private class Keys(shared: BigInteger, private val a: ByteArray, private val b: ByteArray, private val salt: ByteArray, private val name: String) {
        private val key = sha(pad(shared))
        private fun part(purpose: String) = Hkdf.derive(key, "dna-tv link $purpose", sha(a, b))
        val clientProof = Hkdf.hmac(key, "client".toByteArray() + a + b + salt + name.toByteArray())
        val serverProof = Hkdf.hmac(key, "server".toByteArray() + clientProof)
        val request = Frame(part("request"), part("request mac"))
        val reply = Frame(part("reply"), part("reply mac"))
    }

    /** Nachrichten in eine Richtung: [head] und die Nummer gehen in den Prüfwert ein, jede Nummer gibt es nur einmal. */
    internal class Frame(key: ByteArray, private val mac: ByteArray) {
        private val key = SecretKeySpec(key, "AES")

        private fun crypt(number: Long, data: ByteArray): ByteArray = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(bytes(number) + ByteArray(8)))
            doFinal(data)
        }

        fun seal(head: ByteArray, number: Long, plain: ByteArray): ByteArray {
            val start = head + bytes(number) + crypt(number, plain)
            return start + Hkdf.hmac(mac, start)
        }

        /** Nummer und Inhalt; null bei einer veränderten Nachricht. */
        fun open(headSize: Int, frame: ByteArray): Pair<Long, ByteArray>? {
            val end = frame.size - 32
            if (end < headSize + 8) return null
            if (!MessageDigest.isEqual(Hkdf.hmac(mac, frame.copyOf(end)), frame.copyOfRange(end, frame.size))) return null
            var number = 0L
            for (i in headSize until headSize + 8) number = (number shl 8) or (frame[i].toLong() and 0xFF)
            return number to crypt(number, frame.copyOfRange(headSize + 8, end))
        }

        private fun bytes(n: Long) = ByteArray(8) { (n ushr (56 - 8 * it)).toByte() }
    }

    class Answer(val code: Int, val bytes: ByteArray) {
        constructor(code: Int, text: String) : this(code, text.toByteArray())
        val text: String get() = bytes.toString(Charsets.UTF_8)
    }

    /**
     * Seite, mit der sich andere verbinden. [secret]: das Geheimnis zu einem Namen (PIN oder Schlüssel eines gekoppelten Geräts),
     * null = unbekannt. [failed]: jemand kannte es nicht.
     */
    class Server(private val secret: (String) -> ByteArray?, private val failed: (String) -> Unit = {}) {
        private class Pending(val keys: Keys, val name: String, val until: Long)
        private class Session(val keys: Keys, val name: String) {
            private var highest = -1L
            private var window = 0L

            /** Jede Nummer nur einmal; etwas Durcheinander ist erlaubt (mehrere Tasten zugleich unterwegs). */
            @Synchronized fun fresh(number: Long): Boolean {
                if (number < 0) return false
                if (number > highest) {
                    val step = number - highest
                    window = if (step >= 64) 1L else (window shl step.toInt()) or 1L
                    highest = number
                    return true
                }
                val back = highest - number
                if (back >= 64 || window and (1L shl back.toInt()) != 0L) return false
                window = window or (1L shl back.toInt())
                return true
            }
        }

        class Request internal constructor(val path: String, val body: ByteArray, val name: String, internal val number: Long, internal val reply: Frame) {
            val text: String get() = body.toString(Charsets.UTF_8)
        }

        private val pending = lru<Pending>(16)
        private val sessions = lru<Session>(32)

        private fun <T> lru(limit: Int) = object : LinkedHashMap<String, T>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>?) = size > limit
        }

        /** Alle Verbindungen beenden (neue PIN, Kopplungen aufgehoben). */
        fun forget() = synchronized(this) { pending.clear(); sessions.clear() }

        fun hello(text: String): Answer {
            val name = text.substringBeforeLast('.', "")
            val a = runCatching { BigInteger(1, decode(text.substringAfterLast('.').trim())) }.getOrNull()
            if (a == null || a.mod(N).signum() == 0 || a >= N) return Answer(400, "")
            val known = secret(name) ?: return Answer(UNKNOWN, "")
            val salt = ByteArray(16).also(random::nextBytes)
            val v = G.modPow(x(salt, name, known), N)
            val secretB = exponent()
            val b = K.multiply(v).add(G.modPow(secretB, N)).mod(N)
            val u = BigInteger(1, sha(pad(a), pad(b)))
            val shared = a.multiply(v.modPow(u, N)).mod(N).modPow(secretB, N)
            val id = ByteArray(ID).also(random::nextBytes)
            val keys = Keys(shared, pad(a), pad(b), salt, name)
            synchronized(this) { pending[encode(id)] = Pending(keys, name, System.nanoTime() + WAIT_NS) }
            return Answer(200, encode(id) + "." + encode(salt) + "." + encode(pad(b)))
        }

        fun proof(text: String): Answer {
            val id = text.substringBefore('.')
            // Nur ein Versuch je Anlauf: Wer rät, muss jedes Mal von vorn beginnen.
            val start = synchronized(this) { pending.remove(id) } ?: return Answer(EXPIRED, "")
            if (start.until < System.nanoTime()) return Answer(EXPIRED, "")
            val proof = runCatching { decode(text.substringAfter('.').trim()) }.getOrNull()
            if (proof == null || !MessageDigest.isEqual(proof, start.keys.clientProof)) {
                failed(start.name)
                return Answer(WRONG, "")
            }
            synchronized(this) { sessions[id] = Session(start.keys, start.name) }
            return Answer(200, encode(start.keys.serverProof))
        }

        /** Eine Nachricht öffnen; null = Verbindung unbekannt, Nachricht verändert oder schon einmal da gewesen ([EXPIRED]). */
        fun open(frame: ByteArray): Request? {
            if (frame.size < ID) return null
            val session = synchronized(this) { sessions[encode(frame.copyOf(ID))] } ?: return null
            val (number, plain) = session.keys.request.open(ID, frame) ?: return null
            if (!session.fresh(number)) return null
            val line = plain.indexOf('\n'.code.toByte()).takeIf { it >= 0 } ?: return null
            return Request(plain.copyOf(line).toString(Charsets.UTF_8), plain.copyOfRange(line + 1, plain.size), session.name, number, session.keys.reply)
        }

        fun reply(request: Request, answer: Answer): ByteArray =
            request.reply.seal(ByteArray(0), request.number, "${answer.code}\n".toByteArray() + answer.bytes)
    }

    /**
     * Seite, die sich verbindet: mit der PIN ([name] = [PIN]) oder dem Schlüssel aus der Kopplung. [send] schickt einen POST an
     * die Adresse des Fernsehers und liefert Code und Inhalt. Verbindet sich bei Bedarf von selbst (neu).
     */
    class Client(private val name: String, private val secret: ByteArray, private val send: (path: String, body: ByteArray) -> Answer) {
        private class Session(val id: ByteArray, val keys: Keys) { val next = java.util.concurrent.atomic.AtomicLong() }

        @Volatile private var session: Session? = null

        fun call(path: String, body: ByteArray = ByteArray(0)): Answer {
            val before = session
            val first = exchange(before ?: connect(null), path, body)
            if (first != null) return first
            // Der Fernseher wurde neu gestartet oder hat die Verbindung vergessen.
            return exchange(connect(session), path, body) ?: throw IOException("Der Fernseher nimmt die Verbindung nicht an")
        }

        fun call(path: String, body: String): Answer = call(path, body.toByteArray())

        private fun exchange(session: Session, path: String, body: ByteArray): Answer? {
            val number = session.next.getAndIncrement()
            val raw = send(DATA, session.keys.request.seal(session.id, number, "$path\n".toByteArray() + body))
            if (raw.code == EXPIRED) return null
            if (raw.code != 200) throw IOException("Fernseher antwortet mit HTTP ${raw.code}")
            val (at, plain) = session.keys.reply.open(0, raw.bytes) ?: throw IOException("Antwort des Fernsehers ist verfälscht")
            if (at != number) throw IOException("Antwort des Fernsehers passt nicht zur Anfrage")
            val line = plain.indexOf('\n'.code.toByte()).coerceAtLeast(0)
            return Answer(plain.copyOf(line).toString(Charsets.US_ASCII).toIntOrNull() ?: 500, plain.copyOfRange(minOf(line + 1, plain.size), plain.size))
        }

        /** Neu verbinden, außer jemand hat [old] inzwischen schon ersetzt. */
        @Synchronized private fun connect(old: Session?): Session {
            session?.takeIf { it !== old }?.let { return it }
            val secretA = exponent()
            val a = pad(G.modPow(secretA, N))
            val hello = send(HELLO, "$name.${encode(a)}".toByteArray())
            when (hello.code) {
                200 -> Unit
                UNKNOWN -> throw NotPaired()
                // Ältere Versionen kennen diesen Weg nicht und halten ihn für eine falsche PIN.
                403, 404 -> throw IOException("Bitte DnA-TV auf dem Fernseher aktualisieren (gebraucht wird 0.75 oder neuer)")
                else -> throw IOException("Fernseher antwortet mit HTTP ${hello.code}")
            }
            val parts = hello.text.split('.')
            val (id, salt, rawB) = runCatching { parts.take(3).map(::decode) }.getOrNull()?.takeIf { it.size == 3 && it[0].size == ID }
                ?: throw IOException("Antwort des Fernsehers nicht lesbar")
            val b = BigInteger(1, rawB)
            if (b.mod(N).signum() == 0 || b >= N) throw IOException("Antwort des Fernsehers nicht lesbar")
            val u = BigInteger(1, sha(a, pad(b)))
            val x = x(salt, name, secret)
            val shared = b.subtract(K.multiply(G.modPow(x, N))).mod(N).modPow(secretA.add(u.multiply(x)), N)
            val keys = Keys(shared, a, pad(b), salt, name)
            val proof = send(PROOF, "${encode(id)}.${encode(keys.clientProof)}".toByteArray())
            if (proof.code == WRONG) throw WrongSecret()
            if (proof.code != 200) throw IOException("Fernseher antwortet mit HTTP ${proof.code}")
            // Auch der Fernseher muss beweisen, dass er die PIN kennt: Ein untergeschobenes Gerät fällt hier auf.
            if (!MessageDigest.isEqual(runCatching { decode(proof.text.trim()) }.getOrDefault(ByteArray(0)), keys.serverProof)) throw WrongSecret()
            return Session(id, keys).also { session = it }
        }
    }

    /**
     * Gekoppelte Geräte: Nach dem ersten Verbinden mit der PIN bekommt jedes einen eigenen zufälligen Schlüssel (256 Bit) und
     * braucht die PIN nicht mehr – sie muss nirgends gespeichert werden und darf sich ändern. [load] und [store] bewahren die Liste.
     */
    class Devices(private val load: () -> String, private val store: (String) -> Unit) {
        private fun all(): List<List<String>> = load().lines().map { it.split('\t') }.filter { it.size == 3 }

        val names: List<String> get() = all().groupingBy { it[2] }.eachCount().map { (name, n) -> if (n > 1) "$name ($n×)" else name }

        fun secret(id: String): ByteArray? = all().firstOrNull { it[0] == id }?.let { decode(it[1]) }

        /**
         * Neues Gerät; liefert „Kennung Schlüssel“ für die Antwort. Von gleichen Namens bleiben die [SAME] neuesten: Es kann dasselbe
         * sein, neu gekoppelt, oder das zweite Handy desselben Modells im Haus (sonst trennten sich beide abwechselnd).
         */
        @Synchronized fun add(name: String): String {
            val id = "d" + encode(ByteArray(9).also(random::nextBytes))
            val key = encode(ByteArray(32).also(random::nextBytes))
            val label = name.filter { it >= ' ' }.take(60).ifEmpty { "Gerät" }
            val (same, others) = all().partition { it[2] == label }
            store((others + same.takeLast(SAME - 1) + listOf(listOf(id, key, label))).takeLast(MAX).joinToString("\n") { it.joinToString("\t") })
            return "$id $key"
        }

        fun clear() = store("")

        companion object {
            private const val MAX = 12
            private const val SAME = 3

            /** Antwort von [add] auf der Seite des Geräts: Kennung und Schlüssel. */
            fun parse(text: String): Pair<String, ByteArray>? =
                text.trim().split(' ').takeIf { it.size == 2 }?.let { (id, key) -> runCatching { id to decode(key) }.getOrNull() }?.takeIf { it.second.size == 32 }
        }
    }

    private const val ID = 16
    private const val WAIT_NS = 60_000_000_000L
}
