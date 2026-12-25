package de.ayutv.data.security

import okio.Buffer
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.ForwardingSink
import okio.ForwardingSource
import okio.Path
import okio.Sink
import okio.Source
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zwischenspeicher für Logos und Poster, verschlüsselt (AES-256-CTR, je Datei eigener Zufall): Die Bilder zeigen, was jemand
 * schaut, und daneben stehen die Antworten des Anbieters. Das Verzeichnis selbst („journal“) enthält nur Prüfsummen.
 */
class SealedImages(private val key: () -> ByteArray, base: FileSystem = FileSystem.SYSTEM) : ForwardingFileSystem(base) {
    private val aes by lazy { SecretKeySpec(key(), "AES") }

    private fun plain(file: Path) = file.name.startsWith("journal")

    private fun cipher(iv: ByteArray): Cipher =
        Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.ENCRYPT_MODE, aes, IvParameterSpec(iv)) }

    override fun sink(file: Path, mustCreate: Boolean): Sink {
        val target = super.sink(file, mustCreate)
        if (plain(file)) return target
        val iv = ByteArray(IV).also { SecureRandom().nextBytes(it) }
        val cipher = cipher(iv)
        try {
            target.write(Buffer().write(iv), IV.toLong())
        } catch (e: Throwable) {
            runCatching { target.close() }
            throw e
        }
        return object : ForwardingSink(target) {
            override fun write(source: Buffer, byteCount: Long) {
                var left = byteCount
                while (left > 0) {
                    val bytes = source.readByteArray(minOf(left, 8192L))
                    delegate.write(Buffer().write(cipher.update(bytes) ?: ByteArray(0)), bytes.size.toLong())
                    left -= bytes.size
                }
            }
        }
    }

    override fun source(file: Path): Source {
        val from = super.source(file)
        if (plain(file)) return from
        val iv = try {
            val head = Buffer()
            while (head.size < IV) if (from.read(head, IV - head.size) < 0) throw IOException("Bild beschädigt")
            head.readByteArray()
        } catch (e: Throwable) {
            runCatching { from.close() }
            throw e
        }
        val cipher = cipher(iv)
        return object : ForwardingSource(from) {
            private val raw = Buffer()
            override fun read(sink: Buffer, byteCount: Long): Long {
                val n = delegate.read(raw, byteCount)
                if (n > 0) sink.write(cipher.update(raw.readByteArray(n)) ?: ByteArray(0))
                return n
            }
        }
    }

    private companion object {
        const val IV = 16
    }
}
