package de.ayutv.data

import android.os.SystemClock

/**
 * Wer die Fernbedienung in der Hand hat, geht vor: Playlist und TV-Guide laden, vergleichen und schreiben macht Pause, solange jemand durch
 * die Menüs geht oder umschaltet.
 *
 * Anlass (Rückmeldung vom 26.12.): Direkt nach einem Update waren die Menüs ein paar Minuten lang sehr langsam. Android hat die App dann noch
 * nicht übersetzt, jeder Tastendruck kostet das Zwei- bis Dreifache – und genau in diesen Minuten lud sie Senderliste und TV-Guide neu.
 */
object UserFirst {
    /** So lange nach der letzten Taste wartet das Laden noch: Wer blättert, drückt gleich wieder. */
    internal const val QUIET_MS = 3_000L
    /** Länger wartet es nicht am Stück … */
    internal const val PATIENCE_MS = 15_000L
    /** … und arbeitet dann mindestens so lange, auch während jemand drückt: Fertig werden muss es. */
    internal const val WORK_MS = 5_000L
    /** Worauf jemand wartet, macht nur kurz Pause … */
    internal const val SHARE_PAUSE_MS = 200L
    /** … und arbeitet dann wieder so lange (siehe [share]). */
    internal const val SHARE_WORK_MS = 600L

    internal var clock: () -> Long = SystemClock::elapsedRealtime
    internal var sleep: (Long) -> Unit = Thread::sleep

    /** Bis dahin war oder ist die App in Gebrauch; null = seit dem Start nicht. */
    @Volatile private var usedUntil: Long? = null
    /** Bis dahin arbeitet das Laden durch (siehe [WORK_MS]). */
    @Volatile private var workUntil = Long.MIN_VALUE

    /** Eine Taste oder Berührung. */
    fun touched() = reserve(0)

    /** Die nächsten [ms] gehören der Oberfläche, auch ohne Taste (App oder Player gehen gerade auf). */
    fun reserve(ms: Long) {
        val until = clock() + ms
        if (usedUntil.let { it == null || it < until }) usedUntil = until
    }

    /** Wie lange schon niemand etwas getan hat (nach dem Start: [Long.MAX_VALUE], bis jemand etwas tut). */
    fun quietMs(): Long = usedUntil?.let { maxOf(0L, clock() - it) } ?: Long.MAX_VALUE

    /** Wartet (höchstens [atMostMs]), bis [ms] lang niemand etwas getan hat. */
    suspend fun awaitQuiet(ms: Long, atMostMs: Long) {
        val end = clock() + atMostMs
        while (true) {
            val left = minOf(ms - quietMs(), end - clock())
            if (left <= 0) return
            kotlinx.coroutines.delay(left.coerceAtMost(1_000L))
        }
    }

    /**
     * Aus der Arbeit im Hintergrund heraus aufrufen, wo eine Pause nichts aufhält (nie in einer Transaktion): wartet, solange jemand die App
     * bedient, höchstens [atMostMs]. [check] läuft währenddessen immer wieder und darf mit einer Ausnahme abbrechen. Liefert die Wartezeit.
     */
    fun giveWay(atMostMs: Long = PATIENCE_MS, check: () -> Unit = {}): Long {
        if (quietMs() >= QUIET_MS) return 0
        val from = clock()
        if (from < workUntil) return 0
        while (true) {
            check()
            val waited = clock() - from
            if (waited >= atMostMs) {
                workUntil = clock() + WORK_MS
                return waited
            }
            val left = QUIET_MS - quietMs()
            if (left <= 0) return waited
            sleep(minOf(left, STEP_MS, atMostMs - waited))
        }
    }

    /**
     * Wie [giveWay], aber für etwas, worauf gerade jemand wartet (selbst „Aktualisieren“ gedrückt): Es gibt nur kurz nach. Bis 0.80.5 stand
     * auch das bei jeder Taste still, bis zu einer Minute, und arbeitete dann fünf Sekunden – wer nebenbei durch die Menüs ging, wartete auf
     * seine Playlist gut zehnmal so lange wie nötig (Rückmeldung 31.12.2026).
     */
    fun share() {
        if (quietMs() >= QUIET_MS || clock() < workUntil) return
        sleep(SHARE_PAUSE_MS)
        workUntil = clock() + SHARE_WORK_MS
    }

    @androidx.annotation.VisibleForTesting
    internal fun reset() {
        clock = SystemClock::elapsedRealtime
        sleep = Thread::sleep
        usedUntil = null
        workUntil = Long.MIN_VALUE
    }

    private const val STEP_MS = 250L
}
