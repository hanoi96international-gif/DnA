package de.ayutv.player

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Sprachsignal je 100 ms Film (Index = Filmzeit / 100 ms, NaN = nicht gehört). [voice]: echte Wahrscheinlichkeit für
 * Sprache (0–1, [SpeechNet]); sonst nur aus Lautstärke und Silbenrhythmus geschätzt.
 */
class SpeechSignal(val values: FloatArray, val voice: Boolean) {
    /** Sekunden Ton darin. */
    val seconds: Int get() = values.count { !it.isNaN() } / 10

    /** Nur der Ton ab [fromMs] (Filmzeit). */
    fun since(fromMs: Long): SpeechSignal {
        val out = values.copyOf()
        out.fill(Float.NaN, 0, (fromMs / 100).coerceIn(0, out.size.toLong()).toInt())
        return SpeechSignal(out, voice)
    }
}

/**
 * Sprechpausen aus dem Ton: je 100 ms, wie laut es im Sprachband (300–3000 Hz) ist und wie stark die
 * Lautstärke von Silbe zu Silbe schwankt (Sprache pulsiert, Musik klingt gleichmäßiger). Wird vom Ton
 * gefüttert, während der Film läuft ([SpeechTapProcessor]); kostet kaum Rechenzeit.
 *
 * Mit [detector] erkennt zusätzlich ein kleines Netz ([SpeechNet]), wann wirklich gesprochen wird. Das rechnet auf dem
 * Thread von [add] – also nur dort angeben, wo er warten darf (Ton nebenbei dekodiert), nie am Ton-Thread der Wiedergabe.
 */
class SpeechActivity(maxMinutes: Int = 300, private val detector: (() -> SpeechNet?)? = null) {
    private val bins = maxMinutes * 60 * 10
    private val level = FloatArray(bins) { Float.NaN }
    private val flux = FloatArray(bins)
    /**
     * Anteil des Sprachbands an der ganzen Lautstärke (log). Sprache liegt fast ganz zwischen 300 und 3000 Hz; Musik
     * (Bass, Schlagzeug) und Geräusche (Explosionen, Wind, Motoren) haben viel Energie darunter oder darüber. Das trennt
     * Sprache von lauten Szenen besser als die Lautstärke allein (wie bei Sprach-Erkennern, etwa WebRTC VAD).
     */
    private val share = FloatArray(bins)

    /** Wahrscheinlichkeit für Sprache (0–1), nur mit [detector]. */
    private val voice = FloatArray(if (detector != null) bins else 0) { Float.NaN }
    /**
     * Eigene Sperre für das Netz und alles, was dazugehört: Es rechnet je Paket einige Millisekunden, und das nie unter der
     * Sperre der Messwerte – auf die warten auch der Hauptthread ([clear]) und die Ausrichtung ([signal]).
     */
    private val netLock = Any()
    private val net: SpeechNet? by lazy { detector?.invoke() }
    private var netRate = 0
    private var netStartMs = 0L
    /** Zählt bei jedem [clear] hoch: Was danach noch vom vorigen Film kommt, wird verworfen. */
    @Volatile private var generation = 0
    private var netGeneration = 0
    private val voiceBlock = FloatArray(SpeechNet.FRAME)
    private var voiceFill = 0
    private var voiceSamples = 0L
    private var voiceSum = 0f
    private var voiceCount = 0
    private var voiceBin = -1
    @Volatile private var voiceNanos = 0L
    @Volatile private var voiceBlocks = 0L
    /** Das Gerät kommt mit dem Netz nicht nach: dann zählt nur die Lautstärke. */
    @Volatile var tooSlow = false; private set
    /** Rechenzeit des Netzes je Sekunde Ton (ms), für den Fehlerbericht; 0 = lief noch nicht. */
    val voiceMillisPerSecond: Int
        get() = if (voiceBlocks == 0L) 0 else (voiceNanos / 1_000_000.0 / (voiceBlocks * SpeechNet.FRAME) * SpeechNet.RATE).toInt()
    /** Auf 16 kHz: Tiefpass 4. Ordnung, dann zwischen den Proben ablesen. */
    private val down1 = Biquad()
    private val down2 = Biquad()
    private var downStep = 0.0
    private var downAt = 0.0
    private var downLast = 0f

    // Filterzustand (zwei Biquads: Hochpass 300 Hz, Tiefpass 3000 Hz)
    private var rate = 0
    private val hp = Biquad()
    private val lp = Biquad()
    private var frameEnergy = 0.0
    private var frameFull = 0.0
    private var binShare = 0.0
    private var frameSamples = 0
    private var frameSize = 0
    private var binIndex = -1
    private var binSum = 0.0
    private var binFlux = 0.0
    private var binFrames = 0
    private var lastFrameLog = Double.NaN
    private var sampleIndex = 0L
    private var startMs = 0L
    @Volatile private var heardBins = 0

    /** Neuer Abschnitt (Start oder Sprung im Film): ab [positionMs] beginnt der Ton. */
    fun restart(positionMs: Long, sampleRate: Int) {
        restartLoudness(positionMs, sampleRate)
        if (detector != null) synchronized(netLock) { restartNet(positionMs, sampleRate) }
    }

    private fun restartNet(positionMs: Long, sampleRate: Int) {
        if (sampleRate > 0 && sampleRate != netRate) {
            // Alles über 8 kHz muss vor der Umrechnung auf 16 kHz weg (sonst spiegelt es sich in die Sprache).
            val edge = minOf(7_000.0, sampleRate * 0.45)
            down1.lowPass(edge, sampleRate, q = 0.5412)
            down2.lowPass(edge, sampleRate, q = 1.3066)
            downStep = sampleRate.toDouble() / SpeechNet.RATE
        }
        netRate = sampleRate
        netStartMs = positionMs
        netGeneration = generation
        down1.reset(); down2.reset()
        downAt = 1.0; downLast = 0f
        net?.reset()
        voiceFill = 0; voiceSamples = 0; voiceBin = -1
    }

    @Synchronized
    private fun restartLoudness(positionMs: Long, sampleRate: Int) {
        flushBin()
        if (sampleRate <= 0) { rate = 0; return }
        if (sampleRate != rate) {
            rate = sampleRate
            hp.highPass(300.0, sampleRate)
            lp.lowPass(3000.0, sampleRate)
            frameSize = sampleRate / 100
        }
        hp.reset(); lp.reset()
        startMs = positionMs
        sampleIndex = 0
        frameEnergy = 0.0; frameFull = 0.0; frameSamples = 0
        binIndex = -1; binSum = 0.0; binFlux = 0.0; binShare = 0.0; binFrames = 0
        lastFrameLog = Double.NaN
    }

    /** Anderer Film: alles Gehörte vergessen. */
    @Synchronized
    fun clear() {
        level.fill(Float.NaN)
        flux.fill(0f)
        share.fill(0f)
        voice.fill(Float.NaN)
        generation++
        heardBins = 0
        rate = 0
    }

    /** Monosamples (−1…1) in Filmreihenfolge. */
    fun add(samples: FloatArray, count: Int) {
        synchronized(this) {
            if (rate == 0) return
            measure(samples, count)
        }
        if (detector != null && !tooSlow) synchronized(netLock) {
            if (netRate > 0 && netGeneration == generation) net?.let { listen(it, samples, count) }
        }
    }

    /** Dieselben Proben auf 16 kHz bringen und in Blöcken durch das Netz schicken. */
    private fun listen(net: SpeechNet, samples: FloatArray, count: Int) {
        for (k in 0 until count) {
            if (netRate == SpeechNet.RATE) {
                push(net, samples[k])
                continue
            }
            val filtered = down2.process(down1.process(samples[k].toDouble())).toFloat()
            // [downAt]: Abstand der nächsten 16-kHz-Probe hinter der vorigen Eingangsprobe.
            while (downAt <= 1.0) {
                push(net, downLast + (filtered - downLast) * downAt.toFloat())
                downAt += downStep
            }
            downAt -= 1.0
            downLast = filtered
        }
    }

    private fun push(net: SpeechNet, sample: Float) {
        voiceBlock[voiceFill++] = sample
        if (voiceFill < voiceBlock.size) return
        voiceFill = 0
        val started = System.nanoTime()
        val probability = net.process(voiceBlock)
        voiceNanos += System.nanoTime() - started
        voiceBlocks++
        if (voiceBlocks == SLOW_CHECK_BLOCKS && voiceMillisPerSecond > SLOW_MS_PER_SECOND) tooSlow = true
        // Mitte des Blocks entscheidet, zu welchen 100 ms er gehört.
        val ms = netStartMs + (voiceSamples + SpeechNet.FRAME / 2) * 1000 / SpeechNet.RATE
        voiceSamples += SpeechNet.FRAME
        val bin = (ms / 100).toInt()
        if (bin != voiceBin) {
            voiceBin = bin
            voiceSum = 0f
            voiceCount = 0
        }
        voiceSum += probability
        voiceCount++
        if (bin in voice.indices) synchronized(this) { if (netGeneration == generation) voice[bin] = voiceSum / voiceCount }
    }

    /**
     * Stück für Stück bis zum Ende des nächsten 10-ms-Fensters. Die beiden Filter rechnen hier am Stück, mit ihrem Zustand in lokalen
     * Variablen: 48 000-mal je Sekunde vier Aufrufe und zwanzig Felder kosteten auf einem langsamen Gerät gleich nach dem Start der App ein
     * Fünftel der Zeit des Ton-Fadens (31.12.). Es sind dieselben Rechenschritte in derselben Reihenfolge.
     */
    private fun measure(samples: FloatArray, count: Int) {
        val size = frameSize.coerceAtLeast(1)
        val hb0 = hp.b0; val hb1 = hp.b1; val hb2 = hp.b2; val ha1 = hp.a1; val ha2 = hp.a2
        val lb0 = lp.b0; val lb1 = lp.b1; val lb2 = lp.b2; val la1 = lp.a1; val la2 = lp.a2
        // Zwischen den Filtern: Der Ausgang des ersten ist der Eingang des zweiten, auch der gemerkte.
        var x1 = hp.x1; var x2 = hp.x2; var m1 = hp.y1; var m2 = hp.y2; var y1 = lp.y1; var y2 = lp.y2
        var from = 0
        while (from < count) {
            val until = minOf(count, from + size - frameSamples)
            var energy = frameEnergy
            var full = frameFull
            for (k in from until until) {
                val x = samples[k].toDouble()
                val m = hb0 * x + hb1 * x1 + hb2 * x2 - ha1 * m1 - ha2 * m2
                val y = lb0 * m + lb1 * m1 + lb2 * m2 - la1 * y1 - la2 * y2
                x2 = x1; x1 = x; m2 = m1; m1 = m; y2 = y1; y1 = y
                energy += y * y
                full += x * x
            }
            frameEnergy = energy
            frameFull = full
            frameSamples += until - from
            from = until
            if (frameSamples >= size) endFrame()
        }
        hp.x1 = x1; hp.x2 = x2; hp.y1 = m1; hp.y2 = m2
        lp.x1 = m1; lp.x2 = m2; lp.y1 = y1; lp.y2 = y2
    }

    /** Ein 10-ms-Fenster ist voll: Lautstärke, Änderung und Anteil des Sprachbands dem 100-ms-Fach zurechnen. */
    private fun endFrame() {
        val log = ln(frameEnergy / frameSamples + 1e-10)
        val bandShare = ln((frameEnergy + 1e-10) / (frameFull + 1e-10))
        val ms = startMs + sampleIndex * 1000 / rate
        sampleIndex += frameSamples
        frameEnergy = 0.0; frameFull = 0.0; frameSamples = 0
        val bin = (ms / 100).toInt()
        if (bin != binIndex) {
            flushBin()
            binIndex = bin
        }
        binSum += log
        binShare += bandShare
        if (!lastFrameLog.isNaN()) binFlux += abs(log - lastFrameLog)
        lastFrameLog = log
        binFrames++
    }

    private fun flushBin() {
        if (binIndex in 0 until bins && binFrames >= 5) {
            if (level[binIndex].isNaN()) heardBins++
            level[binIndex] = (binSum / binFrames).toFloat()
            flux[binIndex] = (binFlux / binFrames).toFloat()
            share[binIndex] = (binShare / binFrames).toFloat()
        }
        binSum = 0.0; binFlux = 0.0; binShare = 0.0; binFrames = 0
    }

    /** Lautstärke je 100 ms zwischen [fromMs] und [toMs], wie gehört (NaN = nicht gehört). Für die Intro-Erkennung. */
    fun levels(fromMs: Long, toMs: Long): FloatArray {
        val from = (fromMs / 100).coerceIn(0, bins.toLong()).toInt()
        val to = (toMs / 100).coerceIn(from.toLong(), bins.toLong()).toInt()
        synchronized(this) { return level.copyOfRange(from, to) }
    }

    /** Ist der Ton an dieser Stelle des Films schon ausgewertet? */
    @Synchronized
    fun heardAt(ms: Long): Boolean = (ms / 100).let { it in 0 until bins && !level[it.toInt()].isNaN() }

    /** Wie viele Sekunden Ton insgesamt ausgewertet sind. */
    fun seconds(): Int = heardBins / 10

    /**
     * Sprachsignal je 100 ms zwischen [fromMs] und [toMs] (sonst und wo nicht gehört: NaN): Lautstärke
     * und Silbenschwankung, jeweils über dem örtlichen Grundpegel (±15 s), damit laute Musikszenen
     * nicht als Dauersprechen gelten. Index = Filmzeit / 100 ms; das Feld endet bei [toMs] (dahinter wäre ohnehin alles NaN).
     *
     * Ohne eingepackte Zahlen und mit einem Puffer für den Grundpegel: Die Ausrichtung am Ton ruft das alle 20 s mit
     * 15 Minuten Ton auf. Früher entstanden dabei je Aufruf rund 5 MB Speichermüll (720-KB-Feld für 5 Stunden, ein Feld je
     * Sekunde für den Median) – auf dem Fire TV mit 1,6 GB musste die Speicherbereinigung dauernd laufen, und die hält
     * alle Threads kurz an, auch den, der die Bilder zur Zeit zeigt (Kurzbericht 05.12.: 3493 verworfene Bilder bei Serien
     * mit am Ton ausgerichteten Untertiteln).
     *
     * Hat das Netz ([detector]) in diesem Abschnitt genug gehört, zählt allein seine Wahrscheinlichkeit für Sprache.
     */
    fun signal(fromMs: Long = 0, toMs: Long = Long.MAX_VALUE): SpeechSignal {
        val from = (fromMs / 100).coerceIn(0, bins.toLong()).toInt()
        val to = (toMs / 100).coerceIn(0, bins.toLong()).toInt()
        if (voice.isNotEmpty()) {
            val out = FloatArray(to)
            out.fill(Float.NaN)
            if (to > from) voice(fromMs, toMs).copyInto(out, from)
            val signal = SpeechSignal(out, voice = true)
            if (signal.seconds >= SpeechSync.MIN_SECONDS) return signal
        }
        return SpeechSignal(loudness(from, to), voice = false)
    }

    /** Erkannte Sprache (0–1) je 100 ms von [fromMs] bis [toMs]; NaN = nicht gehört. */
    @Synchronized
    fun voice(fromMs: Long, toMs: Long): FloatArray {
        val from = (fromMs / 100).coerceIn(0, voice.size.toLong()).toInt()
        return voice.copyOfRange(from, (toMs / 100).coerceIn(from.toLong(), voice.size.toLong()).toInt())
    }

    private fun loudness(from: Int, to: Int): FloatArray {
        // Kurz unter Sperre kopieren: Der Ton läuft weiter, während gerechnet wird.
        val l: FloatArray
        val f: FloatArray
        val sh: FloatArray
        synchronized(this) {
            l = level.copyOfRange(from, to)
            f = flux.copyOfRange(from, to)
            sh = share.copyOfRange(from, to)
        }
        val out = FloatArray(to)
        out.fill(Float.NaN)
        var count = 0
        for (v in l) if (!v.isNaN()) count++
        if (count == 0) return out
        val known = IntArray(count)
        count = 0
        for (i in l.indices) if (!l[i].isNaN()) known[count++] = i
        val scratch = FloatArray(minOf(known.size, 2 * BASELINE_WINDOW + 1))
        val lb = localBaseline(l, known, scratch)
        val fb = localBaseline(f, known, scratch)
        val sb = localBaseline(sh, known, scratch)
        for (i in known) out[from + i] = (l[i] - lb[i]) + 2f * (f[i] - fb[i]) + SHARE_WEIGHT * (sh[i] - sb[i])
        return out
    }

    private fun localBaseline(values: FloatArray, known: IntArray, scratch: FloatArray): FloatArray {
        val base = FloatArray(values.size)
        val window = BASELINE_WINDOW
        // Median über ein gleitendes Fenster, in Schritten von 1 s (genügt für einen Grundpegel).
        var i = 0
        while (i < known.size) {
            val center = known[i]
            val from = java.util.Arrays.binarySearch(known, center - window).let { if (it < 0) -it - 1 else it }
            val to = java.util.Arrays.binarySearch(known, center + window).let { if (it < 0) -it - 1 else it + 1 }
            val n = to - from
            for (k in 0 until n) scratch[k] = values[known[from + k]]
            java.util.Arrays.sort(scratch, 0, n)
            val median = scratch[n / 2]
            var j = i
            while (j < known.size && known[j] < center + 10) { base[known[j]] = median; j++ }
            i = j
        }
        return base
    }

    private companion object {
        /** Gewicht des Sprachband-Anteils im Sprachsignal. */
        const val SHARE_WEIGHT = 1f
        /** Grundpegel: Median über ±15 s (in 100-ms-Fächern). */
        const val BASELINE_WINDOW = 150
        /** Nach so vielen Blöcken (rund 13 s Ton) prüfen, ob das Gerät mit dem Netz nachkommt … */
        const val SLOW_CHECK_BLOCKS = 400L
        /** … höchstens so viel Rechenzeit (ms) je Sekunde Ton, sonst abschalten. */
        const val SLOW_MS_PER_SECOND = 400
    }

    private class Biquad {
        var b0 = 1.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        fun reset() { x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0 }
        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
        fun lowPass(f: Double, rate: Int, q: Double = 0.7071) = set(f, rate, low = true, q)
        fun highPass(f: Double, rate: Int) = set(f, rate, low = false, 0.7071)
        private fun set(f: Double, rate: Int, low: Boolean, q: Double) {
            val w = 2 * Math.PI * f / rate
            val alpha = kotlin.math.sin(w) / (2 * q)
            val cos = kotlin.math.cos(w)
            val a0 = 1 + alpha
            if (low) { b0 = (1 - cos) / 2; b1 = 1 - cos; b2 = (1 - cos) / 2 } else { b0 = (1 + cos) / 2; b1 = -(1 + cos); b2 = (1 + cos) / 2 }
            a1 = -2 * cos; a2 = 1 - alpha
            b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0
        }
    }
}

/**
 * Richtet geladene Untertitel am gesprochenen Ton aus, wenn der Film keine eigenen Untertitel hat:
 * Wo Untertitel stehen, wird gesprochen. Gesucht wird der Versatz (bis ±10 min) und die Bildrate,
 * bei der Untertitel und Sprachsignal am besten übereinanderliegen; nur ein klar herausragender
 * Treffer zählt, sonst bleibt alles, wie es ist.
 */
object SpeechSync {
    private const val BIN_MS = 100L
    private const val COARSE = 5           // grob: 500-ms-Schritte
    private const val MAX_SHIFT_MS = 600_000L
    // Ab 45 s gehörtem bzw. vorausgelesenem Ton wird es versucht (früher 60 s). Gemessen (SpeechSyncTest): Mit 45 s gibt
    // es nur gelegentlich schon ein Ergebnis, ab ~90 s meist – aber nie ein falsches; falsche Treffer verhindern MIN_Z
    // und CLEAR. Danach wird laufend mit mehr Ton verfeinert.
    const val MIN_SECONDS = 45
    internal val RATIOS = listOf(1.0, 25.0 / 23.976, 23.976 / 25.0, 24.0 / 23.976, 23.976 / 24.0, 25.0 / 24.0, 24.0 / 25.0)

    /** Ab so weit verschoben gilt ein Treffer als fraglich (siehe [suspect]). */
    const val SUSPECT_SHIFT_MS = 60_000L
    /** So viele Satzanfänge im Ton (%) müssen bei einem fraglichen Treffer eine Zeile haben (siehe [confirmed]). */
    const val MIN_MATCH_PERCENT = 45

    /**
     * Fraglicher Treffer: weit verschoben oder mit anderer Bildrate. Dort gibt es mehr zufällige Gipfel – Kurzbericht 29.11.:
     * die Datei eines anderen Films mit Güte 6,6 bei +499 s und Faktor 0,959 übernommen.
     */
    fun suspect(timing: SubtitleTiming): Boolean = abs(timing.offsetMs) > SUSPECT_SHIFT_MS || timing.ratio != 1.0

    /**
     * Gilt ein fraglicher Treffer? Nur mit gemessener Übereinstimmung: [percent] aus [matchPercent] mindestens
     * [MIN_MATCH_PERCENT]. Nicht messbar (null: zu wenige Satzanfänge im Ton, etwa Musik oder ein Dauerton) heißt nicht
     * bestätigt. Früher galt das als bestanden – Rundgang 02.12.: Eine fremde Datei (Zeilen mit zufälligen Zeiten) wurde am
     * Dauerton des Testfilms mit Güte 5,5, Faktor 0,959 und „passt ? %“ übernommen; danach wurde sie nie mehr als falsch
     * erkannt, weil sie als ausgerichtet galt.
     */
    fun confirmed(percent: Int?): Boolean = percent != null && percent >= MIN_MATCH_PERCENT

    /** Treffer an dieser Stelle, der ohne weitere Prüfung gelten darf: nicht fraglich oder durch die Satzanfänge bestätigt. */
    fun trusted(local: Local, cues: List<Pair<Long, Long>>): SubtitleSync.Fit? =
        local.fit?.takeIf { !suspect(it.timing) || confirmed(matchPercent(local.signal, cues, it.timing)) }

    /**
     * Knapper Treffer: So gut passt vereinzelt auch die Datei eines anderen Films. Er darf gelten, aber nie als endgültig: Gerätetest 31.12., eine fremde
     * Datei lag bei +11,3 s mit Güte 5,0 und 48 %. Danach galt sie als ausgerichtet, und die passende daneben wurde nie mehr verglichen.
     *
     * Gemessen an drei Filmen, 3.600 Versuche mit fremden Dateien: In der Nähe kamen sie bis 6,3, weit weg oder mit anderer Bildrate ([suspect]: mehr
     * zufällige Gipfel) bis 8,0. Die richtige liegt meist über 8,5 und kommt mit mehr Ton höher.
     */
    fun marginal(fit: SubtitleSync.Fit): Boolean = fit.votes < (if (suspect(fit.timing)) SUSPECT_SURE_Z else SURE_Z) * 10

    /** [signal] aus [SpeechActivity.signal], [cues] Start/Ende der geladenen Untertitel (Dateizeit, ms). */
    fun estimate(signal: SpeechSignal, cues: List<Pair<Long, Long>>): SubtitleSync.Fit? = estimate(signal, cues, evaluate(signal, cues))

    /** Ergebnis von [estimateAt]: die Lage und der Ton, an dem sie gemessen wurde. */
    class Local(val fit: SubtitleSync.Fit?, val signal: SpeechSignal)

    /**
     * Lage an der Stelle [positionMs]: erst nur mit dem Ton der letzten [LOCAL_MS] (und dem vorausgeladenen), sonst mit allem.
     * So folgt die Ausrichtung einer gekürzten Fassung: Springt der Versatz mitten im Film (fehlende Szene, Werbepause),
     * überwog früher noch viele Minuten der Ton von davor. Nur mit erkannter Sprache – die Lautstärke allein braucht mehr Ton.
     */
    fun estimateAt(signal: SpeechSignal, cues: List<Pair<Long, Long>>, positionMs: Long): Local {
        if (!signal.voice) return Local(estimate(signal, cues), signal)
        val recent = signal.since(positionMs - LOCAL_MS)
        if (recent.seconds !in LOCAL_MIN_SECONDS until signal.seconds) return Local(estimate(signal, cues), signal)
        val here = evaluate(recent, cues)
        estimate(recent, cues, here)?.let { return Local(it, recent) }
        // Nur mit allem Ton eindeutig: gilt hier nur, wenn an dieser Stelle keine andere Lage klar besser passt – sonst spränge
        // die Ausrichtung nach einem Schnitt zwischen neuem und altem Versatz hin und her.
        val all = estimate(signal, cues) ?: return Local(null, signal)
        val better = here != null && here.z >= LOCAL_DOUBT_Z && abs(here.timing.toVideo(positionMs) - all.timing.toVideo(positionMs)) > SAME_MS &&
            (matchPercent(recent, cues, here.timing) ?: 0) >= (matchPercent(recent, cues, all.timing) ?: 0) + LOCAL_DOUBT_PERCENT
        return Local(all.takeIf { !better }, signal)
    }

    /** Wie oben, mit der schon berechneten Bewertung [e] über alle Verschiebungen. */
    private fun estimate(signal: SpeechSignal, cues: List<Pair<Long, Long>>, e: Evaluation?): SubtitleSync.Fit? {
        // Eindeutig: weit über dem Rauschen und deutlich vor der zweitbesten Lösung.
        if (e != null && e.z >= MIN_Z && e.z >= e.runnerUpZ * CLEAR) return SubtitleSync.Fit(e.timing, (e.z * 10).toInt(), e.heardSeconds)
        // Die meisten Dateien liegen nur Sekunden neben dem Film. Nur dort gesucht gibt es viel weniger zufällige Gipfel:
        // Ein Treffer ist schon mit weniger Ton sicher. Gemessen (SpeechSyncTest): mit 45 s Ton ein Drittel statt keiner,
        // mit 60 s die Hälfte statt einem Viertel ausgerichtet; Dateien anderer Filme erreichen dort höchstens 5,1.
        val near = evaluate(signal, cues, NEAR_MS) ?: return null
        // Mit erkannter Sprache genügt weniger, wenn auch die Satzanfänge passen (gemessen: fremde Dateien 0,2 % je Versuch).
        val enough = near.z >= NEAR_MIN_Z && near.z >= near.runnerUpZ * CLEAR || signal.voice && near.z >= VOICE_NEAR_MIN_Z &&
            near.z >= near.runnerUpZ * VOICE_NEAR_CLEAR && confirmed(matchPercent(signal, cues, near.timing))
        if (!enough) return null
        // Weiter weg steht ein ebenso deutlicher Treffer (gekürzte Fassung: zwei Abschnitte mit verschiedenem Versatz):
        // nicht raten, das klärt der Abgleich Abschnitt für Abschnitt.
        if (e != null && e.z >= NEAR_MIN_Z) {
            val first = signal.values.indexOfFirst { !it.isNaN() }.toLong() * BIN_MS
            val last = signal.values.indexOfLast { !it.isNaN() }.toLong() * BIN_MS
            if (listOf(first, last).any { abs(e.timing.toSubtitle(it) - near.timing.toSubtitle(it)) > SAME_MS }) return null
        }
        return SubtitleSync.Fit(near.timing, (near.z * 10).toInt(), near.heardSeconds)
    }

    /**
     * Beste Lage einer Datei am Ton, auch wenn sie nicht eindeutig ist: [Evaluation.z] = wie weit der Treffer über dem
     * Rauschen liegt, [Evaluation.runnerUpZ] = die zweitbeste, andere Lösung. Zum Vergleich mehrerer Dateien: Die richtige
     * liegt nach 1,5 Minuten Gespräch fast immer klar vor Dateien anderer Filme oder Fassungen (siehe SpeechSyncTest).
     */
    class Evaluation(val timing: SubtitleTiming, val z: Double, val runnerUpZ: Double, val heardSeconds: Int)

    fun evaluate(signal: SpeechSignal, cues: List<Pair<Long, Long>>, nearMs: Long = MAX_SHIFT_MS, minSeconds: Int = MIN_SECONDS): Evaluation? =
        if (signal.voice) evaluateVoice(signal.values, cues, nearMs, minSeconds) else evaluateLoudness(signal.values, cues, nearMs, minSeconds)

    private fun evaluateLoudness(signal: FloatArray, cues: List<Pair<Long, Long>>, nearMs: Long, minSeconds: Int): Evaluation? {
        val heard = heardIndices(signal)
        if (heard.size < minSeconds * 10 || cues.size < 20) return null
        // Sprachsignal standardisieren (nur gehörte Stellen).
        var sum = 0.0
        for (i in heard) sum += signal[i].toDouble()
        val mean = sum / heard.size
        var squares = 0.0
        for (i in heard) squares += (signal[i] - mean) * (signal[i] - mean)
        val sd = sqrt(squares / heard.size).takeIf { it > 1e-6 } ?: return null
        val x = FloatArray(signal.size) { if (signal[it].isNaN()) 0f else ((signal[it] - mean) / sd).toFloat() }
        // Nur noch „gesprochen“ (lauteste 40 %) oder „still“, mittelwertfrei: Laute Geräusche und Musikeinsätze
        // überstimmen so nicht mehr ganze Sätze. Gemessen findet das den Versatz mit gut halb so viel Ton.
        val threshold = FloatArray(heard.size) { x[heard[it]] }.also { it.sort() }[heard.size * 6 / 10]
        for (i in heard) x[i] = if (x[i] > threshold) 1f else -2f / 3f

        val sortedCues = cues.sortedBy { it.first }
        val first = heard.first().toLong() * BIN_MS
        val last = heard.last().toLong() * BIN_MS
        // Spektrum des Sprachsignals einmal für alle Bildraten (es hängt nur von der FFT-Länge ab).
        val spectra = HashMap<Int, Spectrum>()
        val found = RATIOS.mapNotNull { ratio -> search(x, heard, sortedCues, ratio, nearMs, spectra)?.let { Found(ratio, it.first, it.second, it.third) } }
        return decide(found, first, last, heard.size / 10)
    }

    /** Beste Lage unter den Bildraten und die zweitbeste, wirklich andere. */
    private fun decide(found: List<Found>, first: Long, last: Long, heardSeconds: Int): Evaluation? {
        val winner = found.maxByOrNull { it.z } ?: return null
        // Andere Lösung = andere Zuordnung irgendwo im gehörten Stück (Bildraten wie 24 und 23,976 fps
        // liegen über kurze Strecken praktisch aufeinander und sind keine Konkurrenz).
        fun differs(o: Found) = listOf(first, last).any { t ->
            abs(o.timing.toSubtitle(t) - winner.timing.toSubtitle(t)) * winner.ratio > SAME_MS
        }
        val runnerUp = maxOf(winner.secondZ, found.filter { it !== winner && differs(it) }.maxOfOrNull { it.z } ?: 0.0)
        // Liegen mehrere Bildraten im gehörten Stück praktisch gleich gut, die übliche nehmen (zuerst
        // "gleiche Bildrate"): 24 statt 23,976 fps liefe sonst nach einer Stunde 4 s daneben.
        val chosen = found.filter { !differs(it) && it.z >= winner.z - TIE_Z }.minBy { RATIOS.indexOf(it.ratio) }
        return Evaluation(chosen.timing, winner.z, runnerUp, heardSeconds)
    }

    /**
     * Wie [evaluate], mit erkannter Sprache ([SpeechNet]). Zwei Übereinstimmungen zusammen: Wo eine Zeile steht, wird
     * gesprochen, und wo nach einer Pause ein Satz anfängt, beginnt eine Zeile. Das zweite trennt am schärfsten: Dialoge
     * überlappen bei vielen Verschiebungen zufällig, ihre Anfänge nicht. Nur Zeilen in Reichweite der Suche zählen; damit
     * ist die Rechnung kürzer als die alte über die ganze Datei, obwohl sie feiner aufgelöst ist.
     */
    private fun evaluateVoice(voice: FloatArray, cues: List<Pair<Long, Long>>, nearMs: Long, minSeconds: Int): Evaluation? {
        var first = 0L
        var last = 0L
        var seconds = 0
        val found = ArrayList<Found>()
        scan(voice, cues, minSeconds) { scan ->
            first = scan.from * BIN_MS
            last = scan.to * BIN_MS
            seconds = scan.seconds
            val half = scan.half
            val near = (nearMs / BIN_MS / VOICE_BLOCK).toInt().coerceAtMost(half)
            val top = (half - near..half + near).maxBy(scan::score)
            val runner = (half - near..half + near).filter { abs(it - top) * VOICE_BLOCK > 20 }.maxOfOrNull(scan::score) ?: scan.mean
            // Fein: dieselbe Bewertung in 100-ms-Schritten rund um den Treffer.
            val coarse = (top - half) * VOICE_BLOCK
            found += Found(scan.ratio, (coarse - 6..coarse + 6).maxBy(scan::fine) * BIN_MS, scan.z(scan.score(top)), scan.z(runner))
        }
        return decide(found, first, last, seconds)
    }

    /**
     * Wie weit jede Lage über dem Rauschen liegt, je Bildrate: Stelle k steht für den Versatz (k − Mitte) × [STEP_MS]. Für die
     * gemeinsame Auswertung mit anderen Hinweisen ([SparseAlign]). null: noch zu wenig Gespräch.
     */
    fun voiceScores(signal: SpeechSignal, cues: List<Pair<Long, Long>>, minSeconds: Int): Map<Double, FloatArray>? {
        if (!signal.voice) return null
        val out = HashMap<Double, FloatArray>()
        scan(signal.values, cues, minSeconds) { scan -> out[scan.ratio] = FloatArray(2 * scan.half + 1) { scan.z(scan.score(it)).toFloat() } }
        return out.takeIf { it.isNotEmpty() }
    }

    /** Bewertung aller Verschiebungen für eine Bildrate. */
    private abstract class Scan(val ratio: Double, val half: Int, val from: Int, val to: Int, val seconds: Int) {
        var mean = 0.0
        var sd = 0.0
        /** Bewertung der Verschiebung (k − [half]) × 200 ms. */
        abstract fun score(k: Int): Double
        /** Bewertung der Verschiebung [d] × 100 ms, einzeln gerechnet. */
        abstract fun fine(d: Int): Double
        fun z(score: Double) = (score - mean) / sd
    }

    private fun scan(voice: FloatArray, cues: List<Pair<Long, Long>>, minSeconds: Int, use: (Scan) -> Unit) {
        val heard = heardIndices(voice)
        if (heard.size < minSeconds * 10 || cues.size < 20) return
        val from = heard.first()
        val to = heard.last()
        var sum = 0.0
        for (i in heard) sum += voice[i]
        val mean = (sum / heard.size).toFloat()
        val begins = speechStarts(voice, VOICE_THRESHOLD, silentBins = 3, speechBins = 1)
        // Zu wenig Gespräch in diesem Stück: Jede Lage wäre Zufall.
        if (begins.size < MIN_VOICE_STARTS) return
        // Beide Folgen mittelwertfrei: a = Sprache, b = Satzanfänge (gewichtet).
        val a = FloatArray(to - from + 1)
        val b = FloatArray(to - from + 1)
        val beginMean = begins.size.toFloat() / heard.size
        for (i in heard) {
            a[i - from] = voice[i] - mean
            b[i - from] = -beginMean * START_WEIGHT
        }
        for (i in begins) b[i - from] += START_WEIGHT

        val maxShift = (MAX_SHIFT_MS / BIN_MS).toInt()
        // Zeilen als Folge ab (Beginn des Tons − größte Verschiebung): Verschiebung d liegt dann bei Stelle maxShift − d.
        val length = a.size + 2 * maxShift + 1
        val blocks = length / VOICE_BLOCK + 1
        var n = 1
        while (n < blocks + a.size / VOICE_BLOCK + 1) n = n shl 1
        val sound = Spectrum(DoubleArray(n), DoubleArray(n))
        for (i in a.indices) {
            sound.re[i / VOICE_BLOCK] += a[i].toDouble()
            sound.im[i / VOICE_BLOCK] += b[i].toDouble()
        }
        fft(sound.re, sound.im, inverse = false)

        val shifts = 2 * maxShift / VOICE_BLOCK + 1
        for (ratio in RATIOS) {
            val lines = FloatArray(length)
            val starts = FloatArray(length)
            for ((s, e) in cues) {
                val i = ((s * ratio) / BIN_MS).toInt() - from + maxShift
                val end = max(i + 3, ((e * ratio) / BIN_MS).toInt() - from + maxShift)
                if (end < 0 || i >= length) continue
                for (k in max(0, i) until min(length, end)) lines[k] = 1f
                for (k in START_SHAPE.indices) {
                    val at = i + k - START_SHAPE_FROM
                    if (at in 0 until length) starts[at] = max(starts[at], START_SHAPE[k])
                }
            }
            // Beide Zeilenfolgen in einer FFT (als Real- und Imaginärteil), danach getrennt zusammenzählen.
            val re = DoubleArray(n); val im = DoubleArray(n)
            for (i in 0 until length) {
                re[i / VOICE_BLOCK] += lines[i].toDouble()
                im[i / VOICE_BLOCK] += starts[i].toDouble()
            }
            fft(re, im, inverse = false)
            val outRe = DoubleArray(n); val outIm = DoubleArray(n)
            for (k in 0 until n) {
                val m = (n - k) and (n - 1)
                // Spektren der vier reellen Folgen: A, B (Ton), S, T (Zeilen).
                val aRe = sound.re[k] + sound.re[m]; val aIm = sound.im[k] - sound.im[m]
                val bRe = sound.im[k] + sound.im[m]; val bIm = sound.re[m] - sound.re[k]
                val sRe = re[k] + re[m]; val sIm = im[k] - im[m]
                val tRe = im[k] + im[m]; val tIm = re[m] - re[k]
                // conj(A)·S + conj(B)·T, geteilt durch 4 (die Hälften von oben)
                outRe[k] = (aRe * sRe + aIm * sIm + bRe * tRe + bIm * tIm) / 4
                outIm[k] = (aRe * sIm - aIm * sRe + bRe * tIm - bIm * tRe) / 4
            }
            fft(outRe, outIm, inverse = true)
            val scan = object : Scan(ratio, shifts / 2, from, to, heard.size / 10) {
                // Verschiebung (in Blöcken) d = k − half liegt bei Stelle (maxShift − d·Block) / Block.
                override fun score(k: Int) = outRe[maxShift / VOICE_BLOCK - (k - half)]
                override fun fine(d: Int): Double {
                    var s = 0.0
                    for (i in a.indices) {
                        val j = i + maxShift - d
                        if (j in 0 until length) s += a[i] * lines[j] + b[i] * starts[j]
                    }
                    return s
                }
            }
            for (k in 0 until shifts) scan.mean += scan.score(k)
            scan.mean /= shifts
            var squares = 0.0
            for (k in 0 until shifts) squares += (scan.score(k) - scan.mean) * (scan.score(k) - scan.mean)
            scan.sd = sqrt(squares / shifts).takeIf { it > 1e-9 } ?: continue
            use(scan)
        }
    }

    /**
     * Wie gut eine Datei in der Lage [timing] zum Ton passt, in Prozent (für die Anzeige „passt X %“, auch ohne
     * eingebettete Untertitel): Anteil der Zeilen im gehörten Stück, die höchstens 0,7 s neben einem Sprach-Einsatz
     * beginnen – gezählt von den Satzanfängen im Ton aus. Die passende Datei liegt hoch, eine fremde nahe am Zufall. null: zu wenig Ton oder Zeilen.
     */
    fun matchPercent(signal: SpeechSignal, cues: List<Pair<Long, Long>>, timing: SubtitleTiming): Int? {
        val onsets = onsets(signal)
        if (onsets.size < 10) return null
        val first = onsets.first()
        val last = onsets.last()
        val starts = cues.map { timing.toVideo(it.first) }.filter { it in first - MATCH_MS..last + MATCH_MS }.sorted().toLongArray()
        if (starts.size < 10) return null
        // Umgekehrt gezählt: Hat jeder deutliche Satzanfang im Ton eine Zeile? (Zeilen nach kurzen Pausen hat der Ton
        // nicht als Einsatz – von dort gezählt läge auch die richtige Datei nur bei gut der Hälfte.)
        val hits = onsets.count { onset ->
            var lo = 0
            var hi = starts.size - 1
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (starts[mid] < onset) lo = mid + 1 else hi = mid
            }
            val near = listOfNotNull(starts.getOrNull(lo), starts.getOrNull(lo - 1)).minOf { abs(it - onset) }
            near <= MATCH_MS
        }
        return hits * 100 / onsets.size
    }

    /**
     * Sprach-Einsätze (Filmzeit, ms): Stellen, an denen nach mindestens 0,5 s Stille wieder gesprochen wird – wie
     * Satzanfänge, also Untertitel-Anfänge. Als Anker für den Zeilen-Abgleich ([SubtitleAlign]) findet so auch eine
     * Fassung mit fehlenden Szenen oder Werbepausen ihre Lage abschnittsweise (Idee wie alass).
     */
    fun onsets(signal: SpeechSignal): List<Long> {
        val heard = heardIndices(signal.values)
        if (heard.size < 100) return emptyList()
        val threshold = if (signal.voice) VOICE_THRESHOLD else
            FloatArray(heard.size) { signal.values[heard[it]] }.also { it.sort() }[heard.size * 6 / 10]
        // Mindestens 0,3 s Sprache, damit einzelne Geräusche nicht zählen.
        return speechStarts(signal.values, threshold, silentBins = 5, speechBins = 3).map { it * BIN_MS }
    }

    /** Stellen (100-ms-Fächer), an denen nach [silentBins] stillen mindestens [speechBins] Fächer lang gesprochen wird. */
    private fun speechStarts(signal: FloatArray, threshold: Float, silentBins: Int, speechBins: Int): List<Int> {
        val out = ArrayList<Int>()
        var silent = 0
        var i = 0
        while (i < signal.size) {
            val v = signal[i]
            if (v.isNaN()) {
                silent = 0
                i++
                continue
            }
            if (v > threshold) {
                var len = 0
                while (i + len < signal.size && !signal[i + len].isNaN() && signal[i + len] > threshold) len++
                if (silent >= silentBins && len >= speechBins) out += i
                silent = 0
                i += maxOf(1, len)
            } else {
                silent++
                i++
            }
        }
        return out
    }

    /**
     * Unter mehreren Dateien die passende wählen ([evaluations] je Datei, null = zu wenig Ton/Einblendungen). Index der
     * Gewinnerin oder null: Sie muss über [COMPARE_MIN_Z] liegen (höher als jede fremde Datei in den Messungen), in sich
     * eindeutig sein und alle anderen um [COMPARE_MARGIN] übertreffen – sonst bleibt alles, wie es ist.
     */
    fun pickBest(evaluations: List<Evaluation?>): Int? {
        val best = evaluations.indices.filter { evaluations[it] != null }.maxByOrNull { evaluations[it]!!.z } ?: return null
        val winner = evaluations[best]!!
        val others = evaluations.filterIndexed { i, e -> i != best && e != null }.maxOfOrNull { it!!.z } ?: 0.0
        if (winner.z < COMPARE_MIN_Z || winner.z < winner.runnerUpZ * COMPARE_CLEAR || winner.z < others * COMPARE_MARGIN) return null
        return best
    }

    /**
     * Wie oben, mit denselben Bedingungen wie für die geladene Datei allein: Eine fragliche Lage ([suspect]) gilt nur, wenn auch die
     * Satzanfänge passen, und ohne weitere Datei zum Vergleich liegt keine „vorn“. Gerätetest 25.12.: Die Datei eines anderen Films
     * wurde bei −188 s mit anderer Bildrate übernommen (Güte 5,9), bevor die passende überhaupt geladen war.
     */
    fun pickBest(signal: SpeechSignal, files: List<List<Pair<Long, Long>>>, evaluations: List<Evaluation?>): Int? {
        if (files.size < 2 || files.size != evaluations.size) return null
        return pickBest(evaluations)?.takeIf { best ->
            val timing = evaluations[best]!!.timing
            !suspect(timing) || confirmed(matchPercent(signal, files[best], timing))
        }
    }

    /**
     * Keine Datei liegt vor allen anderen ([pickBest]), aber eine passt für sich eindeutig – mit derselben Grenze, mit der
     * eine geladene Datei übernommen wird ([estimate], fragliche Lagen nur mit [confirmed]). Mehrere Dateien desselben Films
     * liegen am Ton gleich gut und nahmen sich in [pickBest] gegenseitig den Vorsprung: Kurzbericht 22.12.: vier Runden „keine
     * passt klar besser“ (Güte 5,4 und 5,2 gegen 3,1), ausgerichtet erst nach 570 s – mit einer der verglichenen Dateien.
     * [files] und [evaluations] gehören zusammen; Index der Datei mit der höchsten Güte und ihre Lage, sonst null.
     */
    fun pickFitting(signal: SpeechSignal, files: List<List<Pair<Long, Long>>>, evaluations: List<Evaluation?>): Pair<Int, SubtitleSync.Fit>? =
        files.indices.mapNotNull { i ->
            // Weit unter jeder Grenze: die zweite, nahe Suche sparen (Rechenzeit auf dem Stick).
            val e = evaluations[i]?.takeIf { it.z >= if (signal.voice) VOICE_NEAR_MIN_Z else PICK_FITTING_MIN_Z } ?: return@mapNotNull null
            val fit = estimate(signal, files[i], e) ?: return@mapNotNull null
            if (suspect(fit.timing) && !confirmed(matchPercent(signal, files[i], fit.timing))) null else i to fit
        }.maxByOrNull { it.second.votes }

    private class Found(val ratio: Double, offset: Long, val z: Double, val secondZ: Double) {
        val timing = SubtitleTiming(ratio, offset)
    }

    /** Gehörte Stellen (nicht NaN), aufsteigend – als IntArray statt Liste eingepackter Zahlen (siehe [SpeechActivity.signal]). */
    private fun heardIndices(signal: FloatArray): IntArray {
        var count = 0
        for (v in signal) if (!v.isNaN()) count++
        val out = IntArray(count)
        count = 0
        for (i in signal.indices) if (!signal[i].isNaN()) out[count++] = i
        return out
    }

    /** Spektrum (FFT) einer Folge, für mehrere Kreuzkorrelationen gleicher Länge. */
    private class Spectrum(val re: DoubleArray, val im: DoubleArray)

    /** Bester Versatz für eine Bildrate: grob in 500-ms-Schritten, dann fein in 100 ms. */
    private fun search(
        x: FloatArray, heard: IntArray, cues: List<Pair<Long, Long>>, ratio: Double, nearMs: Long,
        spectra: MutableMap<Int, Spectrum>,
    ): Triple<Long, Double, Double>? {
        val from = heard.first()
        val to = heard.last()
        // Untertitel als 0/1-Folge auf dem 100-ms-Raster der Datei (mit Bildrate umgerechnet in Filmzeit).
        // Weiter hinten vergleicht die Suche nie: Eine unsinnige Endzeit in der Datei soll nicht zig MB belegen.
        val subEnd = min(((cues.maxOf { it.second } * ratio) / BIN_MS).toInt(), to + (MAX_SHIFT_MS / BIN_MS).toInt() + COARSE) + 1
        val sub = FloatArray(subEnd)
        for ((a, b) in cues) {
            val s = max(0, ((a * ratio) / BIN_MS).toInt())
            val e = min(subEnd, ((b * ratio) / BIN_MS).toInt())
            for (i in s until e) sub[i] = 1f
        }
        // Für die Feinsuche: Untertitel stehen nach dem Satz meist noch ein Stück; ihr Ende verschiebt sonst den Treffer.
        val fineSub = FloatArray(subEnd)
        for ((a, b) in cues) {
            val s = max(0, ((a * ratio) / BIN_MS).toInt())
            val e = min(subEnd, max(s + 3, (((b - LINGER_MS) * ratio) / BIN_MS).toInt()))
            for (i in s until e) fineSub[i] = 1f
        }
        val maxShift = (MAX_SHIFT_MS / BIN_MS).toInt()
        // Grob: Summe über 500-ms-Blöcke
        val coarseX = block(x, from, to, COARSE)
        val coarseSub = block(sub, 0, sub.size - 1, COARSE)
        val shifts = (-maxShift / COARSE)..(maxShift / COARSE)
        val base = from / COARSE
        // Alle Verschiebungen auf einmal per FFT (Kreuzkorrelation, wie ffsubsync): gleiche Werte wie Verschiebung für
        // Verschiebung, aber in Millisekunden statt Sekunden – bei mehreren Bildraten und Dateien zählt das.
        val correlation = crossCorrelation(coarseX, coarseSub, spectra)
        val scores = DoubleArray(shifts.count()) { k -> correlation(base - (shifts.first + k)) }
        val m = scores.average()
        val sd = sqrt(scores.sumOf { (it - m) * (it - m) } / scores.size).takeIf { it > 1e-9 } ?: return null
        // Gesucht wird nur in der Nähe ([nearMs]); das Rauschen (m, sd) zählt über alle Verschiebungen.
        val near = scores.indices.filter { abs((shifts.first + it).toLong()) * COARSE * BIN_MS <= nearMs }
        val top = near.maxByOrNull { scores[it] } ?: return null
        // Zweitbester Gipfel mindestens 3 s entfernt
        val runner = near.filter { abs(it - top) > 6 }.maxOfOrNull { scores[it] } ?: m
        // Fein: ±1 s um den groben Treffer in 100-ms-Schritten
        val coarseShift = shifts.first + top
        var bestShift = coarseShift * COARSE
        var bestScore = Double.NEGATIVE_INFINITY
        for (shift in coarseShift * COARSE - 10..coarseShift * COARSE + 10) {
            var s = 0.0
            for (i in heard) {
                val j = i - shift
                if (j < 0 || j >= sub.size) continue
                s += x[i] * fineSub[j]
            }
            if (s > bestScore) { bestScore = s; bestShift = shift }
        }
        return Triple(bestShift * BIN_MS, (scores[top] - m) / sd, (runner - m) / sd)
    }

    /**
     * Kreuzkorrelation c(d) = Σ a[i]·b[i+d] (Werte außerhalb zählen als 0) für alle d per FFT; Abfrage über die
     * zurückgegebene Funktion. Das Spektrum von [a] kommt aus [spectra], wenn es für diese Länge schon berechnet ist (bei
     * allen Bildraten dasselbe Sprachsignal); das Produkt landet in den Feldern von [b], [a] bleibt unverändert.
     */
    private fun crossCorrelation(a: FloatArray, b: FloatArray, spectra: MutableMap<Int, Spectrum>): (Int) -> Double {
        var n = 1
        while (n < a.size + b.size) n = n shl 1
        val spectrum = spectra.getOrPut(n) {
            val re = DoubleArray(n); val im = DoubleArray(n)
            for (i in a.indices) re[i] = a[i].toDouble()
            fft(re, im, inverse = false)
            Spectrum(re, im)
        }
        val ar = spectrum.re; val ai = spectrum.im
        val br = DoubleArray(n); val bi = DoubleArray(n)
        for (i in b.indices) br[i] = b[i].toDouble()
        fft(br, bi, inverse = false)
        // conj(A)·B
        for (k in 0 until n) {
            val re = ar[k] * br[k] + ai[k] * bi[k]
            val im = ar[k] * bi[k] - ai[k] * br[k]
            br[k] = re; bi[k] = im
        }
        fft(br, bi, inverse = true)
        val minD = -(a.size - 1)
        val maxD = b.size - 1
        return { d -> if (d < minD || d > maxD) 0.0 else br[if (d >= 0) d else n + d] }
    }

    /** Radix-2-FFT an Ort und Stelle (Länge Zweierpotenz); invers mit Teilung durch n. */
    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val angle = 2 * Math.PI / len * if (inverse) 1 else -1
            val wr = kotlin.math.cos(angle); val wi = kotlin.math.sin(angle)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val xr = re[i + k + len / 2]; val xi = im[i + k + len / 2]
                    val vr = xr * cr - xi * ci; val vi = xr * ci + xi * cr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) for (k in 0 until n) { re[k] /= n; im[k] /= n }
    }

    private fun block(values: FloatArray, from: Int, to: Int, size: Int): FloatArray {
        val start = from / size
        val out = FloatArray(to / size - start + 1)
        for (i in from..to) out[i / size - start] += values[i]
        return out
    }

    /** Zeile beginnt höchstens so weit neben einem Sprach-Einsatz: zählt als passend. */
    private const val MATCH_MS = 700L
    private const val MIN_Z = 6.0
    /** Erst hiermit ist ein Treffer sicher, ein fraglicher mit dem zweiten Wert ([marginal]). */
    private const val SURE_Z = 7.0
    private const val SUSPECT_SURE_Z = 8.5
    /** Nahe Lage: bis ±30 s um die Dateizeit … */
    private const val NEAR_MS = 30_000L
    /** … und dort so deutlich über dem Rauschen. */
    private const val NEAR_MIN_Z = 5.5
    /** Gemessen (SpeechSyncTest): Dateien anderer Filme erreichen bis 5,8, die richtige nach 90 s Gespräch meist über 5,7. */
    const val COMPARE_MIN_Z = 5.8
    private const val COMPARE_MARGIN = 1.3
    /** Die beste Lage überhaupt liegt nie unter der besten nahen: darunter kann auch die nahe [NEAR_MIN_Z] nicht erreichen. */
    private const val PICK_FITTING_MIN_Z = NEAR_MIN_Z
    private const val COMPARE_CLEAR = 1.15
    // Mit erkannter Sprache (SpeechNet). Gemessen an zwei echten Filmen in 134 Abschnitten gegen je 9 fremde Dateien:
    /** Darüber gilt ein 100-ms-Fach als gesprochen. */
    private const val VOICE_THRESHOLD = 0.5f
    /** Auflösung der Suche: 200 ms. */
    private const val VOICE_BLOCK = 2
    const val STEP_MS = VOICE_BLOCK * BIN_MS
    /** Gewicht eines Satzanfangs gegenüber 100 ms Sprache (0–8 probiert; ab 6 rutschten fremde Dateien durch). */
    private const val START_WEIGHT = 4f
    /** Zeilen beginnen selten auf die Zehntelsekunde mit dem Satz: volle Punkte bis 0,2 s daneben, bis 0,4 s weniger. */
    private val START_SHAPE = floatArrayOf(0.4f, 0.7f, 1f, 1f, 1f, 1f, 0.7f, 0.4f)
    private const val START_SHAPE_FROM = 3
    private const val MIN_VOICE_STARTS = 5
    private const val LOCAL_MS = 4 * 60_000L
    private const val LOCAL_MIN_SECONDS = 120
    private const val LOCAL_DOUBT_Z = 3.5
    private const val LOCAL_DOUBT_PERCENT = 20
    private const val VOICE_NEAR_MIN_Z = 5.0
    private const val VOICE_NEAR_CLEAR = 1.25
    private const val LINGER_MS = 500L
    private const val CLEAR = 1.3
    private const val SAME_MS = 1_500L
    private const val TIE_Z = 1.0
}

/**
 * Wie oft die Ausrichtung am Ton rechnet (gespielte Zeit zwischen zwei Runden). Jede Runde wertet das ganze Fenster aus
 * (15 Minuten Ton); auf dem Fire TV Stick dauert das gut eine Sekunde. Kurzbericht 05.12.: Bei Serien wurde alle 20 s
 * nachgeprüft, eine ganze Folge lang immer mit demselben Ergebnis (Faktor 0,959, Versatz 10,8 s) – und gerade dort
 * verwarf der Player 3493 Bilder. Steht die Lage, wird jetzt seltener nachgeprüft; jede Abweichung, ein Sprung im Film
 * oder eine abschnittsweise Ausrichtung (gekürzte Fassung) bringt den 20-s-Takt zurück.
 */
object SpeechRecheck {
    /** Urteil der [HashCheck] über eine Datei, die laut Datei-Hash genau passt. */
    enum class Verdict { OPEN, CONFIRMED, WRONG }

    /**
     * Gegenprobe am Ton für Untertitel, die laut Datei-Hash genau zum Film gehören (oder an einer solchen Datei ausgerichtet
     * sind). Meist stimmt der Hash; bei OpenSubtitles hängt er aber vereinzelt an der falschen Fassung, und dann blieb die
     * Datei daneben. Bestätigt der Ton die Lage einmal, ist Schluss. Verworfen wird sie nur, wenn erkannte Sprache zweimal
     * nacheinander sicher dieselbe andere Lage zeigt – kein Ergebnis zu haben, ist kein Grund.
     */
    class HashCheck {
        private var doubt: Long? = null

        /** [offMs]: so weit liegt die am Ton gefundene Lage an der aktuellen Stelle neben der jetzigen. */
        fun judge(local: SpeechSync.Local, offMs: Long): Verdict {
            val fit = local.fit
            if (!local.signal.voice || fit == null || SpeechSync.marginal(fit)) return Verdict.OPEN
            if (abs(offMs) < HASH_OFF_MS) return Verdict.CONFIRMED
            val before = doubt
            doubt = offMs
            return if (before != null && abs(before - offMs) <= HASH_SAME_MS) Verdict.WRONG else Verdict.OPEN
        }
    }

    /**
     * Hält eine am Ton gefundene Lage auch mit mehr Ton? Die Datei eines anderen Films kann mit einer Dreiviertelminute Ton zufällig
     * passen. Früher galt sie danach für den ganzen Film als ausgerichtet, und keine andere Datei wurde mehr versucht.
     */
    class Doubt {
        private var rounds = 0

        /** Eine Runde: [confirmed] = der Ton zeigt gerade eine eindeutige Lage, [percent] = so gut passt die jetzige. true = verwerfen. */
        fun judge(timing: SubtitleTiming, confirmed: Boolean, percent: Int?, seconds: Int): Boolean {
            val suspect = SpeechSync.suspect(timing)
            if (confirmed || percent != null && percent >= if (suspect) SpeechSync.MIN_MATCH_PERCENT else NEAR_DOUBT_PERCENT) {
                rounds = 0
                return false
            }
            if (percent == null || seconds < if (suspect) SUSPECT_DOUBT_SECONDS else NEAR_DOUBT_SECONDS) return false
            return ++rounds >= if (suspect) SUSPECT_DOUBT_ROUNDS else NEAR_DOUBT_ROUNDS
        }
    }

    private const val SUSPECT_DOUBT_SECONDS = 90
    private const val SUSPECT_DOUBT_ROUNDS = 2
    /** Nahe Lagen sind viel seltener falsch: Dort braucht es mehr Ton, mehr Runden und eine klar schlechtere Übereinstimmung. */
    private const val NEAR_DOUBT_SECONDS = 240
    private const val NEAR_DOUBT_ROUNDS = 4
    private const val NEAR_DOUBT_PERCENT = 35

    private const val HASH_OFF_MS = 1_500L
    private const val HASH_SAME_MS = 600L
    /** So oft und (ohne Ergebnis) so lange läuft die [HashCheck], in gespielten ms. */
    const val HASH_GAP_MS = 20_000L
    const val HASH_GIVE_UP_MS = 12 * 60_000L

    /** Ausgerichtet: so oft nachprüfen, solange die Lage nicht mehrmals in Folge bestätigt ist. */
    const val CHECK_MS = 20_000L
    /** Vor dem ersten Treffer so lange so oft wie möglich (jede neue Sekunde Ton) … */
    const val EAGER_MS = 120_000L
    /** … danach höchstens so oft (ohne Treffer wurde sonst eine ganze Folge lang alle 2 s gerechnet). */
    const val SEARCH_GAP_MS = 10_000L
    /** Darunter bestätigt eine Runde die Lage (wie beim Übernehmen: unter 250 ms wird nichts verstellt). */
    const val SAME_MS = 250L
    /** Nach so vielen Bestätigungen in Folge doppelt, nach doppelt so vielen dreimal so lang warten. */
    private const val STABLE_STEP = 3

    /** Mindestabstand (gespielte ms) bis zur nächsten Runde. [stable]: Runden in Folge, die die Lage bestätigten. */
    fun gapMs(synced: Boolean, stable: Int, playedMs: Long): Long = when {
        !synced -> if (playedMs < EAGER_MS) 0L else SEARCH_GAP_MS
        stable < STABLE_STEP -> CHECK_MS
        stable < 2 * STABLE_STEP -> 2 * CHECK_MS
        else -> 3 * CHECK_MS
    }
}
