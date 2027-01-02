package app.couchdog.archive

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import java.nio.file.Files
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ApiTest {
    private val eventsToken = "e".repeat(40)

    private fun api(c: Connector = connector(), read: Boolean = true, block: suspend ApplicationTestBuilder.(Connector) -> Unit) = testApplication {
        application { connector(c) }
        if (read) c.catalogue.read()
        block(c)
    }

    private fun pairBody(
        code: String,
        instance: String = "couchdog-1",
        sources: String = """[{"key":"films","sourceId":"archive"}]""",
        address: String = "http://127.0.0.1:8080",
    ) = """{"code":"$code","couchdog":{"instance":"$instance","address":"$address"},"eventsToken":"$eventsToken",
           "sources":$sources,"space":{"kind":"library","roots":["/data/movies"]}}"""

    private suspend fun HttpClient.pair(body: String) = post("/couchdog/pair") { contentType(ContentType.Application.Json); setBody(body) }

    private class Paired(val token: String, val stream: String)

    private suspend fun ApplicationTestBuilder.paired(c: Connector, instance: String = "couchdog-1"): Paired {
        val answer = client.pair(pairBody(c.pairings.currentCode().first, instance)).obj()
        return Paired(answer.str("token"), answer["sources"]!!.jsonArray[0].jsonObject.str("stream"))
    }

    private suspend fun HttpResponse.obj(): JsonObject = json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.str(k: String) = getValue(k).jsonPrimitive.content
    private suspend fun HttpResponse.error() = obj().str("error")

    private suspend fun ApplicationTestBuilder.read(path: String, token: String) = client.get("/couchdog/v1/sources/archive/$path") { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun ApplicationTestBuilder.act(path: String, token: String, key: String? = UUID.randomUUID().toString(), body: String = "", delete: Boolean = false) =
        if (delete) client.delete("/couchdog/v1/sources/archive/$path") { header(HttpHeaders.Authorization, "Bearer $token"); key?.let { header("Idempotency-Key", it) } }
        else client.post("/couchdog/v1/sources/archive/$path") {
            header(HttpHeaders.Authorization, "Bearer $token"); key?.let { header("Idempotency-Key", it) }
            if (body.isNotEmpty()) { contentType(ContentType.Application.Json); setBody(body) }
        }

    @Test
    fun `the handshake says it gives streams of films`() = api(read = false) { c ->
        val h = client.get("/couchdog/source").obj()
        assertEquals("[1]", h["protocol"].toString())
        assertEquals(11, h.getValue("revision").jsonPrimitive.int)
        assertNull(h["update"], "nothing said of its updates without them")
        assertEquals(c.instance, h.str("instance"))
        assertEquals("Internet Archive", h.str("name"))
        // Revision 5: its pairing page, on the address Couchdog calls (so no port or tls).
        assertEquals("""{"page":"/","said":"Open Internet Archive's page and enter the code it shows."}""", h["pairing"].toString())
        assertEquals(
            listOf(
                """{"key":"films","kind":"movie","name":"Movies","speed":"right_away","gives":"stream","pieces":["reads_ahead"],"setup":[]}""",
                """{"key":"shows","kind":"show","name":"Shows","speed":"right_away","gives":"stream","pieces":["reads_ahead"],"setup":[]}""",
            ),
            h["sources"]!!.jsonArray.map { it.toString() },
        )
        // The instance is kept for good.
        assertEquals(c.instance, Connector(c.config, FakeArchive().client, { FakeCouchdog().client }, TestClock()).instance)
    }

    @Test
    fun `run for a household, it gives no code to whoever asks, as its code is on its page`() = api { c ->
        val asked = client.post("/couchdog/pair/code") {
            contentType(ContentType.Application.Json)
            setBody("""{"revision":8}""")
        }
        assertEquals(404, asked.status.value)
        assertEquals(0, c.pairings.count)
    }

    @Test
    fun `pairing answers a token, a stream and no roots, and uses its code`() = api { c ->
        val code = c.pairings.currentCode().first
        val response = client.pair(pairBody(code))
        assertEquals(200, response.status.value)
        val answer = response.obj()
        assertTrue(answer.str("token").length >= 32)
        val source = answer["sources"]!!.jsonArray.single().jsonObject
        assertEquals("films", source.str("key"))
        assertTrue(source.str("stream").startsWith("films-"))
        assertEquals("[]", source["roots"].toString())
        assertEquals("2026-12-14T20:00:00Z", answer.str("pairedAt"))

        // The same request again (a lost answer) gets the same answer; any other use of the code is wrong.
        assertEquals(answer, client.pair(pairBody(code)).obj())
        assertNotEquals(code, c.pairings.currentCode().first)
        assertEquals("wrong_code", client.pair(pairBody(code, instance = "couchdog-2")).error())
        // The answer is kept, readable by its owner alone.
        assertTrue(c.data.read(Pairings.FILE)!!.contains(answer.str("token")))
        assertTrue(DataDir.isOwnerOnly(c.data.path(Pairings.FILE)))
    }

    @Test
    fun `pairing again from the same Couchdog replaces the old pairing`() = api { c ->
        val first = paired(c)
        val second = paired(c)
        assertEquals(401, read("titles", first.token).status.value)
        assertEquals(200, read("titles", second.token).status.value)
        assertNotEquals(first.stream, second.stream)
        assertEquals(1, c.pairings.count)
    }

    @Test
    fun `wrong codes count, and a new code comes after five`() = api(read = false) { c ->
        val code = c.pairings.currentCode().first
        val wrong = if (code == "000000") "111111" else "000000"
        repeat(4) { assertEquals(401, client.pair(pairBody(wrong)).status.value) }
        assertEquals(code, c.pairings.currentCode().first)
        // A request refused for anything but its code doesn't count.
        assertEquals("bad_request", client.pair("""{"code":"$wrong"}""").error())
        assertEquals(code, c.pairings.currentCode().first)
        assertEquals("wrong_code", client.pair(pairBody(wrong)).error())
        assertNotEquals(code, c.pairings.currentCode().first)
    }

    @Test
    fun `past 20 wrong codes in an hour it answers too_many`() = api(read = false) { c ->
        repeat(20) { client.pair(pairBody("999999".takeIf { it != c.pairings.currentCode().first } ?: "888888")) }
        val response = client.pair(pairBody(c.pairings.currentCode().first))
        assertEquals(429, response.status.value)
        assertEquals("too_many", response.error())
        assertEquals("3600", response.headers["Retry-After"])
    }

    @Test
    fun `a code lasts 10 minutes`() {
        val clock = TestClock()
        api(connector(clock = clock), read = false) { c ->
            val code = c.pairings.currentCode().first
            clock.advance(601)
            val response = client.pair(pairBody(code))
            assertEquals(410, response.status.value)
            assertEquals("code_expired", response.error())
        }
    }

    @Test
    fun `its page has its icon`() = api(read = false) { _ ->
        assertTrue("src=\"/icon.png\"" in client.get("/").bodyAsText())
        val icon = client.get("/icon.png")
        assertEquals(200, icon.status.value)
        assertEquals("image/png", icon.headers[HttpHeaders.ContentType])
    }

    @Test
    fun `pairing refuses sources it doesn't have and ids it can't adopt`() = api(read = false) { c ->
        val code = c.pairings.currentCode().first
        assertEquals("unknown_source", client.pair(pairBody(code, sources = """[{"key":"music","sourceId":"s"}]""")).error())
        assertEquals("cannot_adopt", client.pair(pairBody(code, sources = """[{"key":"films","sourceId":"archive","adopt":true}]""")).error())
        assertEquals("bad_request", client.pair(pairBody(code, address = "https://127.0.0.1")).error(), "https needs Couchdog's certificate")
        // None of those used the code; adopting the id it already has for that Couchdog is fine.
        assertEquals(200, client.pair(pairBody(code)).status.value)
        val again = client.pair(pairBody(c.pairings.currentCode().first, sources = """[{"key":"films","sourceId":"archive","adopt":true}]"""))
        assertEquals(200, again.status.value)
    }

    @Test
    fun `calls need the pairing's token for their source`() = api { c ->
        val p = paired(c)
        assertEquals("unauthorized", client.get("/couchdog/v1/sources/archive/titles").error())
        assertEquals("unauthorized", read("titles", "x".repeat(40)).error())
        val other = client.get("/couchdog/v1/sources/other/titles") { header(HttpHeaders.Authorization, "Bearer ${p.token}") }
        assertEquals(403, other.status.value)
        assertEquals("forbidden", other.error())
        assertEquals("application/json", other.contentType()?.withoutParameters().toString())
    }

    @Test
    fun `unpairing forgets the token`() = api { c ->
        val p = paired(c)
        assertEquals(204, client.delete("/couchdog/pair") { header(HttpHeaders.Authorization, "Bearer ${p.token}") }.status.value)
        assertEquals(401, read("titles", p.token).status.value)
        assertEquals(401, client.delete("/couchdog/pair") { header(HttpHeaders.Authorization, "Bearer ${p.token}") }.status.value)
        assertEquals(0, c.pairings.count)
    }

    @Test
    fun `titles come in pages in id order`() = api { c ->
        val p = paired(c)
        val first = read("titles?limit=1", p.token).obj()
        assertEquals(1, first["titles"]!!.jsonArray.single().jsonObject.getValue("id").jsonPrimitive.int)
        assertEquals(1, first.getValue("next").jsonPrimitive.int)
        val second = read("titles?after=1&limit=1", p.token).obj()
        assertEquals(2, second["titles"]!!.jsonArray.single().jsonObject.getValue("id").jsonPrimitive.int)
        assertEquals(2, second.getValue("next").jsonPrimitive.int)
        val last = read("titles?after=3&limit=5", p.token).obj()
        assertEquals(listOf(4), last["titles"]!!.jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.int })
        assertNull(last["next"])
        assertEquals("bad_request", read("titles?after=x", p.token).error())
    }

    @Test
    fun `a limit over 1000 is read as 1000`() {
        val dir = tempDataDir()
        seedCatalogue(dir, 1005)
        api(connector(dir), read = false) { c ->
            val p = paired(c)
            val page = read("titles?limit=5000", p.token).obj()
            assertEquals(1000, page["titles"]!!.jsonArray.size)
            assertEquals(1000, page.getValue("next").jsonPrimitive.int)
            assertEquals(5, read("titles?after=1000&limit=5000", p.token).obj()["titles"]!!.jsonArray.size)
            assertEquals(500, read("titles", p.token).obj()["titles"]!!.jsonArray.size, "500 by default")
        }
    }

    @Test
    fun `a title by its id, and titles by ids`() = api { c ->
        val p = paired(c)
        val title = read("titles/1", p.token).obj()
        assertEquals(mapOf("imdb" to "tt0063350", "tmdb" to "10331"), title["ids"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        assertEquals("false", title["wanted"].toString())
        assertEquals("true", title["hasFile"].toString())
        assertEquals("fedcba9876543210fedcba9876543210", title["playable"]!!.jsonObject.str("version"))
        assertEquals("not_found", read("titles/99", p.token).error())
        assertEquals("not_found", read("titles/abc", p.token).error())
        assertEquals("No such film here", read("titles/99", p.token).obj().str("said"), "its own words, not a generic 404")

        fun ids(o: String) = "titles?ids=" + o.encodeURLParameter()
        assertEquals(listOf(1), read(ids("""{"imdb":"tt0063350"}"""), p.token).obj()["titles"]!!.jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.int })
        assertEquals(listOf(1), read(ids("""{"tmdb":"10331","tvdb":"5"}"""), p.token).obj()["titles"]!!.jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.int })
        assertEquals("[]", read(ids("""{"anidb":"4471"}"""), p.token).obj()["titles"].toString())
        assertEquals("bad_request", read(ids("""[1]"""), p.token).error())
    }

    @Test
    fun `a play is the Archive's download address, credited, with its licence`() = api { c ->
        val p = paired(c)
        val friday = c.catalogue.films.first { it.imdb == "tt0032599" }
        val stream = read("titles/${friday.id}/play", p.token).obj()
        assertEquals("https://archive.test/download/his_girl_friday/films/His%20Girl%20Friday%20%281940%29.mp4", stream.str("url"))
        assertEquals("file", stream.str("form"))
        assertEquals("018837bbf6b64e293b608ce2e32b464fac676a6a", stream.str("version"))
        assertEquals(5_504_570, stream.getValue("lengthMs").jsonPrimitive.long)
        assertEquals(575_274_912, stream.getValue("sizeBytes").jsonPrimitive.long)
        assertEquals("https://creativecommons.org/licenses/by-sa/4.0/", stream.str("licence"))
        assertEquals("His Girl Friday (1940), Howard Hawks. CC BY-SA 4.0.", stream.str("credit"))
        assertNull(stream["expires"])
        assertNull(stream["expiresIn"])
        // Revision 3: the title's playable gives the same credit and licence as its Play.
        val playable = read("titles/${friday.id}", p.token).obj()["playable"]!!.jsonObject
        assertEquals(stream["credit"], playable["credit"])
        assertEquals(stream["licence"], playable["licence"])
        assertEquals(stream["version"], playable["version"])
        assertEquals("not_found", read("titles/99/play", p.token).error())
        // The fixtures hold an uploader's address and one in a creator field: neither ever reaches Couchdog.
        var everything = read("titles", p.token).bodyAsText()
        for (film in c.catalogue.films) everything += read("titles/${film.id}/play", p.token).bodyAsText()
        assertFalse("@" in everything, everything)
    }

    @Test
    fun `a busy or failing Archive is not_ready, passing its Retry-After on`() {
        val archive = FakeArchive()
        api(connector(archive = archive)) { c ->
            val p = paired(c)
            val friday = c.catalogue.films.first { it.imdb == "tt0032599" }
            val path = "/download/his_girl_friday/films/His%20Girl%20Friday%20%281940%29.mp4"
            archive.heads[path] = 429 to "120"
            val busy = read("titles/${friday.id}/play", p.token)
            assertEquals(503, busy.status.value)
            assertEquals("not_ready", busy.error())
            assertEquals("120", busy.headers["Retry-After"])
            archive.heads[path] = 503 to null
            assertEquals("not_ready", read("titles/${friday.id}/play", p.token).error())
            archive.heads[path] = 408 to null
            assertEquals("not_ready", read("titles/${friday.id}/play", p.token).error())
            // None of those drops the film.
            assertEquals("018837bbf6b64e293b608ce2e32b464fac676a6a", read("titles/${friday.id}", p.token).obj()["playable"]!!.jsonObject.str("version"))
            archive.heads.remove(path)
            assertEquals(200, read("titles/${friday.id}/play", p.token).status.value)
        }
    }

    @Test
    fun `a stream that no longer answers is not_found, and the film goes at the next read`() {
        val archive = FakeArchive()
        api(connector(archive = archive)) { c ->
            val p = paired(c)
            val friday = c.catalogue.films.first { it.imdb == "tt0032599" }
            archive.gone += "/download/his_girl_friday/films/His%20Girl%20Friday%20%281940%29.mp4"
            assertEquals("not_found", read("titles/${friday.id}/play", p.token).error())
            // At once: listed without a playable, and an event says so.
            val hidden = read("titles/${friday.id}", p.token).obj()
            assertNull(hidden["playable"])
            assertEquals("false", hidden["hasFile"].toString())
            assertEquals("not_found", read("titles/${friday.id}/play", p.token).error())
            suspend fun events() = read("events?stream=${p.stream}", p.token).obj()["events"]!!.jsonArray.map { it.jsonObject }.map { it.str("type") to it.getValue("title").jsonPrimitive.int }
            assertEquals(listOf("playable_changed" to friday.id), events())
            // At the next read it's gone: its only file is passed over.
            c.catalogue.read()
            assertEquals("not_found", read("titles/${friday.id}", p.token).error())
            assertEquals(listOf("playable_changed" to friday.id, "playable_changed" to friday.id), events())
        }
    }

    @Test
    fun `a new version of what a film plays is an event`() {
        val archive = FakeArchive()
        val clock = TestClock()
        api(connector(archive = archive, clock = clock)) { c ->
            val p = paired(c)
            archive.metadata["his_girl_friday"] = fixture("metadata/his_girl_friday.json").replace("018837bbf6b64e293b608ce2e32b464fac676a6a", "0000aaaa")
            clock.advance(8 * 24 * 3600L)
            c.catalogue.read()
            val events = read("events?stream=${p.stream}", p.token).obj()["events"]!!.jsonArray.map { it.jsonObject }
            assertEquals(1, events.size)
            assertEquals("playable_changed", events[0].str("type"))
            assertEquals(1L, events[0].getValue("seq").jsonPrimitive.long)
            assertEquals("0000aaaa", read("titles/${c.catalogue.films.first { it.imdb == "tt0032599" }.id}", p.token).obj()["playable"]!!.jsonObject.str("version"))
        }
    }

    @Test
    fun `a licence change alone, with the same file, is an event`() {
        val archive = FakeArchive()
        val clock = TestClock()
        api(connector(archive = archive, clock = clock)) { c ->
            val p = paired(c)
            val friday = c.catalogue.films.first { it.imdb == "tt0032599" }
            archive.metadata["his_girl_friday"] = fixture("metadata/his_girl_friday.json").replace("licenses/by-sa/4.0", "licenses/by/4.0")
            clock.advance(8 * 24 * 3600L)
            c.catalogue.read()
            val events = read("events?stream=${p.stream}", p.token).obj()["events"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("playable_changed" to friday.id), events.map { it.str("type") to it.getValue("title").jsonPrimitive.int })
            val playable = read("titles/${friday.id}", p.token).obj()["playable"]!!.jsonObject
            assertEquals(friday.version, playable.str("version"), "the same file")
            assertEquals("https://creativecommons.org/licenses/by/4.0/", playable.str("licence"))
        }
    }

    @Test
    fun `what a stream source doesn't do is unsupported, and films have no episodes`() = api { c ->
        val p = paired(c)
        assertEquals("bad_request", act("get", p.token, key = null, body = """{"ids":{"imdb":"tt0063350"}}""").error())
        assertEquals("bad_request", act("get", p.token, key = "k".repeat(65), body = """{"ids":{"imdb":"tt0063350"}}""").error())
        for (path in listOf("get", "stop", "downloads/control")) assertEquals("unsupported", act(path, p.token, body = """{"ids":{"imdb":"tt0063350"}}""").error(), path)
        assertEquals(501, act("titles/1", p.token, delete = true).status.value)
        for (path in listOf("disk", "imports?since=2026-12-01T00:00:00Z", "titles/1/files", "qualities", "recycle-bin")) {
            assertEquals("unsupported", read(path, p.token).error(), path)
        }
        for (path in listOf("titles/1/episodes", "episodes/5/show", "episodes/5/play")) assertEquals("not_found", read(path, p.token).error(), path)
        assertEquals("""{"upcoming":[]}""", read("upcoming?from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z", p.token).bodyAsText())
        assertEquals("bad_request", read("upcoming?from=soon&to=later", p.token).error())
    }

    @Test
    fun `the downloads piece's reads need no key, and are unsupported`() = api { c ->
        val p = paired(c)
        for (path in listOf("downloads/status", "downloads/progress", "downloads/describe")) {
            val r = act(path, p.token, key = null, body = """{"refs":[]}""")
            assertEquals(501, r.status.value, path)
            assertEquals("unsupported", r.error(), path)
        }
    }

    @Test
    fun `an unsupported action answers unsupported before its key is looked up`() = api { c ->
        val p = paired(c)
        assertEquals(200, act("events/test", p.token, key = "used-once").status.value)
        for (path in listOf("get", "stop")) assertEquals("unsupported", act(path, p.token, key = "used-once", body = """{"ids":{"imdb":"tt0063350"}}""").error(), path)
        assertEquals("unsupported", act("titles/1", p.token, key = "used-once", delete = true).error())
        // The key's first use is still answered as it was.
        assertEquals(200, act("events/test", p.token, key = "used-once").status.value)
        assertEquals(1, read("events?stream=${p.stream}", p.token).obj()["events"]!!.jsonArray.size)
    }

    @Test
    fun `a test event, read back, and its key's answer repeated`() = api { c ->
        val p = paired(c)
        val first = act("events/test", p.token, key = "key-1")
        assertEquals(200, first.status.value)
        assertEquals("Test event sent", first.obj().str("said"))
        assertEquals(200, act("events/test", p.token, key = "key-1").status.value)
        assertEquals("idempotency_conflict", act("events/test", p.token, key = "key-1", body = """{"other":true}""").error())
        val page = read("events?stream=${p.stream}&after=0", p.token).obj()
        val events = page["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, events.size, "the same key again did nothing more")
        assertEquals("test", events[0].str("type"))
        assertEquals("unknown_stream", read("events?stream=films-other", p.token).error())
        assertEquals(mapOf(p.stream to 1L), read("health", p.token).obj()["eventsSent"]!!.jsonObject.mapValues { it.value.jsonPrimitive.long })
    }

    @Test
    fun `events come in pages of 100, and old ones are gone`() {
        val clock = TestClock()
        api(connector(clock = clock), read = false) { c ->
            val p = paired(c)
            c.pairings.write("films", (1..150).map { "playable_changed" to it })
            val first = read("events?stream=${p.stream}", p.token).obj()
            assertEquals(100, first["events"]!!.jsonArray.size)
            assertEquals(100L, first.getValue("next").jsonPrimitive.long)
            assertEquals(50, read("events?stream=${p.stream}&after=100", p.token).obj()["events"]!!.jsonArray.size)
            clock.advance(8 * 24 * 3600L)
            c.pairings.write("films", listOf("playable_changed" to 1))
            val gone = read("events?stream=${p.stream}&after=0", p.token).obj()
            assertEquals("gone", gone.str("error"))
            // Revision 6: from the earliest still kept.
            assertEquals(151L, gone.getValue("from").jsonPrimitive.long)
            assertEquals(151L, read("events?stream=${p.stream}&after=150", p.token).obj()["events"]!!.jsonArray.single().jsonObject.getValue("seq").jsonPrimitive.long)
        }
    }

    @Test
    fun `the port stays 8789 where Couchdogs are already paired and PORT isn't set`() {
        val dir = tempDataDir()
        assertEquals(8810, Config.fromEnvironment(mapOf("DATA_DIR" to dir.toString())).port, "a new install")
        Files.writeString(dir.resolve(Pairings.FILE), """{"pairings":[]}""")
        assertEquals(8810, Config.fromEnvironment(mapOf("DATA_DIR" to dir.toString())).port, "nobody paired")
        Files.writeString(
            dir.resolve(Pairings.FILE),
            """{"pairings":[{"instance":"cd","token":"t","eventsToken":"e","couchdog":"http://127.0.0.1:8787","pairedAt":"2026-12-14T20:00:00Z","sources":{},"streams":{}}]}""",
        )
        val kept = Config.fromEnvironment(mapOf("DATA_DIR" to dir.toString()))
        assertEquals(8789, kept.port)
        assertTrue(kept.keptOldPort)
        val set = Config.fromEnvironment(mapOf("DATA_DIR" to dir.toString(), "PORT" to "8810"))
        assertEquals(8810, set.port, "PORT wins")
        assertFalse(set.keptOldPort)
    }

    @Test
    fun `settings come from the launcher's file, under the environment's`() {
        val file = tempDataDir().resolve("connector.env")
        val env = mapOf("LAUNCHER_ENV_FILE" to file.toString(), "MAX_TITLES" to "7")
        assertEquals(env, Config.withFile(env), "no file yet")
        Files.writeString(file, "\uFEFF# a note=this\r\nPORT=8789\r\nMAX_TITLES=9\r\nARCHIVE_QUERY=\"a=b c\"\r\n\r\nnothing\r\n")
        val config = Config.fromEnvironment(Config.withFile(env))
        assertEquals(8789, config.port)
        assertEquals(7, config.maxTitles, "the environment's wins")
        assertEquals("a=b c", config.query)
        assertEquals(mapOf("PORT" to "1"), Config.withFile(mapOf("PORT" to "1")), "no launcher")
    }

    @Test
    fun `health can't tell before the first read, then is fine, then says when the Archive can't be reached`() {
        val archive = FakeArchive()
        api(connector(archive = archive), read = false) { c ->
            val p = paired(c)
            val first = read("health", p.token).obj()
            assertEquals("cannot_tell", first.str("state"))
            assertEquals("""{"done":0}""", first["reading"].toString())
            c.catalogue.read()
            val fine = read("health", p.token).obj()
            assertEquals("fine", fine.str("state"))
            assertNull(fine["reading"] ?: fine["problems"])
            assertEquals("true", fine["reachesCouchdog"].toString())
            archive.down = true
            c.catalogue.read()
            val problems = read("health", p.token).obj()
            assertEquals("problems", problems.str("state"))
            assertEquals(
                "The Internet Archive is having trouble. Trying again in 5 minutes.",
                problems["said"]!!.jsonArray.single().jsonPrimitive.content,
            )
            assertEquals(
                """[{"id":"reading-the-archive","said":"The Internet Archive is having trouble. Trying again in 5 minutes.","retrying":true}]""",
                problems["problems"].toString(),
            )
            archive.down = false
            archive.unreachable = true
            c.catalogue.read()
            val silent = read("health", p.token).obj()["said"]!!.jsonArray.single().jsonPrimitive.content
            // A second failure in a row waits twice as long.
            assertEquals("The Internet Archive didn't answer. Trying again in 10 minutes.", silent)
            // Nothing a person reads has an address, an exception's words or a status code.
            assertFalse(Regex("""https?:|archive\.org|Exception|Connection refused|[45]\d\d""").containsMatchIn(silent), silent)
        }
    }

    @Test
    fun `events are delivered to Couchdog, and sent again after a failure`() {
        val couchdog = FakeCouchdog(503 to """{"error":"not_ready"}""", 200 to """{"taken":2}""")
        val clock = TestClock()
        api(connector(couchdog = couchdog, clock = clock), read = false) { c ->
            val p = paired(c)
            c.pairings.write("films", listOf("playable_changed" to 1, "playable_changed" to 2))
            c.deliverDue()
            assertEquals(1, couchdog.received.size)
            assertEquals("false", read("health", p.token).obj()["reachesCouchdog"].toString())
            c.deliverDue()
            assertEquals(1, couchdog.received.size, "not again at once")
            clock.advance(16)
            c.deliverDue()
            assertEquals(2, couchdog.received.size)
            val sent = couchdog.received.last()
            assertEquals("http://127.0.0.1:8080/couchdog/v1/sources/archive/events", sent.url.toString())
            assertEquals("Bearer $eventsToken", sent.headers[HttpHeaders.Authorization])
            val batch = json.parseToJsonElement(couchdog.bodies.last()).jsonObject
            assertEquals(p.stream, batch.str("stream"))
            assertEquals(listOf(1L, 2L), batch["events"]!!.jsonArray.map { it.jsonObject.getValue("seq").jsonPrimitive.long })
            assertEquals("true", read("health", p.token).obj()["reachesCouchdog"].toString())
            c.deliverDue()
            assertEquals(2, couchdog.received.size, "nothing left to send")
        }
    }

    @Test
    fun `a stream Couchdog doesn't know is no longer sent on`() {
        val couchdog = FakeCouchdog(409 to """{"error":"unknown_stream"}""")
        val clock = TestClock()
        api(connector(couchdog = couchdog, clock = clock), read = false) { c ->
            paired(c)
            c.pairings.write("films", listOf("playable_changed" to 1))
            c.deliverDue()
            clock.advance(60)
            c.deliverDue()
            assertEquals(1, couchdog.received.size)
        }
    }

    @Test
    fun `errors are JSON`() = api(read = false) { _ ->
        val missing = client.get("/nothing/here")
        assertEquals(404, missing.status.value)
        assertEquals("not_found", missing.error())
    }

    @Test
    fun `its page shows the household the code, as text`() = api(read = false) { c ->
        val response = client.get("/")
        assertEquals(200, response.status.value)
        assertEquals("text/html", response.contentType()?.withoutParameters()?.toString())
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val page = response.bodyAsText()
        assertTrue(showsCode(page, c.pairings.currentCode().first), page)
        assertTrue(page.contains("$WHAT."), page)
        assertTrue(page.contains("name=\"viewport\" content=\"width=device-width"), "readable on a phone")
        // Pairing makes a new code, and the page shows it.
        paired(c)
        assertTrue(showsCode(client.get("/").bodyAsText(), c.pairings.currentCode().first))
    }

    @Test
    fun `a pairing naming another host than it came from is refused, without using the code`() = api(read = false) { c ->
        val code = c.pairings.currentCode().first
        val shown = c.pairings.codesShown
        repeat(6) {
            val refused = client.pair(pairBody(code, address = "http://192.0.2.1:8080"))
            assertEquals(400, refused.status.value)
            val said = refused.obj().str("said")
            assertTrue(said.contains("192.0.2.1") && said.contains("127.0.0.1") && said.contains("COUCHDOG_ADDRESSES"), said)
        }
        assertEquals(code, c.pairings.currentCode().first, "a refused address neither uses the code nor counts against it")
        assertEquals(shown, c.pairings.codesShown)
        assertEquals(200, client.pair(pairBody(code)).status.value)
    }

    @Test
    fun `events go to the address that was checked, not the name looked up again`() {
        val couchdog = FakeCouchdog(200 to """{"taken":1}""")
        api(connector(couchdog = couchdog), read = false) { c ->
            val answer = client.pair(pairBody(c.pairings.currentCode().first, address = "http://localhost:8080/base"))
            assertEquals(200, answer.status.value)
            c.pairings.write("films", listOf("playable_changed" to 1))
            c.deliverDue()
            assertEquals("http://127.0.0.1:8080/base/couchdog/v1/sources/archive/events", couchdog.received.single().url.toString())
        }
    }

    @Test
    fun `an address its settings allow is paired with from anywhere, as it's named`() {
        val dir = tempDataDir()
        val config = testConfig(dir).copy(couchdogAddresses = EventsHost.parseAllowed("http://couchdog.example.com:8787"))
        api(connector(dir = dir, config = config), read = false) { c ->
            val answer = client.pair(pairBody(c.pairings.currentCode().first, address = "http://couchdog.example.com:8787"))
            assertEquals(200, answer.status.value)
            assertEquals("http://couchdog.example.com:8787", c.pairings.byToken(answer.obj().str("token"))!!.couchdog)
            // Only the whole address: the same host on another port is refused.
            assertEquals("bad_request", client.pair(pairBody(c.pairings.currentCode().first, address = "http://couchdog.example.com:8788")).error())
        }
    }

    @Test
    fun `behind a reverse proxy, a request from this machine names none of its own addresses`() {
        // A proxy on this machine shows every request as from loopback: with BEHIND_FORWARDING on, only the setting counts.
        val dir = tempDataDir()
        val config = testConfig(dir).copy(behindForwarding = true, couchdogAddresses = EventsHost.parseAllowed("http://192.0.2.10:8787"))
        api(connector(dir = dir, config = config), read = false) { c ->
            val code = c.pairings.currentCode().first
            val shown = c.pairings.codesShown
            repeat(6) {
                val refused = client.pair(pairBody(code, address = "http://127.0.0.1:9999/x"))
                assertEquals(400, refused.status.value)
                assertEquals("bad_request", refused.obj().str("error"))
            }
            assertEquals(code, c.pairings.currentCode().first, "neither used nor counted")
            assertEquals(shown, c.pairings.codesShown)
            assertEquals(200, client.pair(pairBody(code, address = "http://192.0.2.10:8787")).status.value)
        }
    }

    @Test
    fun `a body over 64 KB is refused`() = api(read = false) { c ->
        val big = pairBody(c.pairings.currentCode().first).replace("\"space\"", "\"padding\":\"${"x".repeat(70_000)}\",\"space\"")
        assertEquals("bad_request", client.pair(big).error())
        assertEquals(200, client.pair(pairBody(c.pairings.currentCode().first)).status.value, "and the code wasn't used")
    }

    private val bothSources = """[{"key":"films","sourceId":"archive"},{"key":"shows","sourceId":"archive-shows"}]"""

    private suspend fun ApplicationTestBuilder.readFrom(source: String, path: String, token: String) =
        client.get("/couchdog/v1/sources/$source/$path") { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun HttpResponse.ids() = obj().getValue("titles").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.int }

    /** A connector a Couchdog is paired with, which loses what [lose] takes from its folder: then a read cut off, a restart, and a whole one. */
    private fun losing(idsKept: Boolean = true, lose: (java.nio.file.Path) -> Unit) {
        val dir = tempDataDir()
        var token = ""
        val before = mutableMapOf<String, List<Int>>()
        val first = connector(dir)
        api(first) { c ->
            c.showCatalogue.read()
            token = client.pair(pairBody(c.pairings.currentCode().first, sources = bothSources)).obj().str("token")
            for (s in listOf("archive", "archive-shows")) before[s] = readFrom(s, "titles", token).ids()
        }
        assertTrue(before.values.all { it.isNotEmpty() })
        lose(dir)

        val archive = FakeArchive().apply { slow = { it.url.parameters["cursor"] in setOf("PAGE2", "STUCK") }; stuck = true }
        suspend fun ApplicationTestBuilder.refused(c: Connector) {
            for (s in listOf("archive", "archive-shows")) {
                val answer = readFrom(s, "titles", token)
                assertEquals(503 to "not_ready", answer.status.value to answer.error(), s)
            }
            // One it has found again is given; one it hasn't isn't said to be gone.
            for ((s, found) in listOf("archive" to c.catalogue.films.map { it.id }, "archive-shows" to c.showCatalogue.shows.map { it.id })) {
                found.forEach { assertEquals(200, readFrom(s, "titles/$it", token).status.value) }
                (before.getValue(s) - found.toSet()).forEach { assertEquals(503, readFrom(s, "titles/$it", token).status.value) }
            }
        }
        // Stopped before it had read anything, it isn't forgotten either.
        api(connector(dir, archive), read = false) { c -> refused(c) }
        api(connector(dir, archive), read = false) { c ->
            refused(c)
            assertNull(c.catalogue.read())
            assertNull(c.showCatalogue.read())
            assertTrue(c.catalogue.films.isNotEmpty(), "it found some again")
            refused(c)
        }
        // Started again part way, it still knows that what it has isn't the whole list.
        archive.stuck = false
        archive.slow = { false }
        api(connector(dir, archive), read = false) { c ->
            // The shows were all found again before the read was cut off: with the ids they had, none is missing now.
            if (idsKept) {
                assertEquals(503, readFrom("archive", "titles", token).status.value)
                assertEquals(before["archive-shows"], readFrom("archive-shows", "titles", token).ids())
            } else refused(c)
            assertNotNull(c.catalogue.read())
            assertNotNull(c.showCatalogue.read())
            for (s in listOf("archive", "archive-shows")) assertEquals(before.getValue(s).size, readFrom(s, "titles", token).ids().size, s)
            assertEquals(404, readFrom("archive", "titles/999999", token).status.value)
        }
    }

    @Test
    fun `a connector that lost its lists never gives a paired Couchdog what it has found again as the whole`() = losing { dir ->
        listOf(Catalogue.CATALOGUE, ShowCatalogue.CATALOGUE).forEach { java.nio.file.Files.delete(dir.resolve(it)) }
    }

    @Test
    fun `nor one whose lists are damaged`() = losing { dir ->
        listOf(Catalogue.CATALOGUE, ShowCatalogue.CATALOGUE).forEach { java.nio.file.Files.writeString(dir.resolve(it), "{") }
    }

    @Test
    fun `nor one whose lists aren't even text, nor when it lost them`() = losing { dir ->
        listOf(Catalogue.CATALOGUE, ShowCatalogue.CATALOGUE, Begun.FILE).forEach { java.nio.file.Files.write(dir.resolve(it), notText) }
    }

    @Test
    fun `nor one that lost its ids with them`() = losing(idsKept = false) { dir ->
        listOf(Catalogue.CATALOGUE, Catalogue.IDS, ShowCatalogue.CATALOGUE, ShowCatalogue.SHOW_IDS, ShowCatalogue.EPISODE_IDS)
            .forEach { java.nio.file.Files.delete(dir.resolve(it)) }
    }

    /** A connector a Couchdog is paired with, which has listed films 1 to [n] and then lost the files [lost]: its folder and the Couchdog's token. */
    private fun lostFilms(n: Int, vararg lost: String): Pair<java.nio.file.Path, String> {
        val dir = tempDataDir()
        var token = ""
        api(connector(dir, FakeArchive().apply { manyFilms(n) })) { c ->
            token = paired(c).token
            assertEquals((1..n).toList(), read("titles", token).ids())
        }
        lost.forEach { java.nio.file.Files.delete(dir.resolve(it)) }
        return dir to token
    }

    @Test
    fun `after a lost list, a search cut short isn't taken for the whole, however often`() {
        val (dir, token) = lostFilms(4, Catalogue.CATALOGUE)
        val archive = FakeArchive().apply { films(listOf(1), total = 4) }
        val clock = TestClock()
        api(connector(dir, archive, clock = clock), read = false) { c ->
            for (wait in listOf(5L, 10L)) {
                assertNull(c.catalogue.read())
                assertEquals(503, read("titles", token).status.value)
                assertEquals(200, read("titles/1", token).status.value, "the one it found")
                assertEquals(503, read("titles/2", token).status.value)
                val failed = assertIs<ReadState.Failed>(c.catalogue.state)
                assertEquals(java.time.Duration.ofMinutes(wait), java.time.Duration.between(clock.now, failed.retryAt))
                clock.now = failed.retryAt
            }
        }
        // A restart knows still.
        api(connector(dir, archive, clock = clock), read = false) { c ->
            assertNull(c.catalogue.read())
            assertEquals(503, read("titles", token).status.value)
            archive.manyFilms(4)
            assertNotNull(c.catalogue.read())
            assertEquals((1..4).toList(), read("titles", token).ids())
        }
    }

    @Test
    fun `titles really gone since the list was lost are let go once a second read says the same`() {
        val (dir, token) = lostFilms(4, Catalogue.CATALOGUE)
        api(connector(dir, FakeArchive().apply { films(listOf(1)) }), read = false) { c ->
            assertNull(c.catalogue.read())
            assertEquals(503, read("titles", token).status.value)
            assertNotNull(c.catalogue.read())
            assertEquals(listOf(1), read("titles", token).ids())
            assertEquals(404, read("titles/2", token).status.value)
        }
        api(connector(dir), read = false) { assertEquals(listOf(1), read("titles", token).ids(), "and a restart has lost nothing") }
    }

    @Test
    fun `two reads that agree don't settle it while the Archive refuses some items, until each has been asked for again`() {
        val (dir, token) = lostFilms(4, Catalogue.CATALOGUE)
        java.io.File(dir.toFile(), "metadata").deleteRecursively()
        val clock = TestClock()
        val archive = FakeArchive().apply { manyFilms(4); refuses = { if (it.url.encodedPath.endsWith("/film_3")) 503 to null else null } }
        api(connector(dir, archive, clock = clock), read = false) { c ->
            assertNull(c.catalogue.read())
            clock.advance(5 * 60)
            assertNull(c.catalogue.read(), "the same again, but one may still be there")
            assertEquals(503, read("titles", token).status.value)
            clock.advance(3 * 24 * 3600)
            assertNotNull(c.catalogue.read(), "refused for days, it holds nothing up for good")
            assertEquals(3, read("titles", token).ids().size)
        }
    }

    @Test
    fun `a lost list is settled three days on, though one item is always refused, a title changes and it restarts every day`() {
        val (dir, token) = lostFilms(4, Catalogue.CATALOGUE)
        java.io.File(dir.toFile(), "metadata").deleteRecursively()
        val clock = TestClock()
        val archive = FakeArchive().apply { refuses = { if (it.url.encodedPath.endsWith("/film_3")) 503 to null else null } }
        for (day in 0..3) {
            archive.films(listOf(1, 2, 3, 10 + day))
            api(connector(dir, archive, clock = clock), read = false) { c ->
                assertEquals(day == 3, c.catalogue.read() != null, "day $day")
                assertEquals(if (day == 3) 200 else 503, read("titles", token).status.value, "day $day")
            }
            clock.advance(24 * 3600)
        }
        api(connector(dir, archive, clock = clock), read = false) { assertEquals(200, read("titles", token).status.value, "and a restart has lost nothing") }
    }

    @Test
    fun `a show given an id but never listed isn't lost`() {
        val dir = tempDataDir()
        // Its one episode's two copies, both named by the list, disagree on its name.
        java.nio.file.Files.writeString(
            dir.resolve(Curated.FILE),
            """{"shows":[{"name":"Bonanza","imdb":"tt0052451","tmdb":"1018","tvdb":"73378","identifiers":["Bonanza_pd","Bonanza-S01E19-HD"]}]}""",
        )
        fun archive() = FakeArchive().apply {
            val copy = fixture("tv/Bonanza-S01E19-HD.json")
            metadata["Bonanza-S01E19-HD"] = copy.replace("Bonanza s01e19 HD.mp4", "Bonanza s01e19 First Name.mp4")
            metadata["Bonanza_pd"] = copy.replace("Bonanza-S01E19-HD", "Bonanza_pd").replace("Bonanza s01e19 HD.mp4", "Bonanza s01e19 Second Name.mp4")
            metadata["Bonanza-TheAbductionEp2x08"] = "{}"
        }
        var token = ""
        var listed = emptyList<Int>()
        api(connector(dir, archive().apply { stuck = true; slow = { it.url.parameters["cursor"] == "STUCK" } }), read = false) { c ->
            token = client.pair(pairBody(c.pairings.currentCode().first, sources = bothSources)).obj().str("token")
            assertNull(c.showCatalogue.read())
            assertTrue(c.showCatalogue.shows.isNotEmpty() && c.showCatalogue.shows.none { it.imdb == "tt0052451" })
            assertTrue("tt0052451" in java.nio.file.Files.readString(dir.resolve(ShowCatalogue.SHOW_IDS)), "it was given an id")
            listed = readFrom("archive-shows", "titles", token).ids()
        }
        api(connector(dir, archive()), read = false) { c ->
            assertEquals(listed, readFrom("archive-shows", "titles", token).ids(), "started again in its first read")
            assertNotNull(c.showCatalogue.read())
            assertEquals(listed, readFrom("archive-shows", "titles", token).ids())
        }
        // Nor does it hold up a list that was lost.
        java.nio.file.Files.delete(dir.resolve(ShowCatalogue.CATALOGUE))
        api(connector(dir, archive()), read = false) { c ->
            assertEquals(503, readFrom("archive-shows", "titles", token).status.value)
            assertNotNull(c.showCatalogue.read())
            assertEquals(listed, readFrom("archive-shows", "titles", token).ids())
        }
    }

    @Test
    fun `after a lost list, a shows' search cut short isn't taken for the whole`() {
        val dir = tempDataDir()
        var token = ""
        var before = emptyList<Int>()
        val archive = FakeArchive()
        api(connector(dir, archive), read = false) { c ->
            c.showCatalogue.read()
            token = client.pair(pairBody(c.pairings.currentCode().first, sources = bothSources)).obj().str("token")
            before = readFrom("archive-shows", "titles", token).ids()
            archive.unlisted += c.showCatalogue.shows.first().episodes.map { it.identifier }
        }
        java.nio.file.Files.delete(dir.resolve(ShowCatalogue.CATALOGUE))
        api(connector(dir, archive), read = false) { c ->
            assertNull(c.showCatalogue.read())
            assertEquals(503, readFrom("archive-shows", "titles", token).status.value)
            archive.unlisted.clear()
            assertNotNull(c.showCatalogue.read())
            assertEquals(before, readFrom("archive-shows", "titles", token).ids())
        }
    }

    @Test
    fun `with its ids lost too, an id given before never comes to mean another film`() {
        val (dir, token) = lostFilms(9, Catalogue.CATALOGUE, Catalogue.IDS)
        // The search in another order, cut off part way; then cut short, as its own total says.
        val archive = FakeArchive().apply { films(listOf(9, 8, 7), total = 9, cursor = "MORE"); slow = { it.url.parameters["cursor"] == "MORE" } }
        api(connector(dir, archive), read = false) { c ->
            suspend fun old(status: Int) = (1..9).forEach { id ->
                assertEquals(status, read("titles/$id", token).status.value, "title $id")
                assertEquals(status, read("titles/$id/play", token).status.value, "playing $id")
            }
            old(503)
            assertNull(c.catalogue.read())
            assertEquals(3, c.catalogue.films.size)
            old(503)
        }
        archive.films(listOf(9, 8, 7), total = 9)
        api(connector(dir, archive), read = false) { c ->
            assertNull(c.catalogue.read())
            assertEquals(503, read("titles", token).status.value)
            archive.films((9 downTo 1).toList())
            assertNotNull(c.catalogue.read())
            val now = read("titles", token).ids()
            assertEquals(9, now.size)
            assertTrue(now.none { it in 1..9 }, now.toString())
            (1..9).forEach { assertEquals(404, read("titles/$it/play", token).status.value) }
        }
    }

    @Test
    fun `shows never read before are listed as they're found, in a connector already paired`() {
        val dir = tempDataDir()
        var token = ""
        api(connector(dir)) { c -> token = client.pair(pairBody(c.pairings.currentCode().first, sources = bothSources)).obj().str("token") }
        repeat(2) {
            val archive = FakeArchive().apply { stuck = true; slow = { it.url.parameters["cursor"] == "STUCK" } }
            api(connector(dir, archive), read = false) { c ->
                assertEquals(c.showCatalogue.shows.map { it.id }, readFrom("archive-shows", "titles", token).ids())
                assertNull(c.showCatalogue.read())
                assertTrue(c.showCatalogue.shows.isNotEmpty())
                assertEquals(c.showCatalogue.shows.map { it.id }, readFrom("archive-shows", "titles", token).ids())
                assertEquals(200, read("titles", token).status.value)
            }
        }
    }

    @Test
    fun `one restarted in its very first read still gives what it finds as it finds it`() {
        val dir = tempDataDir()
        var token = ""
        api(connector(dir), read = false) { c -> token = paired(c).token }
        api(connector(dir, FakeArchive().apply { slow = { it.url.parameters["cursor"] == "PAGE2" } }), read = false) { c ->
            assertNull(c.catalogue.read())
            assertEquals(c.catalogue.films.map { it.id }, read("titles", token).ids())
            assertTrue(c.catalogue.films.isNotEmpty())
        }
    }

    @Test
    fun `one that lost everything refuses the Couchdog it was paired with, and a new one is given what it has found so far`() {
        val dir = tempDataDir()
        var token = ""
        api(connector(dir)) { c -> token = paired(c).token }
        java.nio.file.Files.walk(dir).use { all -> all.sorted(Comparator.reverseOrder()).filter { it != dir }.forEach(java.nio.file.Files::delete) }
        api(connector(dir, FakeArchive().apply { slow = { it.url.parameters["cursor"] == "PAGE2" } }), read = false) { c ->
            assertEquals(401, read("titles", token).status.value, "so that Couchdog's copy stands")
            assertNull(c.catalogue.read())
            val now = paired(c)
            assertEquals(c.catalogue.films.map { it.id }, read("titles", now.token).ids())
            assertTrue(c.catalogue.films.isNotEmpty())
        }
    }
}
