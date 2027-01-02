package app.couchdog.archive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Files
import kotlinx.serialization.json.encodeToJsonElement
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/** What a disk may leave in a file: bytes that are no text in UTF-8. */
val notText = byteArrayOf(0x7b, 0xff.toByte(), 0xfe.toByte(), 0x00, 0x80.toByte())

/** A clock the tests move by hand. */
class TestClock(var now: Instant = Instant.parse("2026-12-14T20:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advance(seconds: Long) { now = now.plusSeconds(seconds) }
}

fun fixture(name: String): String =
    requireNotNull(TestClock::class.java.getResource("/archive/$name")) { "no fixture $name" }.readText()

/**
 * The Internet Archive, from the fixtures in `src/test/resources/archive`: two pages of the scrape API, each item's
 * metadata, and download addresses that answer HEAD requests unless they're [gone].
 */
class FakeArchive {
    val requests = CopyOnWriteArrayList<HttpRequestData>()
    val gone = mutableSetOf<String>()
    /** Metadata to answer in place of a fixture, by identifier. */
    val metadata = mutableMapOf<String, String>()
    /** Identifiers taken out of the scrape API's answers. */
    val unlisted = mutableSetOf<String>()
    var down = false
    /** Nothing answers at all: the connection fails. */
    var unreachable = false
    /** Requests it never answers in time. */
    var slow: (HttpRequestData) -> Boolean = { false }
    /** A status it answers in place of what was asked for, with a `Retry-After` when there is one. */
    var refuses: (HttpRequestData) -> Pair<Int, String?>? = { null }
    /** What the films' search answers, in place of the fixtures. */
    var search: String? = null
    /** HEAD answers by download path: a status and a `Retry-After`. */
    val heads = mutableMapOf<String, Pair<Int, String?>>()
    /** The TV search answers the same cursor every time, as a broken cache would. */
    var stuck = false
    /** The scrape API answers only its first page, with no cursor (a short answer). */
    var short = false
    /** How many requests are answered 429 (with `Retry-After: 7`) before the rest are answered. */
    var busy = 0
    /** While set, metadata requests wait for it: a read caught part way through. */
    @Volatile var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    val wikidata = FakeWikidata()

    val client = HttpClient(MockEngine { request -> answer(request) }) { expectSuccess = false }

    private suspend fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData {
        requests += request
        if (unreachable) throw java.io.IOException("Connection refused: archive.org/208.70.31.1:443")
        if (slow(request)) throw io.ktor.client.network.sockets.SocketTimeoutException("Socket timeout has expired")
        if (down) return respond("", HttpStatusCode.ServiceUnavailable)
        refuses(request)?.let { (status, after) -> return respond("", HttpStatusCode.fromValue(status), after?.let { headersOf(HttpHeaders.RetryAfter, it) } ?: headersOf()) }
        if (busy > 0) {
            busy--
            return respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "7"))
        }
        val path = request.url.encodedPath
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        return when {
            path == "/services/search/v1/scrape" && request.url.parameters["q"].orEmpty().contains("classic_tv") -> {
                var text = fixture("tv/scrape.json")
                if (stuck) text = text.replace(""""count":""", """"cursor":"STUCK","count":""")
                unlisted.forEach { id -> text = text.replace(Regex("""\s*\{\s*"identifier":\s*"$id"[^}]*},?"""), "") }
                respond(text, HttpStatusCode.OK, json)
            }
            path == "/sparql" -> respond(wikidata.sparql(request.url.parameters["query"].orEmpty()), HttpStatusCode.OK, json)
            path == "/services/search/v1/scrape" -> {
                val page = if (request.url.parameters["cursor"] == "PAGE2") "scrape-2.json" else "scrape-1.json"
                search?.let { return respond(it, HttpStatusCode.OK, json) }
                var text = fixture(page)
                unlisted.forEach { id -> text = text.replace(Regex("""\s*\{\s*"identifier":\s*"$id"[^}]*},?"""), "") }
                if (short) {
                    val first = Regex("""\{"identifier":"night_of_the_living_dead"[^}]*}""").find(text)!!.value
                    text = "{\"items\":[$first],\"count\":1}"
                }
                respond(text, HttpStatusCode.OK, json)
            }
            path.startsWith("/metadata/") -> {
                gate?.await()
                val id = path.removePrefix("/metadata/")
                val text = metadata[id] ?: runCatching { fixture("metadata/$id.json") }.getOrNull() ?: runCatching { fixture("tv/$id.json") }.getOrNull() ?: "{}"
                respond(text, HttpStatusCode.OK, json)
            }
            path.startsWith("/download/") && request.method == HttpMethod.Head -> {
                val (status, retryAfter) = heads[path] ?: ((if (path in gone) 404 else 200) to null)
                respond("", HttpStatusCode.fromValue(status), retryAfter?.let { headersOf(HttpHeaders.RetryAfter, it) } ?: headersOf())
            }
            else -> respond("", HttpStatusCode.NotFound)
        }
    }

    /** A search of [n] films, every one of which is listed. */
    fun manyFilms(n: Int) = films((1..n).toList())

    /** A search that gives the films [which], in that order, as `film_1` and so on, saying it has [total]; more to come at [cursor]. */
    fun films(which: List<Int>, total: Int = which.size, cursor: String? = null) {
        val night = fixture("metadata/nightoflivingdead_hd.json")
        val rows = which.joinToString(",") { """{"identifier":"film_$it","title":"Film $it","licenseurl":"https://creativecommons.org/publicdomain/mark/1.0/"}""" }
        search = """{"items":[$rows],"count":${which.size},"total":$total${cursor?.let { ""","cursor":"$it"""" } ?: ""}}"""
        which.forEach { metadata["film_$it"] = night.replace("tt0063350", "tt90000%02d".format(it)) }
    }

    fun metadataFetches(identifier: String) = requests.count { it.url.encodedPath == "/metadata/$identifier" }
}

fun tempDataDir(): Path = Files.createTempDirectory("couchdog-archive-test")

fun testConfig(dir: Path, maxTitles: Int = 500) = Config(
    dataDir = dir, archiveBase = "https://archive.test", maxTitles = maxTitles,
    wikidataSparql = "https://wikidata.test/sparql",
)

/**
 * Wikidata, made up, answering the connector's SPARQL: series by exact name, by IMDb id, their details, and whether an
 * episode is part of a series. It doesn't filter by class itself, so the connector's own checks are what's tested.
 */
class FakeWikidata {
    class S(
        val q: String, val labels: List<String>, val imdb: String?, val tmdb: String? = null, val tvdb: String? = null,
        val start: Int? = null, val end: Int? = null, val minutes: Int? = null, val desc: String? = null,
        val classes: List<String> = listOf("Q5398426"), val bad: Boolean = false, val langs: List<String> = listOf("en", "eng", "English"),
    )
    val series = mutableListOf(
        S("Q101", listOf("The Cisco Kid"), "tt0042093", "4001", "70001", 1950, 1956, desc = "American western television series"),
        S("Q102", listOf("Dragon Patrol"), "tt9100001", "4002", "70002", 1960, 1961),
        S("Q103", listOf("Dragon Patrol"), "tt9100002", "4003", "70003", 1960, 1962),
        S("Q104", listOf("Mystery Theatre"), "tt9100004", "4004", "70004", 1951, 1952),
        S("Q105", listOf("Highway Patrol"), "tt0047734", "4005", "70005", 1955, 1959),
        S("Q862187", listOf("Bonanza", "Ponderosa"), "tt0052451", "1018", "73378", 1959, 1973, minutes = 50, desc = "1959-1973 American western television series"),
        S("Q2570112", listOf("Sherlock Holmes"), "tt0046642", "6560", "73529", 1954, 1955, desc = "1954 television series"),
        S("Q2278328", listOf("Sherlock Holmes"), "tt0271927", null, null, 1967, 1968),
        S("Q3481944", listOf("Sherlock Holmes"), "tt0163492", "23027", "71976", 1965, 1968),
        S("Q7687942", listOf("Tate"), "tt0053545", "14457", "77506", 1960, 1960, minutes = 30),
        S("Q201", listOf("Ghost Squad"), "tt0054529", null, null, 1961, 1964),
        S("Q202", listOf("Ghost Squad"), "tt9200002"),
        // Stargate Universe's "Air", a three-part episode, and Bender's Big Score, a film that's also a four-part episode.
        S("Q862245", listOf("Air"), "tt1394933", start = 2009, classes = listOf("Q50062923")),
        S("Q792734", listOf("Bender's Big Score"), "tt0471711", start = 2007, classes = listOf("Q202866", "Q50914552"), bad = true),
    )
    /** Episode IMDb ids, with the series' they're part of (P179). */
    val partOf = mutableMapOf("tt9900001" to "tt0053545")
    val asked = CopyOnWriteArrayList<String>()

    fun sparql(query: String): String {
        asked += query.lineSequence().firstOrNull { it.trim().startsWith("#") }?.trim() ?: "query"
        if (query.trimStart().startsWith("ASK")) {
            val ids = Regex(""""(tt\d+)"""").findAll(query).map { it.groupValues[1] }.toList()
            return """{"boolean":${partOf[ids[0]] == ids[1]}}"""
        }
        fun binding(vararg kv: Pair<String, String?>) = kv.filter { it.second != null }.joinToString(",", "{", "}") { (k, v) ->
            val type = if (k == "item" || k == "class" || k == "bad") "uri" else "literal"
            val value = if (type == "uri") "http://www.wikidata.org/entity/$v" else v!!.replace("\"", "\\\"")
            """"$k":{"type":"$type","value":"$value"}"""
        }
        val rows = when {
            "# candidates by name" in query -> {
                val name = Regex("""VALUES \?n \{ "([^"]*)"@en""").find(query)!!.groupValues[1]
                series.filter { name in it.labels }.map { binding("item" to it.q) }
            }
            "# candidates by imdb" in query -> {
                val id = Regex("""wdt:P345 "(tt\d+)"""").find(query)!!.groupValues[1]
                series.filter { it.imdb == id }.map { binding("item" to it.q) }
            }
            "# details" in query -> {
                val qs = Regex("""wd:(Q\d+)""").findAll(query.substringBefore("}")).map { it.groupValues[1] }.toSet()
                series.filter { it.q in qs }.flatMap { s ->
                    s.classes.map { binding("item" to s.q, "class" to it) } +
                        s.labels.map { binding("item" to s.q, "label" to it) } +
                        s.langs.map { binding("item" to s.q, "lang" to it) } +
                        listOf(
                            binding("item" to s.q, "imdb" to s.imdb), binding("item" to s.q, "tmdb" to s.tmdb), binding("item" to s.q, "tvdb" to s.tvdb),
                            binding("item" to s.q, "start" to s.start?.let { "$it-01-01T00:00:00Z" }), binding("item" to s.q, "end" to s.end?.let { "$it-12-31T00:00:00Z" }),
                            binding("item" to s.q, "minutes" to s.minutes?.toString()), binding("item" to s.q, "desc" to s.desc),
                            binding("item" to s.q, "bad" to if (s.bad) "Q11424" else null),
                        )
                }
            }
            else -> emptyList()
        }
        return """{"results":{"bindings":[${rows.joinToString(",")}]}}"""
    }
}

/** How long the archive was asked to wait, in the tests that back off; nobody waits. */
val waited = CopyOnWriteArrayList<java.time.Duration>()

/** A Couchdog that takes events: answers in turn from [answers] (the last one again once they run out), and keeps what it was sent. */
class FakeCouchdog(vararg answers: Pair<Int, String>) {
    private val queue = ArrayDeque(answers.toList())
    val received = CopyOnWriteArrayList<HttpRequestData>()
    val bodies = CopyOnWriteArrayList<String>()

    val client = HttpClient(MockEngine { request ->
        received += request
        bodies += String(request.body.toByteArray())
        val (status, body) = if (queue.size > 1) queue.removeFirst() else queue.first()
        respond(body, HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
    }) { expectSuccess = false }
}

private suspend fun io.ktor.http.content.OutgoingContent.toByteArray(): ByteArray = when (this) {
    is io.ktor.http.content.OutgoingContent.ByteArrayContent -> bytes()
    is io.ktor.http.content.TextContent -> text.toByteArray()
    else -> ByteArray(0)
}

fun connector(
    dir: Path = tempDataDir(),
    archive: FakeArchive = FakeArchive(),
    couchdog: FakeCouchdog = FakeCouchdog(200 to """{"taken":0}"""),
    clock: TestClock = TestClock(),
    maxTitles: Int = 500,
    config: Config = testConfig(dir, maxTitles),
    data: DataDir = DataDir(dir),
    housekeeping: java.time.Duration = java.time.Duration.ofMinutes(1),
    selfUpdate: app.couchdog.archive.update.SelfUpdate? = null,
) = Connector(
    config, archive.client, { couchdog.client }, clock, data = data,
    deliveryTick = java.time.Duration.ofMillis(20), housekeepingTick = housekeeping, archiveWait = { waited += it },
    wikidataWait = { }, selfUpdate = selfUpdate,
)

/** Writes a catalogue of [count] made-up films (ids 1 to [count]) into [dir], as a read would have left it. */
fun seedCatalogue(dir: Path, count: Int) {
    val films = (1..count).map { i ->
        Film(
            id = i, imdb = "tt${9_000_000 + i}", identifier = "film_$i", file = "film_$i.mp4", name = "Film $i",
            version = "v$i", licence = "https://creativecommons.org/publicdomain/mark/1.0/", credit = "Film $i", addedAt = "2026-12-01T00:00:00Z",
        )
    }
    val ids = films.joinToString(",", "{", "}") { """"${it.imdb}":{"id":${it.id},"addedAt":"${it.addedAt}"}""" }
    Files.writeString(dir.resolve(Catalogue.IDS), """{"next":${count + 1},"titles":$ids}""")
    Files.writeString(dir.resolve(Catalogue.CATALOGUE), json.encodeToString(kotlinx.serialization.json.buildJsonObject {
        put("readAt", kotlinx.serialization.json.JsonPrimitive("2026-12-01T00:00:00Z"))
        put("films", json.encodeToJsonElement(films))
    }))
}

/** A data folder whose writes of [failing] fail, as a full or read-only disk would. */
class FailingDataDir(root: Path, failing: Set<String>) : DataDir(root) {
    val failing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().also { it += failing }

    override fun write(name: String, text: String, private: Boolean) {
        if (name in failing) throw java.io.IOException("No space left on device")
        super.write(name, text, private)
    }
}
