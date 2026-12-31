package de.ayutv.player.dna.engine

import de.ayutv.data.net.ProviderTls
import de.ayutv.data.parse.XtreamParsing
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/**
 * Schickt der Anbieter wirklich den Sender? Ist die erlaubte Verbindung bei ihm noch belegt, antwortet mancher nicht mit einem Fehler, sondern mit einem
 * Ersatzfilm: ein schwarzes Bild oder eine Tafel mit Text, technisch ein ganz normaler Sender. Bis 0.80.5 spielte die App ihn ab, und der Zuschauer
 * saß vor Schwarz, bis er selbst umschaltete (Fotos und Kurzbericht 30.12.: drei HEVC-Sender in 30 s, statt HEVC mit 25 Bildern kam H.264 mit 30, 13 KB
 * je Sekunde). Dieselbe Verbindung liefert auch später nie den Sender. Erst eine neue tut es, sobald die alte beim Anbieter zu ist.
 *
 * Deshalb sieht sich die App den Anfang jeder Verbindung an, bevor sie etwas davon weitergibt. In einem Sender bewegt sich etwas, und das kostet Daten:
 * ein paar Dutzend KB je Sekunde, auch bei schlechtem Bild. Schwarz oder eine Tafel braucht 1 bis 7. Den Start hält das nicht auf, denn die
 * Wiedergabe wartet ohnehin auf den ersten Vorrat, und der ist länger als das, was hier geprüft wird. Ein Ersatzfilm wird weggeworfen und der Sender
 * neu geholt, bis er kommt ([rejected] sagt, wann).
 *
 * Steht das Bild auch nach [ATTEMPTS] Verbindungen, und der Zugang ist frei, dann gehört das so (Infotafel, Radio mit Standbild): Es wird gezeigt.
 */
object SenderCheck {
    /** Statt des Senders kam ein Ersatzfilm. Die Verbindung taugt nichts, die nächste vielleicht. */
    class Substitute(message: String) : IOException(message)

    private class State {
        /** So oft in Folge kam nur ein Ersatzfilm, und wann zuletzt. */
        var times = 0
        var lastAt = 0L
        /** Der Anbieter sagt, die erlaubten Verbindungen sind belegt; seit wann. */
        var busy = false
        var busySince = 0L
        /** Der Anbieter sagt ausdrücklich, es ist noch eine Verbindung frei. */
        var free = false
        /** Sein Bild steht wirklich: Es wurde nach [ATTEMPTS] Verbindungen gezeigt. */
        var still = false
        /** Womit die letzte Verbindung begann, und ob der Anbieter sie gleich wieder beendete. */
        var start = 0L
        var endedAtOnce = false
        /** Er selbst beginnt mit diesem Bild, obwohl es wie ein Ersatzfilm aussah: So kam es auch bei freiem Zugang immer wieder. Gilt nur für ihn. */
        var own: Long? = null
    }

    private const val MAX_STATES = 60
    private val states = object : LinkedHashMap<String, State>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>) = size > MAX_STATES
    }
    /** Womit Verbindungen begannen: seit wann, und bei welchen Sendern. */
    private class Start(val at: Long) { val channels = HashSet<String>() }
    /**
     * Anbieter und erstes Bild → [Start]. Beginnen mehrere Sender gleich, ist es ein Ersatzfilm. Dass ein einzelner immer gleich beginnt, beweist nichts:
     * Mancher Anbieter startet seine Dauerschleifen („24/7“) mit jeder Verbindung von vorn.
     */
    private val starts = object : LinkedHashMap<String, Start>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Start>) = size > MAX_STATES
    }
    /** Erste Bilder bekannter Ersatzfilme, damit auch bewegte gleich auffallen. Bleiben gespeichert. */
    private val films = LinkedHashSet<Long>()
    private val lock = Any()

    internal const val KEY = "ersatzfilme"
    @Volatile internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    internal fun restore(text: String) = synchronized(lock) { text.split(' ').mapNotNullTo(films) { it.toLongOrNull(16) }; Unit }

    internal fun forget() = synchronized(lock) { states.clear(); starts.clear(); films.clear() }

    private fun state(source: String) = states.getOrPut(source) { State() }

    // ---------------------------------------------------------------- Prüfen

    /**
     * Der Strom [input] einer neuen Verbindung zu [source], sobald feststeht, dass er der Sender ist: vollständig, auch das schon Gelesene. Sonst
     * [Substitute]. [part]: Es ist nur ein Teil (HLS). War er zu kurz, um etwas zu sehen, kommt er so zurück, sonst vorher [onSender]. [onRead]: Es kommen
     * Daten (für die Überwachung der Verbindung).
     */
    fun admit(source: String, input: InputStream, part: Boolean = false, onSender: () -> Unit = {}, onRead: (Int) -> Unit = {}): InputStream {
        val look = Look(source)
        val held = ByteArrayOutputStream(START_BYTES)
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n > 0) {
                onRead(n)
                held.write(buffer, 0, n)
                look.feed(buffer, n)
            }
            if (n < 0 && part && look.verdict == null) return ByteArrayInputStream(held.toByteArray())
            val verdict = when {
                look.verdict != null -> look.verdict
                // Schon zu Ende, bevor etwas zu sehen war: So endet kein Sender. Ohne jedes Bild ist es etwas anderes (leere Antwort, Fehlertext).
                n < 0 -> if (look.pictures > 0) "endet sofort wieder" else ""
                held.size() >= (if (look.known) MAX_BYTES else FOREIGN_BYTES) -> ""
                else -> null
            } ?: continue
            settle(source, look, verdict)
            onSender()
            return SequenceInputStream(ByteArrayInputStream(held.toByteArray()), input)
        }
    }

    /**
     * Dasselbe für einen Sender in Teilen (HLS): [part] ist einer davon, ganz geladen. true = es ist der Sender, false = das zeigt erst der nächste
     * Teil, sonst [Substitute].
     */
    fun admit(source: String, part: ByteArray): Boolean {
        val look = Look(source)
        look.feed(part, minOf(part.size, MAX_BYTES))
        val verdict = look.verdict ?: if (part.size >= MAX_BYTES) "" else return false
        settle(source, look, verdict)
        return true
    }

    private fun settle(source: String, look: Look, verdict: String) {
        if (verdict.isEmpty()) return plays(source)
        if (accept(source, look)) return
        synchronized(lock) { state(source).let { it.times++; it.lastAt = clock() } }
        throw Substitute("Anbieter schickt statt des Senders einen Ersatzfilm ($verdict)")
    }

    /** Der Anfang einer Verbindung. [verdict]: null = noch offen, leer = der Sender, sonst was dagegen spricht. */
    private class Look(private val source: String) {
        var verdict: String? = null; private set
        var pictures = 0; private set
        /** Das ist MPEG-TS, die Spuren sind bekannt. */
        var known = false; private set
        /** Beginnt wie dieser Ersatzfilm. */
        var film: Long? = null; private set
        private var firstUs = 0L
        private var lastUs = 0L
        private var keyUs = Long.MIN_VALUE
        /** Alles außer den ganzen Bildern: So viel bewegt sich. */
        private var movedBytes = 0L
        private var movingBytes = MOVING_BYTES
        private var soundFromUs = Long.MIN_VALUE

        private val demuxer = TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) {
                known = true
                if (tracks.none { it.codec.kind == Kind.VIDEO }) sender()
            }

            override fun onSample(sample: Sample) {
                if (verdict != null) return
                when (sample.track.codec.kind) {
                    Kind.VIDEO -> picture(sample)
                    // Bild angekündigt, es kommt aber nur Ton: Radio.
                    Kind.AUDIO -> if (pictures == 0) {
                        if (soundFromUs == Long.MIN_VALUE) soundFromUs = sample.timeUs
                        if (sample.timeUs - soundFromUs !in 0..SOUND_ONLY_US) sender()
                    }
                    else -> Unit
                }
            }
        }, quiet = true)

        fun feed(data: ByteArray, length: Int) = demuxer.feed(data, 0, length)

        private fun sender() { if (verdict == null) verdict = "" }

        private fun picture(sample: Sample) {
            if (pictures++ == 0) {
                firstUs = sample.timeUs
                lastUs = sample.timeUs
            }
            // Zeit springt: Das ist kein Film von vorn bis hinten.
            if (sample.timeUs < firstUs - JUMP_US || sample.timeUs > lastUs + JUMP_US) return sender()
            lastUs = maxOf(lastUs, sample.timeUs)
            if (sample.keyframe) {
                if (keyUs == Long.MIN_VALUE) print(sample.data).takeIf { knownFilm(source, it) }?.let {
                    film = it
                    verdict = "bekannter Film"
                    return
                }
                // Kleine Bilder brauchen weniger.
                if (keyUs == Long.MIN_VALUE) VideoConfig.forTrack(sample.track, sample.data)?.takeIf { it.width > 0 && it.height > 0 }?.let {
                    movingBytes = (MOVING_BYTES * it.width * it.height / SMALL_PIXELS).coerceIn(MOVING_BYTES / 12, MOVING_BYTES)
                }
                // Dicht hintereinander: ein Strom nur aus ganzen Bildern, da zählen sie mit.
                if (keyUs != Long.MIN_VALUE && sample.timeUs - keyUs < KEY_EVERY_US) movedBytes += sample.data.size
                keyUs = sample.timeUs
            } else movedBytes += sample.data.size
            val spanUs = lastUs - firstUs
            if (spanUs < MIN_US) return
            if (movedBytes * 1_000_000 / spanUs >= movingBytes) sender()
            else if (spanUs >= STILL_US) verdict = "das Bild steht, ${movedBytes * 1_000_000 / spanUs / 1024} KB je Sekunde"
        }
    }

    private fun print(picture: ByteArray): Long = CRC32().run { update(picture); (picture.size.toLong() shl 32) or value }

    /** Beginnt [source] mit dem ersten Bild [print] eines Ersatzfilms? */
    private fun knownFilm(source: String, print: Long): Boolean {
        val all = synchronized(lock) {
            val state = state(source)
            val now = clock()
            val start = starts.getOrPut(startKey(source, print)) { Start(now) }
            start.channels += source.substringAfter("://").substringBefore('?').substringAfter('/').removePrefix("live/").removeSuffix(".ts").removeSuffix(".m3u8")
            // Mehrere Sender beginnen gleich, obwohl der Vorlauf eines Senders längst vorbei wäre (denselben gibt es oft unter zwei Adressen). Oder er
            // begann eben erst so und war gleich wieder zu Ende: ein fertiger Film.
            val proof = start.channels.size >= FILM_CHANNELS && now - start.at > START_MS || state.endedAtOnce && state.start == print
            state.start = print
            state.endedAtOnce = false
            if (state.own == print) return false
            if (print in films) return true
            if (!proof) return false
            films += print
            while (films.size > MAX_FILMS) films.remove(films.first())
            text()
        }
        ProviderTls.keep(KEY, all)
        return true
    }

    private fun startKey(source: String, print: Long) = "${source.substringAfter("://").substringBefore('/')} $print"

    private fun text() = films.joinToString(" ") { it.toString(16) }

    /** Doch zeigen? Nur, wenn es oft genug versucht wurde und niemand anders die Verbindung belegt. */
    private fun accept(source: String, look: Look): Boolean {
        val film = look.film
        val all = synchronized(lock) {
            val state = state(source)
            if (look.pictures == 0) return true
            if (clock() - state.lastAt > EPISODE_MS) { state.times = 0; state.busy = false; state.free = false }
            val enough = if (film != null && state.free) ATTEMPTS_FREE else if (film == null && state.still) ATTEMPTS_STILL else ATTEMPTS
            if (state.busy || state.times + 1 < enough) return false
            state.times = 0
            if (film == null) {
                state.still = true
                DnaLog.i(TAG, "Anbieter schickt auch nach mehreren Verbindungen nur ein stehendes Bild, der Zugang ist frei: Es wird gezeigt")
                return true
            }
            state.own = film
            DnaLog.i(TAG, "Der Sender beginnt auch nach mehreren Verbindungen wie ein Ersatzfilm, der Zugang ist nicht belegt: Er wird gezeigt")
            // Bei anderen bleibt der Verdacht, wenn mehrere so beginnen.
            if ((starts[startKey(source, film)]?.channels?.size ?: 0) >= FILM_CHANNELS || !films.remove(film)) return true
            text()
        }
        ProviderTls.keep(KEY, all)
        return true
    }

    /** Der Sender läuft: Beim nächsten Mal beginnt das Zählen von vorn. */
    private fun plays(source: String) = synchronized(lock) {
        states[source]?.let {
            if (it.times > 0) DnaLog.i(TAG, "Anbieter: nach ${it.times} ${if (it.times == 1) "Ersatzfilm" else "Ersatzfilmen"} kommt der Sender")
            it.times = 0
            it.busy = false
            it.free = false
            it.still = false
        }
        Unit
    }

    /** Der Anbieter hat die Verbindung selbst beendet, nach [lastedMs]. */
    fun ended(source: String, lastedMs: Long) = synchronized(lock) { state(source).endedAtOnce = lastedMs < AT_ONCE_MS }

    // ---------------------------------------------------------------- Danach

    /**
     * [source] schickte einen Ersatzfilm, die Verbindung ist zu. Liefert, wie lange (ms) es sich noch zu warten lohnt, dann neu verbinden. Ab dem zweiten
     * Mal fragt die App den Anbieter mit [http], ob der Zugang noch belegt ist. Ist er das, wartet sie hier, bis er frei wird: Mit jeder neuen Verbindung
     * bliebe er es nur länger. [alive]: Will ihn noch jemand sehen? [pause] wartet so viele ms.
     */
    fun rejected(source: String, http: OkHttpClient, userAgent: String?, pause: (Long) -> Unit = Thread::sleep, alive: () -> Boolean = { true }): Long {
        val times = synchronized(lock) { state(source).times.coerceAtLeast(1) }
        val wait = WAIT_MS[minOf(times, WAIT_MS.size) - 1]
        DnaLog.i(TAG, "Anbieter: Ersatzfilm statt des Senders ($times. Mal)")
        if (times < 2) return wait
        val was = awaitFree(source, http, userAgent, pause, alive)
        if (was != true) ProviderTls.notTheChannel(source)
        return if (was == true || !alive()) 0 else wait
    }

    /**
     * Fragt den Anbieter, ob der Zugang in [source] noch belegt ist, und wartet, bis er frei wird (höchstens [BUSY_MS]). true = er war belegt, jetzt gleich
     * neu verbinden, false = er ist frei, null = der Anbieter sagt es nicht. Auch nach einer Ablehnung (HTTP 403, 460, 509 …).
     */
    fun awaitFree(source: String, http: OkHttpClient, userAgent: String?, pause: (Long) -> Unit = Thread::sleep, alive: () -> Boolean = { true }): Boolean? {
        val until = clock() + BUSY_MS
        var was = false
        while (alive()) {
            val busy = occupied(source, http, userAgent)
            synchronized(lock) {
                val state = state(source)
                if (busy == true && !state.busy) state.busySince = clock()
                state.busy = busy == true
                state.free = busy == false
                if (busy == true || state.times > 0) state.lastAt = clock()
            }
            if (busy != true) return if (was) true else busy
            if (!was) DnaLog.i(TAG, "Anbieter: Der Zugang ist noch belegt, warte, bis er frei ist")
            was = true
            if (clock() >= until) break
            pause(BUSY_ASK_MS)
        }
        return was
    }

    /** Führt [fetch] aus, und solange statt des Senders [source] ein Ersatzfilm kommt, noch einmal (bis zu [ATTEMPTS] mal). Für Messungen und Tests. */
    internal inline fun <T> persist(source: String, http: OkHttpClient, userAgent: String?, fetch: () -> T): T {
        var tries = 0
        while (true) {
            try {
                return fetch()
            } catch (e: Substitute) {
                if (++tries >= ATTEMPTS) throw e
                Thread.sleep(rejected(source, http, userAgent))
            }
        }
    }

    /** Wird [source] gerade neu geholt, weil statt seiner Ersatzfilme kamen oder der Zugang belegt ist? Dann hängt nichts, und niemand muss von vorn anfangen. */
    fun waiting(source: String?): Boolean =
        source != null && synchronized(lock) { states[source]?.let { (it.times > 0 || it.busy) && clock() - it.lastAt < EPISODE_MS } == true }

    /** So lange (ms) belegt laut Anbieter schon jemand anders den Zugang, 0 = niemand. */
    fun busyMs(source: String?): Long = if (source == null) 0 else synchronized(lock) {
        states[source]?.takeIf { it.busy && clock() - it.lastAt < EPISODE_MS }?.let { clock() - it.busySince } ?: 0
    }

    /** [source] läuft, sein Bild steht aber (siehe [ATTEMPTS]): Gibt es eine andere Fassung, ist sie besser. */
    fun stands(source: String?): Boolean = source != null && synchronized(lock) { states[source]?.let { it.still && it.times == 0 } == true }

    /** Sind alle Verbindungen, die der Zugang in [source] erlaubt, gerade belegt? null = der Anbieter sagt es nicht. */
    internal fun occupied(source: String, http: OkHttpClient, userAgent: String?): Boolean? {
        val url = account(source) ?: return null
        val request = Request.Builder().url(url).apply { userAgent?.let { header("User-Agent", it) } }.build()
        val account = runCatching {
            http.newBuilder().callTimeout(ASK_MS, TimeUnit.MILLISECONDS).build().newCall(request).execute()
                .use { if (it.isSuccessful) XtreamParsing.account(it.body.byteStream()) else null }
        }.getOrNull() ?: return null
        val most = account.maxConnections?.takeIf { it > 0 } ?: return null
        return (account.activeConnections ?: return null) >= most
    }

    /** Die Auskunft über den Zugang, aus der Adresse eines Xtream-Senders („…/live/name/passwort/1.ts“ oder ohne „live“). */
    internal fun account(source: String): HttpUrl? {
        val url = source.toHttpUrlOrNull() ?: return null
        val parts = url.pathSegments
        val at = if (parts.firstOrNull() == "live") 1 else 0
        if (parts.size != at + 3 || parts[at + 2].substringBefore('.').toLongOrNull() == null) return null
        return url.newBuilder().encodedPath("/player_api.php").query(null)
            .addQueryParameter("username", parts[at]).addQueryParameter("password", parts[at + 1]).build()
    }

    private const val TAG = "DnaSender"
    private const val START_BYTES = 256 * 1024
    /** So viel braucht kein stehendes Bild. */
    private const val MAX_BYTES = 1536 * 1024
    /**
     * Bis hier keine Spurliste: Es ist etwas anderes als MPEG-TS, oder es kommt so viel auf einmal, dass sie noch aussteht. Ein Ersatzfilm nennt seine
     * Spuren in den ersten paar KB.
     */
    private const val FOREIGN_BYTES = 64 * 1024
    /** So viel Sendung genügt, um Bewegung zu sehen. Der Vorrat, auf den die Wiedergabe wartet, ist länger. */
    private const val MIN_US = 400_000L
    /** So lange darf es am Anfang stillstehen (Schwarzblende vor der Werbung). */
    private const val STILL_US = 2_000_000L
    /** Bewegung kostet mindestens so viel je Sekunde: gemessen 93 KB bei 0,7 Mbit/s, Tafel und Schwarz 1 bis 3 KB (ohne die ganzen Bilder). */
    private const val MOVING_BYTES = 10_000L
    private const val SMALL_PIXELS = 720L * 576
    private const val KEY_EVERY_US = 350_000L
    private const val JUMP_US = 10_000_000L
    private const val SOUND_ONLY_US = 3_000_000L
    /** Mit so vielen Verbindungen versucht es die App, dann zeigt sie, was kommt; [ATTEMPTS_STILL]: War das bei diesem Sender schon so, geht es schneller. */
    internal const val ATTEMPTS = 5
    private const val ATTEMPTS_STILL = 2
    /** Er bewegt sich, beginnt aber wie ein Ersatzfilm, und der Anbieter sagt, der Zugang ist frei: So oft genügt dann. */
    private const val ATTEMPTS_FREE = 3
    private val WAIT_MS = longArrayOf(700, 1_200, 2_000, 3_000, 4_000)
    /** So lange nach dem letzten Ersatzfilm gehört der nächste noch dazu. */
    private const val EPISODE_MS = 20_000L
    private const val AT_ONCE_MS = 3_000L
    private const val ASK_MS = 4_000L
    /** Ist der Zugang belegt: so oft nachfragen, und so lange, bis es trotzdem eine neue Verbindung versucht (falls der Anbieter sich verzählt). */
    private const val BUSY_ASK_MS = 1_500L
    private const val BUSY_MS = 10_000L
    private const val MAX_FILMS = 20
    /** So viele Sender eines Anbieters beginnen mit demselben Bild: Dann ist es keiner von ihnen. Zwei können derselbe unter zwei Adressen sein. */
    private const val FILM_CHANNELS = 3
    /** So lange kann ein laufender Sender gleich beginnen: der Vorlauf des Anbieters. */
    private const val START_MS = 20_000L
}
