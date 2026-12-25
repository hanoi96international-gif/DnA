package de.ayutv.player

import de.ayutv.data.security.SealedMedia
import java.io.ByteArrayOutputStream

/**
 * Hält die Uhr einer Aufnahme fortlaufend. Beginnt der Umrechner des Anbieters während der Aufnahme neu (bei manchen Sendern
 * jede Minute), starten die Zeitstempel wieder von vorn. Unverändert gespeichert hatte die Datei dann für die App eine Dauer
 * von wenigen Sekunden, und die Wiedergabe sprang zurück bzw. blieb stehen. Hier werden PTS, DTS und PCR nach so einem Sprung
 * so verschoben, dass es direkt nach dem bisher Gespeicherten weitergeht – die Datei stimmt damit in jedem Player.
 *
 * Erwartet ganze 188-Byte-Pakete (wie sie [TsReplayFilter] ausgibt) und ändert sie an Ort und Stelle; bis zum ersten Sprung
 * bleibt alles unverändert. Nur für einen Thread.
 */
class TsContinuity {
    /** Verschiebung der laufenden Uhr (90 kHz). */
    private var offset = 0L
    /** Größter Zeitstempel je Strom auf der laufenden Uhr und über alle, dazu der größte ausgegebene. */
    private val latest = HashMap<Int, Long>()
    private var latestAny = -1L
    private var latestPcr = -1L
    private var written = -1L

    /** Pakete seit einem Sprung, bis feststeht, ob er gilt (sonst war es ein einzelner kaputter Zeitstempel). */
    private val held = ByteArrayOutputStream()
    private var suspect = -1L
    private var votesNew = 0
    private var votesOld = 0

    fun process(data: ByteArray, off: Int, len: Int, out: (ByteArray, Int, Int) -> Unit) {
        var run = off
        var i = off
        val end = off + len
        while (i + PACKET <= end) {
            if (suspect >= 0 || jumped(data, i)) {
                if (i > run) out(data, run, i - run)
                run = i + PACKET
                hold(data, i, out)
            } else rewrite(data, i)
            i += PACKET
        }
        if (end > run) out(data, run, end - run)
    }

    /** Ende der Verbindung oder der Aufnahme: Zurückgehaltenes ausgeben. */
    fun flush(out: (ByteArray, Int, Int) -> Unit) {
        if (suspect >= 0) decide(votesNew >= votesOld, out)
    }

    /** Eine frühere Aufnahme geht weiter (Dienst neu gestartet): Stand der Uhr vom Ende der Datei [file] übernehmen. */
    fun resume(file: java.io.File) {
        val length = SealedMedia.length(file)
        if (length < PACKET) return
        val from = (length - TAIL).coerceAtLeast(0) / PACKET * PACKET
        val tail = ByteArray(((length - from) / PACKET * PACKET).toInt())
        de.ayutv.player.dna.engine.FileByteSource(file).use { source ->
            source.seek(from)
            var done = 0
            while (done < tail.size) {
                val n = source.read(tail, done, tail.size - done)
                if (n < 0) return
                done += n
            }
        }
        // Nur ganze Pakete ab einer Paketgrenze (nicht jede Aufnahme ist TS).
        if (tail.indices.step(PACKET).any { tail[it] != 0x47.toByte() }) return
        process(tail, 0, tail.size) { _, _, _ -> }
        flush { _, _, _ -> }
    }

    /** Beginnt mit diesem Paket (oder dieser PCR) eine andere Uhr? Merkt sich die Zeit dann als [suspect]. */
    private fun jumped(b: ByteArray, i: Int): Boolean {
        val pts = TsReplayFilter.pesPts(b, i)
        if (pts != null && latestAny >= 0) {
            val own = latest[pid(b, i)]
            val ahead = TsReplayFilter.diff(pts, own ?: latestAny)
            val back = if (own != null) BACK else NEW_STREAM_BACK
            // Strom nach längerer Pause wieder da, im Takt der anderen: kein Sprung.
            val withOthers = ahead > 0 && TsReplayFilter.diff(pts, latestAny) in -NEW_STREAM_BACK..AHEAD
            if ((ahead < -back || ahead > AHEAD) && !withOthers) {
                suspect = pts
                return true
            }
        }
        val pcr = pcrAt(b, i)
        if (pts == null && pcr != null && latestPcr >= 0) {
            val ahead = TsReplayFilter.diff(pcr, latestPcr)
            if (ahead < -BACK || ahead > AHEAD) {
                suspect = pcr
                return true
            }
        }
        return false
    }

    private fun hold(b: ByteArray, i: Int, out: (ByteArray, Int, Int) -> Unit) {
        held.write(b, i, PACKET)
        TsReplayFilter.pesPts(b, i)?.let { if (onNewClock(it)) votesNew++ else votesOld++ }
        if (votesNew >= VOTES || votesOld >= VOTES || held.size() > HELD_MAX) decide(votesNew >= votesOld, out)
    }

    /** Liegt [time] näher an der vermuteten neuen Uhr als an der bisherigen? */
    private fun onNewClock(time: Long): Boolean {
        val old = if (latestAny >= 0) latestAny else latestPcr
        return kotlin.math.abs(TsReplayFilter.diff(time, suspect)) < kotlin.math.abs(TsReplayFilter.diff(time, old))
    }

    private fun decide(restarted: Boolean, out: (ByteArray, Int, Int) -> Unit) {
        val packets = held.toByteArray()
        held.reset()
        votesNew = 0
        votesOld = 0
        if (restarted) {
            var first = suspect
            for (i in packets.indices step PACKET) {
                val pts = TsReplayFilter.pesPts(packets, i) ?: continue
                if (onNewClock(pts) && TsReplayFilter.diff(pts, first) < 0) first = pts
            }
            offset = if (written >= 0) TsReplayFilter.diff(written + STEP, first) else 0
            latest.clear()
            latestAny = -1
            latestPcr = -1
        }
        suspect = -1
        for (i in packets.indices step PACKET) rewrite(packets, i)
        if (packets.isNotEmpty()) out(packets, 0, packets.size)
    }

    private fun rewrite(b: ByteArray, i: Int) {
        pcrAt(b, i)?.let { pcr ->
            latestPcr = pcr
            if (offset != 0L) {
                val v = wrap(pcr + offset)
                b[i + 6] = (v shr 25).toByte()
                b[i + 7] = (v shr 17).toByte()
                b[i + 8] = (v shr 9).toByte()
                b[i + 9] = (v shr 1).toByte()
                b[i + 10] = ((b[i + 10].toInt() and 0x7F) or ((v and 1).toInt() shl 7)).toByte()
            }
        }
        val pts = TsReplayFilter.pesPts(b, i) ?: return
        val pid = pid(b, i)
        // Einzelne kaputte Zeitstempel (weit weg von allem) zählen nicht als Stand der Uhr.
        val plausible = latestAny < 0 || TsReplayFilter.diff(pts, latestAny) in -AHEAD..AHEAD
        if (plausible) {
            if (latest[pid]?.let { TsReplayFilter.diff(pts, it) > 0 } != false) latest[pid] = pts
            if (latestAny < 0 || TsReplayFilter.diff(pts, latestAny) > 0) latestAny = pts
            val shown = wrap(pts + offset)
            if (written < 0 || TsReplayFilter.diff(shown, written) > 0) written = shown
        }
        if (offset == 0L) return
        val at = TsReplayFilter.pesStart(b, i) + 9
        putTime(b, at, pts + offset)
        // DTS dahinter, wenn vorhanden.
        if (b[at - 2].toInt() and 0x40 != 0 && at + 10 <= i + PACKET) putTime(b, at + 5, TsReplayFilter.time(b, at + 5) + offset)
    }

    private fun putTime(b: ByteArray, at: Int, time: Long) {
        val v = wrap(time)
        b[at] = ((b[at].toInt() and 0xF1) or (((v shr 30) and 0x07).toInt() shl 1)).toByte()
        b[at + 1] = (v shr 22).toByte()
        b[at + 2] = ((((v shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
        b[at + 3] = (v shr 7).toByte()
        b[at + 4] = (((v and 0x7F).toInt() shl 1) or 1).toByte()
    }

    private fun pid(b: ByteArray, i: Int) = ((b[i + 1].toInt() and 0x1F) shl 8) or (b[i + 2].toInt() and 0xFF)

    private fun pcrAt(b: ByteArray, i: Int): Long? {
        if (b[i + 3].toInt() and 0x20 == 0 || (b[i + 4].toInt() and 0xFF) < 7 || b[i + 5].toInt() and 0x10 == 0) return null
        fun u(k: Int) = b[i + 6 + k].toLong() and 0xFF
        return (u(0) shl 25) or (u(1) shl 17) or (u(2) shl 9) or (u(3) shl 1) or (u(4) shr 7)
    }

    companion object {
        private const val PACKET = TsReplayFilter.PACKET
        private const val SECOND = 90_000L
        /** Bilder kommen in Dekodier-Reihenfolge: So weit zurück ist normal; ein neuer Strom darf weiter hinten beginnen. */
        private const val BACK = SECOND * 12 / 10
        private const val NEW_STREAM_BACK = 5 * SECOND
        /** Weiter voraus ist keine kurze Lücke mehr: Ausfall oder andere Uhr. */
        private const val AHEAD = 15 * SECOND
        /** Abstand an der Nahtstelle (ein Bild). */
        private const val STEP = SECOND / 25
        /** So viele Einheiten auf derselben Uhr entscheiden. */
        private const val VOTES = 4
        private const val HELD_MAX = 8 * 1024 * 1024
        private const val TAIL = 2L * 1024 * 1024
        private fun wrap(v: Long) = v and ((1L shl 33) - 1)
    }
}
