package de.ayutv.player.dna.engine

import de.ayutv.data.net.AppProxy
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Ein Sender soll anlaufen: wie lange ein Versuch dauern darf, woran er scheiterte und wann feststeht, dass es so nichts wird.
 *
 * „Manchmal können Sender nicht geöffnet werden“ (Kurzbericht 31.12. mit 0.80.5: „Proxy 1: Server … antwortet nicht“, danach lief minutenlang kein
 * Sender): Der Anbieter leitet jeden Sender an einen seiner Video-Server weiter, und einer davon schwieg. Die Leser verbanden selbst endlos neu, jedes Mal
 * mit 10 s Warten, und der Player erfuhr nichts davon. Nach 15 s fing er mit demselben Sender von vorn an, für immer. Eine andere Fassung, die meist auf
 * einem anderen Server liegt, probierte er nie, und im Bericht stand „Player-Fehler: 0“.
 *
 * Darum hier: kurze erste Fristen, die mit jedem Versuch wachsen (wer wirklich lange braucht, bekommt die Zeit), und nach [ENOUGH] Versuchen ein klares
 * Wort an den Player ([inVain]). Gilt für die Aufzeichnung ([LiveTimeshift]) und für das direkte Lesen ([DnaReader], auch unter Windows).
 */
internal class LiveStart(
    private val upstream: OkHttpClient,
    private val connectMs: Long = CONNECT_MS,
    private val answerMs: Long = ANSWER_MS,
    /** Läuft die Antwort, darf eine Pause so lange dauern (ms, 0 = ohne Ende). */
    private val readMs: Int = upstream.readTimeoutMillis,
) {
    /** Woran es liegt, für den Zuschauer. [way]: Schon der Anbieter war nicht zu erreichen, also hilft auch keine andere Fassung von ihm. */
    class Trouble(val text: String, val way: Boolean, val times: Int)

    private enum class Stage { WAY, SERVER, ANSWER, DATA }

    /** Wie weit der laufende Versuch kam. */
    @Volatile private var stage = Stage.WAY
    /** Er ist schon bei dem Server mit dem Video. */
    @Volatile private var redirected = false
    private var slowConnects = 0
    private var slowAnswers = 0
    private var failures = 0
    private var wayFailures = 0
    private var refusals = 0
    /** Der Anbieter sagt, der Zugang ist frei, und lehnt trotzdem ab: Dann liegt es am Sender. */
    private var free = false
    /** Vom Sender kam schon etwas. */
    @Volatile var started = false; private set

    /** Was gerade im Weg steht; null: nichts, oder es kam schon etwas. */
    @Volatile var trouble: Trouble? = null; private set

    /** Der Anbieter lehnt wiederholt ab. Das tut er oft, solange der Zugang noch belegt ist: Es lohnt sich, ihn danach zu fragen ([account]). */
    val mayBeBusy: Boolean get() = !started && refusals >= 2

    /** So wird es nichts: Der Player soll es anders versuchen. */
    val inVain: Boolean get() = !started && (failures >= ENOUGH || refusals >= if (free) ENOUGH_REFUSALS_FREE else ENOUGH_REFUSALS)

    /** Für den nächsten Versuch. */
    fun client(): OkHttpClient {
        stage = Stage.WAY
        return upstream.newBuilder()
            // Geht es über HTTPS nicht, fragt [de.ayutv.data.net.ProviderTls] in derselben Anfrage noch einmal, dann von vorn.
            .addInterceptor { chain -> stage = Stage.WAY; redirected = false; chain.proceed(chain.request()) }
            .connectTimeout(connectMs * minOf(1 + slowConnects, 3), TimeUnit.MILLISECONDS)
            // Mancher Anbieter startet einen Sender erst, wenn ihn jemand sehen will. Beim zweiten Mal bekommt er dafür mehr Zeit.
            .readTimeout(if (started || slowAnswers == 0) answerMs else answerMs * 5 / 2, TimeUnit.MILLISECONDS)
            .addNetworkInterceptor { chain ->
                stage = Stage.ANSWER
                chain.proceed(chain.request()).also { response ->
                    // Weitergeleitet: Den Server mit dem Video muss er erst noch erreichen.
                    stage = if (response.isRedirect) Stage.SERVER else Stage.DATA
                    if (response.isRedirect) redirected = true
                    runCatching { chain.connection()?.socket()?.soTimeout = readMs }
                }
            }.build()
    }

    /** Vom Sender kam etwas. */
    fun received() {
        started = true
        slowConnects = 0
        slowAnswers = 0
        trouble = null
    }

    /** Der Versuch endete, ohne dass etwas vom Sender kam. [error] null: Der Anbieter beendete ihn selbst. */
    fun failed(error: Throwable?, silent: Boolean = error is java.net.SocketTimeoutException) {
        val code = HTTP_CODE.find(error?.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        if (silent) if (stage == Stage.ANSWER) slowAnswers++ else if (stage != Stage.DATA) slowConnects++
        // Mancher lehnt nicht ab, sondern nimmt an und beendet die Verbindung gleich wieder, ohne ein Wort.
        val refused = if (code != null) ProviderRefusal.isRefusal(code) else error == null
        val way = code == null && stage == Stage.WAY && error != null
        when {
            refused -> refusals++
            way -> wayFailures++
            else -> failures++
        }
        if (started) return
        val text = when {
            error == null -> "Dein Anbieter beendet die Verbindung gleich wieder"
            refused -> "Dein Anbieter lehnt gerade ab (HTTP $code)"
            code == 404 || code == 410 -> "Dein Anbieter hat diesen Sender gerade nicht (HTTP $code)"
            code != null -> "Der Server deines Anbieters meldet einen Fehler (HTTP $code)"
            way -> AppProxy.recentFailure() ?: "Dein Anbieter ist nicht erreichbar"
            redirected && stage != Stage.DATA -> "Der Video-Server deines Anbieters ${if (silent) "antwortet nicht" else "ist nicht erreichbar"}"
            stage == Stage.ANSWER -> "Dein Anbieter antwortet nicht"
            else -> "Von deinem Anbieter kommt kein Bild"
        }
        trouble = Trouble(text, way, failures + wayFailures + refusals)
    }

    /** Der Anbieter lehnt ab, und sein Zugang ist laut Auskunft [busy] belegt oder frei (null: er sagt es nicht). */
    fun account(busy: Boolean?) {
        free = busy == false
        // Belegt: Am Sender liegt es nicht, eine andere Fassung bekäme dieselbe Antwort.
        if (busy == true) refusals = 0
    }

    companion object {
        /** So lange darf der Aufbau einer Verbindung zuerst dauern, danach doppelt und dreimal so lange. Üblich ist unter einer Sekunde. */
        const val CONNECT_MS = 4_000L
        /** So lange darf der Anbieter zuerst bis zur Antwort brauchen. */
        const val ANSWER_MS = 6_000L
        private const val ENOUGH = 2
        /** Eine Ablehnung gibt sich oft nach ein paar Sekunden (der Zugang war noch belegt). */
        private const val ENOUGH_REFUSALS = 5
        private const val ENOUGH_REFUSALS_FREE = 3
        private val HTTP_CODE = Regex("""HTTP (\d{3})""")
        private const val REPORT = "Stream nicht erreichbar ("
        /** Neben einem laufenden Sender soll noch einer laufen, und der Zugang ist schon voll belegt. */
        const val FULL = "Dein Zugang erlaubt gerade keine weitere Verbindung"

        /** So sagt es der Leser dem Player. */
        fun report(reason: String?): String = "$REPORT$reason)"

        /** Der Grund, wenn das ein Leser meldete, der es selbst schon mehrmals versucht hat, sonst null. Ihn gleich noch einmal loszuschicken nützt nichts. */
        fun reasonOf(message: String?): String? = message?.takeIf { it.startsWith(REPORT) }?.removePrefix(REPORT)?.removeSuffix(")")
    }
}
