package de.ayutv.data.security

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Aufnahmen und Downloads, verschlüsselt und trotzdem an jeder Stelle lesbar (Spulen): AES-256-GCM in Stücken von 64 KB, je Datei
 * mit eigenem Schlüssel. Kopf: Kennung, 16 Byte Zufall. Je Stück: 12 Byte Zufall (IV), Geheimtext, 16 Byte Prüfwert; die Nummer
 * des Stücks geht in den Prüfwert ein. Nur diese App auf diesem Gerät kann sie abspielen.
 */
object SealedMedia {
    private val MAGIC = byteArrayOf(0, 'D'.code.toByte(), 'n'.code.toByte(), 'A'.code.toByte(), 'm'.code.toByte(), 1, 0, 0)
    private const val SALT = 16
    private const val IV = 12
    private const val TAG = 16
    internal const val PART = 64 * 1024
    private const val HEAD = 24L
    private const val STEP = (IV + PART + TAG).toLong()
    private val random = SecureRandom()

    fun isSealed(file: File): Boolean = runCatching {
        file.length() >= HEAD && file.inputStream().use { input ->
            val head = ByteArray(MAGIC.size)
            java.io.DataInputStream(input).readFully(head)
            head.contentEquals(MAGIC)
        }
    }.getOrDefault(false)

    /** Mit einem Schlüssel verschlüsselt, den es nicht mehr gibt: Nicht einmal das erste volle Stück lässt sich öffnen. */
    fun isLost(file: File): Boolean = isSealed(file) && file.length() >= HEAD + STEP &&
        runCatching { RandomAccessFile(file, "r").use { Parts(salt(it)).read(it, 0) } == null }.getOrDefault(false)

    /** Länge des Inhalts (nicht der Datei). */
    fun length(file: File): Long = if (isSealed(file)) plainLength(file.length()) else file.length()

    private fun plainLength(size: Long): Long {
        val body = (size - HEAD).coerceAtLeast(0)
        return body / STEP * PART + (body % STEP - IV - TAG).coerceAtLeast(0)
    }

    /** Schreibt eine neue Datei ([keep] = 0) oder setzt sie nach [keep] Byte Inhalt fort. */
    fun writer(file: File, keep: Long = Long.MAX_VALUE): Output {
        // Eine Aufnahme, die eine ältere Version begonnen hat, geht unverschlüsselt zu Ende und wird danach verschlüsselt.
        if (keep > 0 && file.length() > 0 && !isSealed(file)) return PlainOutput(file, keep)
        return SealedOutput(file, keep)
    }

    fun reader(file: File): Reader = Reader(file)

    /** Eine lesbare Datei verschlüsseln. [go] = false bricht ab (die lesbare bleibt dann bis zum nächsten Mal). true = erledigt. */
    fun protect(file: File, go: () -> Boolean): Boolean {
        if (!file.isFile || file.length() == 0L || isSealed(file)) return true
        val fresh = File(file.path + ".neu")
        try {
            fresh.delete()
            val at = file.lastModified()
            val size = file.length()
            writer(fresh, 0).use { out ->
                file.inputStream().use { input ->
                    val buffer = ByteArray(PART)
                    while (true) {
                        if (!go()) return false
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                }
                out.sync()
            }
            // In der Zwischenzeit gelöscht oder weitergeschrieben: nichts zurückholen und nichts verlieren.
            if (!file.isFile || file.length() != size || length(fresh) != size) return false
            fresh.setLastModified(at)
            return fresh.renameTo(file)
        } finally {
            fresh.delete()
        }
    }

    abstract class Output : OutputStream() {
        /** So viel Inhalt steht in der Datei (samt dem, was noch gepuffert ist). */
        abstract val length: Long

        /** Bis auf den Speicher schreiben. */
        abstract fun sync()

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    }

    private class PlainOutput(file: File, keep: Long) : Output() {
        private val raf = RandomAccessFile(file, "rw").apply {
            if (keep < length()) setLength(keep)
            seek(length())
        }
        override val length: Long get() = raf.length()
        override fun write(b: ByteArray, off: Int, len: Int) = raf.write(b, off, len)
        override fun sync() = raf.fd.sync()
        override fun close() = raf.close()
    }

    private class SealedOutput(file: File, keep: Long) : Output() {
        private val raf = RandomAccessFile(file.apply { parentFile?.mkdirs() }, "rw")
        private val part = ByteArray(PART)
        private var used = 0
        private var index = 0L
        private var clean = true
        private val parts: Parts

        override val length: Long get() = index * PART + used

        init {
            try {
                if (keep <= 0 || raf.length() < HEAD) {
                    raf.setLength(0)
                    val salt = ByteArray(SALT).also(random::nextBytes)
                    raf.write(MAGIC + salt)
                    parts = Parts(salt)
                } else {
                    parts = Parts(salt(raf))
                    val size = minOf(plainLength(raf.length()), keep)
                    index = size / PART
                    val rest = (size % PART).toInt()
                    // Das angefangene letzte Stück geht weiter. Ist es zerrissen (Strom weg), fällt es weg.
                    if (rest > 0) parts.read(raf, index)?.let {
                        used = minOf(rest, it.size)
                        it.copyInto(part, 0, 0, used)
                    }
                    raf.setLength(HEAD + index * STEP)
                    clean = used == 0
                    flush()
                }
            } catch (e: Throwable) {
                runCatching { raf.close() }
                throw e
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            val end = off + len
            while (at < end) {
                val n = minOf(PART - used, end - at)
                System.arraycopy(b, at, part, used, n)
                used += n
                at += n
                clean = false
                if (used == PART) {
                    parts.write(raf, index, part, used)
                    index++
                    used = 0
                    clean = true
                }
            }
        }

        /** Auch das angefangene Stück in die Datei schreiben (es wird später ersetzt). */
        override fun flush() {
            if (clean) return
            parts.write(raf, index, part, used)
            clean = true
        }

        override fun sync() {
            flush()
            raf.fd.sync()
        }

        override fun close() {
            try {
                flush()
            } finally {
                raf.close()
            }
        }
    }

    /** Lesen an beliebiger Stelle, auch während die Aufnahme noch läuft. */
    class Reader internal constructor(file: File) : Closeable {
        private val raf = RandomAccessFile(file, "r")
        private val parts = try { Parts(salt(raf)) } catch (e: Throwable) { raf.close(); throw e }
        private var index = -1L
        private var part = ByteArray(0)

        val length: Long get() = plainLength(raf.length())

        /** Bis zu [len] Byte ab [position]; -1 am Ende. */
        fun read(position: Long, target: ByteArray, offset: Int, len: Int): Int {
            if (len <= 0) return 0
            val wanted = position / PART
            val at = (position % PART).toInt()
            if (wanted != index || at >= part.size) {
                val end = length
                if (position >= end) return -1
                // Beschädigt mitten in der Datei: ein Aussetzer statt eines Abbruchs. Am Ende wird das Stück gerade geschrieben.
                part = parts.read(raf, wanted) ?: if ((wanted + 1) * PART <= end) ByteArray(PART) else return -1
                index = wanted
            }
            val n = minOf(len, part.size - at)
            if (n <= 0) return -1
            System.arraycopy(part, at, target, offset, n)
            return n
        }

        override fun close() = raf.close()
    }

    private fun salt(raf: RandomAccessFile): ByteArray {
        val head = ByteArray(HEAD.toInt())
        raf.seek(0)
        raf.readFully(head)
        if (!head.copyOf(MAGIC.size).contentEquals(MAGIC)) throw IOException("Keine verschlüsselte Aufnahme")
        return head.copyOfRange(MAGIC.size, head.size)
    }

    /** Einzelne Stücke einer Datei. Nicht für mehrere Threads zugleich. */
    private class Parts(salt: ByteArray) {
        private val key = SecretKeySpec(Hkdf.derive(SealedStore.files.seal.keyFor("media v1"), "file", salt), "AES")
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val raw = ByteArray(STEP.toInt())

        private fun number(index: Long) = ByteArray(8) { (index ushr (56 - 8 * it)).toByte() }

        fun write(raf: RandomAccessFile, index: Long, plain: ByteArray, size: Int) {
            val iv = ByteArray(IV).also(random::nextBytes)
            iv.copyInto(raw)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(8 * TAG, iv))
            cipher.updateAAD(number(index))
            val n = cipher.doFinal(plain, 0, size, raw, IV)
            raf.seek(HEAD + index * STEP)
            raf.write(raw, 0, IV + n)
        }

        fun read(raf: RandomAccessFile, index: Long): ByteArray? {
            val at = HEAD + index * STEP
            val size = minOf(STEP, raf.length() - at).toInt()
            if (size <= IV + TAG) return null
            raf.seek(at)
            raf.readFully(raw, 0, size)
            return try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(8 * TAG, raw, 0, IV))
                cipher.updateAAD(number(index))
                cipher.doFinal(raw, IV, size - IV)
            } catch (e: GeneralSecurityException) {
                null
            }
        }
    }
}
