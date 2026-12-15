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
    /** HEAD answers by download path: a status and a `Retry-After`. */
    val heads = mutableMapOf<String, Pair<Int, String?>>()
    /** The scrape API answers only its first page, with no cursor (a short answer). */
    var short = false
    /** How many requests are answered 429 (with `Retry-After: 7`) before the rest are answered. */
    var busy = 0

    val client = HttpClient(MockEngine { request -> answer(request) }) { expectSuccess = false }

    private fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData {
        requests += request
        if (down) return respond("", HttpStatusCode.ServiceUnavailable)
        if (busy > 0) {
            busy--
            return respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "7"))
        }
        val path = request.url.encodedPath
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        return when {
            path == "/services/search/v1/scrape" -> {
                val page = if (request.url.parameters["cursor"] == "PAGE2") "scrape-2.json" else "scrape-1.json"
                var text = fixture(page)
                unlisted.forEach { id -> text = text.replace(Regex("""\s*\{"identifier":"$id"[^}]*},?"""), "") }
                if (short) {
                    val first = Regex("""\{"identifier":"night_of_the_living_dead"[^}]*}""").find(text)!!.value
                    text = "{\"items\":[$first],\"count\":1}"
                }
                respond(text, HttpStatusCode.OK, json)
            }
            path.startsWith("/metadata/") -> {
                val id = path.removePrefix("/metadata/")
                val text = metadata[id] ?: runCatching { fixture("metadata/$id.json") }.getOrNull() ?: "{}"
                respond(text, HttpStatusCode.OK, json)
            }
            path.startsWith("/download/") && request.method == HttpMethod.Head -> {
                val (status, retryAfter) = heads[path] ?: ((if (path in gone) 404 else 200) to null)
                respond("", HttpStatusCode.fromValue(status), retryAfter?.let { headersOf(HttpHeaders.RetryAfter, it) } ?: headersOf())
            }
            else -> respond("", HttpStatusCode.NotFound)
        }
    }

    fun metadataFetches(identifier: String) = requests.count { it.url.encodedPath == "/metadata/$identifier" }
}

fun tempDataDir(): Path = Files.createTempDirectory("couchdog-archive-test")

fun testConfig(dir: Path, maxTitles: Int = 500) = Config(dataDir = dir, archiveBase = "https://archive.test", maxTitles = maxTitles)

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
) = Connector(
    config, archive.client, { couchdog.client }, clock, data = data,
    deliveryTick = java.time.Duration.ofMillis(20), housekeepingTick = housekeeping, archiveWait = { waited += it },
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
