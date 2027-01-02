package app.couchdog.archive

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An Archive that answers slowly, or stops answering part way through a read. */
class SlowArchiveTest {
    /** How long OkHttp really waits for a byte with the client [make] gives, which answers without a network. */
    private fun waits(make: (OkHttpClient) -> HttpClient): Int {
        var waits = -1
        val okHttp = OkHttpClient.Builder().addInterceptor { chain ->
            waits = chain.readTimeoutMillis()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("".toResponseBody()).build()
        }.build()
        make(okHttp).use { client -> runBlocking { client.get("http://192.0.2.1/") } }
        return waits
    }

    @Test
    fun `it waits a minute for the Archive, and 30 seconds for Couchdog, not OkHttp's own 10 seconds`() {
        assertEquals(60_000, waits { archiveClient(it) })
        assertEquals(30_000, waits { couchdogClient(null, it) })
        assertEquals(30_000, waits { couchdogClient("00", it) })
    }

    /** A real server on this machine whose first [slow] answers come after the client's limit, and [read] asking it for a page. */
    private fun withServer(slow: Int, read: suspend (Archive, AtomicInteger) -> Unit) {
        val asked = AtomicInteger()
        val threads = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { exchange ->
                if (asked.incrementAndGet() <= slow) Thread.sleep(300)
                val body = """{"items":[{"identifier":"a","title":"A"}],"count":1}""".toByteArray()
                // The client has gone when its limit passed: then there's nobody to answer.
                runCatching { exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) } }
            }
            start()
        }
        try {
            archiveClient(within = Duration.ofMillis(100)).use { client ->
                val archive = Archive(client, DataDir(tempDataDir()), "http://127.0.0.1:${server.address.port}", "test", Duration.ofDays(7), TestClock(), { })
                runBlocking { read(archive, asked) }
            }
        } finally {
            server.stop(0)
            threads.shutdownNow()
        }
    }

    @Test
    fun `a page too slow to answer is asked for again`() = withServer(slow = 2) { archive, asked ->
        assertEquals("a", archive.scrape("q", null, emptyList(), 500, null).rows.single().rowString("identifier"))
        assertEquals(3, asked.get())
    }

    @Test
    fun `a page that stays too slow says it was slow, not that nothing answered`() = withServer(slow = Int.MAX_VALUE) { archive, asked ->
        val e = assertFailsWith<ArchiveException> { archive.scrape("q", null, emptyList(), 500, null) }
        assertEquals(Archive.PAGE_TRIES, asked.get())
        assertTrue(e.slow)
        assertEquals("The Internet Archive took too long to answer.", Words.readFailed(e))
    }

    private fun page(cursor: String): (HttpRequestData) -> Boolean = { it.url.parameters["cursor"] == cursor }

    private fun FakeArchive.searches(q: String) = requests.filter { it.url.encodedPath.endsWith("/scrape") && q in it.url.parameters["q"].orEmpty() }

    @Test
    fun `a read cut off lists the films it found, and the next goes on from there`() = runBlocking<Unit> {
        val archive = FakeArchive().apply { slow = page("PAGE2") }
        val changed = CopyOnWriteArrayList<List<Int>>()
        val dir = tempDataDir()
        val data = DataDir(dir)
        val config = testConfig(dir)
        val catalogue = Catalogue(data, Archive(archive.client, data, config.archiveBase, "test", config.metadataMaxAge, TestClock(), { }), config, TestClock()) { changed += it }

        assertNull(catalogue.read())
        assertIs<ReadState.Failed>(catalogue.state)
        val found = catalogue.films
        assertTrue(found.isNotEmpty(), "the first page's films are listed")
        assertEquals(listOf(found.map { it.id }), changed.toList(), "and Couchdog hears of them")
        assertEquals(1 + Archive.PAGE_TRIES, archive.searches("feature_films").size)
        assertEquals(found, connector(dir).catalogue.films, "a restart still has them")

        archive.slow = { false }
        archive.requests.clear()
        val report = assertNotNull(catalogue.read())
        assertEquals(listOf<String?>("PAGE2"), archive.searches("feature_films").map { it.url.parameters["cursor"] }, "the first page isn't read again")
        // As one read that was never cut off finds them.
        val whole = connector()
        assertEquals(whole.catalogue.read(), report)
        assertEquals(whole.catalogue.films.map { it.imdb to it.identifier }.toSet(), catalogue.films.map { it.imdb to it.identifier }.toSet())
        assertEquals(found.associate { it.imdb to it.id }, catalogue.films.filter { f -> found.any { it.imdb == f.imdb } }.associate { it.imdb to it.id })
    }

    @Test
    fun `a later read cut off takes nothing away`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val c = connector(archive = archive)
        c.catalogue.read()
        val before = c.catalogue.films
        archive.slow = page("PAGE2")
        // Gone from the first page, and the page that could have it never came.
        archive.unlisted += before.first().identifier
        assertNull(c.catalogue.read())
        assertEquals(before, c.catalogue.films)
    }

    @Test
    fun `a read cut off a day ago is read afresh`() = runBlocking<Unit> {
        val archive = FakeArchive().apply { slow = page("PAGE2") }
        val clock = TestClock()
        val c = connector(archive = archive, clock = clock)
        c.catalogue.read()
        archive.slow = { false }
        archive.requests.clear()
        clock.advance(24 * 3600)
        assertNotNull(c.catalogue.read())
        assertEquals(listOf(null, "PAGE2"), archive.searches("feature_films").map { it.url.parameters["cursor"] })
    }

    /** A search of [n] films, every one of which is listed. */
    private fun FakeArchive.manyFilms(n: Int) {
        val night = fixture("metadata/nightoflivingdead_hd.json")
        val rows = (1..n).joinToString(",") { """{"identifier":"film_$it","title":"Film $it","licenseurl":"https://creativecommons.org/publicdomain/mark/1.0/"}""" }
        search = """{"items":[$rows],"count":$n,"total":$n}"""
        (1..n).forEach { metadata["film_$it"] = night.replace("tt0063350", "tt90000%02d".format(it)) }
    }

    @Test
    fun `a first read lists films as it finds them, and Couchdog hears of each once`() = runBlocking<Unit> {
        val clock = TestClock()
        val archive = FakeArchive().apply { manyFilms(10) }
        val changed = CopyOnWriteArrayList<List<Int>>()
        val dir = tempDataDir()
        val data = DataDir(dir)
        val config = testConfig(dir)
        // Each item takes ten seconds to read: two are read at once, so films are listed four at a time.
        archive.slow = { if (it.url.encodedPath.startsWith("/metadata/")) synchronized(clock) { clock.advance(5) }; false }
        fun catalogue() = Catalogue(data, Archive(archive.client, data, config.archiveBase, "test", config.metadataMaxAge, clock, { }), config, clock) { changed += it }
        val catalogue = catalogue()
        assertNotNull(catalogue.read())
        assertEquals((1..10).toList(), changed.flatten(), "each once")
        assertEquals(listOf(4, 4, 2), changed.map { it.size })
        assertTrue(catalogue.readWhole)

        // Read whole, a restart knows, and a later read's new film waits for its end.
        val again = catalogue()
        assertTrue(again.readWhole)
        changed.clear()
        archive.manyFilms(20)
        again.read()
        assertEquals(listOf((11..20).toList()), changed.toList())
    }

    @Test
    fun `a first read that hasn't ended isn't taken for a whole one after a restart`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val c = connector(dir, FakeArchive().apply { slow = page("PAGE2") })
        c.catalogue.read()
        val again = connector(dir)
        assertTrue(again.catalogue.films.isNotEmpty())
        assertTrue(!again.catalogue.readWhole)
        again.catalogue.read()
        assertTrue(again.catalogue.readWhole)
    }

    @Test
    fun `a read stops once nothing answers any more, and later reads what it couldn't`() = runBlocking<Unit> {
        val archive = FakeArchive().apply { manyFilms(40) }
        archive.slow = { it.url.encodedPath.startsWith("/metadata/") && it.url.encodedPath.substringAfter("film_").toInt() > 4 }
        val c = connector(archive = archive)
        assertNull(c.catalogue.read())
        assertEquals(4, c.catalogue.films.size)
        assertEquals(ArchiveReader.GIVE_UP_AFTER * Archive.ITEM_TRIES, archive.requests.count(archive.slow), "the other 30 aren't asked for")

        archive.slow = { false }
        assertEquals(40, assertNotNull(c.catalogue.read()).metadataRead)
        assertEquals(40, c.catalogue.films.size)
        assertEquals(1, archive.metadataFetches("film_1"))
    }

    @Test
    fun `shows found before a read was cut off are listed, and the next goes on from there`() = runBlocking<Unit> {
        val archive = FakeArchive().apply { stuck = true; slow = page("STUCK") }
        val c = connector(archive = archive)
        assertNull(c.showCatalogue.read())
        val found = c.showCatalogue.shows
        assertTrue(found.isNotEmpty())

        archive.slow = { false }
        archive.stuck = false
        archive.requests.clear()
        val report = assertNotNull(c.showCatalogue.read())
        assertEquals(listOf<String?>("STUCK"), archive.searches("classic_tv").map { it.url.parameters["cursor"] })
        val whole = connector()
        assertEquals(whole.showCatalogue.read(), report)
        assertEquals(whole.showCatalogue.shows, c.showCatalogue.shows)
    }
}
