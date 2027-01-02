package app.couchdog.archive

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostedTest {
    private val clock = TestClock()

    private fun hosted(forwarding: Boolean = true, couchdog: FakeCouchdog = FakeCouchdog(200 to """{"taken":0}""")): Connector {
        val dir = tempDataDir()
        return connector(dir, couchdog = couchdog, clock = clock, config = testConfig(dir).copy(hosted = true, behindForwarding = forwarding))
    }

    private fun api(c: Connector = hosted(), block: suspend ApplicationTestBuilder.(Connector) -> Unit) = testApplication {
        application { connector(c) }
        block(c)
    }

    private class Visit(val code: String, val cookie: String?, val page: String, val status: Int)

    /** Opens the page as a visitor at [from], with the cookie of an earlier visit if any. */
    private suspend fun ApplicationTestBuilder.visit(from: String = "198.51.100.7", cookie: String? = null, proto: String = "https", fetch: Map<String, String> = emptyMap()): Visit {
        val r = client.get("/") {
            header("X-Forwarded-For", from)
            header("X-Forwarded-Proto", proto)
            cookie?.let { header(HttpHeaders.Cookie, it) }
            fetch.forEach { (k, v) -> header(k, v) }
        }
        val page = r.bodyAsText()
        val code = Regex("""data-code="(\d{6})"""").find(page)?.groupValues?.get(1).orEmpty()
        return Visit(code, r.headers[HttpHeaders.SetCookie], page, r.status.value)
    }

    private fun cookieOf(setCookie: String?) = setCookie!!.substringBefore(';')

    private fun pairBody(code: String, instance: String = "couchdog-${UUID.randomUUID()}", address: String = "http://192.0.2.10:8787", adopt: Boolean = false, revision: Int = 6) =
        """{"code":"$code","couchdog":{"instance":"$instance","address":"$address"},"revision":$revision,"eventsToken":"${"e".repeat(40)}",
           "sources":[{"key":"films","sourceId":"archive"${if (adopt) ""","adopt":true""" else ""}}],"space":{"kind":"library","roots":["/data/movies"]}}"""

    private suspend fun HttpClient.pair(body: String, from: String = "198.51.100.7") = post("/couchdog/pair") {
        header("X-Forwarded-For", from)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpResponse.obj(): JsonObject = json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.str(k: String) = getValue(k).jsonPrimitive.content

    private class Paired(val token: String, val stream: String)

    private suspend fun ApplicationTestBuilder.paired(from: String = "198.51.100.7", instance: String = "couchdog-${UUID.randomUUID()}"): Paired {
        val answer = client.pair(pairBody(visit(from).code, instance), from).obj()
        return Paired(answer.str("token"), answer["sources"]!!.jsonArray[0].jsonObject.str("stream"))
    }

    private suspend fun ApplicationTestBuilder.read(path: String, token: String) =
        client.get("/couchdog/v1/sources/archive/$path") { header(HttpHeaders.Authorization, "Bearer $token") }

    @Test
    fun `its handshake says Couchdog reads its events, that it gives a code on request, and nothing of updating itself`() = api { c ->
        val h = client.get("/couchdog/source").obj()
        assertEquals("11", h.str("revision"))
        assertEquals("true", h.getValue("pairing").jsonObject.str("on_request"), "revision 8: a code for the Couchdog that asks")
        assertEquals("read", h.str("events"))
        assertNull(h["update"])
        assertEquals(0, c.pairings.codesShown, "no code in the log: each visitor's is on the page")
        assertEquals("/", h.getValue("pairing").jsonObject.str("page"), "the page is on the address Couchdog calls, the public one")
    }

    @Test
    fun `each visitor gets a code of their own, kept for their visit, and nothing of other households`() = api { _ ->
        val first = visit("198.51.100.7")
        assertEquals(200, first.status)
        assertTrue(showsCode(first.page, first.code))
        assertTrue(PRIVACY in first.page, "it says it keeps no play log")
        assertFalse("Paired with" in first.page)
        val again = visit("198.51.100.7", cookie = cookieOf(first.cookie))
        assertEquals(first.code, again.code, "the same visit keeps its code")
        val other = visit("203.0.113.9")
        assertNotEquals(first.code, other.code)
    }

    /** The apps, and the web app from another site's page, load them from here with no pairing: never counted against an address. */
    @Test
    fun `it serves its titles' pictures to any page, however many`() = api { c ->
        val address = c.described.of("tt1254207", "Big Buck Bunny", 2008, null).poster!!.substringAfter("/pictures/")
        repeat(60) {
            val r = client.get("/pictures/$address") {
                header("X-Forwarded-For", "198.51.100.7")
                header(HttpHeaders.Origin, "https://couchdog.example")
                header("Sec-Fetch-Dest", "image")
                header("Sec-Fetch-Mode", "cors")
                header("Sec-Fetch-Site", "cross-site")
            }
            assertEquals(200, r.status.value)
            assertEquals("*", r.headers[HttpHeaders.AccessControlAllowOrigin])
            assertNull(r.headers[HttpHeaders.SetCookie])
        }
        assertEquals(200, visit().status, "its codes are as they were")
        assertEquals(200, client.get("/pictures").status.value)
    }

    /** Asks for a code as a Couchdog at [from] does (revision 8). */
    private suspend fun ApplicationTestBuilder.askCode(
        from: String = "198.51.100.7", body: String = """{"revision":8}""", type: ContentType? = ContentType.Application.Json,
        headers: Map<String, String> = emptyMap(),
    ) =
        client.post("/couchdog/pair/code") {
            header("X-Forwarded-For", from)
            type?.let { contentType(it) }
            headers.forEach { (k, v) -> header(k, v) }
            setBody(body)
        }

    @Test
    fun `a Couchdog that asks is given a code of its own, which pairs once`() = api { c ->
        val asked = askCode()
        assertEquals(200, asked.status.value, asked.bodyAsText())
        assertNull(asked.headers[HttpHeaders.AccessControlAllowOrigin], "no page on another site reads it")
        assertEquals("no-store", asked.headers[HttpHeaders.CacheControl])
        val answer = asked.obj()
        val code = answer.str("code")
        assertTrue(Regex("\\d{6}").matches(code), code)
        assertEquals(clock.instant().plus(Pairings.CODE_LIFE).wire(), answer.str("until"), "good for 10 minutes, as a visit's")
        assertNotEquals(code, askCode().obj().str("code"), "each ask gets a code of its own")
        assertNotEquals(code, visit().code, "and a visit another")
        assertEquals(200, client.pair(pairBody(code)).status.value)
        assertEquals("wrong_code", client.pair(pairBody(code)).obj().str("error"), "used once")
        assertEquals(1, c.pairings.count)
    }

    @Test
    fun `a code is given only to a request of JSON, with revision 8 or later`() = api { _ ->
        // What a page on another site can send without the browser asking first: refused, and no code is made.
        for (type in listOf(ContentType.Text.Plain, ContentType.Application.FormUrlEncoded, null)) {
            val refused = askCode(type = type)
            assertEquals(400, refused.status.value, "$type")
            assertEquals("bad_request", refused.obj().str("error"))
        }
        assertEquals(400, askCode(body = """{"revision":7}""").status.value, "a Couchdog before revision 8 never asks")
        assertEquals(400, askCode(body = "{}").status.value)
        assertEquals(400, askCode(body = "not json").status.value)
        repeat(Pairings.CODES_AN_HOUR) { assertEquals(200, askCode().status.value, "none of those counted against the address") }
    }

    @Test
    fun `a code is never given to what a browser sends for a page, whatever is in front of the connector`() = api { _ ->
        for (marks in listOf(
            mapOf(HttpHeaders.Origin to "https://another.example"),
            mapOf("Sec-Fetch-Site" to "cross-site", "Sec-Fetch-Mode" to "cors"),
            mapOf("Sec-Fetch-Site" to "same-origin"),
        )) {
            val refused = askCode(headers = marks)
            assertEquals(400, refused.status.value, "$marks")
            assertFalse("\"code\"" in refused.bodyAsText(), "$marks")
        }
        // Nor does it answer a preflight that would let a page send JSON.
        val preflight = client.options("/couchdog/pair/code") {
            header(HttpHeaders.Origin, "https://another.example")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "content-type")
        }
        assertTrue(preflight.headers.names().none { it.startsWith("Access-Control-Allow", ignoreCase = true) }, preflight.headers.toString())
        repeat(Pairings.CODES_AN_HOUR) { assertEquals(200, askCode().status.value, "none of those counted against the address") }
    }

    @Test
    fun `its page makes a code only for a visit, and can't be framed`() = api { _ ->
        // An image, frame or script another site loads: no code, so no other site spends a visitor's count.
        for (load in listOf(
            mapOf("Sec-Fetch-Dest" to "image", "Sec-Fetch-Mode" to "no-cors"),
            mapOf("Sec-Fetch-Dest" to "iframe", "Sec-Fetch-Mode" to "navigate"),
            mapOf("Sec-Fetch-Dest" to "script", "Sec-Fetch-Mode" to "no-cors"),
        )) {
            repeat(Pairings.CODES_AN_HOUR + 1) {
                val v = visit(fetch = load)
                assertEquals(200, v.status, "$load")
                assertEquals("", v.code, "$load")
                assertNull(v.cookie, "$load")
            }
        }
        val visited = visit(fetch = mapOf("Sec-Fetch-Dest" to "document", "Sec-Fetch-Mode" to "navigate", "Sec-Fetch-Site" to "none"))
        assertEquals(6, visited.code.length, "a visit is given one, none of those loads counted")
        assertEquals(6, visit().code.length, "as is a request without them (an older browser)")
        val r = client.get("/") { header("X-Forwarded-For", "198.51.100.7") }
        assertEquals("frame-ancestors 'none'", r.headers["Content-Security-Policy"])
        assertEquals("DENY", r.headers["X-Frame-Options"])
    }

    /** As a browser sends the page's own script's request. */
    private val update = mapOf(PAGE_UPDATE to "1", "Sec-Fetch-Dest" to "empty", "Sec-Fetch-Mode" to "cors", "Sec-Fetch-Site" to "same-origin")

    @Test
    fun `its page updates itself with the code it has, and is never given another`() = api { _ ->
        val opened = visit()
        val cookie = cookieOf(opened.cookie)
        repeat(Pairings.CODES_AN_HOUR * 2) {
            val again = visit(cookie = cookie, fetch = update)
            assertEquals(opened.code, again.code)
            assertNull(again.cookie)
            assertTrue("id=\"status\"" in again.page)
        }
        clock.advance(540)
        assertTrue("New code in 1 min" in visit(cookie = cookie, fetch = update).page)
        clock.advance(60)
        val late = visit(cookie = cookie, fetch = update)
        assertEquals("" to null, late.code to late.cookie)
        assertTrue("id=\"gone\"" in late.page, late.page)
        assertNotEquals(opened.code, visit(cookie = cookie).code, "opened again, it gives a new one")

        val used = visit()
        assertEquals(200, client.post("/couchdog/pair") { header("X-Forwarded-For", "198.51.100.7"); setBody(pairBody(used.code)) }.status.value)
        assertTrue("id=\"gone\"" in visit(cookie = cookieOf(used.cookie), fetch = update).page, "a used code no longer works")
    }

    @Test
    fun `no other site, and no one without a visit, is given a code by asking as its page does`() = api { _ ->
        val cookie = cookieOf(visit().cookie)
        for (site in listOf("cross-site", "same-site", "none")) {
            val v = visit(cookie = cookie, fetch = update + ("Sec-Fetch-Site" to site))
            assertEquals("" to null, v.code to v.cookie, site)
        }
        repeat(Pairings.CODES_AN_HOUR * 2) {
            val v = visit(fetch = update)
            assertEquals("" to null, v.code to v.cookie)
        }
        assertEquals(6, visit().code.length, "none of them counted")
    }

    @Test
    fun `its page says to type its address, as Couchdog finds only what's at home`() = api { _ ->
        val page = visit().page
        assertTrue(WHERE_HOSTED in page)
        assertFalse(WHERE in page)
    }

    @Test
    fun `asking for codes counts against the address as visits do`() = api { _ ->
        repeat(Pairings.CODES_AN_HOUR / 2) { askCode(); visit() }
        val tooMany = askCode()
        assertEquals(429, tooMany.status.value)
        assertEquals("too_many", tooMany.obj().str("error"))
        assertEquals("3600", tooMany.headers[HttpHeaders.RetryAfter])
        assertEquals(429, visit().status, "the page counts them too")
        assertEquals(200, askCode(from = "203.0.113.9").status.value, "another address is another visitor")
    }

    @Test
    fun `when it holds as many codes as it takes, asking says so`() = api { c ->
        repeat(Pairings.MAX_CODES) { i -> c.pairings.visitorCode(null, "visitor-$i") }
        val full = askCode()
        assertEquals(503, full.status.value)
        assertEquals("not_ready", full.obj().str("error"))
    }

    @Test
    fun `behind the proxy, the cookie is Secure only when the visitor came over https`() = api { _ ->
        assertTrue("; Secure" in visit(proto = "https").cookie!!)
        assertFalse("; Secure" in visit(from = "203.0.113.9", proto = "http").cookie!!)
    }

    @Test
    fun `an address is given 10 codes an hour`() = api { _ ->
        repeat(Pairings.CODES_AN_HOUR) { assertEquals(200, visit("198.51.100.7").status) }
        assertEquals(429, visit("198.51.100.7").status)
        assertEquals(200, visit("203.0.113.9").status, "another address is another visitor")
        clock.advance(3601)
        assertEquals(200, visit("198.51.100.7").status)
    }

    @Test
    fun `a pairing's address isn't checked, a code pairs once, and the same request again gets its answer again`() = api { c ->
        val code = visit().code
        // Neither the address the request came from nor a name that resolves to it.
        val body = pairBody(code, address = "http://192.0.2.200:8787")
        val first = client.pair(body)
        assertEquals(200, first.status.value, first.bodyAsText())
        assertEquals(first.bodyAsText(), client.pair(body).bodyAsText(), "an answer that was lost is given again")
        assertEquals("wrong_code", client.pair(pairBody(code)).obj().str("error"), "a code is used once")
        assertEquals(1, c.pairings.count)
    }

    @Test
    fun `wrong codes are counted by address`() = api { _ ->
        visit()
        repeat(Pairings.MAX_WRONG_AN_HOUR) { assertEquals("wrong_code", client.pair(pairBody("000000"), from = "198.51.100.66").obj().str("error")) }
        assertEquals("too_many", client.pair(pairBody("000000"), from = "198.51.100.66").obj().str("error"))
        assertEquals(200, client.pair(pairBody(visit("203.0.113.9").code), from = "203.0.113.9").status.value, "another address may still pair")
    }

    @Test
    fun `households are kept apart`() = api { c ->
        val a = paired("198.51.100.7")
        val b = paired("203.0.113.9")
        assertEquals(409, read("events?stream=${b.stream}", a.token).status.value, "A can't read B's stream with its own token")
        assertEquals("unknown_stream", read("events?stream=${b.stream}", a.token).obj().str("error"))
        c.pairings.byToken(a.token)!!.let { c.pairings.write(it.streams.getValue("films"), "test") }
        assertEquals(1, read("events?stream=${a.stream}", a.token).obj()["events"]!!.jsonArray.size)
        assertEquals(0, read("events?stream=${b.stream}", b.token).obj()["events"]!!.jsonArray.size, "A's test event isn't B's")
        val health = read("health", a.token).obj()
        assertEquals(setOf(a.stream), health.getValue("eventsSent").jsonObject.keys, "A's health names A's stream alone")
        assertEquals(204, client.delete("/couchdog/pair") { header(HttpHeaders.Authorization, "Bearer ${a.token}") }.status.value)
        assertEquals(401, read("health", a.token).status.value)
        assertEquals(200, read("health", b.token).status.value, "unpairing A leaves B")
    }

    @Test
    fun `pairing again with another household's instance never ends that household's pairing`() = api { c ->
        val a = paired("198.51.100.7", instance = "couchdog-a")
        val again = client.pair(pairBody(visit("203.0.113.9").code, instance = "couchdog-a", adopt = true), from = "203.0.113.9")
        assertEquals(200, again.status.value, again.bodyAsText())
        assertEquals(200, read("health", a.token).status.value)
        assertEquals(2, c.pairings.count)
    }

    @Test
    fun `Couchdog reads its events, so none is sent, its events reach Couchdog, and gone says from where`() = runBlocking {
        val couchdog = FakeCouchdog(200 to """{"taken":0}""")
        val c = hosted(couchdog = couchdog)
        testApplication {
            application { connector(c) }
            val p = paired()
            c.pairings.write("films", (1..3).map { "playable_changed" to it })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            c.start(scope)
            delay(200)
            scope.cancel()
            assertTrue(couchdog.received.isEmpty(), "nothing is sent")
            assertEquals("true", read("health", p.token).obj().str("reachesCouchdog"))
            clock.advance(8 * 24 * 3600L)
            c.pairings.write("films", listOf("playable_changed" to 1))
            val gone = read("events?stream=${p.stream}&after=0", p.token).obj()
            assertEquals("gone", gone.str("error"))
            val from = gone.getValue("from").jsonPrimitive.long
            assertTrue(from > 3, "the events written before were let go")
            val kept = read("events?stream=${p.stream}&after=${from - 1}", p.token).obj()["events"]!!.jsonArray
            assertEquals(from, kept.first().jsonObject.getValue("seq").jsonPrimitive.long, "reading on from it, nothing is gone")
        }
    }

    @Test
    fun `a pairing no call has used for 30 days is forgotten, one in use is kept`() = api { c ->
        val used = paired("198.51.100.7")
        val unused = paired("203.0.113.9")
        clock.advance(20 * 24 * 3600L)
        assertEquals(200, read("health", used.token).status.value)
        clock.advance(11 * 24 * 3600L)
        c.pairings.forgetUnused()
        assertEquals(200, read("health", used.token).status.value)
        assertEquals(401, read("health", unused.token).status.value)
        assertEquals(1, c.pairings.count)
    }

    @Test
    fun `when it holds as many codes as it takes, the page says so`() {
        val c = hosted()
        repeat(Pairings.MAX_CODES) { i -> assertIs<Pairings.Visit.Code>(c.pairings.visitorCode(null, "visitor-$i")) }
        assertEquals(Pairings.Visit.Full, c.pairings.visitorCode(null, "one more"))
        clock.advance(Pairings.CODE_LIFE.seconds)
        assertIs<Pairings.Visit.Code>(c.pairings.visitorCode(null, "one more"), "expired codes make room")
    }

    @Test
    fun `without the proxy setting, a forwarded address isn't believed`() = api(hosted(forwarding = false)) { _ ->
        repeat(Pairings.CODES_AN_HOUR) { i -> assertEquals(200, visit("198.51.100.$i").status) }
        assertEquals(429, visit("198.51.100.200").status, "every request is from the same socket")
    }

    @Test
    fun `a Couchdog before revision 6 isn't paired, and the code isn't used`() = api { _ ->
        val code = visit().code
        val refused = client.pair(pairBody(code, revision = 5))
        assertEquals(400, refused.status.value)
        assertTrue("revision 6" in refused.obj().str("said"))
        assertEquals(200, client.pair(pairBody(code)).status.value)
    }

    @Test
    fun `an IPv6 network's addresses share one limit`() = api { _ ->
        repeat(Pairings.CODES_AN_HOUR) { i -> assertEquals(200, visit("2001:db8:1:2::${i + 1}").status) }
        assertEquals(429, visit("2001:db8:1:2:ffff::1").status, "the same /64")
        assertEquals(200, visit("2001:db8:1:3::1").status, "another /64")
    }

    @Test
    fun `one network holds only so many pairings`() {
        val c = hosted()
        repeat(Pairings.MAX_PAIRINGS_PER_NETWORK) { i ->
            if (i > 0 && i % Pairings.CODES_AN_HOUR == 0) clock.advance(3601)
            val code = assertIs<Pairings.Visit.Code>(c.pairings.visitorCode(null, "198.51.100.7")).code
            assertEquals(200, c.pairings.pair(pairBody(code), "198.51.100.7").status)
        }
        clock.advance(3601)
        val code = assertIs<Pairings.Visit.Code>(c.pairings.visitorCode(null, "198.51.100.7")).code
        assertEquals(429, c.pairings.pair(pairBody(code), "198.51.100.7").status)
        val other = assertIs<Pairings.Visit.Code>(c.pairings.visitorCode(null, "203.0.113.9")).code
        assertEquals(200, c.pairings.pair(pairBody(other), "203.0.113.9").status, "another network may still pair")
    }

    @Test
    fun `forwarded headers are believed only from a proxy beside it, and only with the setting`() {
        assertEquals("198.51.100.7" to "https", forwardedFrom("127.0.0.1", "http", "203.0.113.1, 198.51.100.7", "https", trusted = true), "the last entry, the proxy's own")
        assertEquals("10.0.0.5" to "https", forwardedFrom("10.0.0.5", "http", null, "https", trusted = true))
        assertEquals("203.0.113.50" to "http", forwardedFrom("203.0.113.50", "http", "198.51.100.7", "https", trusted = true), "a stranger reaching the port itself")
        assertEquals("127.0.0.1" to "http", forwardedFrom("127.0.0.1", "http", "198.51.100.7", "https", trusted = false))
    }

    @Test
    fun `nothing is ever due to be sent on a pairing made to be read`() = api { c ->
        paired()
        c.pairings.write("films", listOf("playable_changed" to 1))
        assertTrue(c.pairings.due().isEmpty())
    }

    @Test
    fun `a play that finds its file gone writes nothing any household can read`() = runBlocking {
        val archive = FakeArchive()
        val dir = tempDataDir()
        val c = connector(dir, archive = archive, clock = clock, config = testConfig(dir).copy(hosted = true))
        c.catalogue.read()
        testApplication {
            application { connector(c) }
            val p = paired()
            val before = read("events?stream=${p.stream}", p.token).obj()["events"]!!.jsonArray.size
            val film = c.catalogue.films.first()
            archive.gone += java.net.URI(Rules.downloadUrl("https://archive.test", film.identifier, film.file)).rawPath
            assertEquals(404, read("titles/${film.id}/play", p.token).status.value)
            assertEquals(before, read("events?stream=${p.stream}", p.token).obj()["events"]!!.jsonArray.size)
        }
    }

    @Test
    fun `a wider network has five times a network's codes`() = api { _ ->
        repeat(Pairings.WIDER) { n -> repeat(Pairings.CODES_AN_HOUR) { i -> assertEquals(200, visit("2001:db8:7:$n::${i + 1}").status) } }
        assertEquals(429, visit("2001:db8:7:ff::1").status, "another /64 in the same /48")
        assertEquals(200, visit("2001:db8:8::1").status, "another /48")
    }

    @Test
    fun `counting many networks lets the oldest go, and never refuses a new one`() {
        val c = hosted()
        repeat(Pairings.MAX_NETWORKS + 1) { i -> c.pairings.pair(pairBody("000000"), "10.${i / 65536}.${(i / 256) % 256}.${i % 256}") }
        val code = assertIs<Pairings.Visit.Code>(c.pairings.visitorCode(null, "203.0.113.9")).code
        assertEquals(200, c.pairings.pair(pairBody(code), "203.0.113.9").status)
    }

    @Test
    fun `a day's first call marks a pairing used without writing the file there and then`() {
        val dir = tempDataDir()
        val c = connector(dir, clock = clock, config = testConfig(dir).copy(hosted = true))
        val code = assertIs<Pairings.Visit.Code>(c.pairings.visitorCode(null, "198.51.100.7")).code
        val token = (json.parseToJsonElement(c.pairings.pair(pairBody(code), "198.51.100.7").body!!) as JsonObject).str("token")
        val file = dir.resolve(Pairings.FILE)
        val written = java.nio.file.Files.getLastModifiedTime(file)
        val text = java.nio.file.Files.readString(file)
        clock.advance(24 * 3600L)
        assertNotNull(c.pairings.byToken(token))
        assertEquals(text, java.nio.file.Files.readString(file), "not written by the call")
        c.pairings.saveIfDirty()
        assertTrue(java.nio.file.Files.readString(file) != text || java.nio.file.Files.getLastModifiedTime(file) != written, "written by the next save")
    }
}
