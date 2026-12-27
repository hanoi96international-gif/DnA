package de.ayutv.desktop.translate

import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread

/** Antwortet auf diesem Rechner wie DeepL und „übersetzt“ jede Zeile zu „DE:<Zeile>“. */
internal class FakeDeepL : AutoCloseable {
    private val socket = ServerSocket(0)
    val url get() = "http://127.0.0.1:${socket.localPort}"
    val requests: MutableList<String> = Collections.synchronizedList(ArrayList())

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                runCatching { client.use(::answer) }
            }
        }
    }

    private fun answer(client: java.net.Socket) {
        val input = client.getInputStream().bufferedReader()
        val head = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val length = head.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
        val body = CharArray(length).also { var read = 0; while (read < length) read += input.read(it, read, length - read) }.concatToString()
        requests += head.first() + "\n" + body
        val texts = Regex("\"text\":\\[(.*?)]").find(body)?.groupValues?.get(1)?.split("\",\"")?.map { it.trim('"') }.orEmpty()
        val json = if ("/usage" in head.first()) """{"character_count":1234,"character_limit":500000}"""
        else """{"translations":[${texts.joinToString(",") { "{\"text\":\"DE:$it\"}" }}]}"""
        client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.toByteArray().size}\r\nConnection: close\r\n\r\n$json".toByteArray())
    }

    override fun close() = socket.close()
}
