package app.couchdog.archive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RobustnessTest {
    private fun pairDirectly(c: Connector): Pairing {
        val code = c.pairings.currentCode().first
        val answer = c.pairings.pair(
            """{"code":"$code","couchdog":{"instance":"cd","address":"http://127.0.0.1"},"eventsToken":"${"e".repeat(40)}",
               "sources":[{"key":"films","sourceId":"archive"},{"key":"shows","sourceId":"tv"}],"space":{"kind":"library","roots":["/m"]}}""",
            from = "127.0.0.1",
        )
        val token = (json.parseToJsonElement(answer.body!!) as JsonObject)["token"]!!.toString().trim('"')
        return c.pairings.byToken(token)!!
    }

    @Test
    fun `a failing write doesn't stop events or code renewal, and health says so`() = runBlocking {
        val dir = tempDataDir()
        val clock = TestClock()
        val couchdog = FakeCouchdog(200 to """{"taken":1}""")
        val c = connector(dir, couchdog = couchdog, clock = clock, data = FailingDataDir(dir, setOf(Catalogue.CATALOGUE)), housekeeping = Duration.ofMillis(20))
        val pairing = pairDirectly(c)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            c.start(scope)
            withTimeout(10_000) { while (c.catalogue.state == ReadState.Never) delay(10) }
            // The read found films and wrote their events, but couldn't save the catalogue.
            val health = c.health(pairing)
            assertEquals("problems", health.state)
            assertEquals(listOf("Something went wrong reading the Internet Archive. Trying again in 24 hours."), health.said)
            // Its events were written before the catalogue, so they're delivered all the same.
            withTimeout(10_000) { while (couchdog.bodies.isEmpty()) delay(10) }
            assertTrue(couchdog.bodies.first().contains("playable_changed"))
            // And housekeeping goes on: once nothing is paired, an expired code is replaced and shown.
            c.pairings.unpair(pairing.token)
            val shown = c.pairings.codesShown
            clock.advance(601)
            withTimeout(10_000) { while (c.pairings.codesShown == shown) delay(10) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a full disk doesn't stop it starting, and what it has listed is saved once it can be`() {
        val dir = tempDataDir()
        connector(dir).let { c ->
            runBlocking { c.catalogue.read() }
            pairDirectly(c)
        }
        // As a version before it kept what it had listed.
        val file = dir.resolve(Pairings.FILE)
        val old = json.parseToJsonElement(java.nio.file.Files.readString(file)) as kotlinx.serialization.json.JsonObject
        java.nio.file.Files.writeString(file, kotlinx.serialization.json.JsonObject(old.filterKeys { it != "listed" }).toString())
        val full = FailingDataDir(dir, setOf(Pairings.FILE))
        val c = connector(dir, data = full)
        assertTrue(c.catalogue.films.isNotEmpty())
        full.failing.clear()
        c.pairings.saveIfDirty()
        assertTrue("\"listed\"" in java.nio.file.Files.readString(file))
    }

    @Test
    fun `what goes wrong says it's being put right, until it has lasted a day, and is one problem for both sources`() = runBlocking<Unit> {
        val clock = TestClock()
        val archive = FakeArchive().apply { down = true }
        val c = connector(tempDataDir(), archive = archive, clock = clock)
        val p = pairDirectly(c)
        c.catalogue.read()
        clock.advance(60)
        c.showCatalogue.read()
        val movies = c.health(p).problems!!.single()
        assertEquals(movies, c.health(p, Connector.SHOWS).problems!!.single())
        assertEquals("The Internet Archive is having trouble. Trying again in 4 minutes.", movies.said)
        assertEquals(true, movies.retrying)
        clock.advance(24 * 3600)
        c.catalogue.read()
        val lasting = c.health(p).problems!!.single()
        assertEquals(movies.id, lasting.id)
        assertNull(lasting.retrying)
        archive.down = false
        c.catalogue.read()
        assertNull(c.health(p).problems)
        assertEquals(movies.id, c.health(p, Connector.SHOWS).problems!!.single().id)
    }

    @Test
    fun `a problem's day is counted through restarts, and starts again once it's over`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val clock = TestClock()
        val archive = FakeArchive().apply { down = true }
        val token = connector(dir, archive = archive, clock = clock).let { c -> c.catalogue.read(); pairDirectly(c).token }
        fun Connector.retrying() = health(pairings.byToken(token)!!).problems!!.single().retrying
        clock.advance(13 * 3600)
        connector(dir, archive = archive, clock = clock).let { c -> c.catalogue.read(); assertEquals(true, c.retrying()) }
        clock.advance(13 * 3600)
        connector(dir, archive = archive, clock = clock).let { c ->
            c.catalogue.read()
            assertNull(c.retrying())
            archive.down = false
            c.catalogue.read()
            archive.down = true
            c.catalogue.read()
            assertEquals(true, c.retrying())
        }
    }

    @Test
    fun `a job that throws keeps running, and health says so`() = runBlocking {
        val dir = tempDataDir()
        val data = FailingDataDir(dir, emptySet())
        val c = connector(dir, data = data, couchdog = FakeCouchdog(200 to """{"taken":0}"""))
        val p = pairDirectly(c)
        // From now on every save of the pairings fails: delivering events throws each time it saves.
        data.failing += Pairings.FILE
        assertFailsWith<java.io.IOException> { c.pairings.write("films", listOf("playable_changed" to 1)) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            c.start(scope)
            withTimeout(10_000) { while (c.health(p).said.orEmpty().none { it == "The connector couldn't send its events to Couchdog. Trying again in a moment." }) delay(10) }
            // The other jobs weren't stopped by it: the catalogue is still read (and, on the same full disk, can't save).
            withTimeout(10_000) { while (c.catalogue.state == ReadState.Never) delay(10) }
            assertIs<ReadState.Failed>(c.catalogue.state)
            assertEquals("problems", c.health(p).state)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a lower taken from Couchdog sends events again`() = runBlocking {
        val couchdog = FakeCouchdog(200 to """{"taken":3}""", 200 to """{"taken":1}""", 200 to """{"taken":3}""")
        val clock = TestClock()
        val c = connector(couchdog = couchdog, clock = clock)
        pairDirectly(c)
        c.pairings.write("films", listOf("playable_changed" to 1, "playable_changed" to 2, "playable_changed" to 3))
        c.deliverDue()
        c.deliverDue()
        assertEquals(1, couchdog.received.size, "all taken: nothing more to send")
        // Couchdog came back from a backup: it answers a later batch with taken 1.
        c.pairings.write("films", listOf("playable_changed" to 4))
        c.deliverDue()
        clock.advance(16)
        c.deliverDue()
        val again = json.parseToJsonElement(couchdog.bodies.last()) as JsonObject
        assertEquals("[2,3,4]", again["events"].toString().let { e -> Regex(""""seq":(\d+)""").findAll(e).joinToString(",", "[", "]") { it.groupValues[1] } })
    }

    @Test
    fun `the same key while the first is still running is in_progress`() {
        val c = connector()
        val stream = StreamState("films-x", "archive")
        val body = json.parseToJsonElement("{}")
        assertEquals(Pairings.Claim.Go, c.pairings.claim(stream, "k", "POST /events/test", body))
        val second = assertIs<Pairings.Claim.Answer>(c.pairings.claim(stream, "k", "POST /events/test", body))
        assertEquals(409, second.reply.status)
        assertTrue(second.reply.body!!.contains("in_progress"))
        c.pairings.answered(stream, "k", Reply.said("done"))
        assertEquals("""{"said":"done"}""", assertIs<Pairings.Claim.Answer>(c.pairings.claim(stream, "k", "POST /events/test", body)).reply.body)
    }

    @Test
    fun `state files, what can be rebuilt is, and what can't stops startup saying why`() {
        // A catalogue without its ids: refused.
        val noIds = tempDataDir()
        seedCatalogue(noIds, 3)
        Files.delete(noIds.resolve(Catalogue.IDS))
        val e1 = assertFailsWith<StateException> { connector(noIds) }
        assertTrue(e1.message!!.contains("without ids.json"), e1.message)

        // Damaged ids: refused.
        val badIds = tempDataDir()
        Files.writeString(badIds.resolve(Catalogue.IDS), "{not json")
        assertTrue(assertFailsWith<StateException> { connector(badIds) }.message!!.contains("ids.json"))

        // Damaged pairings: refused, naming the file.
        val badPairings = tempDataDir()
        Files.writeString(badPairings.resolve(Pairings.FILE), "{\"pairings\":[{")
        assertTrue(assertFailsWith<StateException> { connector(badPairings) }.message!!.contains("pairings.json"))

        // A damaged catalogue with its ids: read afresh. A damaged left-out list: started afresh.
        val badCatalogue = tempDataDir()
        seedCatalogue(badCatalogue, 3)
        Files.writeString(badCatalogue.resolve(Catalogue.CATALOGUE), "{\"films\":[")
        Files.writeString(badCatalogue.resolve(Catalogue.LEFT_OUT), "[[[")
        val c = connector(badCatalogue)
        assertEquals(0, c.catalogue.films.size)
        runBlocking { c.catalogue.read() }
        // Ids aren't used again: the read's films come after the three the ids file knew.
        assertTrue(c.catalogue.films.all { it.id > 3 }, c.catalogue.films.map { it.id }.toString())
    }

    @Test
    fun `a file that isn't text is as good as lost where it can be rebuilt, and named where it can't`() = runBlocking<Unit> {
        val dir = tempDataDir()
        connector(dir).let { it.catalogue.read(); it.showCatalogue.read() }
        val cached = dir.resolve("metadata").toFile().walk().filter { it.isFile }.map { it.toPath() }.toList()
        assertTrue(cached.isNotEmpty())
        val rebuilt = listOf(Begun.FILE, Catalogue.CATALOGUE, Catalogue.LEFT_OUT, ShowCatalogue.CATALOGUE, "shows-left-out.json", "failing.json", "shows-failing.json")
        (rebuilt.map(dir::resolve) + cached).forEach { Files.write(it, notText) }
        val c = connector(dir)
        assertEquals(0, c.catalogue.films.size)
        assertNotNull(c.catalogue.read())
        assertNotNull(c.showCatalogue.read())
        for (kept in listOf(Pairings.FILE, Catalogue.IDS)) {
            val bad = tempDataDir()
            Files.write(bad.resolve(kept), notText)
            assertTrue(kept in assertFailsWith<StateException> { connector(bad) }.message!!, kept)
        }
    }

    @Test
    fun `the next id is past every id known, whatever ids json says`() {
        val dir = tempDataDir()
        seedCatalogue(dir, 5)
        Files.writeString(dir.resolve(Catalogue.IDS), """{"next":2,"titles":{}}""")
        // Capped at the fixtures' rows, so the seeded films going isn't taken for a short answer.
        val c = connector(dir, config = testConfig(dir).copy(maxCandidates = 9))
        runBlocking { c.catalogue.read() }
        assertTrue(c.catalogue.films.all { it.id > 5 }, c.catalogue.films.map { it.id }.toString())
    }

    @Test
    fun `settings out of range stop startup with words`() {
        fun refused(vararg env: Pair<String, String>) = assertFailsWith<ConfigException> { Config.fromEnvironment(env.toMap()) }.message!!
        assertTrue(refused("REFRESH_HOURS" to "0").contains("REFRESH_HOURS"))
        assertTrue(refused("MAX_TITLES" to "0").contains("MAX_TITLES"))
        assertTrue(refused("MAX_CANDIDATES" to "-5").contains("MAX_CANDIDATES"))
        assertTrue(refused("PORT" to "70000").contains("PORT"))
        assertTrue(refused("MIN_MINUTES" to "lots").contains("whole number"))
        assertTrue(refused("IMDB_FROM_DESCRIPTION" to "maybe").contains("true or false"))
        assertTrue(refused("ARCHIVE_BASE" to "archive.org").contains("ARCHIVE_BASE"))
        assertEquals(40, Config.fromEnvironment(emptyMap()).minMinutes)
        assertEquals(Duration.ofHours(1), Config.fromEnvironment(mapOf("REFRESH_HOURS" to "1")).refreshEvery)
    }

    @Test
    fun `while a first read runs, health can't tell yet and says how far it's got`() = runBlocking {
        val dir = tempDataDir()
        val archive = FakeArchive()
        val c = connector(dir, archive)
        val p = pairDirectly(c)
        assertEquals("cannot_tell", c.health(p).state)
        assertEquals(listOf("Finding movies."), c.health(p).said)
        assertEquals(listOf("Finding shows."), c.health(p, Connector.SHOWS).said)

        archive.gate = kotlinx.coroutines.CompletableDeferred()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val reading = scope.launch { c.catalogue.read() }
            withTimeout(10_000) { while (c.catalogue.progress?.first != 2) delay(10) }
            val during = c.health(p)
            assertEquals("cannot_tell", during.state)
            assertEquals(listOf("Finding movies. 2 of 7 checked."), during.said)
            archive.gate!!.complete(Unit)
            reading.join()
        } finally {
            scope.cancel()
        }
        assertEquals("fine", c.health(p).state)
        assertNull(c.health(p).said)

        // A restart with a catalogue already there is fine while it reads again, and says nothing.
        // Long enough after that it reads the items' metadata again, so the read waits at the gate.
        val again = connector(dir, archive, clock = TestClock().apply { advance(30L * 24 * 3600) })
        val p2 = again.pairings.byToken(p.token)!!
        assertEquals("fine", again.health(p2).state)
        assertNull(again.health(p2).said)
        archive.gate = kotlinx.coroutines.CompletableDeferred()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            scope2.launch { again.catalogue.read() }
            withTimeout(10_000) { while (again.catalogue.progress == null) delay(10) }
            assertEquals("fine", again.health(p2).state)
            assertNull(again.health(p2).said)
        } finally {
            archive.gate!!.complete(Unit)
            scope2.cancel()
        }
    }
}
