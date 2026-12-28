package app.couchdog.archive

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShowsTest {
    @Test
    fun `episode numbers come from names, never guessed`() {
        assertEquals(EpisodeNumber(1, 19, null, "Bonanza "), EpisodeNames.numbered("Bonanza s01e19.mp4"))
        assertEquals(2 to 2, EpisodeNames.numbered("BonanzaS02e02.mp4")!!.let { it.season to it.number }, "as Bonanza_pd names some")
        assertEquals("Home Town", EpisodeNames.numbered("Tate-s01e01-HOME TOWN.mp4")!!.name)
        assertEquals("The Lone Ranger Fights on", EpisodeNames.numbered("The Lone Ranger 1949 (S01E02) The Lone Ranger Fights on.mp4")!!.name)
        assertEquals(2 to 8, EpisodeNames.numbered("Bonanza-TheAbductionEp2x08.mp4")!!.let { it.season to it.number })
        assertEquals("The Name", EpisodeNames.numbered("Show Season 3 Episode 4 - The Name.mp4")!!.name)
        assertEquals("Death on Sun Mountain", EpisodeNames.numbered("Bonanza s01e05 DeathOnSunMountain.mp4")!!.name, "words run together by capitals are split and spaced")
        assertEquals("The Abduction", EpisodeNames.numbered("Bonanza 2x08 TheAbduction.mp4")!!.name)
        assertEquals("Home Town", EpisodeNames.numbered("Show s01e01 HomeTown.mp4")!!.name)
        assertEquals("Mr. Smith", EpisodeNames.numbered("Show s01e02 Mr. Smith.mp4")!!.name, "a name with spaces is left as it is")
        assertEquals("Ep7", EpisodeNames.numbered("Show s01e03 Ep7.mp4")!!.name, "a letter and a digit aren't two words")
        assertEquals("Second Avenue Assassin", EpisodeNames.numbered("MAN WITH A CAMERA s01e01 Second Avenue Assassin.ia.mp4")!!.name)
        assertEquals("The Speckled Band", EpisodeNames.numbered("s01e01.The.Speckled.Band.mp4")!!.name)
        assertNull(EpisodeNames.numbered("Bonanza s01e19 HD.mp4")!!.name, "a copy's quality isn't the episode's name")
        assertEquals("Wednesday Night", EpisodeNames.numbered("Show s02e01 Wednesday Night.mp4")!!.name, "only whole words go")
        assertNull(EpisodeNames.numbered("Sherlock Holmes 01 The Case of the Cunningham Heritage.mp4"))
        assertNull(EpisodeNames.numbered("Video 1920x1080.mp4"), "a resolution isn't an episode")
        assertNull(EpisodeNames.numbered("Dragnet-theBigFraud.mp4"))
        assertNull(EpisodeNames.numbered("S01.mp4"), "a season with no episode")
        assertNull(EpisodeNames.numbered("Classes 2 e 3.mp4"))
        assertEquals(1 to 1, EpisodeNames.absolute("Sherlock Holmes 01 The Case of the Cunningham Heritage.mp4")!!.let { it.season to it.number })
        assertEquals(1 to 1, EpisodeNames.absolute("(1954)-Sherlock Holmes Ep 1.mp4")!!.let { it.season to it.number }, "a year isn't a number")
    }

    @Test
    fun `parts and double episodes are refused`() {
        for (name in listOf("Show s01e03 Part 1.mp4", "Show s01e03 pt.2.mp4", "Show s01e03 CD1.mp4", "Show s01e03 Part Two.mp4")) {
            assertEquals("it's one part of an episode", EpisodeNames.numbered(name)!!.refused, name)
        }
        for (name in listOf("Show s01e01e02.mp4", "Show s01e01-e02.mp4", "Show s01e01-02.mp4", "Show 1x01-1x02.mp4", "Show s01e01 & e02.mp4")) {
            assertEquals("it holds two episodes", EpisodeNames.numbered(name)!!.refused, name)
        }
        assertNull(EpisodeNames.numbered("Tate-s01e01-HOME TOWN.mp4")!!.refused)
        assertNull(EpisodeNames.numbered("Show s01e01 - 1959 Pilot.mp4")!!.refused, "a year after isn't a second episode")
    }

    @Test
    fun `the text before the number must be the show`() {
        val names = listOf("The Cisco Kid")
        assertTrue(EpisodeNames.isShow("The Cisco Kid ", names))
        assertTrue(EpisodeNames.isShow("", names))
        assertTrue(EpisodeNames.isShow("Cisco Kid - ", names))
        assertFalse(EpisodeNames.isShow("Hopalong Cassidy ", names))
        assertTrue(EpisodeNames.isShow("Bonanza-TheAbductionEp", listOf("Bonanza")), "the show, then the episode's title")
        assertTrue(EpisodeNames.isShow("The Lone Ranger 1949 (", listOf("The Lone Ranger")))
        assertTrue(EpisodeNames.isShow("(1954)-Sherlock Holmes Ep ", listOf("Sherlock Holmes")))
        assertFalse(EpisodeNames.isShow("Bonanzaville ", listOf("Bonanza")))
    }

    @Test
    fun `a show's name and year from an item's title, a year in brackets first`() {
        assertEquals("Tate" to 1960, ShowCatalogue.showName("Tate (TV Series 1960)"))
        assertEquals("The Adventures of Sherlock Holmes" to 1954, ShowCatalogue.showName("The Adventures of Sherlock Holmes (1954)"))
        assertEquals("The Lone Ranger" to 1949, ShowCatalogue.showName("The Lone Ranger 1949 (S01E02) The Lone Ranger Fights On"))
        assertEquals("Bonanza" to null, ShowCatalogue.showName("Bonanza - The Abduction Ep 2x08"))
        assertEquals("Dragnet" to null, ShowCatalogue.showName("Dragnet: The Big Fraud"))
        assertEquals("Highway Patrol" to 1955, ShowCatalogue.showName("Highway Patrol 1957 (1955)"), "the bracketed year wins")
    }

    @Test
    fun `a series' run holds a year, a year either side`() {
        val s = Series("Q1", startYears = listOf(1959), endYears = listOf(1973))
        assertTrue(s.ran(1958) && s.ran(1966) && s.ran(1974))
        assertFalse(s.ran(1957) || s.ran(1975))
        assertFalse(Series("Q2").ran(1960), "no dates, no run")
        assertTrue(Series("Q3", publishedYears = listOf(1951)).ran(1951))
    }

    @Test
    fun `shows are named by the list, Wikidata or their own IMDb id, and left out at any doubt`() = runBlocking<Unit> {
        val c = connector()
        val report = c.showCatalogue.read()!!
        val shows = c.showCatalogue.shows
        assertEquals(listOf("tt0052451", "tt0046642", "tt0053545", "tt0042093", "tt0047734"), shows.map { it.imdb })
        assertEquals(mapOf(Route.LIST to 3, Route.WIKIDATA to 1, Route.ITEM to 1), c.showCatalogue.routes)
        assertEquals(
            mapOf(
                "rights" to 1, "no year" to 1, "several on Wikidata" to 2, "absolute numbering" to 1, "IMDb id not a series" to 1,
                "not on Wikidata" to 3, "language" to 1, "undated on Wikidata" to 1,
            ),
            report.leftOut,
        )
        val tate = shows.first { it.name == "Tate" }
        assertEquals(mapOf("imdb" to "tt0053545", "tmdb" to "14457", "tvdb" to "77506"), tate.ids)
        assertEquals(listOf("Home Town", "Stopover"), tate.episodes.map { it.name })
        val sherlock = shows.first { it.imdb == "tt0046642" }
        assertEquals(listOf(1 to 1, 1 to 2), sherlock.episodes.map { it.season to it.number })
        assertEquals("The Case of Lady Beryl", sherlock.episodes[1].name, "TMDB's name, from the list, not the file's \"Case Of\"")
        // The show's description is Wikidata's, never an upload's (the item says "The 1954 series with Ronald Howard.").
        assertEquals("1954 television series", sherlock.overview)
        val cisco = shows.first { it.imdb == "tt0042093" }
        assertEquals("4001", cisco.tmdb)
        assertEquals(1950, cisco.year)
        assertEquals("The Gay Caballero", cisco.episodes.first().name)
        // The year shown is the series' start, not the title's.
        assertEquals(1955, shows.first { it.imdb == "tt0047734" }.year)
    }

    @Test
    fun `a description link never names a show, and an item's own id must be the title's series`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val c = connector(archive = archive)
        c.showCatalogue.read()
        // "From the producer of Bonanza" links Bonanza's IMDb page; the item isn't Bonanza.
        assertTrue(c.showCatalogue.shows.flatMap { it.episodes }.none { it.identifier == "producer_of_bonanza" })
        // An item whose own IMDb id is Highway Patrol's, under another show's name, isn't Highway Patrol.
        archive.metadata["highway_patrol_s01e01"] = fixture("tv/highway_patrol_s01e01.json").replace("Highway Patrol S01E01 Prison Break\",", "Ride the Range S01E01\",")
        val other = connector(archive = archive)
        val report = other.showCatalogue.read()!!
        assertEquals(1, report.leftOut["IMDb id another series"])
    }

    @Test
    fun `the class filter keeps out episodes and films`() = runBlocking<Unit> {
        val c = connector()
        c.showCatalogue.read()
        // "Air (2009)" is Stargate Universe's three-part episode; Bender's Big Score is a film and a four-part episode.
        assertTrue(c.showCatalogue.shows.none { it.imdb == "tt1394933" || it.imdb == "tt0471711" })
        val wd = Wikidata(FakeArchive().client, DataDir(tempDataDir()), "https://wikidata.test/sparql", Config.USER_AGENT, TestClock(), wait = {})
        assertEquals(emptyList(), wd.seriesNamed("Air"))
        assertEquals(emptyList(), wd.seriesNamed("Bender's Big Score"))
        assertEquals(listOf("Q862187"), wd.seriesNamed("Ponderosa").map { it.item }, "an alias counts")
    }

    @Test
    fun `a curated item carrying an episode's IMDb id is its show when Wikidata says the episode is part of it`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val c = connector(archive = archive)
        c.showCatalogue.read()
        assertEquals(2, c.showCatalogue.shows.first { it.imdb == "tt0053545" }.episodes.size, "tateseason1 names tt9900001, a Tate episode")
        archive.wikidata.partOf.clear()
        val again = connector(archive = archive)
        val report = again.showCatalogue.read()!!
        assertEquals(1, report.leftOut["ids disagree"])
    }

    @Test
    fun `a show's episodes come from all its uploads, never a fragment, part or another show's file`() = runBlocking<Unit> {
        val c = connector()
        c.showCatalogue.read()
        val bonanza = c.showCatalogue.shows.first { it.imdb == "tt0052451" }
        assertEquals(listOf(1 to 19, 1 to 20, 2 to 8), bonanza.episodes.map { it.inFiles }, "s01e21 is a 2-minute fragment")
        assertEquals(listOf(1 to 1, 1 to 2, 2 to 1), bonanza.episodes.map { it.season to it.number }, "a season's episodes are numbered in order, 1 to n")
        assertEquals("Bonanza-TheAbductionEp2x08", bonanza.episodes.last().identifier, "a one-episode upload, numbered in its name")
        assertEquals("Bonanza S02E01 The Abduction. Public Domain Mark 1.0.", bonanza.episodes.last().credit, "the films' form, with no archive.org address")
        // Parts, a double episode, another show's file, and one number on files of different lengths: only 1 and 2 are left.
        assertEquals(listOf(1, 2), c.showCatalogue.shows.first { it.imdb == "tt0042093" }.episodes.map { it.number })
        // As Couchdog reads it: our words and pictures, by its series' IMDb id.
        val said = c.showCatalogue.title(bonanza).description
        assertTrue("Ponderosa" in said.overview!!, said.overview)
        assertEquals(listOf("Western", "Drama"), said.genres)
        assertTrue("/tt0052451.jpg?v=" in said.poster!!)
        assertTrue("/tt0052451-wide.jpg?v=" in said.backdrop!!)
    }

    private fun localList(dir: java.nio.file.Path, entry: String) =
        Files.writeString(dir.resolve(Curated.FILE), """{"shows":[{"name":"Bonanza","imdb":"tt0052451","tmdb":"1018","tvdb":"73378",$entry}]}""")

    /** A data folder whose `checked.json` holds [entries], and leaves out the shipped list. */
    private fun checkedList(vararg entries: String) = tempDataDir().also {
        val shipped = Checked.load(DataDir(tempDataDir())).titles.joinToString(",") { t -> "\"${t.identifier}\"" }
        Files.writeString(it.resolve(Checked.FILE), entries.joinToString(",", """{"leaveOut":[$shipped],"titles":[""", "]}"))
    }

    private val checkedBonanza = """{"identifier":"Bonanza_pd","kind":"show","episodes":["S01E20"],"licence":"https://creativecommons.org/publicdomain/mark/1.0/",
        "credit":"NBC. Public domain in the US: copyright not renewed.","checked":"Not renewed."}"""

    @Test
    fun `with CATALOGUE=checked only the checked items' checked episodes are listed, at their files' numbers, with the check's credit`() = runBlocking<Unit> {
        val dir = checkedList(
            checkedBonanza,
            // Named by Wikidata without the list, but a checked show must be in shows.json.
            """{"identifier":"the_cisco_kid_1950","kind":"show","licence":"https://creativecommons.org/publicdomain/mark/1.0/","credit":"PD.","checked":"x"}""",
        )
        val archive = FakeArchive()
        val c = connector(dir, archive, config = testConfig(dir).copy(checkedOnly = true, maxShows = 1))
        val report = c.showCatalogue.read()!!
        val bonanza = c.showCatalogue.shows.single()
        assertEquals("tt0052451", bonanza.imdb)
        assertEquals(listOf(1 to 20), bonanza.episodes.map { it.inFiles }, "not S01E19, nor the other uploads' episodes")
        assertEquals(20, bonanza.episodes.single().number, "a checked list of some episodes isn't renumbered 1 to n")
        assertEquals("Bonanza S01E20 The Fear Merchants. NBC. Public domain in the US: copyright not renewed.", bonanza.episodes.single().credit)
        assertEquals(0, archive.requests.count { it.url.encodedPath.startsWith("/services/search") }, "the search isn't read")
        assertEquals(1, report.leftOut["not in shows.json"])
    }

    @Test
    fun `shows read before the list was turned on are never served under it, and Couchdog hears of them`() = runBlocking<Unit> {
        val dir = checkedList(checkedBonanza)
        val before = connector(dir)
        before.showCatalogue.read()
        val ids = before.showCatalogue.shows.map { it.id }
        assertTrue(ids.size > 1)

        val changed = mutableListOf<Pair<Int, List<Int>?>>()
        val data = DataDir(dir)
        val archive = FakeArchive()
        val config = testConfig(dir).copy(checkedOnly = true)
        val a = Archive(archive.client, data, config.archiveBase, config.userAgent, config.metadataMaxAge, TestClock(), { })
        val shows = ShowCatalogue(data, a, Wikidata(archive.client, data, config.wikidataSparql, config.userAgent, TestClock(), wait = { }), Curated.load(data), config, TestClock(), Checked.load(data)) { changed += it }
        // Even Bonanza's S01E20, which is checked, carried the uploader's credit: nothing is served before the first read.
        assertEquals(emptyList(), shows.shows, "before its first read")
        shows.read()
        assertEquals(listOf(1 to 20), shows.shows.single().episodes.map { it.inFiles })
        assertEquals(ids.sorted(), changed.map { it.first }.sorted(), "every show taken away or changed is in the first read's events")
        assertTrue(changed.all { it.second == null }, "named whole")
    }

    @Test
    fun `the same episode in several uploads keeps the best copy, its name and credit its own`() = runBlocking<Unit> {
        val dir = tempDataDir()
        localList(dir, """"prefixes":["Bonanza-S01E19"]""")
        val c = connector(dir)
        c.showCatalogue.read()
        val e19 = c.showCatalogue.shows.first { it.imdb == "tt0052451" }.episodes.first { it.inFiles == 1 to 19 }
        assertEquals("Bonanza-S01E19-HD", e19.identifier, "the 720p upload beats the 360p one")
        assertEquals("Bonanza S01E01. CC0 1.0.", e19.credit, "the chosen copy's licence")
    }

    @Test
    fun `a list that says its files' numbers are the show's keeps them, and gives the show's own names`() = runBlocking<Unit> {
        val dir = tempDataDir()
        localList(dir, """"identifiers":["Bonanza_pd","Bonanza-TheAbductionEp2x08","Bonanza-S01E19-HD","Bonanza-S01E19-SD"],"keepNumbers":true,"episodeNames":{"s01e19":"The Mustang"}""")
        val c = connector(dir)
        c.showCatalogue.read()
        val bonanza = c.showCatalogue.shows.first { it.imdb == "tt0052451" }
        assertEquals(listOf(1 to 19, 1 to 20, 2 to 8), bonanza.episodes.map { it.season to it.number })
        val e19 = bonanza.episodes.first { it.number == 19 }
        assertEquals("The Mustang", e19.name)
        assertEquals("Bonanza S01E19 The Mustang. CC0 1.0.", e19.credit)
    }

    @Test
    fun `without that, a season's episodes are numbered 1 to n in the order their files give, and their ids stay`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val archive = FakeArchive()
        val first = connector(dir, archive)
        first.showCatalogue.read()
        val before = first.showCatalogue.shows.first { it.imdb == "tt0052451" }.episodes.filter { it.season == 1 }
        assertEquals(listOf(1, 2), before.map { it.number })
        assertEquals(listOf(19, 20), before.map { it.inFiles.second })
        // The same files read again keep their ids (they go by the files' numbers).
        val again = connector(dir, archive)
        again.showCatalogue.read()
        assertEquals(before.map { it.id }, again.showCatalogue.shows.first { it.imdb == "tt0052451" }.episodes.filter { it.season == 1 }.map { it.id })
    }

    @Test
    fun `copies that disagree on an episode's name follow the curated upload, else the most uploads, else none`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val archive = FakeArchive()
        archive.metadata["Bonanza_pd"] = fixture("tv/Bonanza_pd.json").replace("Bonanza s01e19.mp4", "Bonanza s01e19 A Rose for Lotta.mp4")
        archive.metadata["Bonanza-S01E19-HD"] = fixture("tv/Bonanza-S01E19-HD.json").replace("Bonanza s01e19 HD.mp4", "Bonanza s01e19 The Mustang HD.mp4")
        // Matched by a prefix, the HD upload isn't one the list names exactly: Bonanza_pd's numbering wins, though it's 360p.
        localList(dir, """"prefixes":["Bonanza-S01E19"]""")
        val c = connector(dir, archive)
        c.showCatalogue.read()
        val e19 = c.showCatalogue.shows.first { it.imdb == "tt0052451" }.episodes.first { it.inFiles == 1 to 19 }
        assertEquals("Bonanza_pd", e19.identifier)
        assertEquals("A Rose for Lotta", e19.name)
        // Both named exactly by the list, one upload each: nothing settles it, and the episode is left out.
        val dir2 = tempDataDir()
        localList(dir2, """"identifiers":["Bonanza-S01E19-HD"]""")
        val both = connector(dir2, archive)
        both.showCatalogue.read()
        assertTrue(both.showCatalogue.shows.first { it.imdb == "tt0052451" }.episodes.none { it.inFiles == 1 to 19 })
    }

    @Test
    fun `an episode left out because its copies disagree takes no number, so a season's numbers run 1 to n`() = runBlocking<Unit> {
        val archive = FakeArchive()
        archive.metadata["Bonanza_pd"] = fixture("tv/Bonanza_pd.json").replace("Bonanza s01e20.mp4", "Bonanza s01e20 First Name.mp4").replace("120.5", "2892.0")
        archive.metadata["Bonanza-S01E19-HD"] = fixture("tv/Bonanza-S01E19-HD.json").replace("Bonanza s01e19 HD.mp4", "Bonanza s01e20 Second Name HD.mp4")
        val dir = tempDataDir()
        // Both uploads named exactly by the list: nothing settles episode 20's name, so it's left out of the middle of season 1.
        localList(dir, """"identifiers":["Bonanza_pd","Bonanza-S01E19-HD"]""")
        val c = connector(dir, archive)
        c.showCatalogue.read()
        val season1 = c.showCatalogue.shows.first { it.imdb == "tt0052451" }.episodes.filter { it.season == 1 }
        assertEquals(listOf(19, 21), season1.map { it.inFiles.second })
        assertEquals(listOf(1, 2), season1.map { it.number })
    }

    @Test
    fun `keepNumbers and the list's names come from the entry for the show, whichever upload comes first`() = runBlocking<Unit> {
        val dir = tempDataDir()
        // The entry names only the HD upload; the others are named by the shipped list or their own ids.
        localList(dir, """"identifiers":["Bonanza-S01E19-HD"],"keepNumbers":true,"episodeNames":{"S01E19":"The Mustang"}""")
        val c = connector(dir)
        c.showCatalogue.read()
        val bonanza = c.showCatalogue.shows.first { it.imdb == "tt0052451" }
        assertEquals(listOf(19, 20, 8), bonanza.episodes.map { it.number })
        assertEquals("The Mustang", bonanza.episodes.first { it.number == 19 }.name)
    }

    @Test
    fun `turning keepNumbers on puts the carried episodes back at their files' numbers, with none mixed or doubled`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val archive = FakeArchive()
        connector(dir, archive).showCatalogue.read()
        // The list now keeps the files' numbers; the one-episode upload isn't reached this time, so its episode is carried.
        localList(dir, """"identifiers":["Bonanza_pd","Bonanza-S01E19-HD"],"keepNumbers":true""")
        archive.unlisted += "Bonanza-TheAbductionEp2x08"
        val c = connector(dir, archive)
        c.showCatalogue.read()
        val bonanza = c.showCatalogue.shows.first { it.imdb == "tt0052451" }
        assertEquals(listOf(1 to 19, 1 to 20, 2 to 8), bonanza.episodes.map { it.season to it.number })
        assertEquals(bonanza.episodes.size, bonanza.episodes.map { it.season to it.number }.toSet().size)
    }

    @Test
    fun `an episodeNames key that isn't S01E19 is left out when the list loads`() {
        val shows = Curated.parse(
            """{"shows":[{"name":"X","imdb":"tt0052451","identifiers":["a"],"episodeNames":{"S1E19":"a","1x19":"b","S01E19 ":"c","s01e20":"Twenty","S01E21":"Twenty-one"}}]}""", "test",
        )
        assertEquals(mapOf("S01E20" to "Twenty", "S01E21" to "Twenty-one"), shows.single().episodeNames)
    }

    @Test
    fun `names with Mc or Mac in them aren't split`() {
        assertEquals("McCloud", EpisodeNames.numbered("Show s01e05 McCloud.mp4")!!.name)
        assertEquals("MacGyver", EpisodeNames.numbered("Show s01e05 MacGyver.mp4")!!.name)
        assertEquals("Death on McCloud", EpisodeNames.numbered("Show s01e05 DeathOnMcCloud.mp4")!!.name)
        assertEquals("Death on Sun Mountain", EpisodeNames.numbered("Show s01e05 DeathOnSunMountain.mp4")!!.name)
    }

    @Test
    fun `ids for shows and episodes are kept and never used again, and episodes not read this time stay`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val archive = FakeArchive()
        val first = connector(dir, archive)
        first.showCatalogue.read()
        val ids = first.showCatalogue.shows.flatMap { s -> s.episodes.map { "${s.imdb}/${it.season}/${it.inFiles.second}" to it.id } }.toMap()
        val again = connector(dir, archive)
        again.showCatalogue.read()
        assertEquals(ids, again.showCatalogue.shows.flatMap { s -> s.episodes.map { "${s.imdb}/${it.season}/${it.inFiles.second}" to it.id } }.toMap())
        // An upload the read doesn't reach this time: its episode stays.
        archive.unlisted += "Bonanza-TheAbductionEp2x08"
        again.showCatalogue.read()
        assertTrue(again.showCatalogue.shows.first { it.imdb == "tt0052451" }.episodes.any { it.inFiles == 2 to 8 })
        // Back, as another episode: that one gets a new id.
        archive.unlisted -= "Bonanza-TheAbductionEp2x08"
        archive.metadata["Bonanza-TheAbductionEp2x08"] = fixture("tv/Bonanza-TheAbductionEp2x08.json").replace("2x08", "2x09")
        val clock = TestClock().also { it.advance(8 * 24 * 3600L) }
        val later = connector(dir, archive, clock = clock)
        later.showCatalogue.read()
        val season2 = later.showCatalogue.shows.first { it.imdb == "tt0052451" }.episodes.filter { it.season == 2 }
        assertEquals(listOf(9), season2.map { it.inFiles.second })
        assertTrue(season2.single().id > ids.values.max())
    }

    @Test
    fun `each read asks the search afresh, and a cursor that repeats fails the read`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val clock = TestClock()
        val c = connector(archive = archive, clock = clock)
        c.showCatalogue.read()
        clock.advance(3600)
        c.showCatalogue.read()
        val fields = archive.requests.filter { it.url.parameters["q"].orEmpty().contains("classic_tv") }.map { it.url.parameters["fields"] }
        assertEquals(2, fields.distinct().size, "a field per read: $fields")
        archive.stuck = true
        val before = c.showCatalogue.shows
        assertNull(c.showCatalogue.read())
        assertEquals("The Internet Archive is having trouble right now.", (c.showCatalogue.state as ReadState.Failed).why)
        assertEquals(before, c.showCatalogue.shows)
    }

    @Test
    fun `the shows are in place before their events are written`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val archive = FakeArchive()
        lateinit var catalogue: ShowCatalogue
        var seen = -1
        val config = testConfig(dir)
        val data = DataDir(dir)
        val wd = Wikidata(archive.client, data, config.wikidataSparql, config.userAgent, Clock.systemUTC(), wait = {})
        val a = Archive(archive.client, data, config.archiveBase, config.userAgent, config.metadataMaxAge, Clock.systemUTC())
        catalogue = ShowCatalogue(data, a, wd, Curated.load(data), config, Clock.systemUTC()) { _ -> seen = catalogue.shows.size }
        catalogue.read()
        assertEquals(5, seen)
    }

    @Test
    fun `a credit change alone, with the same file, names the episodes in an event`() = runBlocking<Unit> {
        val archive = FakeArchive()
        val clock = TestClock()
        val events = mutableListOf<Pair<Int, List<Int>?>>()
        val dir = tempDataDir()
        val c = connector(dir, archive, clock = clock)
        c.showCatalogue.read()
        val bonanza = c.showCatalogue.shows.first { it.imdb == "tt0052451" }
        val e19 = bonanza.episodes.first { it.inFiles == 1 to 19 }
        assertEquals("Bonanza S01E01 The Gunmen. Public Domain Mark 1.0.", e19.credit)
        // The uploader adds who made it: the credit changes, the file doesn't.
        archive.metadata["Bonanza_pd"] = fixture("tv/Bonanza_pd.json").replace(""""title":""", """"creator":"NBC","title":""")
        clock.advance(8 * 24 * 3600L)
        val config = testConfig(dir)
        val data = DataDir(dir)
        val wd = Wikidata(archive.client, data, config.wikidataSparql, config.userAgent, clock, wait = {})
        val a = Archive(archive.client, data, config.archiveBase, config.userAgent, config.metadataMaxAge, clock)
        val again = ShowCatalogue(data, a, wd, Curated.load(data), config, clock) { events += it }
        again.read()
        val now = again.shows.first { it.imdb == "tt0052451" }.episodes.first { it.inFiles == 1 to 19 }
        assertEquals(e19.version, now.version)
        assertEquals("Bonanza S01E01 The Gunmen, NBC. Public Domain Mark 1.0.", now.credit)
        val expected: List<Pair<Int, List<Int>?>> = listOf(bonanza.id to bonanza.episodes.filter { it.identifier == "Bonanza_pd" }.map { it.id }.sorted())
        assertEquals(expected, events.toList())
    }

    @Test
    fun `Wikidata's answers are cached`() = runBlocking<Unit> {
        val dir = tempDataDir()
        val archive = FakeArchive()
        connector(dir, archive).showCatalogue.read()
        val asked = archive.wikidata.asked.size
        assertTrue(asked > 0)
        connector(dir, archive).showCatalogue.read()
        assertEquals(asked, archive.wikidata.asked.size)
    }

    @Test
    fun `the curated list is checked when it's read`() {
        fun refused(text: String) = assertFailsWith<StateException> { Curated.parse(text, "test") }.message!!
        assertTrue(refused("""{"shows":[{"name":"X","imdb":"0052451","identifiers":["x"]}]}""").contains("isn't an IMDb id"))
        assertTrue(refused("""{"shows":[{"name":"X","imdb":"tt0052451"}]}""").contains("names no identifiers"))
        assertTrue(refused("""{"shows":[{"name":"X","imdb":"tt0052451","prefixes":["Bon"]}]}""").contains("prefix shorter"))
        assertTrue(refused("""{"shows":[{"name":"X","imdb":"tt0000001","identifiers":["a"]},{"name":"Y","imdb":"tt0000002","identifiers":["a"]}]}""").contains("is under X and Y"))
        assertTrue(refused("""{"shows":[{"name":"X","imdb":"tt0052451","tmdb":"1","identifiers":["a"]},{"name":"X","imdb":"tt0052451","tmdb":"2","identifiers":["b"]}]}""").contains("different TMDB"))
        val shipped = Curated.load(DataDir(tempDataDir()))
        assertEquals("tt0052451", shipped.match("Bonanza-TheAbductionEp2x08")!!.imdb)
        assertNull(shipped.match("Bonanza-TheStranger"), "only the uploads it names")
        assertEquals("tt0041038", shipped.match("the-lone-ranger-1949-s-01-e-02-the-lone-ranger-fights-on")!!.imdb)
        assertNull(shipped.match("theloneranger_201705"))
    }

    private val eventsToken = "e".repeat(40)

    @Test
    fun `the shows source over the protocol`() {
        val archive = FakeArchive()
        val c = connector(archive = archive)
        testApplication {
            application { connector(c) }
            c.showCatalogue.read()
            val code = c.pairings.currentCode().first
            val answer = client.post("/couchdog/pair") {
                contentType(ContentType.Application.Json)
                setBody(
                    """{"code":"$code","couchdog":{"instance":"cd","address":"http://127.0.0.1"},"eventsToken":"$eventsToken",
                       "sources":[{"key":"shows","sourceId":"tv"}],"space":{"kind":"library","roots":["/data/tv"]}}""",
                )
            }.bodyAsText().let { json.parseToJsonElement(it).jsonObject }
            assertEquals(listOf("shows"), answer["sources"]!!.jsonArray.map { it.jsonObject["key"]!!.jsonPrimitive.content })
            val token = answer["token"]!!.jsonPrimitive.content
            val stream = answer["sources"]!!.jsonArray[0].jsonObject["stream"]!!.jsonPrimitive.content
            suspend fun get(path: String) = client.get("/couchdog/v1/sources/tv/$path") { header(HttpHeaders.Authorization, "Bearer $token") }
            suspend fun obj(path: String) = json.parseToJsonElement(get(path).bodyAsText()).jsonObject

            val bonanza = c.showCatalogue.shows.first { it.imdb == "tt0052451" }
            val title = obj("titles/${bonanza.id}")
            assertEquals("show", title["kind"]!!.jsonPrimitive.content)
            assertEquals("true", title["hasFile"].toString())
            assertEquals(3, title["files"]!!.jsonPrimitive.int)
            assertNull(title["playable"])
            // aired and total are the highest number held: a season's episodes are numbered 1 to n, so Bonanza's season 1 here is 2 of 2.
            assertEquals(
                """[{"number":1,"wanted":false,"files":2,"aired":2,"total":2},{"number":2,"wanted":false,"files":1,"aired":1,"total":1}]""",
                title["seasons"].toString(),
            )
            val episodes = obj("titles/${bonanza.id}/episodes?pictures=false")["episodes"]!!.jsonArray.map { it.jsonObject }
            assertEquals(3, episodes.size)
            assertTrue(episodes.all { it["title"]!!.jsonPrimitive.int == bonanza.id && it["wanted"].toString() == "false" && it["playable"] != null })
            val e = episodes.first()
            val eid = e["id"]!!.jsonPrimitive.int
            assertEquals(bonanza.id, obj("episodes/$eid/show")["title"]!!.jsonPrimitive.int)
            val play = obj("episodes/$eid/play")
            assertEquals("https://archive.test/download/Bonanza_pd/Bonanza%20s01e19.mp4", play["url"]!!.jsonPrimitive.content)
            // Revision 3: the playable carries the Play's credit and licence, the same words.
            val playable = e["playable"]!!.jsonObject
            assertEquals(playable["version"], play["version"])
            assertEquals(playable["credit"], play["credit"])
            assertEquals(playable["licence"], play["licence"])
            assertTrue(play["credit"]!!.jsonPrimitive.content.startsWith("Bonanza S01E01 The Gunmen."))
            assertEquals("not_found", obj("titles/${bonanza.id}/play")["error"]!!.jsonPrimitive.content, "a show plays by its episodes")
            assertEquals("not_found", obj("episodes/999999/play")["error"]!!.jsonPrimitive.content)
            assertEquals("not_found", obj("titles/999999/episodes")["error"]!!.jsonPrimitive.content)
            assertEquals(listOf("tt0052451"), obj("titles?ids=%7B%22tvdb%22%3A%2273378%22%7D")["titles"]!!.jsonArray.map { it.jsonObject["ids"]!!.jsonObject["imdb"]!!.jsonPrimitive.content })

            // An episode whose file is gone: at once no playable, the season counts one fewer, and an event names it.
            archive.gone += "/download/Bonanza_pd/Bonanza%20s01e19.mp4"
            assertEquals("not_found", obj("episodes/$eid/play")["error"]!!.jsonPrimitive.content)
            val after = obj("titles/${bonanza.id}/episodes")["episodes"]!!.jsonArray.map { it.jsonObject }.first { it["id"]!!.jsonPrimitive.int == eid }
            assertNull(after["playable"])
            assertEquals(1, obj("titles/${bonanza.id}")["seasons"]!!.jsonArray[0].jsonObject["files"]!!.jsonPrimitive.int)
            val events = obj("events?stream=$stream")["events"]!!.jsonArray.map { it.jsonObject }
            assertEquals("""{"seq":1,"at":"2026-12-14T20:00:00Z","type":"playable_changed","title":${bonanza.id},"episodes":[$eid]}""", events.last().toString())
            // At the next read it's gone: its only copy is passed over, and another event names it.
            c.showCatalogue.read()
            assertTrue(obj("titles/${bonanza.id}/episodes")["episodes"]!!.jsonArray.none { it.jsonObject["id"]!!.jsonPrimitive.int == eid })
            // (And the season's other episode, now numbered 1 and credited so: its credit changed.)
            val named = obj("events?stream=$stream")["events"]!!.jsonArray.flatMap { it.jsonObject["episodes"]!!.jsonArray.map { id -> id.jsonPrimitive.int } }
            assertTrue(eid in named, "$named")
            assertFalse("@" in get("titles").bodyAsText())
            assertIs<ReadState.Read>(c.showCatalogue.state)
        }
    }
}
