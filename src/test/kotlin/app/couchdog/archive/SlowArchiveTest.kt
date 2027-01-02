package app.couchdog.archive

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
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
    fun `it waits a minute for the Archive, 10 seconds for Wikidata and 30 for Couchdog`() {
        assertEquals(60_000, waits { archiveClient(it) })
        assertEquals(10_000, waits { wikidataClient(it) })
        assertEquals(30_000, waits { couchdogClient(null, it) })
        assertEquals(30_000, waits { couchdogClient("00", it) })
    }

    /** [read] asking for a page over a client whose first [slow] answers don't come in time, as OkHttp says it, with no time passing. */
    private fun withSlow(slow: Int, read: suspend (Archive, AtomicInteger) -> Unit) {
        val asked = AtomicInteger()
        val okHttp = OkHttpClient.Builder().addInterceptor { chain ->
            if (asked.incrementAndGet() <= slow) throw java.net.SocketTimeoutException("timeout")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"items":[{"identifier":"a","title":"A"}],"count":1}""".toResponseBody()).build()
        }.build()
        archiveClient(okHttp).use { client ->
            runBlocking { read(Archive(client, DataDir(tempDataDir()), "http://192.0.2.1", "test", Duration.ofDays(7), TestClock(), { }), asked) }
        }
    }

    @Test
    fun `a page too slow to answer is asked for again`() = withSlow(2) { archive, asked ->
        assertEquals("a", archive.scrape("q", null, emptyList(), 500, null).rows.single().rowString("identifier"))
        assertEquals(3, asked.get())
    }

    @Test
    fun `a page that stays too slow says it was slow, not that nothing answered`() = withSlow(Int.MAX_VALUE) { archive, asked ->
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
        val archive = forty()
        archive.slow = { (it.film() ?: 0) > 4 }
        val c = connector(archive = archive)
        assertNull(c.catalogue.read())
        assertEquals(4, c.catalogue.films.size)
        assertEquals(Patience.GIVE_UP_AFTER * Archive.ITEM_TRIES, archive.requests.count(archive.slow), "the other 30 aren't asked for")

        archive.slow = { false }
        assertEquals(40, assertNotNull(c.catalogue.read()).metadataRead)
        assertEquals(40, c.catalogue.films.size)
        assertEquals(1, archive.metadataFetches("film_1"))
    }

    /** An Archive of 40 films, `film_1` to `film_40`. */
    private fun forty() = FakeArchive().apply { manyFilms(40) }

    /** Which of [forty]'s films a request is for the metadata of. */
    private fun HttpRequestData.film(): Int? = url.encodedPath.takeIf { it.startsWith("/metadata/film_") }?.substringAfter("film_")?.toInt()

    @Test
    fun `items that never answer hold no read up, are asked for last, and less and less often`() = runBlocking<Unit> {
        for (dead in listOf(setOf(5, 12, 19, 26, 33, 40), (5..10).toSet())) {
            val archive = forty().apply { slow = { it.film() in dead } }
            val clock = TestClock()
            val dir = tempDataDir()
            var c = connector(dir, archive, clock = clock)
            // Next to each other they look like an Archive that stopped answering: that read ends, and the next goes past them.
            if (c.catalogue.read() == null) assertNotNull(c.catalogue.read(), "$dead")
            assertEquals(34, c.catalogue.films.size)
            val askedOn = (1..8).filter { day ->
                clock.advance(24 * 3600)
                // What's put off stays so over a restart.
                c = connector(dir, archive, clock = clock)
                archive.requests.clear()
                assertNotNull(c.catalogue.read(), "$dead, day $day")
                assertEquals(34, c.catalogue.films.size)
                val asked = archive.requests.mapNotNull { it.film() }
                if (asked.any { it in dead }) assertTrue(asked.dropWhile { it !in dead }.all { it in dead }, "the dead ones are last: $asked")
                asked.any { it in dead }
            }
            assertTrue(askedOn.size in 2..3, "$dead: asked for on days $askedOn")
            archive.slow = { false }
            clock.advance(7 * 24 * 3600)
            assertNotNull(c.catalogue.read())
            assertEquals(40, c.catalogue.films.size, "once they answer, they're listed")
        }
    }

    /** A catalogue of [archive]'s films that keeps how long it was asked to wait, with no one waiting. */
    private fun waiting(archive: FakeArchive, waits: MutableList<Duration>, clock: TestClock = TestClock()): Catalogue {
        val dir = tempDataDir()
        val data = DataDir(dir)
        val config = testConfig(dir)
        return Catalogue(data, Archive(archive.client, data, config.archiveBase, "test", config.metadataMaxAge, clock, { waits += it }), config, clock) { }
    }

    private fun List<Duration>.total(): Duration = fold(Duration.ZERO, Duration::plus)

    @Test
    fun `an Archive that answers 503 ends the read like one that doesn't answer`() = runBlocking<Unit> {
        val archive = forty().apply { refuses = { r -> (503 to null).takeIf { (r.film() ?: 0) > 4 } } }
        val waits = CopyOnWriteArrayList<Duration>()
        val catalogue = waiting(archive, waits)
        assertNull(catalogue.read())
        assertEquals(4, catalogue.films.size)
        assertEquals(Patience.GIVE_UP_AFTER, archive.requests.mapNotNull { it.film() }.filter { it > 4 }.distinct().size)
        assertTrue(waits.total() < Patience.LIMIT, "${waits.total()}")
        assertEquals("The Internet Archive is having trouble.", assertIs<ReadState.Failed>(catalogue.state).why)

        archive.refuses = { null }
        assertNotNull(catalogue.read())
        assertEquals(40, catalogue.films.size)
    }

    @Test
    fun `a read waits half an hour in all at most, however often the Archive answers in the end`() = runBlocking<Unit> {
        val refused = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val archive = forty().apply { refuses = { r -> r.film()?.takeIf { refused.add(it) }?.let { 503 to "300" } } }
        val waits = CopyOnWriteArrayList<Duration>()
        val catalogue = waiting(archive, waits)
        var reads = 1
        while (catalogue.read() == null) {
            assertTrue(waits.total() <= Patience.LIMIT, "${waits.total()}")
            waits.clear()
            // It got further, so the next read is soon.
            assertEquals(1, assertIs<ReadState.Failed>(catalogue.state).tries)
            assertTrue(++reads < 15)
        }
        assertEquals(40, catalogue.films.size)
    }

    @Test
    fun `the wait before the next read starts over once a read got further`() {
        val config = testConfig(tempDataDir())
        val now = TestClock().now
        val e = ArchiveException("no answer", noAnswer = true)
        var state: ReadState = ReadState.Never
        fun wait(further: Boolean) = failedRead(state, e, config, now, further).also { state = it }.let { Duration.between(now, it.retryAt).toMinutes() }
        assertEquals(listOf(5L, 10, 20, 5, 10), listOf(false, false, false, true, false).map(::wait))
    }

    @Test
    fun `a page that's always refused is asked for less and less often`() = runBlocking<Unit> {
        val archive = FakeArchive().apply { refuses = { r -> (400 to null).takeIf { r.url.parameters["cursor"] in setOf("PAGE2", "STUCK") } }; stuck = true }
        val clock = TestClock()
        val c = connector(archive = archive, clock = clock)
        for ((read, state) in listOf(suspend { c.catalogue.read() } to { c.catalogue.state }, suspend { c.showCatalogue.read() } to { c.showCatalogue.state })) {
            val until = clock.now.plus(Duration.ofDays(1))
            var reads = 0
            while (clock.now < until) {
                assertNull(read())
                assertTrue(++reads <= 10, "$reads reads in under a day")
                clock.now = assertIs<ReadState.Failed>(state()).retryAt
            }
        }
        // Once it answers, the read ends, and the next trouble is tried again soon.
        archive.refuses = { null }
        assertNotNull(c.catalogue.read())
        archive.slow = page("PAGE2")
        assertNull(c.catalogue.read())
        assertEquals(Duration.ofMinutes(5), Duration.between(clock.now, assertIs<ReadState.Failed>(c.catalogue.state).retryAt))
    }

    @Test
    fun `a list read part way is saved as that, until it has been read whole`() = runBlocking<Unit> {
        val archive = FakeArchive().apply { slow = { it.url.parameters["cursor"] in setOf("PAGE2", "STUCK") }; stuck = true }
        val dir = tempDataDir()
        val c = connector(dir, archive)
        assertNull(c.catalogue.read())
        assertNull(c.showCatalogue.read())
        connector(dir).let {
            assertTrue(it.catalogue.films.isNotEmpty() && it.showCatalogue.shows.isNotEmpty())
            assertEquals(false to false, it.catalogue.readWhole to it.showCatalogue.readWhole)
        }
        archive.slow = { false }
        archive.stuck = false
        assertNotNull(c.catalogue.read())
        assertNotNull(c.showCatalogue.read())
        connector(dir).let { assertEquals(true to true, it.catalogue.readWhole to it.showCatalogue.readWhole) }
        // A later read cut off doesn't make it less than whole.
        archive.slow = page("PAGE2")
        assertNull(c.catalogue.read())
        assertTrue(connector(dir).catalogue.readWhole)
    }

    @Test
    fun `a Wikidata that doesn't answer is asked three times, then left alone for a while`() = runBlocking<Unit> {
        val archive = FakeArchive().apply { slow = { it.url.encodedPath == "/sparql" } }
        val clock = TestClock()
        val wikidata = Wikidata(archive.client, DataDir(tempDataDir()), "https://wikidata.test/sparql", "test", clock, wait = { })
        repeat(8) { assertFailsWith<WikidataException> { wikidata.seriesNamed("Tate") } }
        assertEquals(Wikidata.GIVE_UP_AFTER, archive.requests.size)
        archive.slow = { false }
        clock.advance(Wikidata.REST.seconds)
        assertEquals("Q7687942", wikidata.seriesNamed("Tate").single().item)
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
