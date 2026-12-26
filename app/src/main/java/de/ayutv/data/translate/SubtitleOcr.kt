package de.ayutv.data.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.Process
import de.ayutv.Log
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.util.concurrent.Executors

/**
 * Texterkennung für Bild-Untertitel (Blu-ray/PGS, DVB, DVD) auf dem Gerät: PaddleOCR PP-OCRv5
 * für lateinische Schrift (Deutsch, Englisch, Französisch, … inkl. Umlaute), als ONNX-Modell
 * (Apache 2.0, einmalig ca. 8 MB). Die Zeilen findet und liest [OcrReader], gerechnet wird mit ONNX Runtime
 * oder dem DnA-Rechenkern ([Engine]).
 */
class SubtitleOcr(baseDir: File, private val http: OkHttpClient) {
    @Volatile
    var onProgress: (String) -> Unit = {}

    /** Meldet jeden Schritt in nativem Code vorher (und null danach): Bei einem Absturz ist klar, wo. */
    @Volatile
    var trace: (String?) -> Unit = {}

    private val baseDir = baseDir
    private val dir = File(baseDir, "ocr")
    private val env by lazy { OrtEnvironment.getEnvironment().also { runCatching { it.setTelemetry(false) } } }
    private var session: Recognizer? = null
    private var reader: OcrReader? = null
    private val lock = Mutex()
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(null, {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "dna-ocr", 16L * 1024 * 1024)
    }.asCoroutineDispatcher()

    val installed: Boolean get() = OcrFiles.installed(dir)

    /** Text einer Einblendung, Zeilen durch "\n" getrennt ("" wenn nichts erkennbar). */
    suspend fun recognize(image: GrayImage): String = withContext(dispatcher) {
        model().read(image)
    }

    suspend fun release() = withContext(dispatcher) {
        lock.withLock {
            session?.close()
            session = null
            reader = null
        }
    }

    private inner class OrtRecognizer(private val model: OrtSession) : Recognizer {
        override fun scores(input: FloatArray, width: Int): Array<FloatArray> =
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, OcrReader.HEIGHT.toLong(), width.toLong())).use { tensor ->
                trace("Texterkennung rechnet (Zeile ${width}×${OcrReader.HEIGHT})")
                model.run(mapOf(model.inputNames.first() to tensor)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    (result[0].value as Array<Array<FloatArray>>)[0].also { trace(null) }
                }
            }

        override fun close() = model.close()
    }

    private suspend fun model(): OcrReader = lock.withLock {
        reader?.let { return@withLock it }
        if (!installed) download()
        kind = Engine.select(baseDir)
        try {
            val recognizer = if (kind == Engine.Kind.KERN) {
                KernRecognizer(File(dir, OcrFiles.MODEL), KERN_THREADS)
            } else {
                val options = OrtSession.SessionOptions().apply {
                    // Ein Thread (der eigene, mit Hintergrund-Vorrang): kein Thread-Pool, der dem Video Rechenzeit nimmt.
                    setIntraOpNumThreads(1)
                    setMemoryPatternOptimization(false)
                    setCPUArenaAllocator(false)
                    addConfigEntry("session.intra_op.allow_spinning", "0")
                    addConfigEntry("session.inter_op.allow_spinning", "0")
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.EXTENDED_OPT)
                }
                trace("Texterkennung startet")
                OrtRecognizer(env.createSession(File(dir, OcrFiles.MODEL).path, options)).also { trace(null) }
            }
            session = recognizer
            OcrReader(recognizer, OcrFiles.alphabet(dir)).also { reader = it }
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw IOException("Texterkennung defekt, wird neu geladen: ${e.message}", e)
        }
    }

    private fun download() {
        onProgress("Lade Texterkennung für Bild-Untertitel (einmalig ca. 8 MB) …")
        OcrFiles.download(http, dir)
        Log.i(TAG, "Texterkennung geladen")
    }

    /** Womit zuletzt gerechnet wurde. */
    @Volatile
    var kind: Engine.Kind? = null
        private set

    companion object {
        /** Threads des Rechenkerns für die Texterkennung (Hintergrund-Vorrang, Bild und Ton gehen vor). */
        private const val KERN_THREADS = 2

        private const val TAG = "DnAOcr"
    }
}
