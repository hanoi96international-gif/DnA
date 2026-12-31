package de.ayutv.data.net

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.concurrent.thread

/**
 * HTTPS zum IPTV-Anbieter, wo er es kann. Fast alle Playlists nennen „http://“-Adressen: Benutzername, Passwort und jeder
 * angesehene Sender gehen dann lesbar über die Leitung – für den Internetanbieter, im WLAN und für den Betreiber des Proxys.
 * Viele Server beherrschen HTTPS trotzdem. Das findet die App selbst heraus und nimmt dann diesen Weg.
 *
 * Ablauf je Server (Name und Port aus der Playlist):
 * 1. Verbindungsprobe auf den üblichen Ports, ohne Zugangsdaten ([probe]). Antwortet dort niemand, zeigt eine Verbindung zum gewöhnlichen
 *    Port auf demselben Weg, ob es am Anbieter liegt oder am Weg dorthin ([obstacle]).
 * 2. Die nächste echte Anfrage geht über HTTPS. Kommt eine brauchbare Antwort, bleibt es dabei; kommt keine, wird dieselbe
 *    Anfrage sofort wie bisher gestellt und HTTPS erst später wieder versucht: nach 10 Minuten, einer Stunde, einem Tag ([refuseWay]).
 *    Listen, Bilder und Videos werden getrennt beurteilt: Mancher Anbieter liefert nur die Listen über HTTPS. Bleibt auf einem
 *    bewährten Weg ein Video aus, zeigt der Vergleich ohne HTTPS, woran es liegt ([mayCompare]).
 * 3. Leitet der Anbieter auf einen anderen Server um (Lastverteiler), gilt für den dasselbe ([redirects]). Kann der es nicht, sucht die App
 *    einen Weg, auf dem die Videos trotzdem ganz verschlüsselt kommen: über den Hauptserver ([detours]) oder als HLS ([asHls]). Käme das
 *    Video sonst gar nicht („Durchgehend“), versucht sie den Hauptserver gleich beim ersten. Alles Übrige prüft sie, sobald niemand schaut
 *    ([wanted], [searchQuietly]), oder wenn der Nutzer neu prüfen lässt ([recheck]). Was dabei herauskam, gilt drei Tage ([Tried]).
 *
 * Öffnet jemand einen Sender, der auch so spielen darf, wartet er auf nichts davon: dieselben Anfragen wie ohne die Suche nach HTTPS, und was die
 * App über einen Video-Server lernt, gilt für alle desselben Anbieters ([Fleet], [overall]). Bis 0.80.5 fragte sie mit „An“ bei jedem neuen
 * Video-Server erst den Hauptserver, ob er das Video selbst schickt. Schwieg der, blieb das Bild schwarz (Rückmeldung 31.12.).
 *
 * Jedes Nein gilt nur für den Weg, auf dem es kam: Mit einem anderen Proxy wird neu geprüft ([wayIs]).
 *
 * Zertifikate: Ein gültiges ist Pflicht für alle Dienste der App. Nur Server, die sonst gar nicht verschlüsselt würden, dürfen
 * ein selbst ausgestelltes haben. Dessen Schlüssel merkt sich die App; ein anderer fällt danach auf ([Trust]). Das schützt nicht so
 * gut wie ein gültiges Zertifikat, aber immer besser als Klartext.
 *
 * [onlyEncrypted]: Unverschlüsselt geht gar nichts mehr hinaus, es sei denn, der Weg selbst ist es ([plainAllowed]). [throughout]: auch dann nicht.
 */
object ProviderTls : Interceptor {
    /** Merkt sich das Gelernte über einen Neustart hinweg (verschlüsselt abgelegt). */
    interface Memory {
        fun all(): Map<String, String>
        fun put(key: String, value: String?)
    }

    @Volatile var onlyEncrypted = false
        set(value) {
            val on = value && !field
            field = value
            // Als HLS sucht die App nur damit: Vielleicht ist jetzt wieder etwas offen.
            if (on) signal()
        }
    /** „Durchgehend“: Ein VPN oder ein Proxy der Art „HTTPS“ genügt nicht, denn hinter ihm wäre es lesbar. Gilt nur mit [onlyEncrypted]. */
    @Volatile var throughout = false
    internal val strict: Boolean get() = onlyEncrypted && throughout
    val level: OnlyEncrypted get() = OnlyEncrypted.of(onlyEncrypted, throughout)
    /** Fernseher ohne DnA-TV holen das Bild offen vom Handy oder PC. „Durchgehend“ lässt auch das nicht zu, null: Es darf. */
    val castStopped: String?
        get() = if (!strict) null else "Dieser Fernseher kann das Bild nur unverschlüsselt empfangen. „Nur verschlüsselt“ steht auf „Durchgehend“ $WHERE"
    /** So lange ohne Antwort, dass es beim Wegschalten nicht nur Ungeduld war. Für Tests kürzer. */
    @Volatile internal var silentMs = 4_000L
    /** Geht alles aus diesem Gerät durch ein VPN? Einen Proxy der Art „HTTPS“ beurteilt [plainAllowed] selbst, je Verbindung. */
    @Volatile var pathEncrypted: () -> Boolean = { false }
    /**
     * Geht eine bestehende Verbindung mit dieser eigenen Adresse durch das VPN? Android hält alle darin fest, dort genügt [pathEncrypted].
     * Unter Windows kann eine einzelne daran vorbei laufen, etwa im Augenblick eines Ausfalls oder über IPv6.
     */
    @Volatile var insideVpn: (java.net.InetAddress?) -> Boolean = { pathEncrypted() }
    /** Für Tests stellbar. */
    @Volatile internal var clock: () -> Long = System::currentTimeMillis

    /** Warum es ohne HTTPS geht. */
    private enum class Why {
        /** Der Port ist zu, oder dahinter ist kein TLS. */
        NONE,
        /** Keine Antwort: ein Filter, vielleicht auch nur ein schlechter Augenblick. */
        SILENT,
        /** Der Proxy lässt die Verbindung nicht zu. */
        BLOCKED,
        /** Es kam eine Antwort, aber keine brauchbare. */
        ANSWER,
    }

    private sealed interface Answer

    /** [port] mit TLS; [pin] = Schlüssel eines selbst ausgestellten Zertifikats, null = gültiges. */
    private data class Tls(val port: Int, val pin: String?) : Answer

    /** Was ein Versuch ohne Erfolg zeigte; [note] kurz für Anzeige und Bericht, nie mit Namen oder Adressen. */
    private class Finding(val why: Why, val note: String) : Answer

    /** Ein Nein zu HTTPS, gilt bis [until]. [times]: das wievielte nacheinander, [at]: wann. */
    private class No(val until: Long, val why: Why, val times: Int, val at: Long, val note: String) {
        val active: Boolean get() = until > now()
        val text: String get() = "$note, " + java.text.SimpleDateFormat("dd.MM. HH:mm", java.util.Locale.GERMANY).format(java.util.Date(at))
        override fun toString() = "nein $until $why $times $at $note"

        companion object {
            /** null: von 0.75.0, ohne Grund und Weg. Das gilt nicht mehr, es wird neu geprüft. */
            fun read(text: String): No? = runCatching {
                val parts = text.split(' ', limit = 6)
                No(parts[1].toLong(), Why.valueOf(parts[2]), parts[3].toInt(), parts[4].toLong(), parts[5])
            }.getOrNull()
        }
    }

    /**
     * Auf diesem Weg kam schon etwas Brauchbares. [video]: nachweislich ein Video – dann ist ein Nein des Servers ein echtes Nein. [plainEnd]:
     * Das Video selbst schickte zuletzt dieser andere Server des Anbieters, und zwar ohne HTTPS (leer: welcher, ist nicht bekannt, bis 0.75.2).
     * [named]: In dessen Adresse stehen auch Benutzername oder Passwort (null: nicht bekannt, bis 0.80.0).
     */
    private data class Proof(val video: Boolean, val plainEnd: String? = null, val named: Boolean? = null) {
        override fun toString() = "ok" + (if (video) " $MEDIA" else "") +
            (if (plainEnd != null) " offen $plainEnd".trimEnd() + (if (plainEnd.isEmpty() || named == null) "" else if (named) " mit" else " ohne") else "")

        companion object {
            fun read(parts: List<String>): Proof {
                val open = parts.indexOf("offen")
                if (open < 0) return Proof(MEDIA in parts)
                return Proof(MEDIA in parts, parts.getOrElse(open + 1) { "" }, when (parts.getOrNull(open + 2)) { "mit" -> true; "ohne" -> false; else -> null })
            }
        }
    }

    @Volatile private var memory: Memory? = null
    private val found = ConcurrentHashMap<String, Tls>()
    /** Server aus [found], bei denen sich auf dem Weg, der jetzt gilt, noch nichts gezeigt hat. */
    private val unconfirmed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Schlüssel: „server:port“ (kein HTTPS) oder „server:port art“ (darüber kommt nichts Brauchbares). Auch abgelaufene: Sie zählen für das nächste Mal. */
    private val refused = ConcurrentHashMap<String, No>()
    /** Wege („server:port art“), auf denen schon etwas Brauchbares kam. */
    private val proven = ConcurrentHashMap<String, Proof>()
    private val failures = ConcurrentHashMap<String, Int>()
    /** Wege, auf denen mehrmals nichts kam, bis der Nutzer wegschaltete: Die nächste Anfrage vergleicht. */
    private val doubted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Vergleiche ohne HTTPS, die nichts brachten, je Weg, siehe [mayCompare]. */
    private val vain = ConcurrentHashMap<String, Vain>()
    private class Vain { val since = now(); val paths: MutableSet<String> = ConcurrentHashMap.newKeySet() }
    /** Probe ohne Erfolg, und ob der Server überhaupt da ist, war nicht zu sehen: Das zeigt die nächste Antwort. Gilt nur kurz. */
    private val unproven = ConcurrentHashMap<String, Unproven>()
    private class Unproven(val until: Long, val no: No) { val active: Boolean get() = until > now() }
    /** Server, zu denen gerade gar nichts durchkam, und warum. */
    private val stuck = ConcurrentHashMap<String, String>()
    private val hints = ConcurrentHashMap<String, Int>()
    /** Server, auf die ein anderer weiterleitete → HTTPS-Ports, die für jenen gelten. Anbieter nehmen meist für alle ihre Server denselben. */
    private val near = ConcurrentHashMap<String, Set<Int>>()
    /** Server mit Videos, der kein HTTPS kann → „name:port“ des Hauptservers, der sie unter derselben Adresse auch selbst schickt, mit HTTPS. */
    private val detours = ConcurrentHashMap<String, String>()
    /** Anbieter, deren Sender nur als HLS ganz verschlüsselt kommen. */
    private val asHls: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Sender, die es dort nicht als HLS gibt. */
    private val notAsHls: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Server mit Videos ohne HTTPS → was dabei herauskam, als die App für sie einen anderen Weg suchte. */
    private val searched = ConcurrentHashMap<String, Tried>()
    /** Anbieter → was zuletzt für alle seine Server mit Videos herauskam. Er hat oft ein Dutzend davon, und sie sind gleich eingerichtet. */
    private val overall = ConcurrentHashMap<String, Tried>()
    /** Anbieter → seine Server mit Videos, die kein HTTPS haben ([Fleet]). */
    private val fleets = ConcurrentHashMap<String, Fleet>()
    /** Server mit Videos → der Anbieter („name:port“ des Servers, der dorthin schickte). Nur im Speicher. */
    private val owners = ConcurrentHashMap<String, String>()

    /** Diese Server ([keys]) eines Anbieters haben nachweislich kein HTTPS, zuletzt so gesehen [at]; [note]: was dabei herauskam. */
    private class Fleet(val at: Long, val keys: Set<String>, val why: Why, val note: String) {
        val active: Boolean get() = now() - at in 0 until 3 * DAY
        /** So viele sprechen auch für die übrigen: Bei denen klopft die App nicht mehr an. */
        val settled: Boolean get() = active && keys.size >= SPEAKERS
        override fun toString() = "$FLEET $at $why ${keys.joinToString(",")} $note"

        companion object {
            fun read(text: String): Fleet? = runCatching {
                val parts = text.split(' ', limit = 5)
                Fleet(parts[1].toLong(), parts[3].split(',').toSet(), Why.valueOf(parts[2]), parts[4])
            }.getOrNull()
        }
    }

    /** Server mit Videos → Sender (Pfade), die nur er schickt und der Hauptserver nicht. */
    private val elsewhere = ConcurrentHashMap<String, MutableSet<String>>()
    /** … und wie viele es zuletzt nacheinander waren ([miss]). */
    private val misses = ConcurrentHashMap<String, Int>()

    private enum class Found {
        /** Beim Abspielen: Der Hauptserver schickt sie nicht selbst. Mehr ist noch nicht versucht. */
        NOT_FROM_MAIN,
        /** Gerade lief kein Sender, das sagt nichts. */
        NOTHING_PLAYED,
        /** Es gibt keinen anderen Weg. Als HLS ist es nicht versucht, das geht nur mit [onlyEncrypted]. */
        NO_WAY,
        /** Es gibt keinen anderen Weg, auch nicht als HLS. */
        NO_WAY_NOR_HLS,
    }

    /** Ergebnis einer Suche von [at]. */
    private class Tried(val at: Long, val found: Found) {
        /** Gilt noch. Danach sucht die App von selbst noch einmal: Anbieter stellen um. */
        val active: Boolean get() = now() - at in 0 until if (found == Found.NOTHING_PLAYED) 6 * HOUR else 3 * DAY
        /** Bis dahin ist die Frage beantwortet. */
        val settled: Boolean get() = active && when (found) { Found.NOT_FROM_MAIN -> false; Found.NO_WAY -> !onlyEncrypted; else -> true }
        /** Der Hauptserver springt nicht ein. */
        val closed: Boolean get() = active && found != Found.NOTHING_PLAYED
        override fun toString() = "$SEARCHED $at $found"

        companion object {
            fun read(parts: List<String>): Tried? = runCatching { Tried(parts[1].toLong(), Found.valueOf(parts[2])) }.getOrNull()
        }
    }

    private val signals = MutableStateFlow(0)
    /** Ändert sich, sobald ein Video lesbar kam und offen ist, ob es auch anders ginge ([worthSearching]). Dann sucht die App, sobald niemand schaut. */
    val wanted: StateFlow<Int> get() = signals
    /** Immer nur eine Suche: Mancher Anbieter erlaubt nur eine Verbindung. */
    private val searching = java.util.concurrent.locks.ReentrantLock()
    /** Der Nutzer lässt gerade selbst prüfen: Die Suche nebenbei macht Platz. */
    private val asking = java.util.concurrent.atomic.AtomicInteger()
    /** Die Suche, die gerade läuft, ohne dass ein Zuschauer darauf wartet, und die Server, um die es ihr geht. */
    @Volatile private var running: Running? = null
    private class Running(val hosts: Set<String>) { @Volatile var viewer = false; @Volatile var finder: EncryptedVideo? = null }

    /**
     * Jemand schaut etwas von [host] an: Dann gehört die Verbindung ihm, und die Suche hört auf, noch bevor seine Anfrage hinausgeht. Bis 0.80.5
     * lief „sucht einen verschlüsselten Weg …“ aus den Einstellungen dabei weiter. Erlaubt der Anbieter nur eine Verbindung, schickt er dann statt
     * des Senders einen schwarzen Ersatzfilm (Foto und Kurzbericht 30.12.: drei Sender in 30 s).
     */
    private fun makeRoom(host: String) {
        val name = host.lowercase()
        watched[name] = now()
        running?.takeIf { name in it.hosts }?.let { it.viewer = true; it.finder?.stop() }
        val open = synchronized(asides) { asides.filter { it.first == name }.also(asides::removeAll) }
        open.forEach { it.second.cancel() }
    }

    /** Der Player, in dem gerade jemand schaut. Unter Windows gibt es nur einen, dort bleibt das null. */
    private var viewer: Any? = null

    /** Der Player [who] ist zu sehen. */
    fun viewerCame(who: Any) = synchronized(asides) { viewer = who }

    /**
     * Der Zuschauer hat den Player [who] verlassen: Die Vorschau und was sonst nebenbei läuft, darf gleich wieder an die Verbindung. Zur nächsten Folge
     * öffnet Android den neuen Player, bevor der alte zu ist: Dann gehört sie schon dem neuen.
     */
    fun viewerLeft(who: Any? = null) = synchronized(asides) {
        if (viewer === who) {
            viewer = null
            watched.clear()
        }
    }

    /** Anbieter → wann zuletzt jemand etwas von ihm anzuschauen begann. */
    private val watched = ConcurrentHashMap<String, Long>()
    /** Was gerade nebenbei läuft ([aside]). */
    private val asides = ArrayDeque<Pair<String, okhttp3.Call>>()
    private object Aside

    /**
     * Für alles, was die App nebenbei von einem Sender oder Film holt: Vorschau, Sender-Check, Messungen, Untertitel im Voraus. Schaut jemand etwas vom
     * selben Anbieter an, wird es getrennt, noch bevor die Anfrage des Zuschauers hinausgeht, und so bald auch nicht wieder verbunden. Vorher endete
     * es irgendwann danach von selbst, und so lange war die einzige erlaubte Verbindung belegt.
     */
    fun aside(http: OkHttpClient): OkHttpClient = http.newBuilder().apply {
        interceptors().add(0) { chain -> chain.proceed(chain.request().newBuilder().tag(Aside::class.java, Aside).build()) }
    }.build()

    private fun giveWay(host: String, call: okhttp3.Call) {
        val name = host.lowercase()
        // Erst eintragen, dann nachsehen: Beginnt jemand genau jetzt, trennt entweder er oder sie hält selbst an.
        synchronized(asides) {
            asides += name to call
            while (asides.size > MAX_ASIDES) asides.removeFirst()
        }
        if (watched[name]?.let { now() - it in 0 until ASIDE_PAUSE } == true) throw IOException("Die Verbindung gehört gerade dem Zuschauer")
    }

    /** Wie die letzten Sender und Filme ankamen: Adresse → ganz verschlüsselt? Nur im Speicher ([arrival]). */
    private val arrivals = Recent<Boolean>()
    /** Unterlisten eines HLS-Senders → seine Adresse. */
    private val parents = Recent<String>()
    /** Sender (Pfad) → der Server ohne HTTPS, zu dem der Anbieter ihn zuletzt schickte. */
    private val ends = Recent<String>()
    /** Sender (Pfad) → der Server ohne HTTPS, statt dem ihn zuletzt der Hauptserver schickte. */
    private val rounds = Recent<String>()

    /**
     * Statt des Senders [url] kam ein Ersatzfilm, obwohl der Zugang frei ist. Kam er über den Hauptserver ([detours]), hat der den Sender nicht: Ab jetzt
     * kommt er wieder von dort, wohin der Anbieter ihn schickt. Sonst bliebe er für immer schwarz.
     */
    fun notTheChannel(url: String) {
        val path = parse(url)?.encodedPath ?: return
        rounds.remove(path)?.let { miss(it, path) }
    }

    /** Server → die Server ohne HTTPS, zu denen er Videos schickt, und wie oft. Nur im Speicher ([openServers]). */
    private val sentTo = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()

    private class Recent<T> {
        private val values = object : LinkedHashMap<String, T>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>?) = size > 100
        }
        operator fun get(key: String): T? = synchronized(values) { values[key] }
        operator fun set(key: String, value: T) = synchronized(values) { values[key] = value }
        fun remove(key: String): T? = synchronized(values) { values.remove(key) }
        fun clear() = synchronized(values) { values.clear() }
    }
    /** Für Tests kürzer. */
    @Volatile internal var pauseMs = 1_500L
    private val probing = ConcurrentHashMap<String, CountDownLatch>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val background by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "ProviderTls").apply { isDaemon = true } } }
    @Volatile private var client: OkHttpClient? = null
    /** Weg ins Internet ([AppProxy]), der gerade gilt, und der, für den das Gemerkte gilt. */
    @Volatile private var way: String? = null
    @Volatile private var knownWay: String? = null

    /** Versuch einer Anfrage: Welche HTTPS-Wege hat sie benutzt (der Reihe nach), und welche zum Vergleich ausgelassen? */
    private class Attempt(val path: String, val mayDetour: Boolean) {
        val used: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        val skipped: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Server, statt dem der Hauptserver gefragt wurde ([detours]). */
        @Volatile var around: String? = null
        @Volatile var main: String? = null
        /** Ob der Hauptserver einspringt, zeigt erst dieser Versuch. */
        @Volatile var trial = false
        /** Auch der Hauptserver schickte wieder zu einem Server ohne HTTPS. */
        @Volatile var ledBack = false
        /** Hat geantwortet und weitergeleitet. */
        val passed: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /**
         * Wohin es zuletzt ohne HTTPS weiterging. Kommt von dort nichts, liegt es an diesem Server und nicht an dem, der dorthin schickte: Bis
         * 0.80.5 galt nach dem dritten Mal der Hauptserver als stumm, und seine Adressen mit Benutzername und Passwort gingen ohne HTTPS hinaus.
         */
        @Volatile var open = false
        /**
         * Woran es liegen kann, wenn nichts kommt: am letzten eigenen HTTPS-Weg. Hat der schon weitergeleitet, dann vielleicht an einem davor, der
         * an die falsche Stelle schickte. Früher galt immer alles als schuld: Konnte nur der Lastverteiler kein HTTPS, ging auch die Adresse
         * davor wieder lesbar hinaus, mit Benutzername und Passwort darin.
         */
        val suspects: List<String> get() = used.lastOrNull()?.takeIf { it !in passed }?.let(::listOf) ?: used.filter { !open || proven[it]?.video != true }
    }

    /** Einmal beim Start: [http] (über ihn läuft auch die Probe, also über Proxy und Tunnel) und das Gemerkte. */
    fun start(http: OkHttpClient, memory: Memory) {
        client = http
        knownWay = null
        for ((key, value) in runCatching { memory.all() }.getOrDefault(emptyMap())) {
            if (key.endsWith(" ${OpenStretch.KEY}")) {
                OpenStretch.restore(key.substringBefore(' '), value)
                continue
            }
            if (key == de.ayutv.player.dna.engine.SenderCheck.KEY) {
                de.ayutv.player.dna.engine.SenderCheck.restore(value)
                continue
            }
            val parts = value.split(' ')
            when (parts[0]) {
                "tls" -> parts.getOrNull(1)?.toIntOrNull()?.let { found[key] = Tls(it, parts.getOrNull(2)) }
                "ok" -> proven[key] = Proof.read(parts)
                AROUND -> parts.getOrNull(1)?.let { detours[key.substringBefore(' ')] = it }
                HLS -> asHls += key.substringBefore(' ')
                SEARCHED -> Tried.read(parts)?.let { (if (key.endsWith(" $OVERALL")) overall else searched)[key.substringBefore(' ')] = it }
                FLEET -> Fleet.read(value)?.let { fleets[key.substringBefore(' ')] = it }
                SURVEY -> Survey.read(parts)?.let { surveys[key.substringBefore(' ')] = it }
                "nein" -> No.read(value)?.let { refused[key] = it } ?: memory.put(key, null)
                WAY -> knownWay = parts.getOrNull(1)
                PORT -> parts.getOrNull(1)?.toIntOrNull()?.let { hints[key.substringBefore(' ')] = it }
            }
        }
        this.memory = memory
        compareWay()
        if (proven.any { (use, proof) -> worth(proof.plainEnd, use.substringBefore(' ')) }) signal()
    }

    private fun signal() = signals.update { it + 1 }

    /**
     * Ab jetzt geht es auf diesem Weg hinaus ([next] erkennt ihn wieder: „direkt“ oder welche Proxys). War es vorher ein anderer, zählt kein Nein von dort:
     * Ein Proxy, der HTTPS nicht durchließ, ließ den Anbieter sonst noch einen Tag lang als „kann kein HTTPS“ dastehen, auch wenn er längst wieder aus war.
     */
    internal fun wayIs(next: String) {
        way = next
        compareWay()
    }

    @Synchronized private fun compareWay() {
        val next = way ?: return
        val memory = memory ?: return
        if (next == knownWay) return
        if (knownWay != null) {
            dropVerdicts()
            unconfirmed += found.keys
        }
        knownWay = next
        memory.put(WAY, "$WAY $next")
    }

    /** Was über HTTPS kam und was nicht. Dass ein Server es kann, hängt nicht am Weg und bleibt. */
    private fun dropVerdicts() {
        val keys = refused.keys + proven.keys + searched.keys.map { "$it $SEARCHED" } + surveys.keys.map { "$it $SURVEY" } +
            overall.keys.map { "$it $OVERALL" } + fleets.keys.map { "$it $FLEET" }
        refused.clear(); proven.clear(); failures.clear(); unproven.clear(); stuck.clear(); doubted.clear(); vain.clear()
        searched.clear(); surveys.clear(); elsewhere.clear(); misses.clear(); overall.clear(); fleets.clear()
        for (key in keys) if (!found.containsKey(key)) memory?.put(key, null)
    }

    /** Der Anbieter nennt seinen HTTPS-Port selbst (Anmeldung bei Xtream). */
    fun hint(url: String, port: Int?) {
        val key = keyOf(url) ?: return
        if (port == null || port !in 1..65535 || hints.put(key, port) == port) return
        memory?.put("$key $PORT", "$PORT $port")
        // Gefragt wurden seine Server mit Videos noch ohne diesen Port.
        if (port !in USUAL && port != PRESET) anotherLook(key)
        // Sein Server mit den Videos galt bisher als „kann es nicht“, vielleicht nur, weil dieser Port noch nicht bekannt war.
        if (port !in USUAL) proven["$key $MEDIA"]?.plainEnd?.ifEmpty { null }?.takeIf { !found.containsKey(it) }?.let { end ->
            nearTo(end, key)
            refused.remove(end)
            unproven.remove(end)
            memory?.put(end, null)
            later(end)
        }
        if (!found.containsKey(key)) {
            // Die Probe kannte ihn noch nicht: gleich noch einmal.
            refused.remove(key)
            unproven.remove(key)
            later(key)
        }
    }

    /** Server neuer Playlists schon einmal prüfen, damit gleich die erste Anmeldung verschlüsselt ist. Wartet höchstens einige Sekunden. */
    fun learn(url: String) {
        val key = keyOf(url) ?: return
        if (!found.containsKey(key) && !isRefused(key)) probe(key)
    }

    /**
     * Prüft, was auf dem jetzigen Weg noch offen ist: die Playlist [url] und die Server ihrer Sender ([streams], siehe [status]). Wartet auf das
     * Ergebnis, höchstens einige Sekunden je Server.
     */
    fun check(url: String, streams: Collection<String> = emptyList()): Status {
        for (key in servers(url, streams)) if ((!found.containsKey(key) || key in unconfirmed) && !isRefused(key)) probe(key, again = true)
        return status(url, streams)
    }

    /**
     * Wie [check], aber alles neu und gründlich: Was vorher herauskam, zählt nicht mehr, und gefragt wird mit Geduld und auch an seltenen Ports.
     * Kommen die Videos von einem Server ohne HTTPS, sucht die App an [channels] (Adressen von Sendern und Filmen, die laufen sollten, die
     * wichtigsten zuerst) nach einem anderen Weg; [agent]: Kennung des Players. [stopped]: Niemand wartet mehr darauf. Dann, oder sobald jemand
     * etwas von diesem Anbieter anschaut, hört sie sofort auf, und es bleibt, wie es vorher war.
     */
    fun recheck(
        url: String, streams: Collection<String> = emptyList(), channels: Collection<String> = emptyList(), agent: String? = null, stopped: () -> Boolean = { false },
    ): Status {
        asking.incrementAndGet()
        searching.lock()
        val mine = Running(hosts(url, streams)).also { running = it }
        try {
            return recheckNow(url, streams, channels, agent) { mine.viewer || stopped() }
        } finally {
            running = null
            searching.unlock()
            asking.decrementAndGet()
        }
    }

    private fun hosts(url: String, streams: Collection<String>): Set<String> = (listOf(url) + streams).mapNotNull { parse(it)?.host?.lowercase() }.toSet()

    private fun recheckNow(url: String, streams: Collection<String>, channels: Collection<String>, agent: String?, stopped: () -> Boolean): Status {
        val servers = servers(url, streams)
        val old = Verdicts()
        val line = way
        // Von welchem Server die Videos zuletzt lesbar kamen, bleibt bekannt: Auch der wird neu gefragt.
        val ends = (listOf(url) + streams).mapNotNull(::parse).map { "${keyOf(it)} $MEDIA" }.distinct()
            .mapNotNull { use -> proven[use]?.takeIf { it.plainEnd != null }?.let { use to it } }.take(MAX_SERVERS)
        dropVerdicts()
        for ((use, proof) in ends) {
            proven[use] = proof
            memory?.put(use, proof.toString())
            proof.plainEnd?.let { nearTo(it, use.substringBefore(' ')) }
        }
        for (key in (servers + ends.mapNotNull { it.second.plainEnd?.ifEmpty { null } }).distinct()) if (!stopped()) probe(key, again = true, thorough = true)
        val before = ends.toMap()
        for (use in uses(url, streams)) {
            if (stopped() || !search(use, before[use], channels, agent, stopped)) {
                if (line == way) old.restore()
                break
            }
            // Kam dabei nichts heraus, bleibt es, wie es war.
            if (surveys[use.substringBefore(' ')] == null && line == way) before[use]?.let { prove(use, it) }
        }
        return status(url, streams)
    }

    /** Was bisher bekannt war: Bricht das neue Prüfen ab, gilt es weiter, soweit sich nichts Neues zeigte. */
    private class Verdicts {
        private val refused = HashMap(ProviderTls.refused)
        private val proven = HashMap(ProviderTls.proven)
        private val searched = HashMap(ProviderTls.searched)
        private val surveys = HashMap(ProviderTls.surveys)
        private val overall = HashMap(ProviderTls.overall)
        private val fleets = HashMap(ProviderTls.fleets)

        fun restore() {
            for ((key, no) in refused) if (!found.containsKey(key) && !ProviderTls.proven.containsKey(key) && ProviderTls.refused.putIfAbsent(key, no) == null) memory?.put(key, no.toString())
            for ((use, proof) in proven) if (!ProviderTls.refused.containsKey(use) && ProviderTls.proven.putIfAbsent(use, proof) == null) memory?.put(use, proof.toString())
            for ((end, tried) in searched) if (ProviderTls.searched.putIfAbsent(end, tried) == null) memory?.put("$end $SEARCHED", tried.toString())
            for ((key, survey) in surveys) if (ProviderTls.surveys.putIfAbsent(key, survey) == null) memory?.put("$key $SURVEY", survey.toString())
            for ((key, tried) in overall) if (ProviderTls.overall.putIfAbsent(key, tried) == null) memory?.put("$key $OVERALL", tried.toString())
            for ((key, fleet) in fleets) if (ProviderTls.fleets.putIfAbsent(key, fleet) == null) memory?.put("$key $FLEET", fleet.toString())
        }
    }

    /** Server, von denen Videos dieses Anbieters ohne HTTPS kommen („name:port“), die häufigsten zuerst. Für [OpenStretch]. */
    internal fun openServers(url: String, streams: Collection<String>): List<String> = uses(url, streams).flatMap { use ->
        val key = use.substringBefore(' ')
        val seen = sentTo[key]?.entries?.sortedByDescending { it.value }?.map { it.key }.orEmpty() + listOfNotNull(proven[use]?.plainEnd?.ifEmpty { null })
        // Er leitet nicht weiter, also kommen sie von ihm selbst.
        seen.ifEmpty { listOf(key).filter { refused.containsKey(it) } }
    }.distinct().filter(::stillOpen).take(MAX_SERVERS)

    /** Kann der Server [end] kein HTTPS, und springt auch kein anderer für ihn ein? */
    internal fun stillOpen(end: String): Boolean = !found.containsKey(end) && !detours.containsKey(end)

    internal fun serverOf(url: String): String? = parse(url)?.let(::keyOf)

    internal fun keep(key: String, value: String?) { memory?.put(key, value) }

    private fun uses(url: String, streams: Collection<String>) = (listOf(url) + streams).mapNotNull(::parse).map { "${keyOf(it)} $MEDIA" }.distinct().take(MAX_SERVERS)

    /** Der Sender [url] war eben gesperrt. Gibt es für ihn inzwischen einen verschlüsselten Weg? */
    fun hasWay(url: String): Boolean = playable(url) != url || parse(url)?.encodedPath?.let { path ->
        ends[path]?.let { found.containsKey(it) || detours.containsKey(it) && elsewhere[it]?.contains(path) != true }
    } == true

    /**
     * Kommen Videos vom Server [end] des Anbieters [main] lesbar, und ist offen, ob es auch anders ginge? [waiting]: Ein Zuschauer steht vor dem
     * gesperrten Sender – lief bei der letzten Suche gerade nichts, zählt das für ihn nicht als Antwort.
     *
     * Eine Suche öffnet Sender mit dem Zugang des Nutzers, und der erlaubt oft nur eine Verbindung. Ihr Ergebnis gilt deshalb für alle Server des
     * Anbieters: Bis 0.80.5 begann sie bei jedem neuen von vorn, sobald eine Viertelminute niemand eine Taste drückte.
     */
    private fun worth(end: String?, main: String, waiting: Boolean = false): Boolean {
        fun answered(tried: Tried?) = tried != null && tried.settled && !(waiting && tried.found == Found.NOTHING_PLAYED)
        // Für einen Teil der Server gibt es einen Weg: Für die übrigen fragt sie höchstens alle paar Stunden.
        val lately = !waiting && surveys[main]?.let { it.encrypted > 0 && now() - it.at in 0 until 6 * HOUR } == true
        return !end.isNullOrEmpty() && !found.containsKey(end) && !detours.containsKey(end) && !lately && !answered(searched[end]) && !answered(overall[main])
    }

    /** Lohnt es sich, für die Sender von [url] nach einem ganz verschlüsselten Weg zu suchen? */
    fun worthSearching(url: String, streams: Collection<String> = emptyList(), waiting: Boolean = false): Boolean =
        uses(url, streams).any { worth(proven[it]?.plainEnd, it.substringBefore(' '), waiting) }

    /**
     * Nebenbei nach einem ganz verschlüsselten Weg suchen, wo es sich lohnt. Anders als bei [recheck] bleibt sonst alles, wie es ist. [stopped]: Der
     * Nutzer braucht die Verbindung, sofort aufhören; dann ist die Frage noch offen. Zurück kommt, ob die Suche zu Ende lief.
     */
    fun searchQuietly(
        url: String, streams: Collection<String>, channels: Collection<String>, agent: String?, stopped: () -> Boolean, waiting: Boolean = false,
    ): Boolean {
        // Die Suche nebenbei macht einem Zuschauer, der wartet, gleich Platz.
        if (!searching.tryLock(2, TimeUnit.SECONDS)) return false
        // Wartet ein Zuschauer, sagt er selbst Bescheid, wenn er wegschaltet.
        val mine = if (waiting) null else Running(hosts(url, streams))
        running = mine
        try {
            for (use in uses(url, streams)) {
                val proof = proven[use]?.takeIf { worth(it.plainEnd, use.substringBefore(' '), waiting) } ?: continue
                if (!search(use, proof, channels, agent) { mine?.viewer == true || stopped() || asking.get() > 0 }) return false
            }
            return true
        } finally {
            running = null
            searching.unlock()
        }
    }

    /** Was die letzte Suche bei einem Anbieter ergab: So viele Sender und Filme liefen, und so viele davon kommen ganz verschlüsselt. */
    private class Survey(val at: Long, val asked: Int, val encrypted: Int, val servers: Int) {
        val text: String get() = "Geprüft am ${java.text.SimpleDateFormat("dd.MM.", java.util.Locale.GERMANY).format(java.util.Date(at))}: " +
            (if (asked == 1) "ein Sender" else "$asked Sender und Filme") + " von " + (if (servers == 1) "einem Server" else "$servers Servern") +
            when (encrypted) { 0 -> ", keiner kommt"; 1 -> ", einer kommt"; else -> ", $encrypted kommen" } + " ganz verschlüsselt"
        override fun toString() = "$SURVEY $at $asked $encrypted $servers"

        companion object {
            fun read(parts: List<String>): Survey? = runCatching { Survey(parts[1].toLong(), parts[2].toInt(), parts[3].toInt(), parts[4].toInt()) }.getOrNull()
        }
    }
    private val surveys = ConcurrentHashMap<String, Survey>()

    /**
     * Woher kommen die Sender und Filme [channels] des Anbieters auf dem Weg [use], und kommen sie ganz verschlüsselt? Für jeden Server, der
     * kein HTTPS kann, sucht die App einen anderen Weg und merkt ihn sich. [proof]: was bisher bekannt war. false: [stopped] kam dazwischen, oder
     * der Weg ins Internet ist jetzt ein anderer.
     */
    private fun search(use: String, proof: Proof?, channels: Collection<String>, agent: String?, stopped: (() -> Boolean)? = null): Boolean {
        val http = client ?: return true
        val key = use.substringBefore(' ')
        val samples = channels.mapNotNull(::parse).filter { keyOf(it) == key }.distinct().take(MAX_SAMPLES)
        val main = samples.firstOrNull()?.let(::encrypted)
        if (main == null) {
            // Nichts zum Fragen: Sonst versuchte es die App gleich wieder.
            nothingPlayed(proof?.plainEnd, key)
            return true
        }
        val finder = EncryptedVideo(http, agent, pauseMs, ::encrypted)
        running?.let { it.finder = finder; if (it.viewer) finder.stop() }
        val done = java.util.concurrent.atomic.AtomicBoolean()
        if (stopped != null) thread(isDaemon = true, name = "https-suche-halt") {
            while (!done.get()) if (runCatching(stopped).getOrDefault(true)) { finder.stop(); break } else Thread.sleep(100)
        }
        try {
            return search(use, key, proof, samples, main, finder)
        } finally {
            done.set(true)
        }
    }

    private fun search(use: String, key: String, proof: Proof?, samples: List<HttpUrl>, main: HttpUrl, finder: EncryptedVideo): Boolean {
        val line = way
        fun over() = finder.stopped || line != way
        var until = now() + SEARCH_MS / 2
        // Jeder Server einmal, in der Reihenfolge der Sender: Zuerst stehen die, die der Nutzer schaut.
        val sources = LinkedHashMap<String, MutableList<Pair<HttpUrl, HttpUrl>>>()
        for (sample in samples) {
            if (now() > until || over()) break
            val start = encrypted(sample) ?: break
            finder.source(start)?.let { sources.getOrPut(if (it == start) key else keyOf(it)) { ArrayList() } += start to it }
        }
        if (over()) return false
        for (end in sources.keys - key) nearTo(end, key, main.port)
        // Nebeneinander, denn ein Server, der schweigt, kostet lange.
        (sources.keys - key).filter { !found.containsKey(it) && !isRefused(it) && !likeTheOthers(it) }.take(MAX_SERVERS)
            .map { thread(isDaemon = true, name = "https-suche") { runCatching { probe(it, thorough = true) } } }.forEach { while (it.isAlive && !over()) it.join(100) }
        if (over()) return false
        until = now() + SEARCH_MS
        // Der Hauptserver zuerst, dann die übrigen, die HTTPS können.
        val able = (listOf(main) + sources.values.mapNotNull { encrypted(it.first().second) }).distinctBy { it.host to it.port }.take(1 + TRIES)
        var asked = 0
        var good = 0
        var open: Pair<HttpUrl, HttpUrl>? = null
        val hls = onlyEncrypted
        var needsHls = false
        for ((end, group) in sources) {
            // Der Hauptserver schickte das Video gerade selbst.
            var works: Boolean? = if (end == key) true else null
            for ((start, source) in group.take(TRIES)) {
                if (works == true || now() > until && asked > 0) break
                val direct = encrypted(source)
                if (direct != null) { if (finder.plays(direct)) works = true; continue }
                // HLS schaltet langsamer um: nur, wenn Verschlüsselung ausdrücklich verlangt ist.
                val other = finder.around(start, source, able, hls)
                if (over()) return false
                works = other != null
                if (other?.server != null) detour(end, "${other.server.host}:${other.server.port}")
                else if (other != null) {
                    needsHls = true
                    asHls += key
                    notAsHls.clear()
                    memory?.put("$key $HLS", HLS)
                }
            }
            if (over()) return false
            // Läuft von dort gerade nichts, sagt das nichts.
            if (works == null) continue
            asked += group.size
            if (works) {
                good += group.size
                elsewhere.remove(end)
                misses.remove(end)
            } else {
                detour(end, null)
                tried(end, if (hls) Found.NO_WAY_NOR_HLS else Found.NO_WAY)
                if (open == null) open = group.first()
            }
        }
        // Der Server, um den es ging, war nicht dabei, oder von ihm lief gerade nichts.
        nothingPlayed(proof?.plainEnd, key, all = asked == 0)
        if (asked == 0) return true
        // Fand sich für einen Teil ein Weg, zeigt sich bei den übrigen Servern erst einzeln, ob er auch für sie gilt.
        together(key, if (good > 0) null else if (hls) Found.NO_WAY_NOR_HLS else Found.NO_WAY)
        if (!needsHls && hls && asHls.remove(key)) memory?.put("$key $HLS", null)
        surveys[key] = Survey(now(), asked, good, sources.size).also { memory?.put("$key $SURVEY", it.toString()) }
        prove(use, open?.let { (start, source) -> Proof(true, keyOf(source), names(start, source) ?: proof?.named) } ?: Proof(true))
        return true
    }

    /** Der Server [end], um den es ging, war bei der Suche nicht dabei, oder von ihm lief gerade nichts. [all]: von keinem. */
    private fun nothingPlayed(end: String?, main: String, all: Boolean = true) {
        if (end == null || !worth(end, main)) return
        tried(end, Found.NOTHING_PLAYED)
        if (all) together(main, Found.NOTHING_PLAYED)
    }

    /** Für alle Server mit Videos des Anbieters [main] gilt [found] (null: Das ist wieder je Server offen). */
    private fun together(main: String, found: Found?) {
        if (found == null) { if (overall.remove(main) != null) memory?.put("$main $OVERALL", null) }
        else if (found != Found.NOT_FROM_MAIN || overall[main]?.closed != true) overall[main] = Tried(now(), found).also { memory?.put("$main $OVERALL", it.toString()) }
    }

    private fun tried(end: String, found: Found) {
        // Was die Suche ergab, wiegt mehr als ein einzelner Sender.
        if (found == Found.NOT_FROM_MAIN && searched[end]?.closed == true) return
        searched[end] = Tried(now(), found).also { memory?.put("$end $SEARCHED", it.toString()) }
    }

    /**
     * Den Sender [path] schickt der Hauptserver nicht, der Server [end] ohne HTTPS schon. Er kommt ab jetzt gleich von dort. Beim zweiten
     * nacheinander nützt der ganze Umweg nichts (mehr).
     */
    private fun miss(end: String, path: String) {
        if (elsewhere.computeIfAbsent(end) { ConcurrentHashMap.newKeySet() }.add(path) && misses.merge(end, 1, Int::plus)!! >= MISSES) {
            misses.remove(end)
            detour(end, null)
            tried(end, Found.NOT_FROM_MAIN)
            // Springt er auch für keinen anderen ein, ist die Frage für den ganzen Anbieter beantwortet.
            owners[end]?.takeIf { detours.isEmpty() }?.let { together(it, Found.NOT_FROM_MAIN) }
        }
    }

    /** Videos vom Server [end] kommen ab jetzt vom Hauptserver [main] (null: nicht mehr). */
    private fun detour(end: String, main: String?) {
        if (main == null) { if (detours.remove(end) == null) return } else detours[end] = main
        memory?.put("$end $AROUND", main?.let { "$AROUND $it" })
    }

    /** [url] mit HTTPS; null: Dieser Server kann es nicht. */
    private fun encrypted(url: HttpUrl): HttpUrl? {
        if (url.isHttps) return url
        val key = keyOf(url)
        if (!found.containsKey(key) && !isRefused(key)) probe(key)
        return found[key]?.let { url.newBuilder().scheme("https").port(it.port).build() }
    }

    /** Adresse, unter der ein Sender spielen soll: als HLS, wenn er nur so ganz verschlüsselt kommt und das verlangt ist. */
    fun playable(url: String): String {
        if (!onlyEncrypted || asHls.isEmpty() || url in notAsHls) return url
        return url.takeIf { parse(it)?.let(::keyOf) in asHls }?.let(EncryptedVideo::hlsForm) ?: url
    }

    /** Diesen Sender gibt es nicht als HLS. */
    fun noHls(url: String) { notAsHls += url }

    /** [key] gehört zum selben Anbieter wie [source], der gerade auf [port] über HTTPS antwortete (null: nicht bekannt). */
    private fun nearTo(key: String, source: String?, port: Int? = null) {
        if (source != null && source != key) owners[key] = source
        val ports = setOfNotNull(source?.let(hints::get), source?.let(found::get)?.port, port)
        if (ports.isNotEmpty()) near[key] = ports
    }

    private fun servers(url: String, streams: Collection<String>): List<String> = (listOf(url) + streams).mapNotNull(::keyOf).distinct().take(MAX_SERVERS)

    /** Der Server [end] hat kein HTTPS. Sind es genug, spricht das für alle seines Anbieters. */
    private fun noHttps(end: String, no: No) {
        val main = owners[end] ?: return
        val known = fleets[main]?.takeIf { it.active }?.keys.orEmpty()
        fleets[main] = Fleet(now(), (known - end).toList().takeLast(SPEAKERS - 1).toSet() + end, no.why, no.note).also { memory?.put("$main $FLEET", it.toString()) }
    }

    /** Einer hat es doch, oder der Anbieter nennt einen Port, den die App noch nicht kannte: wieder jeden einzeln fragen. */
    private fun anotherLook(main: String) {
        val fleet = fleets.remove(main) ?: return
        memory?.put("$main $FLEET", null)
        for ((end, owner) in owners) if (owner == main && end !in fleet.keys) if (refused.remove(end) != null) memory?.put(end, null)
    }

    /** Hat [end] nach allem, was die App über die übrigen Server des Anbieters weiß, kein HTTPS? Dann steht es ab jetzt auch bei ihm. */
    private fun likeTheOthers(end: String): Boolean {
        val fleet = owners[end]?.let(fleets::get)?.takeIf { it.settled } ?: return false
        refuse(end, No(fleet.at + 3 * DAY, fleet.why, 1, fleet.at, fleet.note))
        return true
    }

    /** Alles vergessen. */
    fun forget() {
        for (key in found.keys) memory?.put(key, null)
        for (key in hints.keys) memory?.put("$key $PORT", null)
        for (key in detours.keys) memory?.put("$key $AROUND", null)
        for (key in asHls) memory?.put("$key $HLS", null)
        found.clear(); hints.clear(); near.clear(); owners.clear(); synchronized(waiting) { waiting.clear() }; detours.clear(); asHls.clear(); notAsHls.clear(); arrivals.clear(); parents.clear(); ends.clear(); rounds.clear(); sentTo.clear()
        OpenStretch.forget()
        memory?.put(de.ayutv.player.dna.engine.SenderCheck.KEY, null)
        de.ayutv.player.dna.engine.SenderCheck.forget()
        unconfirmed.clear()
        dropVerdicts()
    }

    enum class State(val label: String) {
        ENCRYPTED("verschlüsselt (HTTPS)"),
        SELF_SIGNED("verschlüsselt (HTTPS, eigenes Zertifikat des Anbieters)"),
        LISTS_ONLY("nur Listen verschlüsselt, Videos nicht"),
        VIDEOS_ONLY("nur Videos verschlüsselt, Listen nicht"),
        PLAIN("unverschlüsselt, der Anbieter kann kein HTTPS"),
        /** Ob das am Anbieter liegt oder an etwas dazwischen, ist so nicht zu sehen. */
        NO_ANSWER("unverschlüsselt, über HTTPS kommt keine Verbindung zustande"),
        BLOCKED("unverschlüsselt, der Proxy lässt HTTPS nicht durch"),
        UNREACHABLE("nicht zu prüfen, es kommt keine Verbindung zustande"),
        UNKNOWN("noch nicht geprüft"),
    }

    /** Wie die App gerade mit einem Anbieter spricht: [state], und was dazu zu wissen ist ([detail], leer = nichts). Ohne Namen und Adressen. */
    class Status(val state: State, val detail: String = "", internal val proxied: Boolean = false) {
        val label: String get() = if (pathEncrypted() && !strict) throughVpn(state).let { if (atExit) it.replace("VPN-Server", "letzten Proxy") else it } else state.label
        /** Nur das Stück vom letzten Proxy zum Anbieter ist lesbar. */
        internal val atExit: Boolean get() = proxied && AppProxy.current.exitEncrypted
        override fun toString() = label + if (detail.isEmpty()) "" else " – $detail"
    }

    /** Mit laufendem VPN ist nichts davon ganz lesbar. Bis 0.75.4 stand trotzdem nur „Videos nicht verschlüsselt“ da. */
    private fun throughVpn(state: State): String = when (state) {
        State.LISTS_ONLY -> "Listen ganz verschlüsselt, Videos bis zum VPN-Server"
        State.VIDEOS_ONLY -> "Videos ganz verschlüsselt, Listen bis zum VPN-Server"
        State.PLAIN, State.NO_ANSWER, State.BLOCKED -> state.label.replaceFirst("unverschlüsselt", "bis zum VPN-Server verschlüsselt")
        else -> state.label
    }

    fun state(url: String): State = status(url).state

    /** [streams]: Adressen der Sender, wenn sie von anderen Servern kommen als die Liste (bei M3U-Playlists oft). */
    fun status(url: String, streams: Collection<String> = emptyList()): Status {
        val address = parse(url) ?: return Status(State.UNKNOWN)
        val lists = look(address, LIST)
        val servers = streams.mapNotNull(::parse).distinctBy(::keyOf).take(MAX_SERVERS).ifEmpty { listOf(address) }.map { look(it, MEDIA) }
        // Ein einziger Server ohne HTTPS genügt, damit Sender lesbar ankommen.
        val videos = servers.firstOrNull { it.plain != null } ?: servers.firstOrNull { it.how != How.YES } ?: servers.first()
        val next = "zeigt der nächste Sender"
        val proxied = AppProxy.proxies(address.host)
        val listsPlain = lists.plain
        val videosPlain = videos.plain
        return when {
            lists.how == How.YES && videosPlain != null ->
                Status(State.LISTS_ONLY, (if (videos.part || servers.any { it.how == How.YES }) "bei einem Teil der Sender: " else "") + videos.note, proxied)
            lists.how == How.YES -> Status(if (lists.own) State.SELF_SIGNED else State.ENCRYPTED, if (videos.how == How.YES) "" else "ob auch Videos so kommen, $next")
            lists.how == How.STUCK -> Status(State.UNREACHABLE, lists.note)
            listsPlain == null -> Status(State.UNKNOWN)
            videos.how == How.YES -> Status(State.VIDEOS_ONLY, lists.note, proxied)
            videosPlain == null -> Status(listsPlain, "Listen: ${lists.note}; ob Videos verschlüsselt kommen, $next", proxied)
            else -> Status(
                // Verschiedene Gründe: der, der am wenigsten behauptet.
                if (listsPlain == videosPlain) listsPlain else State.NO_ANSWER,
                if (lists.note == videos.note) lists.note else "Listen: ${lists.note}; Videos: ${videos.note}",
                proxied,
            )
        }
    }

    private enum class How { YES, NO, STUCK, OPEN }

    /** Wie Anfragen einer Art bei einem Server ankommen; [plain]: unverschlüsselt, und warum. [own]: mit selbst ausgestelltem Zertifikat. [part]: nicht alle. */
    private class Look(val how: How, val note: String = "", val plain: State? = null, val own: Boolean = false, val part: Boolean = false)

    private fun look(address: HttpUrl, kind: String): Look {
        val key = keyOf(address)
        val proof = proven["$key $kind"]
        proof?.plainEnd?.let { end ->
            // Der Server mit den Videos kann es doch, nur wusste das beim ersten noch niemand: Das nächste kommt verschlüsselt. Bis 0.75.2 stand
            // hier trotzdem „Videos nicht“, sobald ein Video (oft nur beim Sender-Check im Hintergrund) von einem neuen Server kam.
            // Und welcher es war, merkte sich bis 0.75.2 niemand: Dann zeigt erst der nächste Sender, wie es jetzt ist.
            if (end.isEmpty() || found.containsKey(end) && refused["$end $MEDIA"]?.active != true) return Look(How.OPEN, own = found[key]?.pin != null)
            val no = refused["$end $MEDIA"]?.takeIf { found.containsKey(end) } ?: refused[end]
            val inside = when (proof.named) { true -> ", mit Benutzername und Passwort in der Adresse"; false -> "; Benutzername und Passwort stehen dabei nicht offen da"; null -> "" }
            val tried = searched[end]?.takeIf { it.active }?.found
            return Look(How.NO, OTHER_SERVER + inside + when {
                no != null -> ". Dort geht es nicht: ${no.text}"
                else -> ". Ob er es kann, ist noch nicht geprüft"
            } + when (tried) {
                Found.NO_WAY -> ". Auch über den Hauptserver kommen sie nicht verschlüsselt"
                Found.NO_WAY_NOR_HLS -> ". Auch über den Hauptserver und als HLS kommen sie nicht verschlüsselt"
                else -> ""
            } + surveys[key]?.let { ". ${it.text}" }.orEmpty(),
                State.PLAIN, part = (surveys[key]?.encrypted ?: 0) > 0)
        }
        if (address.isHttps) return Look(How.YES)
        // Zuletzt kam gar nichts durch: Dann ist offen, wie es wäre, wenn wieder etwas geht.
        stuck[key]?.let { return Look(How.STUCK, it) }
        val tls = found[key]
        val no = (refused[key]?.takeIf { it.active } ?: refused["$key $kind"]?.takeIf { it.active && tls != null })
        if (no != null) return Look(How.NO, no.text, when (no.why) {
            Why.BLOCKED -> State.BLOCKED
            Why.SILENT -> State.NO_ANSWER
            // Dass dieser Server HTTPS spricht, steht schon fest: Er kann es also, nur kommt gerade nichts zustande.
            Why.NONE -> if (tls != null) State.NO_ANSWER else State.PLAIN
            Why.ANSWER -> State.PLAIN
        })
        return Look(if (tls != null && key !in unconfirmed && (kind == LIST || proof?.video == true)) How.YES else How.OPEN, own = tls?.pin != null)
    }

    /** Alles, was in den Einstellungen unter „Verbindung zu …“ steht, auf dem Fernseher wie unter Windows. */
    fun explain(status: Status?): String {
        val open = status?.let(::meaning).orEmpty()
        return listOfNotNull(
            status?.detail?.ifEmpty { null }?.let { it.replaceFirstChar(Char::uppercase) + "." },
            // Steht schon da, was gerade nicht geht, braucht es die allgemeine Erklärung nicht.
            open.ifEmpty { "Kann der Server HTTPS, nimmt die App es von selbst: Zugangsdaten und Sender sind dann bis zum Anbieter nicht lesbar." },
            "OK prüft neu.",
        ).joinToString(" ")
    }

    /** Was ein [Status] für den Nutzer heißt, solange etwas unverschlüsselt ist; leer, wenn nichts zu sagen ist. */
    fun meaning(status: Status): String = when {
        status.state !in setOf(State.LISTS_ONLY, State.VIDEOS_ONLY, State.PLAIN, State.NO_ANSWER, State.BLOCKED) -> ""
        strict -> "Das ist gesperrt, weil „Nur verschlüsselt“ auf „Durchgehend“ steht. Dass der Server HTTPS kann, liegt allein beim Anbieter." +
            if (pathEncrypted()) " Mit „An“ läuft es über dein VPN: bis zum VPN-Server verschlüsselt, danach lesbar." else ""
        status.atExit && (AppProxy.current.streams || status.state != State.LISTS_ONLY) ->
            "Bis zu deinem letzten Proxy ist der Weg verschlüsselt, nur von dort zum Anbieter ist das lesbar. Dieses Stück kann nur der Anbieter schließen."
        pathEncrypted() -> "Dein VPN verschlüsselt den Weg bis zum VPN-Server, danach ist das lesbar" + when {
            !status.proxied || !AppProxy.current.streams && status.state == State.LISTS_ONLY -> ""
            AppProxy.current.chained -> ", auch für deine beiden Proxys"
            else -> ", auch für deinen Proxy"
        } + ". Ganz schließen kann das nur der Anbieter, kürzer wird es mit einem VPN-Standort in seiner Nähe."
        AppProxy.current.encrypted -> "Bis zum Proxy ist der Weg verschlüsselt, danach ist das lesbar."
        onlyEncrypted -> "Das ist gesperrt, weil „Nur verschlüsselt“ an ist."
        else -> "Das ist auf dem ganzen Weg lesbar. Bis zu einem VPN-Server verschlüsselt es ein VPN oder der eigene Tunnel hier, den Rest kann nur der Anbieter ändern."
    }

    /** Wie der Sender oder Film mit der Adresse [url] ankommt, kurz für die Stream-Info. null: noch nicht bekannt, oder er kommt aus dem Heimnetz. */
    fun arrival(url: String?): String? {
        val address = url?.let(::parse) ?: return null
        return when {
            arrivals[address.toString()] ?: return null -> "ganz verschlüsselt"
            AppProxy.current.let { it.exitEncrypted && it.streams } && AppProxy.proxies(address.host) ->
                if (AppProxy.current.chained) "bis ${AppProxy.current.names.last()} verschlüsselt" else "bis zum Proxy verschlüsselt"
            pathEncrypted() -> "bis zum VPN-Server verschlüsselt"
            AppProxy.current.let { it.encrypted && it.streams } && AppProxy.proxies(address.host) -> "bis zum Proxy verschlüsselt"
            else -> "nicht verschlüsselt"
        }
    }

    /**
     * Hat „Nur verschlüsselt“ die Verbindung verhindert? Dann der Grund aus der Fehlermeldung [message], ohne das, was der Player davor schreibt.
     * Sonst sucht der Nutzer den Fehler beim Sender: Bis 0.80.0 stand dort „Keine Verbindung zum Server“.
     */
    fun blocked(message: String?): String? {
        val end = message?.indexOf(BLOCKED)?.takeIf { it > 0 } ?: return null
        val rest = message.indexOf(WHERE, end).takeIf { it > 0 } ?: return null
        return message.substring(0, rest + WHERE.length).let { text -> WRAPPED.find(text)?.let { text.substring(it.range.last + 1) } ?: text }
    }

    /** Und bleibt das so, wenn man es gleich noch einmal versucht? */
    fun blockedForGood(reason: String): Boolean = CANNOT.any { it in reason }

    /**
     * „Durchgehend“ sperrt [url], mit „An“ käme es: verschlüsselt bis wohin? null: Es liegt nicht daran. So lässt sich dem Zuschauer gleich sagen,
     * was hilft – bis 0.80.2 stand er nur vor einem Sender, der nicht spielt.
     */
    fun wouldPlayOn(url: String): String? {
        val address = parse(url)?.takeIf { strict } ?: return null
        return when {
            pathEncrypted() -> "VPN-Server"
            AppProxy.current.let { it.encrypted && it.streams } && AppProxy.proxies(address.host) -> "Proxy"
            else -> null
        }
    }

    /** Geht zu [url] auch ohne HTTPS nichts lesbar aus dem Haus (VPN oder verschlüsselter erster Proxy)? Dann läuft mit „An“ alles weiter. */
    fun carried(url: String): Boolean =
        pathEncrypted() || AppProxy.current.let { it.encrypted && it.streams } && parse(url)?.let { AppProxy.proxies(it.host) } == true

    /**
     * Steht fest, dass keiner der Server mit den Sendern und Filmen dieses Anbieters HTTPS kann? Dann spielt mit „Durchgehend“ nichts von ihm. Solange
     * nur einer es kann oder noch nicht alles geprüft ist: false.
     */
    fun neverEncrypted(url: String, streams: Collection<String> = emptyList()): Boolean {
        val address = parse(url) ?: return false
        return streams.mapNotNull(::parse).distinctBy(::keyOf).ifEmpty { listOf(address) }.all { server ->
            val key = keyOf(server)
            val video = look(server, MEDIA)
            video.how == How.NO && !video.part && when {
                // Er schickt zu anderen Servern weiter: Gemerkt sind sie nur, solange keiner davon HTTPS hat.
                proven["$key $MEDIA"]?.plainEnd != null -> fleets[key]?.active == true || surveys[key]?.let { it.encrypted == 0 && now() - it.at in 0 until 3 * DAY } == true
                else -> video.plain == State.PLAIN || video.plain == State.NO_ANSWER
            }
        }
    }

    /** Fand die letzte Suche bei diesem Anbieter keinen einzigen ganz verschlüsselten Sender? Dann hilft auch keine andere Fassung von dort. */
    fun hopeless(url: String): Boolean = keyOf(url)?.let(surveys::get)?.let { it.encrypted == 0 && now() - it.at in 0 until 3 * DAY } == true

    // ------------------------------------------------------------------ Anfragen

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (AppProxy.isLocal(request.url.host) || request.tag(Probing::class.java) != null) return chain.proceed(request)
        val kind = kindOf(request.url)
        if (request.url.scheme == "http") {
            val key = keyOf(request.url)
            if (!found.containsKey(key) && !isRefused(key)) {
                // Listen (sie tragen die Zugangsdaten, und nach ihnen richtet sich alles Weitere) warten beim ersten Mal auf die Probe,
                // Videos und spätere Wiederholungen nie – außer, unverschlüsselt ginge es ohnehin nicht.
                if (kind == LIST && !refused.containsKey(key) || kind != IMAGE && !plainAllowed(request.url)) probe(key)
                else later(key)?.let { if (kind == MEDIA) await(it, chain) }
            }
        }
        val path = request.url.encodedPath
        val line = way
        var last: IOException? = null
        // Wege, die in dieser Anfrage nicht gingen, und was bis dahin von ihnen bekannt war. Geht es unverschlüsselt auch nicht, lag es nicht an ihnen.
        val blamed = LinkedHashMap<String, Pair<Proof?, No?>>()
        fun blame(ways: Collection<String>, finding: Finding, quick: Boolean) {
            // Inzwischen geht es über einen anderen Proxy hinaus: Für den sagt das nichts.
            if (line != way) return
            for (use in ways) {
                blamed.putIfAbsent(use, proven[use] to refused[use])
                refuseWay(use, finding, quick)
            }
        }
        fun acquit() {
            for ((use, before) in blamed) {
                val (proof, no) = before
                if (no != null) refused[use] = no else refused.remove(use)
                if (proof != null) prove(use, proof) else memory?.put(use, no?.toString())
                vain.compute(use) { _, old -> old?.takeIf { now() - it.since < HOUR } ?: Vain() }!!.paths += path
            }
            blamed.clear()
        }
        // Eine Frage der Suche ([EncryptedVideo]).
        val asIs = request.tag(EncryptedVideo.AsIs::class.java) != null
        // Über den Hauptserver kam nichts ([detours]): Jetzt zeigt sich, ob es am Umweg lag.
        var around: String? = null
        fun inVain() = around?.let { end -> vain.compute("$end $AROUND") { _, old -> old?.takeIf { now() - it.since < HOUR } ?: Vain() }!!.paths += path }
        fun detourFailed(attempt: Attempt): Boolean {
            val end = attempt.around ?: return false
            // Beim bloßen Versuch sagt erst der gewohnte Weg, woran es liegt, auch wenn er gesperrt ist.
            if (around != null || !attempt.trial && !mayCompare("$end $AROUND", request.url)) return false
            around = end
            return true
        }
        repeat(MAX_TRIES) {
            val attempt = Attempt(path, mayDetour = around == null && !asIs)
            val start = now()
            val url = secure(request.url, attempt)
            if (!url.isHttps) try {
                refusePlain(url)
            } catch (e: IOException) {
                // „Nur verschlüsselt“: Ob es am HTTPS lag, bleibt offen. Sonst hieße es nach einem Aussetzer einen Tag lang „kann kein HTTPS“.
                acquit()
                throw last ?: e
            }
            if (kind == MEDIA && !asIs) if (request.tag(Aside::class.java) == null) makeRoom(request.url.host) else giveWay(request.url.host, chain.call())
            val response = try {
                chain.proceed(request.newBuilder().url(url).tag(Attempt::class.java, attempt).build())
            } catch (e: IOException) {
                val fresh = attempt.suspects.filterNot(proven::containsKey)
                if (chain.call().isCanceled()) {
                    acquit()
                    // Weggeschaltet, während HTTPS schwieg: Geschieht das mehrmals nacheinander, vergleicht die nächste Anfrage. Sonst liefe hier
                    // womöglich nie ein Sender an, denn bis zum Ende wartet niemand.
                    // Schwieg der Umweg über den Hauptserver, liegt es an dem: Auf dem Weg davor hat er ja geantwortet. Bis 0.80.2 galt der ganze
                    // Hauptserver als stumm, und seine Adressen mit Benutzername und Passwort gingen danach lesbar hinaus, obwohl er HTTPS kann
                    // (Kurzbericht 30.12.: „Videos … es kam nichts, bis umgeschaltet wurde“).
                    if (now() - start > silentMs && !AppProxy.gateClosed) attempt.around?.let { miss(it, path) } ?: run {
                        doubted += attempt.suspects.filter { failures.merge(it, 1, Int::plus)!! >= if (proven.containsKey(it)) MAX_FAILURES else 2 }
                    }
                    throw e
                }
                if (attempt.ledBack) attempt.around?.let { miss(it, path) }
                if (!AppProxy.gateClosed) inVain()
                if (!AppProxy.gateClosed && !attempt.ledBack && detourFailed(attempt)) {
                    last = e
                    return@repeat
                }
                // Ist nur das VPN gerade weg, sagt das nichts über HTTPS.
                val broken = if (AppProxy.stoppedByGate(url.toString()) || AppProxy.gateClosed) emptyList() else fresh.ifEmpty { failedAgain(attempt.suspects, request.url) }
                if (broken.isEmpty()) {
                    acquit()
                    unproven.remove(keyOf(request.url))
                    throw e
                }
                blame(broken, finding(e, url), quick = now() - start < QUICK_MS)
                last = e
                return@repeat
            }
            stuck.remove(keyOf(request.url))
            // Der Server ist da, nur eben ohne HTTPS.
            if (!url.isHttps) unproven.remove(keyOf(url))?.takeIf { it.active && line == way }?.let { refuse(keyOf(url), it.no) }
            blame(attempt.skipped, Finding(Why.SILENT, "es kam nichts, bis umgeschaltet wurde"), quick = false)
            val fresh = attempt.suspects.filterNot(proven::containsKey)
            // Ob der Hauptserver einspringt, zeigt erst, dass etwas kommt: Mit einer leeren Antwort bliebe jeder Sender dieses Servers schwarz.
            val good = usable(response, kind) && !(attempt.trial && attempt.around != null && !attempt.ledBack && runCatching { response.peekBody(1).contentLength() }.getOrDefault(0) == 0L)
            if (!good) inVain() else {
                around?.let { miss(it, path) }
                attempt.around?.let { end ->
                    // Auch von dort ging es wieder zu einem Server ohne HTTPS: Der Umweg nützt nichts.
                    if (attempt.ledBack) miss(end, path) else {
                        rounds[path] = end
                        misses.remove(end)
                        if (attempt.main != detours[end]) detour(end, attempt.main)
                    }
                }
            }
            if (!good && response.code !in NO_VERDICT && detourFailed(attempt)) {
                response.close()
                return@repeat
            }
            val broken = when {
                good || response.code in NO_VERDICT -> emptyList()
                fresh.isNotEmpty() -> fresh
                // Ob über diesen Weg überhaupt Videos kommen, ist noch offen (bis 0.75.0 galt schon ein Senderlogo als Beweis).
                kind == MEDIA -> attempt.suspects.filter { proven[it]?.video == false && mayCompare(it, request.url) }
                else -> emptyList()
            }
            if (broken.isEmpty()) {
                attempt.used.forEach(failures::remove)
                if (!good) acquit()
                val type = response.header("Content-Type").orEmpty().lowercase()
                // Ein Bild ohne Endung in der Adresse beweist nichts über Videos.
                if (good && !asIs && !(kind == MEDIA && type.startsWith("image/"))) {
                    val video = kind == MEDIA && VIDEO_TYPES.any(type::contains)
                    // Wohin auch immer weitergeleitet wurde: Kam das Bild selbst am Ende verschlüsselt? Bei HLS zählen die Stücke, nicht die Liste.
                    val stream = request.url.toString().let { parents[it] ?: it }
                    val end = response.request.url.takeIf { video }?.let { if (it.isHttps) plainPiece(response, request.url, stream) else it }
                    if (video) arrivals[stream] = end == null
                    val open = Proof(video = true, end?.let(::keyOf), end?.let { names(request.url, it) })
                    fun after(known: Proof?) = if (open.named == null && known != null && known.plainEnd == open.plainEnd) open.copy(named = known.named) else open
                    for (use in attempt.used) {
                        val known = proven[use]
                        val proof = if (video) after(known) else known ?: Proof(false)
                        if (proof != known) prove(use, proof)
                    }
                    // Playlists mit https-Adresse gehen immer verschlüsselt los. Gemerkt wird nur, wenn der Anbieter danach woandershin schickt.
                    // Bei HLS sind es die Stücke eines Senders, der mit „http://“ in der Playlist steht: Dann gilt es für den.
                    if (request.isHttps && video) for (use in usesOf(request.url)) {
                        val known = proven[use]
                        val proof = after(known)
                        if (proof != known && (end != null || known != null)) prove(use, proof)
                    }
                }
                return response
            }
            response.close()
            val answer = if (response.code in 200..399) "über HTTPS kam nichts Brauchbares" else "über HTTPS kam Fehler ${response.code}"
            blame(broken, Finding(Why.ANSWER, answer), quick = now() - start < QUICK_MS)
        }
        acquit()
        throw last ?: IOException("Keine brauchbare Antwort vom Server")
    }

    /**
     * Eine HLS-Liste kam verschlüsselt. Und die Stücke, die darin stehen? Kommen sie von einem Server ohne HTTPS, dessen Adresse, sonst null. Bis
     * 0.80.0 zählte nur die Liste, und die Anzeige sagte „verschlüsselt“, während die Bilder lesbar kamen. [asked]: die verlangte Adresse, [stream]: die des
     * Senders.
     */
    private fun plainPiece(response: Response, asked: HttpUrl, stream: String): HttpUrl? {
        val url = response.request.url
        if (!url.encodedPath.endsWith(".m3u8", ignoreCase = true) && "mpegurl" !in response.header("Content-Type").orEmpty().lowercase()) return null
        val text = runCatching { response.peekBody(EncryptedVideo.MAX_LIST).string() }.getOrDefault("")
        val entries = EncryptedVideo.entries(text)
        // Eine Liste der Auflösungen: Was in den Unterlisten steht, gehört zum selben Sender. Der Player fragt sie von der Adresse aus, unter der
        // die Liste am Ende kam, oder von der aus, unter der er sie verlangte.
        if (EncryptedVideo.isMaster(text)) for (entry in entries.take(20)) for (base in setOf(url, asked)) base.resolve(entry)?.let { parents[it.toString()] = stream }
        val piece = entries.firstOrNull()?.let(url::resolve)?.takeIf { !it.isHttps && !AppProxy.isLocal(it.host) } ?: return null
        val key = keyOf(piece)
        nearTo(key, null, url.port)
        if (!found.containsKey(key) && !isRefused(key)) later(key)
        return piece.takeIf { !found.containsKey(key) }
    }

    /** Stehen Benutzername oder Passwort aus [from] (Xtream: „/live/name/passwort/1.ts“) auch in [to]? */
    private fun names(from: HttpUrl, to: HttpUrl): Boolean? {
        val parts = from.pathSegments
        val secret = if (parts.size == 4 && parts[0] in setOf("live", "movie", "series")) parts.subList(1, 3).filter { it.length > 2 } else emptyList()
        if (secret.isEmpty()) return null
        val seen = to.pathSegments + to.queryParameterNames.flatMap(to::queryParameterValues).filterNotNull()
        return secret.any(seen::contains)
    }

    /** Wege, für die ein Video von dieser https-Adresse zählt: sie selbst, und der Server ohne „s“, der dorthin gehört. */
    private fun usesOf(url: HttpUrl): List<String> {
        val host = url.host.lowercase()
        return (found.entries.filter { it.value.port == url.port && it.key.substringBeforeLast(':') == host }.map { it.key } + keyOf(url)).map { "$it $MEDIA" }
    }

    /**
     * Über einen bewährten Weg kommt nichts. Gibt es den Sender nicht, oder liefert der Anbieter ihn nur ohne HTTPS? Das zeigt nur ein
     * Vergleich – je Sender einmal, und bringt er bei mehreren nichts, eine Stunde lang keiner mehr: Sonst ginge jede tote Adresse auch noch
     * lesbar hinaus.
     */
    private fun mayCompare(use: String, url: HttpUrl): Boolean =
        plainAllowed(url) && vain[use]?.takeIf { now() - it.since < HOUR }?.let { url.encodedPath !in it.paths && it.paths.size < MAX_COMPARES } != false

    /**
     * Netzwerk-Interceptor: Umleitungen auf „http://“ gehen ebenfalls auf HTTPS, sobald der Zielserver es kann. Hier ist auch die
     * letzte Kontrolle, bevor etwas gesendet wird.
     */
    val redirects = Interceptor { chain ->
        val request = chain.request()
        if (!request.isHttps && !AppProxy.isLocal(request.url.host)) refusePlain(request.url, chain.connection())
        val response = chain.proceed(request)
        if (request.tag(Probing::class.java) != null) return@Interceptor response
        val attempt = request.tag(Attempt::class.java)
        if (response.isRedirect && request.isHttps) attempt?.used?.lastOrNull()?.let { attempt.passed += it }
        val target = if (response.isRedirect) response.header("Location")?.let(request.url::resolve) else null
        if (target == null || target.isHttps || AppProxy.isLocal(target.host)) return@Interceptor response
        val key = keyOf(target)
        val here = "${request.url.host}:${request.url.port}"
        fun around(attempt: Attempt, main: String): Response {
            attempt.around = key
            attempt.main = main
            attempt.trial = !detours.containsKey(key)
            val url = target.newBuilder().scheme("https").host(main.substringBeforeLast(':')).port(main.substringAfterLast(':').toInt()).build()
            return response.newBuilder().header("Location", url.toString()).build()
        }
        val open = kindOf(target) == MEDIA && !found.containsKey(key) && attempt?.mayDetour == true && attempt.around == null && elsewhere[key]?.contains(attempt.path) != true
        val from = attempt?.used?.lastOrNull()?.substringBefore(' ') ?: keyOf(request.url)
        val free = plainAllowed(target)
        // Dieser Server kann kein HTTPS, der Hauptserver hat dieselben Videos aber auch.
        // Springt er für einen Server ein, dann oft auch für die übrigen, auf die der Anbieter verteilt.
        if (open) (detours[key] ?: here.takeIf { searched[key]?.closed != true && overall[from]?.closed != true && it in detours.values })?.let { return@Interceptor around(attempt, it) }
        nearTo(key, from, request.url.port.takeIf { request.isHttps })
        // Darf dorthin nichts unverschlüsselt, scheiterte die Anfrage gleich: lieber kurz auf die Probe warten. Sonst stört sie den Sender nicht.
        if (!found.containsKey(key) && !isRefused(key)) when {
            !free -> probe(key)
            likeTheOthers(key) -> Unit
            // Hatte schon einer der übrigen Server keines, lohnt es sich nicht, darauf zu warten.
            onlyEncrypted -> later(key)?.let { if (kindOf(target) != IMAGE && fleets[from]?.active != true) await(it, chain) }
            else -> whenItRuns(key)
        }
        if (attempt == null) return@Interceptor response
        // Er kann es nicht (oder schweigt noch), und ohne HTTPS darf es nicht kommen: gleich versuchen, ob der Hauptserver das Video unter dieser
        // Adresse selbst schickt. Das kostet einmal eine Anfrage. Steht dort dieselbe Adresse wie eben, käme nur wieder dieselbe Weiterleitung. Darf
        // es auch so kommen („An“ mit VPN), spielt es sofort, und danach fragt die Suche nebenbei: Schwieg der Hauptserver darauf, stand der
        // Zuschauer bis 0.80.5 bei jedem neuen Video-Server vor einem schwarzen Bild.
        if (open && !free && request.isHttps && !found.containsKey(key) && searched[key]?.closed != true && overall[from]?.closed != true &&
            (target.encodedPath != request.url.encodedPath || target.encodedQuery != request.url.encodedQuery)
        ) return@Interceptor around(attempt, here)
        if (attempt.around != null && !found.containsKey(key)) attempt.ledBack = true
        if (kindOf(target) == MEDIA) {
            ends[attempt.path] = key
            sentTo.computeIfAbsent(attempt.used.lastOrNull()?.substringBefore(' ') ?: keyOf(request.url)) { ConcurrentHashMap() }.merge(key, 1, Int::plus)
        }
        // Von dort kommt gleich nichts, weil es gesperrt ist. In den Einstellungen steht dann auch, warum.
        if (kindOf(target) == MEDIA && refused[key]?.active == true && !plainAllowed(target)) attempt.used.toList().forEach { prove(it, Proof(true, key)) }
        val secure = secure(target, attempt)
        attempt.open = secure == target
        if (secure == target) response else response.newBuilder().header("Location", secure.toString()).build()
    }

    /**
     * Darf etwas auch ohne HTTPS hinaus? Ja, solange es niemand verbietet oder der Weg selbst verschlüsselt ist: durch ein VPN, oder bis zu
     * einem Proxy der Art „HTTPS“. Der zählt nur für Verbindungen, die wirklich über ihn laufen – Videos können am Proxy vorbei gehen, nicht
     * gewählte Playlists auch. Bis 0.75.0 gingen die dann lesbar hinaus, obwohl „Nur verschlüsselt“ an war.
     */
    private fun plainAllowed(url: HttpUrl): Boolean =
        !onlyEncrypted || !strict && (pathEncrypted() || AppProxy.current.let { it.encrypted && AppProxy.proxies(url.host) && (it.streams || kindOf(url) != MEDIA) })

    /** [connection]: die Verbindung, über die es gleich hinausgeht. null: Sie gibt es noch nicht; was sich erst dort zeigt, entscheidet sich auch erst dort. */
    private fun refusePlain(url: HttpUrl, connection: okhttp3.Connection? = null) {
        if (!onlyEncrypted || !strict && (if (connection == null) pathEncrypted() else insideVpn(AppProxy.ownAddress(connection.socket())))) return
        val route = connection?.route()
        if (!strict && AppProxy.current.encrypted && if (route == null) AppProxy.proxies(url.host) else route.proxy.type() != java.net.Proxy.Type.DIRECT) return
        val key = keyOf(url)
        val name = de.ayutv.data.Redaction.label(url.host)
        val why = when {
            connection != null && pathEncrypted() && !strict -> "Die Verbindung zu $name geht am VPN vorbei"
            stuck.containsKey(key) -> "$name ist gerade nicht zu erreichen (${stuck[key]})"
            refused[key]?.why == Why.BLOCKED -> "Der Proxy lässt kein HTTPS zu $name durch"
            found.containsKey(key) -> "$name ${CANNOT[1]}"
            isRefused(key) -> "$name ${CANNOT[0]}"
            else -> "Ob $name HTTPS kann, ist noch nicht geprüft"
        }
        throw IOException("$why$BLOCKED ${if (strict) "steht auf „Durchgehend“" else "ist an"} $WHERE")
    }

    private fun secure(url: HttpUrl, attempt: Attempt): HttpUrl {
        if (url.scheme != "http") return url
        val key = keyOf(url)
        val tls = found[key] ?: return url
        val use = "$key ${kindOf(url)}"
        if (isRefused(use)) return url
        if (use in doubted && mayCompare(use, url)) {
            doubted -= use
            failures -= use
            attempt.skipped += use
            return url
        }
        attempt.used += use
        return url.newBuilder().scheme("https").port(tls.port).build()
    }

    /** Antwort des Anbieters selbst oder nur die Seite eines anderen Dienstes auf demselben Port? */
    private fun usable(response: Response, kind: String): Boolean {
        if (response.code !in 200..399) return false
        val html = response.header("Content-Type").orEmpty().startsWith("text/html", ignoreCase = true)
        if (kind != LIST) return !html
        // Listen: Viele Server nennen auch JSON „text/html“, deshalb zählt der Anfang des Inhalts.
        val start = runCatching { response.peekBody(64).string() }.getOrDefault("").trimStart('\uFEFF', ' ', '\r', '\n', '\t').lowercase()
        return start.isNotEmpty() && !start.startsWith("<!doctype") && !start.startsWith("<html")
    }

    /** Ein bestätigter Weg scheitert. Erst beim dritten Mal in Folge ist es vielleicht nicht mehr das Netz: eine Stunde wie früher, falls es so geht. */
    private fun failedAgain(used: List<String>, url: HttpUrl): List<String> =
        used.filter { failures.merge(it, 1, Int::plus)!! >= MAX_FAILURES && mayCompare(it, url) }.onEach(failures::remove)

    private fun prove(use: String, proof: Proof) {
        proven[use] = proof
        use.substringBefore(' ').let { unconfirmed -= it; stuck.remove(it) }
        refused.remove(use)
        memory?.put(use, proof.toString())
        if (worth(proof.plainEnd, use.substringBefore(' '))) signal()
    }

    /** Auf [use] kam nichts, ohne HTTPS schon. */
    private fun refuseWay(use: String, finding: Finding, quick: Boolean) {
        val times = (refused[use]?.times ?: 0) + 1
        val ms = when {
            // Bis eben ging es: bald wieder versuchen.
            proven.containsKey(use) -> HOUR
            // Hängt am Proxy, und mit einem anderen wird ohnehin neu geprüft.
            finding.why == Why.BLOCKED -> DAY
            // Eine schnelle Absage kostet beim nächsten Versuch fast nichts, und oft liegt sie an etwas ganz anderem: Der Anbieter erlaubt nur
            // eine Verbindung, und die vorige ist beim Umschalten noch nicht zu. Früher blieben Videos deshalb einen Tag lang unverschlüsselt.
            quick -> STEPS[minOf(times, STEPS.size) - 1]
            else -> STEPS[minOf(times + 1, STEPS.size) - 1]
        }
        refuse(use, No(now() + ms, finding.why, times, now(), finding.note))
    }

    private fun refuse(key: String, no: No) {
        refused[key] = no
        proven.remove(key)
        memory?.put(key, no.toString())
    }

    private fun isRefused(key: String): Boolean = unproven[key]?.active == true || refused[key]?.active == true

    // ------------------------------------------------------------------ Probe

    /** Läuft gerade keine Probe im Hintergrund? (Für Tests, die danach etwas am Weg ändern.) */
    internal val idle: Boolean get() = probing.isEmpty()

    /** Server mit Videos, die nach HTTPS gefragt werden, sobald der Sender von dort läuft ([whenItRuns]). */
    private val waiting = LinkedHashSet<String>()
    /** So lange gehört die Leitung nach dem Öffnen allein dem Sender. Für Tests kürzer. */
    @Volatile internal var settleMs = ASIDE_PAUSE

    /**
     * Fragt den Server [key] nach HTTPS, aber erst, wenn seit dem letzten Umschalten eine Weile vergangen ist. Bis 0.80.5 klopfte die App genau dann an
     * drei weiteren Ports an, während der Sender von dort anlaufen sollte.
     */
    private fun whenItRuns(key: String) {
        if (synchronized(waiting) { !waiting.add(key) || waiting.size > 1 }) return
        thread(isDaemon = true, name = "https-warten") {
            while (true) {
                val since = now() - (watched.values.maxOrNull() ?: 0L)
                if (since !in 0 until settleMs) break
                Thread.sleep((settleMs - since).coerceIn(10, 1_000))
            }
            synchronized(waiting) { waiting.toList().also { waiting.clear() } }.forEach(::later)
        }
    }

    /** Eine Probe nebenbei: Was dabei schiefgeht, darf die App nie beenden. Beim nächsten Abruf wird neu gefragt. Zurück kommt, wann sie fertig ist. */
    private fun later(key: String): CountDownLatch? {
        if (client == null) return null
        val done = CountDownLatch(1)
        probing.putIfAbsent(key, done)?.let { return it }
        background.execute { try { runCatching { if (!likeTheOthers(key)) probe(key) } } finally { probing.remove(key); done.countDown() } }
        return done
    }

    /**
     * „Nur verschlüsselt“ ist an, und unverschlüsselt ginge es nur, weil ein VPN läuft: Beim ersten Video von einem neuen Server kurz auf die
     * Probe warten. Die meisten antworten sofort, und dann ist schon dieses verschlüsselt. Sonst geht es wie bisher weiter, und die Probe
     * läuft nebenbei zu Ende. Ohne „Nur verschlüsselt“ zählt das schnelle Umschalten mehr.
     */
    private fun await(probe: CountDownLatch, chain: Interceptor.Chain) {
        // Läuft noch die Probe eines anderen Servers, käme diese ohnehin nicht rechtzeitig dran.
        if (!onlyEncrypted || probing.size > 1) return
        val end = System.nanoTime() + FIRST_WAIT_MS * 1_000_000
        try {
            while (!chain.call().isCanceled() && System.nanoTime() < end) if (probe.await(50, TimeUnit.MILLISECONDS)) return
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * TLS auf den üblichen Ports, ohne Zugangsdaten und ohne die Adresse des Senders. [again]: auch wenn schon ein Port bekannt ist. [thorough]:
     * mit Geduld und auch an seltenen Ports, siehe [patiently].
     */
    private fun probe(key: String, again: Boolean = false, thorough: Boolean = false) {
        val http = client ?: return
        val host = key.substringBeforeLast(':')
        synchronized(locks.getOrPut(host) { Any() }) {
            if (found.containsKey(key) && !again || isRefused(key)) return
            val line = way
            val quick = http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(4, TimeUnit.SECONDS)
                .followRedirects(false).retryOnConnectionFailure(false).build()
            val tried = LinkedHashMap<Int, String>()
            // Ein Server mit Videos: Viele Anbieter lassen dort den Port, den ihre Software vorgibt.
            val ports = USUAL + listOfNotNull(PAIRS[key.substringAfterLast(':').toInt()], PRESET.takeIf { near.containsKey(key) })
            fun candidates() = listOfNotNull(hints[key]) + near[key].orEmpty() + ports
            fun next(): Int? = candidates().firstOrNull { it !in tried }
            // Der erste Port zählt: der, den der Anbieter nennt, sonst der übliche.
            var first: Finding? = null
            var silent = false
            val slow = LinkedHashSet<Int>()
            fun take(answer: Tls) {
                found[key] = answer
                unconfirmed -= key
                stuck.remove(key)
                memory?.put(key, "tls ${answer.port}" + (answer.pin?.let { " $it" } ?: ""))
                owners[key]?.let(::anotherLook)
            }
            var port = next()
            while (port != null) {
                val answer = ask(quick, host, port, mayWait = plainAllowed(HttpUrl.Builder().scheme("http").host(host).port(key.substringAfterLast(':').toInt()).build()))
                if (answer is Tls) return take(answer)
                var no = answer as Finding?
                tried[port] = no?.note.orEmpty()
                if (first == null) first = no
                silent = silent || no?.why == Why.SILENT
                if (no == null || no.why == Why.SILENT) slow += port
                port = if (no == null) null else next()
                if (port != null) continue
                // Kein HTTPS gefunden. Liegt es am Anbieter, oder kommt auf diesem Weg gar nichts bei ihm an?
                var tookMs = 0L
                val reason = obstacle(http, host, key.substringAfterLast(':').toInt()) { tookMs = it }
                if (line != way) return
                // Zwei Proxys hintereinander, ein langsames VPN: Da braucht schon das Verbinden so lange, dass die Zeit oben zu knapp war. Bis
                // 0.75.4 hieß es dann „keine Antwort“, und die Videos blieben lesbar, obwohl der Server HTTPS kann.
                // Und mancher Proxy sagt gar nichts, wenn der Server dahinter schweigt. Dann sah es hier aus, als wäre der Proxy gestört, und die App
                // fragte bei jedem Sender von vorn. Kommt über ihn etwas an, zeigt die zweite Runde, dass nur diese Ports schweigen.
                if (reason.isNullOrEmpty() && (thorough || tookMs > SLOW_MS || no == null && reason == null && AppProxy.proxies(host))) {
                    // Brach schon das erste Verbinden ab, kamen die übrigen Ports noch gar nicht dran.
                    val open = slow + (candidates() + if (thorough) RARE else emptySet()).filter { it !in tried }
                    val waitMs = (tookMs * 6).coerceIn(PATIENCE_MS, 4 * PATIENCE_MS)
                    val late = patiently(http, host, open, waitMs, tried)
                    if (late is Tls) return take(late)
                    // Mancher Server spricht auf seinem gewöhnlichen Port beides.
                    if (thorough) ask(patient(http, waitMs), host, key.substringAfterLast(':').toInt(), mayWait = true)?.let { if (it is Tls) return take(it) }
                    if (line != way) return
                    no = late as Finding? ?: no
                    silent = silent || late?.why == Why.SILENT
                    if (first == null) first = no
                    slow.clear()
                }
                if (reason.isNullOrEmpty()) stuck.remove(key) else stuck[key] = reason
                // Schon der Weg war gestört, jetzt geht er wieder: Beim nächsten Mal wird neu gefragt.
                if (no == null) return
                // Hier ging es einmal, jetzt nicht mehr, obwohl der Server da ist.
                if (reason.isNullOrEmpty() && found.remove(key) != null) memory?.put(key, null)
                val verdict = No(now() + if (silent) HOUR else DAY, first!!.why, 1, now(), told(tried))
                if (reason == null) { refuse(key, verdict); noHttps(key, verdict) } else unproven[key] = Unproven(now() + PAUSE_MS, verdict)
                // Nennt der Anbieter seinen Port erst, während die Probe schon läuft, kommt er gleich mit dran. Sonst gälte „kann kein HTTPS“
                // einen Tag lang, obwohl er es selbst gesagt hat.
                port = next() ?: return
                refused.remove(key)
                unproven.remove(key)
                memory?.put(key, null)
            }
        }
    }

    /**
     * Zweite Runde, mit Geduld: Zu welchen [ports] kommt überhaupt eine Verbindung zustande (alle zugleich)? Nur die werden nach TLS gefragt. Steht
     * es, gilt der Port, auch wenn auf die Frage nach „/“ nichts kommt: Ob Videos kommen, zeigt das nächste. Was herauskam, steht in [tried]; zurück
     * kommt es vom ersten Port.
     */
    private fun patiently(http: OkHttpClient, host: String, ports: Set<Int>, waitMs: Long, tried: MutableMap<Int, String>): Answer? {
        if (ports.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(minOf(ports.size, 4)) { r -> Thread(r, "ProviderTls").apply { isDaemon = true } }
        val connects = try {
            ports.map { port ->
                port to pool.submit<Finding?> {
                    try {
                        AppProxy.reach(host, port, waitMs.toInt(), http.dns::lookup).close()
                        null
                    } catch (e: Exception) {
                        val why = (e as? ProxyChain.ChainException)?.takeIf { it.beyond }?.reason
                        when {
                            why == ProxyChain.Reason.DENIED -> Finding(Why.BLOCKED, "der Proxy lässt HTTPS dorthin nicht zu")
                            why == ProxyChain.Reason.REFUSED || generateSequence<Throwable>(e) { it.cause }.take(5).any { it.message?.contains("refused", ignoreCase = true) == true } ->
                                Finding(Why.NONE, "der HTTPS-Port ist zu")
                            else -> Finding(Why.SILENT, "keine Antwort")
                        }
                    }
                }
            }.map { (port, answer) -> port to answer.get() }
        } finally {
            pool.shutdownNow()
        }
        val calm = patient(http, waitMs)
        var first: Finding? = null
        for ((port, closed) in connects) {
            val answer = closed ?: ask(calm, host, port, mayWait = false) ?: continue
            if (answer is Tls) return answer
            tried[port] = (answer as Finding).note
            if (first == null) first = answer
        }
        return first
    }

    private fun patient(http: OkHttpClient, waitMs: Long): OkHttpClient =
        http.newBuilder().connectTimeout(waitMs, TimeUnit.MILLISECONDS).readTimeout(waitMs, TimeUnit.MILLISECONDS)
            .callTimeout(2 * waitMs, TimeUnit.MILLISECONDS).followRedirects(false).retryOnConnectionFailure(false).build()

    /** „Port 443/8443 und 8 weitere: keine Antwort, Port 2053: der HTTPS-Port ist zu“, bei gleichem Ergebnis zusammengefasst. */
    private fun told(tried: Map<Int, String>): String = tried.entries.groupBy({ it.value }, { it.key }).entries.joinToString(", ") { (note, ports) ->
        val named = if (ports.size > MAX_NAMED) ports.sortedBy { it !in USUAL }.take(2) else ports
        "Port ${named.joinToString("/")}${if (named.size < ports.size) " und ${ports.size - named.size} weitere" else ""}: $note"
    }

    /**
     * So eine Anfrage will nur wissen, ob dort HTTPS geht. Wohin der Server dabei verweist, ist gleich: Viele verweisen auf ihre Adresse ohne HTTPS. Bis
     * 0.80.2 fragte die App mit „Durchgehend“ deshalb wieder nach HTTPS, bekam denselben Verweis und so fort, bis sie abbrach.
     */
    private object Probing

    /** Spricht [port] TLS? [mayWait]: Unverschlüsselt ginge es auch, dann zählt nur eine Antwort. null: Schon der Weg dorthin war gestört (VPN, Netz, Proxy), das sagt nichts über den Server. */
    private fun ask(http: OkHttpClient, host: String, port: Int, mayWait: Boolean): Answer? {
        Trust.learning[host] = ""
        var greeted = false
        val watched = http.newBuilder().eventListener(object : okhttp3.EventListener() {
            override fun secureConnectEnd(call: okhttp3.Call, handshake: okhttp3.Handshake?) { greeted = handshake != null }
        }).build()
        fun tls() = Tls(port, Trust.learning[host].orEmpty().ifEmpty { null })
        return try {
            AppProxy.trying(host, port) { trial ->
                try {
                    watched.newCall(Request.Builder().url(HttpUrl.Builder().scheme("https").host(host).port(port).build()).head().tag(Probing::class.java, Probing).build()).execute().close()
                    tls()
                } catch (e: IOException) {
                    trial.gaveUp = !greeted
                    // TLS steht, nur auf die Frage nach „/“ sagt der Server nichts: Videoserver legen da oft einfach auf. Ob Videos kommen, zeigt
                    // das erste. Schweigt er, gilt das nur, wenn es ohne HTTPS ohnehin nicht weiterginge.
                    if (greeted && !AppProxy.gateClosed && (e !is java.io.InterruptedIOException || !mayWait)) tls()
                    else if (e is java.net.UnknownHostException || e is java.net.NoRouteToHostException || trial.wayBroken || AppProxy.gateClosed) null
                    else finding(e, HttpUrl.Builder().scheme("https").host(host).port(port).build())
                }
            }
        } finally {
            Trust.learning.remove(host)
        }
    }

    /** Was ein gescheiterter Versuch über HTTPS zeigt. */
    private fun finding(e: IOException, url: HttpUrl): Finding {
        val texts = generateSequence<Throwable>(e) { it.cause }.take(5).mapNotNull { it.message }.toList()
        fun says(text: String) = texts.any { it.contains(text, ignoreCase = true) }
        // HTTP-Proxy: „Unexpected response code for CONNECT: 403“.
        val tunnel = texts.firstNotNullOfOrNull { t -> t.substringAfter("response code for CONNECT: ", "").take(3).toIntOrNull() }
        return when {
            tunnel in 502..504 -> Finding(Why.SILENT, "der Proxy erreicht den Port nicht")
            tunnel != null || says("not allowed by ruleset") || AppProxy.denied(url.host, url.port) -> Finding(Why.BLOCKED, "der Proxy lässt HTTPS dorthin nicht zu")
            says("refused") -> Finding(Why.NONE, "der HTTPS-Port ist zu")
            e is java.io.InterruptedIOException || says("unreachable") || says("TTL expired") -> Finding(Why.SILENT, "keine Antwort")
            // Nur aufgelegt, ohne ein Wort: Das kann auch ein Proxy oder ein Filter gewesen sein.
            e !is javax.net.ssl.SSLException || CUT.any(::says) -> Finding(Why.SILENT, "Verbindung getrennt")
            else -> Finding(Why.NONE, "der HTTPS-Port spricht kein HTTPS")
        }
    }

    /**
     * Warum auf demselben Weg gar nichts beim Server ankommt, auch unverschlüsselt nicht. null: Es kommt an, "": So ist es nicht zu sagen. Hier
     * wird nur verbunden und nichts gesendet. Mancher Proxy sagt zu allem Ja und trennt dann. [took]: wie lange das Verbinden brauchte.
     */
    private fun obstacle(http: OkHttpClient, host: String, port: Int, took: (Long) -> Unit): String? {
        val proxy = AppProxy.current.takeIf { AppProxy.proxies(host) }
        val start = System.nanoTime()
        return try {
            AppProxy.reach(host, port, if (proxy == null) CHECK_MS else 2 * CHECK_MS, http.dns::lookup).use { socket ->
                took((System.nanoTime() - start) / 1_000_000)
                socket.soTimeout = 400
                val gone = try { socket.getInputStream().read() < 0 } catch (_: java.net.SocketTimeoutException) { false }
                if (!gone) null else if (proxy != null) "${proxy.label} trennt jede Verbindung zum Anbieter gleich wieder" else "der Anbieter trennt die Verbindung gleich wieder"
            }
        } catch (e: IOException) {
            // Mancher HTTP-Proxy lässt Tunnel nur zu HTTPS-Ports zu und holt alles andere selbst.
            if ((e as? ProxyChain.ChainException)?.let { it.beyond && it.reason == ProxyChain.Reason.DENIED } == true && proxy?.single?.type == ProxyType.HTTP) ""
            else when {
                e is ProxyChain.ChainException || AppProxy.gateClosed || proxy != null -> de.ayutv.data.Redaction.apply(e.message.orEmpty()).ifEmpty { "keine Verbindung" }
                e is java.net.UnknownHostException -> "Name des Servers nicht gefunden"
                e is java.net.SocketTimeoutException -> "der Anbieter antwortet nicht"
                else -> "keine Verbindung zum Anbieter"
            }
        }
    }

    // ------------------------------------------------------------------ Zertifikate

    /** Prüfung wie im System; nur für Server mit gemerktem eigenem Zertifikat gilt dessen Schlüssel. */
    object Trust : X509ExtendedTrustManager(), HostnameVerifier {
        /** Server, die gerade geprüft werden → Schlüssel ihres Zertifikats, falls es nicht gültig ist. */
        internal val learning = ConcurrentHashMap<String, String>()

        private val system: X509ExtendedTrustManager =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
                .trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()

        val factory: javax.net.ssl.SSLSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@Trust), null) }.socketFactory

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) =
            check((socket as? SSLSocket)?.handshakeSession?.peerHost, chain) { system.checkServerTrusted(chain, authType, socket) }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) =
            check(engine.handshakeSession?.peerHost, chain) { system.checkServerTrusted(chain, authType, engine) }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = system.checkServerTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) = system.checkClientTrusted(chain, authType, socket)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) = system.checkClientTrusted(chain, authType, engine)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

        private fun check(host: String?, chain: Array<X509Certificate>, ask: () -> Unit) {
            try {
                ask()
            } catch (e: CertificateException) {
                if (host == null || !accepts(host, chain.first())) throw e
            }
        }

        override fun verify(host: String, session: javax.net.ssl.SSLSession): Boolean {
            if (okhttp3.internal.tls.OkHostnameVerifier.verify(host, session)) return true
            val certificate = runCatching { session.peerCertificates.first() as X509Certificate }.getOrNull() ?: return false
            return accepts(host, certificate)
        }

        private fun accepts(name: String, certificate: X509Certificate): Boolean {
            val host = name.lowercase()
            val pin = fingerprint(certificate)
            if (learning.computeIfPresent(host) { _, _ -> pin } != null) return true
            val known = found.entries.filter { it.key.substringBeforeLast(':') == host && it.value.pin != null }
            if (known.isEmpty()) return false
            if (known.any { it.value.pin == pin }) return true
            // Neues eigenes Zertifikat. Wer nur verschlüsselt verbinden will, soll das merken; sonst wäre der Ausweg Klartext, also neu merken.
            if (onlyEncrypted && (strict || !pathEncrypted())) return false
            for ((key, tls) in known) {
                found[key] = tls.copy(pin = pin)
                memory?.put(key, "tls ${tls.port} $pin")
            }
            return true
        }

        private fun fingerprint(certificate: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded).joinToString("") { "%02x".format(it) }
    }

    /** In einen Client einbauen: Umleitungen, Zertifikate und die Anfragen selbst. */
    fun OkHttpClient.Builder.withProviderTls(): OkHttpClient.Builder =
        sslSocketFactory(Trust.factory, Trust).hostnameVerifier(Trust).addInterceptor(this@ProviderTls).addNetworkInterceptor(redirects)

    internal fun now() = clock()
    private fun keyOf(url: HttpUrl) = "${url.host.lowercase()}:${url.port}"
    private fun parse(url: String): HttpUrl? = okhttp3.HttpUrl.Companion.run { url.trim().toHttpUrlOrNull() }?.takeIf { !AppProxy.isLocal(it.host) }
    /** null: im Heimnetz, oder die Adresse beginnt schon mit „https://“. */
    private fun keyOf(url: String): String? = parse(url)?.takeIf { !it.isHttps }?.let(::keyOf)

    /** Listen und Anmeldung (player_api.php, get.php, xmltv.php), Bilder oder alles andere (Videos). */
    private fun kindOf(url: HttpUrl): String = when (url.encodedPath.substringAfterLast('/').substringAfterLast('.', "").lowercase()) {
        "php" -> LIST
        "png", "jpg", "jpeg", "webp", "gif", "svg", "ico", "bmp" -> IMAGE
        else -> MEDIA
    }

    private const val LIST = "liste"
    private const val IMAGE = "bild"
    private const val MEDIA = "video"
    private val VIDEO_TYPES = listOf("video/", "audio/", "mpegurl", "octet-stream", "mp2t")
    /** Sagt nichts über den Weg: Anmeldung am Proxy, Stelle hinter dem Ende, zu viele Anfragen. */
    private val NO_VERDICT = setOf(407, 416, 429)
    /** So melden Java und Android einen Abbruch mitten im Handschlag. */
    private val CUT = listOf("terminated the handshake", "closed", "reset", "broken pipe", "unexpected end", "EOF")
    private const val WAY = "weg"
    private const val PORT = "port"
    private const val AROUND = "umweg"
    private const val HLS = "hls"
    private const val SEARCHED = "suche"
    private const val SURVEY = "stand"
    /** Wie [SEARCHED], aber für alle Server mit Videos eines Anbieters ([overall]). */
    private const val OVERALL = "gesamt"
    private const val FLEET = "gleiche"
    /** Aufbau der Meldung, wenn „Nur verschlüsselt“ etwas verhindert ([refusePlain], [blocked]). */
    private const val BLOCKED = ", und „Nur verschlüsselt“"
    private const val WHERE = "(Einstellungen → Netz & Daten)"
    private val CANNOT = listOf("kann kein HTTPS", "schickt das nicht über HTTPS")
    /** Was die Leser der DNA Engine davorsetzen. */
    private val WRAPPED = Regex("""^(?:Stream nicht erreichbar|HLS nicht abspielbar|Datei lässt sich nicht lesen) \(""")
    /** So viele Sender nacheinander, die der Hauptserver nicht hat, beenden den Umweg über ihn. */
    private const val MISSES = 2
    /** An so vielen Sendern und Filmen und so lange sucht die App nach einem ganz verschlüsselten Weg. */
    private const val MAX_SAMPLES = 12
    private const val SEARCH_MS = 40_000L
    /** So viele Sender je Server, und so viele andere Server, sind einen Versuch wert. */
    private const val TRIES = 2
    private val USUAL = listOf(443, 8443)
    /** HTTPS-Port, den die verbreitete Server-Software der Anbieter vorgibt, und welcher zu einem ungewöhnlichen Port ohne HTTPS gehört. */
    private const val PRESET = 25463
    private val PAIRS = mapOf(25461 to PRESET, 2052 to 2053, 2082 to 2083, 2086 to 2087, 2095 to 2096)
    /** Was es sonst noch gibt: die HTTPS-Ports von Cloudflare und beliebte Ausweichports. Gefragt wird dort nur, wenn der Nutzer neu prüfen lässt. */
    private val RARE = setOf(PRESET, 2053, 2083, 2087, 2096, 4443, 9443, 10443)
    private const val OTHER_SERVER = "die Videos kommen von einem anderen Server des Anbieters, und zwar ohne HTTPS"
    private const val MAX_TRIES = 4
    /** Bis zu so viele Ports nennt die Anzeige einzeln. */
    private const val MAX_NAMED = 3
    private const val MAX_FAILURES = 3
    /** So viele Server mit Videos ohne HTTPS sprechen für alle übrigen desselben Anbieters. */
    private const val SPEAKERS = 2
    private const val MAX_COMPARES = 10
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR
    /** So lange kein neuer Versuch mit HTTPS: beim ersten, zweiten und jedem weiteren Mal nacheinander. */
    private val STEPS = longArrayOf(10 * 60_000L, HOUR, DAY)
    /** Eine Absage in dieser Zeit kostet beim nächsten Mal kaum etwas. */
    private const val QUICK_MS = 2_000L
    /** So lange keine neue Probe, solange unklar ist, ob überhaupt etwas zum Server durchkommt. */
    private const val PAUSE_MS = 60_000L
    private const val CHECK_MS = 3_000
    /** Braucht schon das Verbinden länger, war die Zeit der ersten Probe knapp. */
    private const val SLOW_MS = 600L
    private const val PATIENCE_MS = 5_000L
    /** So lange wartet das erste Video von einem neuen Server höchstens auf die Probe. */
    private const val FIRST_WAIT_MS = 1_500L
    /** Von so vielen Servern einer M3U-Playlist wird gefragt, ob sie HTTPS können. */
    private const val MAX_SERVERS = 5
    private const val MAX_ASIDES = 16
    /** So lange nach dem Beginn einer Wiedergabe holt sich nichts nebenbei die Verbindung zurück. */
    private const val ASIDE_PAUSE = 20_000L
}
