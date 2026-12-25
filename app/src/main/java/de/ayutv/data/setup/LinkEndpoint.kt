package de.ayutv.data.setup

/**
 * Was ein Gerät im Heimnetz einem anderen antwortet: die (leere) Seite für Browser und die drei Anfragen von [LocalLink]. Alles
 * andere gibt es nicht. [handle] beantwortet, was verschlüsselt ankommt.
 */
class LinkEndpoint(
    private val link: LocalLink.Server,
    private val page: String,
    private val script: String,
    private val handle: suspend (LocalLink.Server.Request) -> LocalLink.Answer,
) {
    class Reply(val code: Int, val type: String, val bytes: ByteArray, val headers: Map<String, String> = emptyMap())

    /** [wrong]: Pause nach einer falschen PIN (bremst Durchprobieren). */
    suspend fun answer(method: String, path: String, body: ByteArray, wrong: suspend () -> Unit): Reply {
        val route = path.substringBefore('?').trimEnd('/').ifEmpty { "/" }
        if (method == "GET" && route == "/") return Reply(200, "text/html; charset=utf-8", page.toByteArray(), LinkPage.headers(script))
        // Adressen älterer Versionen: „/s“ und „/<PIN>“ (darin stand die PIN lesbar).
        if (route == "/s") return plain(LocalLink.Answer(LocalLink.OLD, "Bitte DnA-TV auf diesem Gerät aktualisieren"))
        if (method != "POST") return plain(LocalLink.Answer(404, "Nicht gefunden"))
        return when (route) {
            LocalLink.HELLO -> plain(link.hello(body.toString(Charsets.UTF_8)))
            LocalLink.PROOF -> {
                val answer = link.proof(body.toString(Charsets.UTF_8))
                if (answer.code == LocalLink.WRONG) wrong()
                plain(answer)
            }
            LocalLink.DATA -> {
                val request = link.open(body) ?: return plain(LocalLink.Answer(LocalLink.EXPIRED, ""))
                Reply(200, "application/octet-stream", link.reply(request, handle(request)), SAFE)
            }
            else -> plain(LocalLink.Answer(404, "Nicht gefunden"))
        }
    }

    private fun plain(answer: LocalLink.Answer) = Reply(answer.code, "text/plain; charset=utf-8", answer.bytes, SAFE)

    companion object {
        private val SAFE = mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff")

        /** Antwort als Text für einen einfachen HTTP-Server. */
        fun head(reply: Reply): ByteArray = buildString {
            append("HTTP/1.1 ${reply.code} ${if (reply.code == 200) "OK" else "X"}\r\nContent-Type: ${reply.type}\r\nContent-Length: ${reply.bytes.size}\r\n")
            for ((name, value) in reply.headers) append("$name: $value\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray()
    }
}
