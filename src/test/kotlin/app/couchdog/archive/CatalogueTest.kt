package app.couchdog.archive

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatalogueTest {
    @Test
    fun `only films named in IMDb with shareable rights and an MP4 are listed, one per film`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val c = connector(archive = archive)
        val report = assertNotNull(c.catalogue.read())

        val films = c.catalogue.films
        assertEquals(listOf("tt0063350", "tt0042192", "tt0032599", "tt1172203"), films.map { it.imdb })
        assertEquals(9, report.lookedAt)
        // Two uploads of Night of the Living Dead, one named by a link in its description, His Girl Friday and Sita.
        assertEquals(5, report.qualified)
        assertEquals(mapOf("rights" to 2, "no MP4" to 1, "too short" to 1), report.leftOut)
        // Items whose search row has no shareable licence aren't read at all.
        assertEquals(0, archive.metadataFetches("no_licence_film"))
        assertEquals(0, archive.metadataFetches("copyrighted_film"))
    }

    @Test
    fun `of two uploads of a film the better file wins`() = runBlocking<Unit> {
        val c = connector()
        c.catalogue.read()
        val night = c.catalogue.films.first { it.imdb == "tt0063350" }
        assertEquals("nightoflivingdead_hd", night.identifier)
        assertEquals("Night of the Living Dead [1968] HD.mp4", night.file)
        assertEquals("fedcba9876543210fedcba9876543210", night.version)
        assertEquals(5_760_500, night.lengthMs)
        assertEquals(2_100_000_000, night.sizeBytes)
        assertEquals(1968, night.year)
    }

    @Test
    fun `a title says what it is`() = runBlocking<Unit> {
        val c = connector()
        c.catalogue.read()
        val friday = c.catalogue.films.first { it.imdb == "tt0032599" }.title()
        assertEquals(mapOf("imdb" to "tt0032599"), friday.ids)
        assertEquals(false, friday.wanted)
        assertEquals(true, friday.hasFile)
        assertEquals("His Girl Friday", friday.description.name)
        assertEquals(1940, friday.description.year)
        assertEquals(92, friday.description.runtimeMinutes)
        assertEquals("018837bbf6b64e293b608ce2e32b464fac676a6a", friday.playable!!.version)
        assertEquals("2026-12-14T20:00:00Z", friday.addedAt)
        assertTrue(friday.description.overview!!.startsWith("A newspaper editor"))
    }

    @Test
    fun `an id in the description is taken unless turned off`() = runBlocking<Unit> {
        val on = connector()
        on.catalogue.read()
        assertTrue(on.catalogue.films.any { it.imdb == "tt0042192" })
        val off = Connector(testConfig(tempDataDir()).copy(imdbFromDescription = false), FakeArchive().client, { FakeCouchdog().client }, TestClock())
        val report = off.catalogue.read()!!
        assertTrue(off.catalogue.films.none { it.imdb == "tt0042192" })
        assertEquals(1, report.leftOut["no IMDb id (one in the description, not taken)"])
    }

    @Test
    fun `the setting is on unless set false`() {
        assertTrue(Config.fromEnvironment(emptyMap()).imdbFromDescription)
        assertTrue(Config.fromEnvironment(mapOf("IMDB_FROM_DESCRIPTION" to "true")).imdbFromDescription)
        assertFalse(Config.fromEnvironment(mapOf("IMDB_FROM_DESCRIPTION" to "false")).imdbFromDescription)
    }

    @Test
    fun `ids stay the same across reads and restarts, and are never used again`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val archive = FakeArchive()
        val clock = TestClock()
        // Capped so the search never runs out: films that go aren't taken for a short answer.
        val config = testConfig(dir).copy(maxCandidates = 8)
        val first = connector(dir, archive, clock = clock, config = config)
        first.catalogue.read()
        val ids = first.catalogue.films.associate { it.imdb to it.id }
        assertEquals(setOf(1, 2, 3), ids.values.toSet())

        // A restart reads the same films with the same ids, from its metadata cache.
        val fetches = archive.requests.count { it.url.encodedPath.startsWith("/metadata/") }
        val second = connector(dir, archive, clock = clock, config = config)
        assertEquals(ids, second.catalogue.films.associate { it.imdb to it.id }, "the last catalogue is served before the first read")
        second.catalogue.read()
        assertEquals(ids, second.catalogue.films.associate { it.imdb to it.id })
        assertEquals(fetches, archive.requests.count { it.url.encodedPath.startsWith("/metadata/") }, "metadata came from the cache")

        // A film that goes, and a new one: the new one gets a new id, not the old one's.
        archive.unlisted += "his_girl_friday"
        second.catalogue.read()
        assertNull(second.catalogue.films.firstOrNull { it.imdb == "tt0032599" })
        assertEquals(4, second.catalogue.films.first { it.imdb == "tt1172203" }.id)
        archive.unlisted -= "his_girl_friday"
        archive.metadata["his_girl_friday"] = fixture("metadata/his_girl_friday.json").replace("tt0032599", "tt9999999")
        clock.advance(8 * 24 * 3600L) // past the cache's age
        second.catalogue.read()
        assertEquals(5, second.catalogue.films.first { it.imdb == "tt9999999" }.id)
        assertEquals(ids["tt0063350"], second.catalogue.films.first { it.imdb == "tt0063350" }.id)
    }

    @Test
    fun `the cap stops the read`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val c = connector(archive = archive, maxTitles = 1)
        val report = assertNotNull(c.catalogue.read())
        assertEquals(1, report.titles)
        assertEquals(listOf("tt0063350"), c.catalogue.films.map { it.imdb })
        assertEquals(0, archive.metadataFetches("his_girl_friday"))
    }

    @Test
    fun `an Archive that can't be reached keeps what was read, and says so`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val c = connector(archive = archive)
        assertIs<ReadState.Never>(c.catalogue.state)
        c.catalogue.read()
        archive.down = true
        assertNull(c.catalogue.read())
        assertIs<ReadState.Failed>(c.catalogue.state)
        assertEquals(4, c.catalogue.films.size)
    }

    @Test
    fun `the scrape query asks for the collection, sorted, with spaces as percent-20`() = runBlocking<Unit> {
        val archive = FakeArchive()
        connector(archive = archive).catalogue.read()
        val url = archive.requests.first { it.url.encodedPath == "/services/search/v1/scrape" }.url
        assertEquals("collection:feature_films AND mediatype:movies", url.parameters["q"])
        assertEquals("downloads desc", url.parameters["sorts"])
        assertTrue("identifier" in url.parameters["fields"]!! && "title" in url.parameters["fields"]!!)
        assertTrue("%20AND%20" in url.encodedQuery, url.encodedQuery)
        assertTrue(archive.requests.all { it.headers["User-Agent"] == Config.USER_AGENT })
    }
    @Test
    fun `an extra or a trailer never stands in for the film`() = runBlocking<Unit> {
        val c = connector()
        val report = c.catalogue.read()!!
        val sita = c.catalogue.films.first { it.imdb == "tt1172203" }
        assertEquals("Sita_Sings_the_Blues.mp4", sita.file, "not the higher-resolution extra")
        assertEquals(4_891_300, sita.lengthMs)
        // The 1080p trailer upload of Night of the Living Dead is too short; the 720p film wins.
        assertEquals("nightoflivingdead_hd", c.catalogue.films.first { it.imdb == "tt0063350" }.identifier)
        assertEquals(1, report.leftOut["too short"])
    }

    @Test
    fun `uploads that disagree on the film's length leave it out`() = runBlocking<Unit> {
        val archive = FakeArchive()
        // A second upload of His Girl Friday, 60 minutes long against the other's 92.
        archive.metadata["ogg_only_film"] = fixture("metadata/his_girl_friday.json").replace("5504.57", "3600").replace("018837bbf6b64e293b608ce2e32b464fac676a6a", "0abc")
        val c = connector(archive = archive)
        val report = c.catalogue.read()!!
        assertNull(c.catalogue.films.firstOrNull { it.imdb == "tt0032599" })
        assertEquals(2, report.leftOut["uploads disagree on length"])
    }

    @Test
    fun `a rights field saying all rights are reserved leaves the item out`() = runBlocking<Unit> {
        val archive = FakeArchive()
        archive.metadata["no_imdb_film"] = fixture("metadata/no_imdb_film.json").replace(""""year":"1950",""", """"year":"1950","rights":"All rights reserved",""")
        val c = connector(archive = archive)
        c.catalogue.read()
        assertTrue(c.catalogue.films.none { it.imdb == "tt0042192" })
    }

    @Test
    fun `a read that failed because of the Archive is tried again after 5, 10, 20 minutes, never past the refresh, and a good read starts over`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val clock = TestClock()
        val c = connector(archive = archive, clock = clock)
        archive.down = true
        val waits = (1..12).map {
            c.catalogue.read()
            val state = assertIs<ReadState.Failed>(c.catalogue.state)
            java.time.Duration.between(state.at, state.retryAt).toMinutes().also { clock.advance(1) }
        }
        assertEquals(listOf(5L, 10, 20, 40, 80, 160, 320, 640, 1280, 1440, 1440, 1440), waits)
        archive.down = false
        assertNotNull(c.catalogue.read())
        archive.down = true
        c.catalogue.read()
        val again = assertIs<ReadState.Failed>(c.catalogue.state)
        assertEquals(5L, java.time.Duration.between(again.at, again.retryAt).toMinutes())
    }

    @Test
    fun `a read refused for what it found waits for the normal refresh`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val c = connector(archive = archive)
        c.catalogue.read()
        archive.short = true
        repeat(3) {
            assertNull(c.catalogue.read())
            val state = assertIs<ReadState.Failed>(c.catalogue.state)
            assertEquals(24L * 60, java.time.Duration.between(state.at, state.retryAt).toMinutes())
        }
    }

    @Test
    fun `health says the time left until a read is tried again, and now while it runs`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val clock = TestClock()
        val c = connector(archive = archive, clock = clock)
        c.catalogue.read()
        archive.down = true
        c.catalogue.read()
        val paired = c.pairings.let {
            val code = it.currentCode().first
            val answer = it.pair("""{"code":"$code","couchdog":{"instance":"cd","address":"http://127.0.0.1"},"eventsToken":"${"e".repeat(40)}","sources":[{"key":"films","sourceId":"archive"}],"space":{"kind":"library","roots":["/m"]}}""", from = "127.0.0.1")
            it.byToken(kotlinx.serialization.json.Json.parseToJsonElement(answer.body!!).let { j -> (j as kotlinx.serialization.json.JsonObject)["token"]!!.toString().trim('"') })!!
        }
        assertEquals("The Internet Archive is having trouble right now. Trying again in 5 minutes. Still offering what it read before.", c.health(paired).said!!.single())
        clock.advance(4 * 60)
        assertEquals("The Internet Archive is having trouble right now. Trying again in 1 minute. Still offering what it read before.", c.health(paired).said!!.single())
        clock.advance(2 * 60)
        assertEquals("The Internet Archive is having trouble right now. Trying again now. Still offering what it read before.", c.health(paired).said!!.single())
    }

    @Test
    fun `a short answer from the search keeps the catalogue, and says so`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val c = connector(archive = archive)
        c.catalogue.read()
        archive.short = true
        assertNull(c.catalogue.read())
        val state = assertIs<ReadState.Failed>(c.catalogue.state)
        assertEquals("The Internet Archive is having trouble right now.", state.why)
        assertEquals(4, c.catalogue.films.size)
    }

    @Test
    fun `a busy Archive is asked again as it says`() = runBlocking<Unit> {
        val archive = FakeArchive()
        archive.busy = 2
        waited.clear()
        val c = connector(archive = archive)
        assertNotNull(c.catalogue.read())
        assertEquals(4, c.catalogue.films.size)
        assertEquals(listOf(java.time.Duration.ofSeconds(7), java.time.Duration.ofSeconds(7)), waited.toList())
    }

    @Test
    fun `cached metadata is kept apart for identifiers differing only in case, and checked against the identifier`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val dir = tempDataDir()
        archive.metadata["Film"] = """{"metadata":{"title":"Upper"},"files":[]}"""
        archive.metadata["film"] = """{"metadata":{"title":"Lower"},"files":[]}"""
        val a = Archive(archive.client, DataDir(dir), "https://archive.test", Config.USER_AGENT, java.time.Duration.ofDays(7), TestClock())
        assertEquals("Upper", a.item("Film")!!.metadata.string("title"))
        assertEquals("Lower", a.item("film")!!.metadata.string("title"))
        assertEquals(2, a.fetched)
        assertEquals("Upper", a.item("Film")!!.metadata.string("title"))
        assertEquals("Lower", a.item("film")!!.metadata.string("title"))
        assertEquals(2, a.fetched, "both from the cache")
        // A cache entry holding another identifier's metadata is fetched again.
        val upper = dir.resolve("metadata/${Archive.sha256("Film")}.json")
        java.nio.file.Files.writeString(upper, java.nio.file.Files.readString(dir.resolve("metadata/${Archive.sha256("film")}.json")))
        assertEquals("Upper", a.item("Film")!!.metadata.string("title"))
        assertEquals(3, a.fetched)
    }

    /** A data folder whose `checked.json` holds [entries] (each a JSON object), beside the shipped list, which it leaves out. */
    private fun checkedList(vararg entries: String) = tempDataDir().also {
        val shipped = Checked.load(DataDir(tempDataDir())).titles.joinToString(",") { t -> "\"${t.identifier}\"" }
        java.nio.file.Files.writeString(it.resolve(Checked.FILE), entries.joinToString(",", """{"leaveOut":[$shipped],"titles":[""", "]}"))
    }

    private fun checkedConfig(dir: java.nio.file.Path) = testConfig(dir).copy(checkedOnly = true)

    private val pd = "https://creativecommons.org/publicdomain/mark/1.0/"

    private val friday = """{"identifier":"his_girl_friday","kind":"film","name":"His Girl Friday","year":1940,"imdb":"tt0032599","tmdb":"3085","licence":"$pd",
        "credit":"His Girl Friday (1940), Columbia Pictures. Public domain in the US: copyright not renewed.","checked":"Not renewed."}"""

    /** A ten-minute short whose uploader gave no licence at all, with two MP4s: the checked one is the smaller. */
    private val openShort = """{"metadata":{"identifier":"open_short","title":"open short upload","year":"2020","description":"Uploaded under CC BY-ND, says the uploader."},"files":[
        {"name":"short-4k.mp4","format":"h.264","size":"900000000","length":"600.0","width":"3840","height":"2160","md5":"s4k"},
        {"name":"short-1080p.mp4","format":"h.264","size":"200000000","length":"600.0","width":"1920","height":"1080","md5":"s1080"}]}"""

    private val openShortEntry = """{"identifier":"open_short","kind":"film","name":"Open Short","year":2019,"imdb":"tt7654321","file":"short-1080p.mp4",
        "licence":"https://creativecommons.org/licenses/by/4.0/","credit":"Open Short (2019), its makers. CC BY 4.0.","checked":"CC BY 4.0 by its maker's own page."}"""

    @Test
    fun `with CATALOGUE=checked only the checked list is listed, read by identifier with no search`() = runBlocking<Unit> {
        val dir = checkedList(friday, openShortEntry)
        val archive = FakeArchive().apply { metadata["open_short"] = openShort }
        // The list is its own cap: MAX_TITLES is for the search.
        val c = connector(dir, archive, config = checkedConfig(dir).copy(maxTitles = 1))
        c.catalogue.read()

        assertEquals(listOf("tt0032599", "tt7654321"), c.catalogue.films.map { it.imdb }, "Night of the Living Dead and Sita qualify, but aren't checked")
        assertEquals(0, archive.requests.count { it.url.encodedPath.startsWith("/services/search") }, "the search isn't read")
        assertEquals(0, archive.metadataFetches("night_of_the_living_dead"))
        val fri = c.catalogue.films.first { it.imdb == "tt0032599" }
        // The check's licence and credit, not the uploader's CC BY-SA, its TMDB id, and no overview the entry doesn't give.
        assertEquals(pd, fri.licence)
        assertEquals("His Girl Friday (1940), Columbia Pictures. Public domain in the US: copyright not renewed.", fri.credit)
        assertEquals("3085", fri.tmdb)
        assertNull(fri.overview, "the uploader's description isn't the check's")
        // A short the uploader gave no licence, listed by its checked file whatever MIN_MINUTES says, under the entry's name and year.
        val open = c.catalogue.films.first { it.imdb == "tt7654321" }
        assertEquals("short-1080p.mp4", open.file)
        assertEquals("Open Short", open.name)
        assertEquals(2019, open.year)
        assertNull(open.overview)
        assertEquals("Open Short (2019), its makers. CC BY 4.0.", open.credit)
    }

    /** A film the connector describes, as Couchdog reads it: its words, genres and pictures; the entry's own overview first. */
    @Test
    fun `a described film's title carries its overview, genres and pictures`() = runBlocking<Unit> {
        val upload = openShort.replace("open_short", "open_bunny")
        fun entry(rest: String) = openShortEntry.replace("open_short", "open_bunny").replace("tt7654321", "tt1254207").replace("\"file\"", "$rest\"file\"")
        suspend fun title(entry: String): Description {
            val dir = checkedList(entry)
            val c = connector(dir, FakeArchive().apply { metadata["open_bunny"] = upload }, config = checkedConfig(dir).copy(picturesBase = "https://p.example"))
            c.catalogue.read()
            return c.catalogue.title(c.catalogue.films.single()).description
        }
        val ours = title(entry(""))
        assertTrue(ours.overview!!.startsWith("A big, gentle rabbit"), ours.overview)
        assertEquals(listOf("Animation", "Comedy"), ours.genres)
        assertTrue(ours.poster!!.startsWith("https://p.example/tt1254207.jpg?v="))
        assertTrue(ours.backdrop!!.startsWith("https://p.example/tt1254207-wide.jpg?v="))
        assertEquals(10, ours.runtimeMinutes)
        val own = title(entry("\"overview\":\"The household's.\","))
        assertEquals("The household's.", own.overview)
        assertEquals(ours.poster, own.poster)
    }

    @Test
    fun `a checked item is left out when it names another film, or its checked file isn't one to stream`() = runBlocking<Unit> {
        fun film(id: String, imdb: String, file: String?) =
            """{"identifier":"$id","kind":"film","name":"$id","imdb":"$imdb",${file?.let { "\"file\":\"$it\"," } ?: ""}"licence":"$pd","credit":"x","checked":"x"}"""
        val dir = checkedList(
            friday.replace("tt0032599", "tt0000001"),
            film("sita_sings_the_blues", "tt1172203", "Sita_Sings_the_Blues_640x360_XviD.avi"),
            film("open_short", "tt7654321", "gone.mp4"),
            // Without a file, it's chosen as usual: a ten-minute film is too short.
            film("night_trailer_1080p", "tt0063350", null),
        )
        val archive = FakeArchive().apply { metadata["open_short"] = openShort }
        val c = connector(dir, archive, config = checkedConfig(dir))
        val report = assertNotNull(c.catalogue.read())

        assertEquals(emptyList(), c.catalogue.films)
        assertEquals(1, report.leftOut["ids disagree"])
        assertEquals(2, report.leftOut["checked file"])
        assertEquals(1, report.leftOut["too short"])
        val why = json.decodeFromString<Map<String, String>>(dir.resolve(Catalogue.LEFT_OUT).toFile().readText())
        assertEquals("it names tt0032599, and checked.json says it's tt0000001", why["his_girl_friday"])
        assertEquals("its checked file \"Sita_Sings_the_Blues_640x360_XviD.avi\" isn't an H.264 MP4", why["sita_sings_the_blues"])
        assertEquals("its checked file \"gone.mp4\" isn't among its files", why["open_short"])
    }

    @Test
    fun `a checked film whose file stops answering is left out at the next read, never streamed from another file`() = runBlocking<Unit> {
        val dir = checkedList(openShortEntry)
        val archive = FakeArchive().apply { metadata["open_short"] = openShort }
        val c = connector(dir, archive, config = checkedConfig(dir))
        c.catalogue.read()
        c.catalogue.markGone(c.catalogue.films.single())
        c.catalogue.read()
        assertEquals(emptyList(), c.catalogue.films, "the 4K file is there, but it isn't the one checked")
    }

    @Test
    fun `a catalogue read before the list was turned on is never served under it, and Couchdog hears of what went`() = runBlocking<Unit> {
        val dir = checkedList(friday)
        val before = connector(dir)
        before.catalogue.read()
        val night = before.catalogue.films.first { it.imdb == "tt0063350" }.id
        val friId = before.catalogue.films.first { it.imdb == "tt0032599" }.id
        assertEquals("https://creativecommons.org/licenses/by-sa/4.0/", before.catalogue.films.first { it.id == friId }.licence, "the uploader's, read without the list")

        val changed = mutableListOf<Int>()
        val dataDir = DataDir(dir)
        val archive = FakeArchive()
        val config = checkedConfig(dir)
        val catalogue = Catalogue(dataDir, Archive(archive.client, dataDir, config.archiveBase, config.userAgent, config.metadataMaxAge, TestClock(), { }), config, TestClock(), Checked.load(dataDir)) { changed += it }
        // Even His Girl Friday, which is checked, isn't served with the uploader's licence and credit before the first read.
        assertEquals(emptyList(), catalogue.films, "before its first read")
        catalogue.read()
        assertEquals(listOf(friId), catalogue.films.map { it.id })
        assertEquals(pd, catalogue.films.single().licence)
        assertTrue(night in changed, "the films taken away are in the first read's events")
        assertTrue(friId in changed, "and so is the one whose licence and credit changed")
    }

    @Test
    fun `CATALOGUE is all unless set to checked`() {
        assertFalse(Config.fromEnvironment(emptyMap()).checkedOnly)
        assertFalse(Config.fromEnvironment(mapOf("CATALOGUE" to "all")).checkedOnly)
        assertTrue(Config.fromEnvironment(mapOf("CATALOGUE" to "Checked")).checkedOnly)
        val e = kotlin.test.assertFailsWith<ConfigException> { Config.fromEnvironment(mapOf("CATALOGUE" to "Curated")) }
        assertEquals("CATALOGUE must be all or checked, not \"Curated\"", e.message)
    }
}
