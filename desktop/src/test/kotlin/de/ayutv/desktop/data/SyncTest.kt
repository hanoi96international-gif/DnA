package de.ayutv.desktop.data

import de.ayutv.data.parse.Hid

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class SyncTest {
    @Test
    fun refreshLoadsOnlyWhatIsDue() = runBlocking {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(Hid.s("awIoXiB4emm2")) { exchange ->
            requests.incrementAndGet()
            val body = Hid.s("ZysZeRllQlDgTBw6CGMSbDpr4242ATRdeSJ+Lq9seUwFaHQqNwysZShMbWkRbDcIl0VkJgUnPCJjKvkma19zGnpmOWrtOGtfb1knXDQfm10NIAcXeWc3PbFmMR5sWT0iez/+KwArYVF0AHg2rytoPBVhdGJcUKt9MB57AntnJW3tOWpebxx7ZDkusAM=").toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val store = Store(Files.createTempDirectory(Hid.s("IAAgACcveTk=")).toFile())
            // Ohne freies EPG (kein Internet im Test).
            store.updateUser { it.copy(publicEpg = false) }
            store.savePlaylist(Playlist(1, "M3U", PlaylistType.M3U, "${Hid.s("LBo1XW55OGvxPmpebx16Zy0=")}${server.address.port}${Hid.s("awIoXiB4emm2")}"))
            val sync = Sync(store, okhttp3.OkHttpClient())

            assertEquals(emptyList<String>(), sync.refreshDue())
            assertEquals(1, requests.get())
            assertEquals(2, store.channels().size)
            assertEquals(listOf(Hid.s("ACt7DQYCW3qLTQ==")), store.allVisible().map { it.name })
            assertTrue(store.user.value.guideSyncedAt > 0)

            // Gleich danach ist nichts fällig.
            sync.refreshDue()
            assertEquals(1, requests.get())

            // 13 Stunden später lädt die Playlist neu.
            sync.refreshDue(now = System.currentTimeMillis() + 13 * 3_600_000L)
            assertEquals(2, requests.get())
        } finally {
            server.stop(0)
        }
    }

    /** Den HTTPS-Port, den der Anbieter bei der Anmeldung nennt, merkte sich bis 0.75.3 nur die Fire-TV-App. */
    @Test
    fun theHttpsPortOfTheProviderIsRemembered() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/player_api.php") { exchange ->
            val body = when (Regex("action=(\\w+)").find(exchange.requestURI.query.orEmpty())?.groupValues?.get(1)) {
                "get_live_streams" -> """[{"stream_id":1,"name":"Eins","category_id":"1"}]"""
                null -> """{"user_info":{"auth":1,"status":"Active"},"server_info":{"https_port":"2096","timezone":"Europe/Berlin"}}"""
                else -> """[{"category_id":"1","category_name":"Gruppe"}]"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val memory = java.util.concurrent.ConcurrentHashMap<String, String>()
        try {
            val local = okhttp3.OkHttpClient.Builder().dns(object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            }).build()
            de.ayutv.data.net.ProviderTls.start(local, object : de.ayutv.data.net.ProviderTls.Memory {
                override fun all() = HashMap(memory)
                override fun put(key: String, value: String?) { if (value == null) memory.remove(key) else memory[key] = value }
            })
            val store = Store(Files.createTempDirectory("dna").toFile())
            store.updateUser { it.copy(publicEpg = false) }
            store.savePlaylist(Playlist(1, "X", PlaylistType.XTREAM, "http://anbieter.example:${server.address.port}/", username = "u", password = "p"))
            Sync(store, local).syncPlaylist(1)
            assertEquals("Europe/Berlin", store.playlists.value.single().timezone)
            assertEquals("port 2096", memory["anbieter.example:${server.address.port} port"])
        } finally {
            de.ayutv.data.net.ProviderTls.forget()
            server.stop(0)
        }
    }

    @Test
    fun guideSourceFormatAndUserAgent() {
        val store = Store(Files.createTempDirectory("dna").toFile())
        store.savePlaylist(Playlist(1, "M3U", PlaylistType.M3U, "http://liste.example/a.m3u", epgUrl = "http://liste.example/guide.xml"))
        val sync = Sync(store, okhttp3.OkHttpClient())
        val public = de.ayutv.data.parse.EpgSources.PUBLIC
        val own = "http://liste.example/guide.xml"
        fun sources(change: (UserData) -> UserData): List<String> { store.updateUser(change); return sync.guideSources() }
        // Wie bisher, solange niemand etwas anderes wählt.
        assertEquals(own, sync.guideSources().first())
        assertTrue(sync.guideSources().containsAll(public))
        assertTrue(sources { it.copy(publicEpg = false) }.none { it in public })
        assertEquals(public, sources { it.copy(guideSource = GuideSource.OWN) })
        assertEquals(public.first(), sources { it.copy(guideSource = GuideSource.OWN_FIRST) }.first())
        assertTrue(own in sync.guideSources())
        assertEquals(own, sources { it.copy(guideSource = GuideSource.PROVIDER_FIRST) }.first())
        assertTrue(sources { it.copy(guideSource = GuideSource.PROVIDER) }.none { it in public })

        fun channel(url: String) = Channel("1:c:1", 1, "Eins", "A", url = url)
        val ts = channel("http://anbieter.example/live/u/p/1.ts")
        assertEquals(ts.url, sync.liveUrl(ts))
        assertEquals(Sync.USER_AGENT, sync.userAgent)
        store.updateUser { it.copy(liveHls = true, userAgent = "Anderer/1.0") }
        assertEquals("http://anbieter.example/live/u/p/1.m3u8", sync.liveUrl(ts))
        assertEquals("http://andere.example/kanal.ts", sync.liveUrl(channel("http://andere.example/kanal.ts")))
        assertEquals("Anderer/1.0", sync.userAgent)
    }

    @Test
    fun outageAtTheProviderKeepsTheLists() = runBlocking {
        // „Nicht angemeldet“ ist gültiges JSON ohne einen einzigen Sender; Filme antworten mit einem Fehler.
        var mode = "ok"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/player_api.php") { exchange ->
            val action = Regex("action=(\\w+)").find(exchange.requestURI.query.orEmpty())?.groupValues?.get(1)
            val full = when (action) {
                "get_live_streams" -> """[{"stream_id":1,"name":"Eins","category_id":"1"}]"""
                "get_vod_streams" -> """[{"stream_id":2,"name":"Film","category_id":"1","container_extension":"mkv"}]"""
                "get_series" -> """[{"series_id":3,"name":"Serie","category_id":"1"}]"""
                null -> """{"user_info":{"auth":1,"status":"Active"}}"""
                else -> """[{"category_id":"1","category_name":"Gruppe"}]"""
            }
            val fails = mode == "library" && action in setOf("get_vod_streams", "get_series")
            val body = (if (mode == "auth") """{"user_info":{"auth":0}}""" else full).toByteArray()
            exchange.sendResponseHeaders(if (fails) 500 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val store = Store(Files.createTempDirectory("dna").toFile())
            store.updateUser { it.copy(publicEpg = false) }
            store.savePlaylist(Playlist(1, "X", PlaylistType.XTREAM, "http://127.0.0.1:${server.address.port}", username = "u", password = "p"))
            val sync = Sync(store, okhttp3.OkHttpClient())
            fun counts() = store.content.value.getValue(1).let { Triple(it.channels.size, it.movies.size, it.series.size) }
            sync.syncPlaylist(1)
            assertEquals(Triple(1, 1, 1), counts())
            mode = "library"
            sync.syncPlaylist(1)
            assertEquals(Triple(1, 1, 1), counts())
            mode = "auth"
            assertTrue(runCatching { sync.syncPlaylist(1) }.exceptionOrNull() is de.ayutv.data.parse.SparseSync.LostAll)
            assertEquals(Triple(1, 1, 1), counts())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun outageOfTheGuideKeepsTheProgramme() = runBlocking {
        var mode = "ok"
        val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss Z", java.util.Locale.ROOT)
        val hour = 3_600_000L
        val now = System.currentTimeMillis()
        fun programme(channel: String, title: String, inHours: Int) =
            """<programme channel="$channel" start="${fmt.format(now + inHours * hour)}" stop="${fmt.format(now + (inHours + 1) * hour)}"><title>$title</title></programme>"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun page(path: String, body: () -> String?) = server.createContext(path) { exchange ->
            val bytes = body()?.toByteArray()
            // „…“ am Ende: mehr angekündigt, als kommt – die Verbindung reißt mittendrin ab.
            val cut = if (bytes != null && String(bytes).endsWith("…")) 10_000 else 0
            exchange.sendResponseHeaders(if (bytes == null) 500 else 200, bytes?.let { it.size.toLong() + cut } ?: -1)
            // Java 25 schickt den Anfang sonst nicht mehr ab, wenn weniger kommt als angekündigt.
            runCatching { exchange.responseBody.use { if (bytes != null) { it.write(bytes); it.flush() } } }
            exchange.close()
        }
        page("/list.m3u") { "#EXTM3U\n#EXTINF:-1 tvg-id=\"eins\",Eins\nhttp://127.0.0.1/1.ts\n#EXTINF:-1 tvg-id=\"zwei\",Zwei\nhttp://127.0.0.1/2.ts\n" }
        page("/a.xml") {
            when (mode) {
                "ok" -> """<tv><channel id="eins"><display-name>Eins</display-name></channel>${programme("eins", "Alt A", 1)}</tv>"""
                "a" -> """<tv><channel id="eins"><display-name>Eins</display-name></channel>${programme("eins", "Neu A", 1)}</tv>"""
                else -> null
            }
        }
        page("/b.xml") {
            when (mode) {
                "ok" -> """<tv><channel id="zwei"><display-name>Zwei</display-name></channel>${programme("zwei", "Alt B", 1)}${programme("zwei", "Alt B2", 2)}</tv>"""
                // Bricht mitten in der Datei ab.
                "a" -> """<tv><channel id="zwei"><display-name>Zwei</display-name></channel>${programme("zwei", "Neu B", 1)}…"""
                else -> null
            }
        }
        server.start()
        try {
            val store = Store(Files.createTempDirectory("dna").toFile())
            store.updateUser { it.copy(publicEpg = false) }
            val base = "http://127.0.0.1:${server.address.port}"
            store.savePlaylist(Playlist(1, "M", PlaylistType.M3U, "$base/list.m3u", epgUrl = "$base/a.xml,$base/b.xml"))
            val sync = Sync(store, okhttp3.OkHttpClient())
            fun titles() = store.channels().associate { c -> c.name to store.programmes(c).map { it.title } }
            sync.syncPlaylist(1)
            sync.syncGuide()
            assertEquals(mapOf("Eins" to listOf("Alt A"), "Zwei" to listOf("Alt B", "Alt B2")), titles())

            // Eine Quelle fällt mittendrin aus: Neues zählt, der Rest bleibt wie bisher.
            mode = "a"
            sync.syncGuide()
            assertEquals(mapOf("Eins" to listOf("Neu A"), "Zwei" to listOf("Neu B", "Alt B2")), titles())

            // Alle fallen aus: Der TV-Guide bleibt, der Ausfall wird gemeldet, und in einer Stunde geht es weiter.
            mode = "down"
            val before = titles()
            val problems = sync.syncAll()
            assertTrue("$problems", problems.single().startsWith("TV-Guide:"))
            assertEquals(before, titles())
            val next = store.user.value.guideSyncedAt + Sync.GUIDE_EVERY - System.currentTimeMillis()
            assertTrue("nächster Versuch in ${next / 60_000} min", next in 50 * 60_000L..hour)
        } finally {
            server.stop(0)
        }
    }

    /** Viele Anbieter packen Playlist und TV-Guide mit gzip, ohne dass es am Namen zu sehen ist. Der Fire TV las sie schon immer, Windows bis 0.80.5 nicht. */
    @Test
    fun packedListsAreReadWhateverTheirNameIs() = runBlocking {
        val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss Z", java.util.Locale.ROOT)
        val now = System.currentTimeMillis()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun page(path: String, body: String) = server.createContext(path) { exchange ->
            val bytes = java.io.ByteArrayOutputStream().also { out -> java.util.zip.GZIPOutputStream(out).use { it.write(body.toByteArray()) } }.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        page("/get.php", "#EXTM3U\n#EXTINF:-1 tvg-id=\"eins\",Eins\nhttp://127.0.0.1/1.ts\n")
        page("/guide.php", """<tv><channel id="eins"><display-name>Eins</display-name></channel><programme channel="eins" """ +
            """start="${fmt.format(now + 3_600_000L)}" stop="${fmt.format(now + 7_200_000L)}"><title>Gepackt</title></programme></tv>""")
        server.start()
        try {
            val store = Store(Files.createTempDirectory("dna").toFile())
            store.updateUser { it.copy(publicEpg = false) }
            val base = "http://127.0.0.1:${server.address.port}"
            store.savePlaylist(Playlist(1, "M", PlaylistType.M3U, "$base/get.php?type=m3u", epgUrl = "$base/guide.php?token=a"))
            val sync = Sync(store, okhttp3.OkHttpClient())
            sync.syncPlaylist(1)
            sync.syncGuide()
            assertEquals(mapOf("Eins" to listOf("Gepackt")), store.channels().associate { c -> c.name to store.programmes(c).map { it.title } })
        } finally {
            server.stop(0)
        }
    }

    /** Falsche Kennung in der ersten Quelle, „Sendepause“ und fremde Sportart in der nächsten: dieselben Regeln wie auf dem Fire TV. */
    @Test
    fun aLaterSourceOnlyReplacesWhatItKnowsBetter() {
        fun grade(name: String, fits: Boolean, title: String) = de.ayutv.data.parse.GuideChoice.grade(
            name, fits, true, listOf(de.ayutv.data.parse.GuidePlausibility.Item(title, null, null, 0, 3_600_000L)), 0,
        )
        val pause = grade("DE: FUSSBALL KANAL 3 HD", true, "Sendepause")
        assertTrue(de.ayutv.data.parse.GuideChoice.better(grade("DE: FUSSBALL KANAL 3 HD", true, "Bundesliga: Köln - Bremen"), pause))
        assertTrue(!de.ayutv.data.parse.GuideChoice.better(grade("DE: FUSSBALL KANAL 3 HD", true, "MotoGP Highlights"), pause))
        assertTrue(de.ayutv.data.parse.GuideChoice.better(pause, grade("DE: FUSSBALL KANAL 3 HD", false, "Nachrichten")))
    }

    /** Umbenannt, ausgeschaltet oder gelöscht, während geladen wird: Das gilt, nicht der Stand vom Anfang. */
    @Test
    fun changesDuringLoadingStay() = runBlocking {
        lateinit var store: Store
        var during: () -> Unit = {}
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/list") { exchange ->
            during()
            val body = "#EXTM3U\n#EXTINF:-1,Eins\nhttp://h/1.ts\n".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            store = Store(Files.createTempDirectory("dna").toFile())
            store.updateUser { it.copy(publicEpg = false) }
            val playlist = Playlist(1, "Alt", PlaylistType.M3U, "http://127.0.0.1:${server.address.port}/list")
            store.savePlaylist(playlist)
            val sync = Sync(store, okhttp3.OkHttpClient())
            during = { store.savePlaylist(playlist.copy(name = "Neu")) }
            assertTrue(sync.syncPlaylist(1))
            val loaded = store.playlists.value.single()
            assertEquals("Neu", loaded.name)
            assertTrue(loaded.lastSync > 0)
            // Ausgeschaltet: Sie bleibt aus, und das Laden hört auf, wie auf dem Fire TV.
            during = { assertEquals(false, store.togglePlaylist(1)) }
            assertEquals(false, sync.syncPlaylist(1))
            assertEquals(loaded.copy(enabled = false), store.playlists.value.single())
            // „Aktualisieren“ bei einer ausgeschalteten lädt sie trotzdem.
            during = {}
            assertTrue(sync.syncPlaylist(1))
            assertEquals(false, store.playlists.value.single().enabled)
            during = { store.deletePlaylist(1) }
            sync.syncPlaylist(1)
            assertEquals(emptyList<Playlist>(), store.playlists.value)
            assertEquals(null, store.content.value[1])
        } finally {
            server.stop(0)
        }
    }

    /**
     * Ausgeschaltet, während der Anbieter mitten in der Liste hängt oder sie noch hinter einer anderen wartet: Sie lädt nicht mehr, und die anderen kommen
     * dran. Wieder eingeschaltet, holt sie gleich ihre Sender und ihr Programm. Bis 0.80.5 kam das Programm unter Windows erst nach bis zu 8 Stunden.
     */
    @Test
    fun switchingOffStopsLoadingAndOnBringsEverything() = runBlocking {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val free = java.util.concurrent.CountDownLatch(1)
        val hour = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).withMinute(0)
        fun at(hours: Long) = hour.plusHours(hours).format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmm00 +0000"))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            asked += path
            val hangs = path == "/haengt.m3u"
            val name = path.substringAfter('/').substringBefore('.')
            val body = if (path.endsWith(".xml")) """<tv><channel id="$name"><display-name>$name</display-name></channel><programme start="${at(0)}" stop="${at(2)}" channel="$name"><title>Film auf $name</title></programme></tv>"""
            else "#EXTM3U x-tvg-url=\"http://127.0.0.1:${server.address.port}/$name.xml\"\n#EXTINF:-1 tvg-id=\"$name\",$name\nhttp://h/$name.ts\n"
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                out.write(body.toByteArray())
                out.flush()
                if (hangs) free.await(60, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            val store = Store(Files.createTempDirectory("dna").toFile())
            store.updateUser { it.copy(publicEpg = false) }
            listOf("haengt", "eins", "zwei").forEachIndexed { i, name -> store.savePlaylist(Playlist(i + 1L, name, PlaylistType.M3U, "http://127.0.0.1:${server.address.port}/$name.m3u")) }
            val sync = Sync(store, okhttp3.OkHttpClient())
            val stuck = async(Dispatchers.Default) { sync.syncPlaylist(1) }
            withTimeout(10_000) { while ("/haengt.m3u" !in asked) delay(20) }
            val queued = async(Dispatchers.Default) { sync.syncPlaylist(2) }
            delay(300)
            assertEquals(false, store.togglePlaylist(2))
            // Aus und gleich wieder an: Der hängende Abruf ist weg, und das ist kein Fehler.
            assertEquals(false, store.togglePlaylist(1))
            withTimeout(3_000) { assertEquals(listOf(false, false), listOf(stuck.await(), queued.await())) }
            assertEquals(listOf("/haengt.m3u"), asked.toList())
            assertTrue(sync.syncPlaylist(3))
            sync.syncGuide()
            fun titles() = store.channels().associate { c -> c.name to store.programmes(c).map { it.title } }
            assertEquals(mapOf("zwei" to listOf("Film auf zwei")), titles())
            assertEquals(true, store.togglePlaylist(2))
            sync.switchedOn(2)
            assertEquals(mapOf("eins" to listOf("Film auf eins"), "zwei" to listOf("Film auf zwei")), titles())
            // Kurz aus und wieder an: Alles ist noch da, der Anbieter wird nicht gefragt.
            val before = asked.size
            store.togglePlaylist(2)
            store.togglePlaylist(2)
            sync.switchedOn(2)
            assertEquals(emptyList<String>(), asked.drop(before))
        } finally {
            free.countDown()
            server.stop(0)
        }
    }

    /**
     * Gelöscht, während sie lädt: Das Laden endet gleich, die Meldung ist weg, der Anbieter bekommt keine Anfrage mehr, und die nächste Playlist lädt.
     * Bis 0.80.5 lud Windows sie zu Ende, so lange der Anbieter eben brauchte.
     */
    @Test
    fun deletingWhileLoadingStopsAtOnce() = runBlocking {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val free = java.util.concurrent.CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/player_api.php") { exchange ->
            val query = exchange.requestURI.query
            asked += query.substringAfter("action=", "konto")
            val body = when {
                "_categories" in query -> """[{"category_id":"1","category_name":"G"}]"""
                "get_live_streams" in query -> """[{"num":1,"name":"Eins","stream_id":1,"category_id":"1"}]"""
                else -> null
            }
            exchange.sendResponseHeaders(200, 0)
            // Die Filme und alles danach: Der Anbieter schickt nur den Anfang.
            exchange.responseBody.use { out ->
                out.write((body ?: "[").toByteArray())
                out.flush()
                if (body == null) free.await(60, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        server.createContext("/liste.m3u") { exchange ->
            val body = "#EXTM3U\n#EXTINF:-1,Eins\nhttp://h/1.ts\n".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val store = Store(Files.createTempDirectory("dna").toFile())
            store.savePlaylist(Playlist(1, "Konto", PlaylistType.XTREAM, base, username = "a", password = "b"))
            store.savePlaylist(Playlist(2, "Liste", PlaylistType.M3U, "$base/liste.m3u"))
            val sync = Sync(store, okhttp3.OkHttpClient())
            val loading = async(Dispatchers.Default) { sync.syncPlaylist(1) }
            withTimeout(10_000) { while ("get_vod_streams" !in asked) delay(20) }
            delay(300)
            assertEquals("Konto wird geladen …", sync.status.value)
            val before = asked.size
            store.deletePlaylist(1)
            withTimeout(3_000) {
                sync.status.first { it == null }
                assertEquals(false, loading.await())
                assertTrue(sync.syncPlaylist(2))
            }
            assertEquals(emptyList<String>(), asked.drop(before))
            assertEquals(null, store.content.value[1])
            assertEquals(1, store.content.value[2]?.channels?.size)
        } finally {
            free.countDown()
            server.stop(0)
        }
    }
}
