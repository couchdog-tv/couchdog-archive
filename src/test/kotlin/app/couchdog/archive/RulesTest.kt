package app.couchdog.archive

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RulesTest {
    private fun meta(text: String) = json.parseToJsonElement(text).jsonObject

    @Test
    fun `rights name Creative Commons or public domain`() {
        listOf(
            "http://creativecommons.org/publicdomain/mark/1.0/",
            "https://creativecommons.org/publicdomain/zero/1.0/",
            "http://creativecommons.org/licenses/publicdomain/",
            "https://creativecommons.org/licenses/by/4.0/",
            "https://www.creativecommons.org/licenses/by-nc-sa/3.0/us/",
            " https://creativecommons.org/licenses/by-sa/4.0 ",
        ).forEach { assertTrue(Rights.shareable(it), it) }
        listOf(
            null, "", "http://example.com/all-rights-reserved", "https://creativecommons.org/", "https://creativecommons.org/licenses/",
            "https://creativecommons.org.evil.example/licenses/by/4.0/", "ftp://creativecommons.org/licenses/by/4.0/", "not a url",
            // Not on the allow-list: a sampling licence, an old developing-nations one, a page that isn't a licence.
            "https://creativecommons.org/licenses/sampling+/1.0/", "https://creativecommons.org/licenses/devnations/2.0/",
            "https://creativecommons.org/licenses/mylicense/", "https://creativecommons.org/publicdomain/certification/1.0/",
        ).forEach { assertFalse(Rights.shareable(it), it.toString()) }
        listOf("by-nd", "by-nc", "by-nc-nd", "by-nc-sa").forEach { assertTrue(Rights.shareable("https://creativecommons.org/licenses/$it/2.5/"), it) }
    }

    @Test
    fun `a rights field saying all rights are reserved vetoes the item`() {
        assertTrue(Rights.reserved(meta("""{"rights":"© 1999 Somebody. All Rights Reserved."}""")))
        assertTrue(Rights.reserved(meta("""{"rights":["Public", "ALL RIGHTS RESERVED"]}""")))
        assertFalse(Rights.reserved(meta("""{"rights":"Public domain in the USA"}""")))
        assertFalse(Rights.reserved(meta("""{"title":"x"}""")))
    }

    @Test
    fun `licences have names for the credit`() {
        assertEquals("Public Domain Mark 1.0", Rights.name("http://creativecommons.org/publicdomain/mark/1.0/"))
        assertEquals("CC0 1.0", Rights.name("https://creativecommons.org/publicdomain/zero/1.0/"))
        assertEquals("Public domain", Rights.name("http://creativecommons.org/licenses/publicdomain/"))
        assertEquals("CC BY-SA 4.0", Rights.name("https://creativecommons.org/licenses/by-sa/4.0/"))
        assertEquals("CC BY-NC 3.0 US", Rights.name("https://creativecommons.org/licenses/by-nc/3.0/us/"))
    }

    @Test
    fun `an IMDb id comes from external-identifier or the imdb field`() {
        assertEquals(Imdb.One("tt0063350", "external-identifier"), Rules.imdb(meta("""{"external-identifier":["urn:oclc:1","urn:imdb:tt0063350"]}"""), false))
        assertEquals(Imdb.One("tt0063350", "external-identifier"), Rules.imdb(meta("""{"external-identifier":"urn:imdb:tt0063350"}"""), false))
        assertEquals(Imdb.One("tt0032599", "imdb"), Rules.imdb(meta("""{"imdb":"https://www.imdb.com/title/tt0032599/"}"""), false))
        // The same id twice is one id; two different ones are a guess, so none.
        assertEquals(Imdb.One("tt0063350", "external-identifier"), Rules.imdb(meta("""{"external-identifier":"urn:imdb:tt0063350","imdb":"tt0063350"}"""), false))
        assertEquals(Imdb.Several(setOf("tt0063350", "tt0000001")), Rules.imdb(meta("""{"external-identifier":"urn:imdb:tt0063350","imdb":"tt0000001"}"""), false))
        assertEquals(Imdb.None, Rules.imdb(meta("""{"title":"x"}"""), false))
    }

    @Test
    fun `a single IMDb link in the description counts only when asked`() {
        val m = meta("""{"description":"See <a href=\"https://www.imdb.com/title/tt0042192/\">IMDb</a>."}""")
        assertEquals(Imdb.None, Rules.imdb(m, false))
        assertEquals(Imdb.One("tt0042192", "description"), Rules.imdb(m, true))
        val two = meta("""{"description":"imdb.com/title/tt0042192 and imdb.com/title/tt0042193"}""")
        assertEquals(Imdb.Several(setOf("tt0042192", "tt0042193")), Rules.imdb(two, true))
    }

    @Test
    fun `a TMDB id when one is given`() {
        assertEquals("10331", Rules.tmdb(meta("""{"tmdb":"10331"}""")))
        assertEquals("603", Rules.tmdb(meta("""{"external-identifier":["urn:imdb:tt0133093","urn:tmdb:movie:603"]}""")))
        assertNull(Rules.tmdb(meta("""{"tmdb":"abc"}""")))
    }

    private fun chosen(files: List<ArchiveFile>, runtime: Double? = null, min: Double = 40 * 60.0) =
        (Rules.chooseFile(files, runtime, min) as? Rules.FileChoice.Chosen)?.file?.name

    private fun why(files: List<ArchiveFile>, runtime: Double? = null, min: Double = 40 * 60.0) =
        (Rules.chooseFile(files, runtime, min) as Rules.FileChoice.None).kind

    @Test
    fun `among full-length MP4s the best is the highest resolution, then bitrate, then size`() {
        val files = listOf(
            ArchiveFile("a.mpeg", "MPEG2", 3_000_000_000, 5000.0, 720, 480),
            ArchiveFile("a_512kb.mp4", "512Kb MPEG4", 400_000_000, 5000.0, 320, 240),
            ArchiveFile("a.mp4", "h.264", 600_000_000, 5000.0, 640, 480),
            ArchiveFile("a.ogv", "Ogg Video", 380_000_000, 5000.0, 400, 300),
            ArchiveFile("b.mp4", "h.264", 700_000_000, 5000.0, 640, 480),
        )
        assertEquals("b.mp4", chosen(files))
        assertEquals("a.mp4", (Rules.chooseFile(files, null, 2400.0) { it.name == "b.mp4" } as Rules.FileChoice.Chosen).file.name)
        assertEquals("no MP4", why(files.filter { !Rules.isMp4(it) }))
    }

    @Test
    fun `length comes first, so an extra at a higher resolution never wins`() {
        // As Sita Sings the Blues has: a 279 s extra at 1280x720 beside the 4891 s film at 640x360.
        val files = listOf(ArchiveFile("film.mp4", "h.264", 800_000_000, 4891.3, 640, 360), ArchiveFile("extra.mp4", "h.264", 60_000_000, 279.0, 1280, 720))
        assertEquals("film.mp4", chosen(files))
    }

    @Test
    fun `a film is at least the minimum length, unless its runtime says it's shorter`() {
        val trailer = listOf(ArchiveFile("trailer.mp4", "h.264 HD", 90_000_000, 151.2, 1920, 1080))
        assertEquals("too short", why(trailer))
        val short = listOf(ArchiveFile("short.mp4", "h.264", 90_000_000, 1200.0, 640, 480))
        assertEquals("too short", why(short))
        assertEquals("short.mp4", chosen(short, runtime = 1200.0))
        // A runtime longer than every file: none is the whole film.
        assertEquals("no full-length MP4", why(short, runtime = 5400.0))
        assertEquals("no length", why(listOf(ArchiveFile("x.mp4", "h.264", 1, null, 640, 480))))
    }

    @Test
    fun `h264 MPEG4 counts as H264, and only an MP4 named as something else is passed over`() {
        val original = ArchiveFile("orig.mp4", "h.264 MPEG4", 4_000_000_000, 5000.0, 1920, 1080)
        val derivative = ArchiveFile("orig.ia.mp4", "h.264 IA", 700_000_000, 5000.0, 640, 360)
        assertTrue(Rules.isH264(original))
        assertEquals("orig.mp4", chosen(listOf(original, derivative)), "the format doesn't outrank resolution")
        val hevc = ArchiveFile("hevc.mp4", "HEVC", 9_000_000_000, 5000.0, 3840, 2160)
        assertFalse(Rules.isH264(hevc))
        assertEquals("orig.ia.mp4", chosen(listOf(hevc, derivative)))
        assertTrue(Rules.isH264(ArchiveFile("noformat.mp4")))
    }

    @Test
    fun `descriptions lose their HTML and are cut at a word`() {
        assertEquals("One. Two & three “four”", Rules.overview("<p>One.</p><br/>Two &amp; three &ldquo;four&rdquo;"))
        val long = Rules.overview(("word ".repeat(200)))!!
        assertTrue(long.length <= 501 && long.endsWith("word…"), long)
        assertNull(Rules.overview("<p> </p>"))
    }

    @Test
    fun `lengths in the Archive's ways`() {
        assertEquals(5504.57, Rules.seconds("5504.57"))
        assertEquals(5504.0, Rules.seconds("1:31:44"))
        assertEquals(4483.0, Rules.seconds("74:43"))
        assertEquals(5460.0, Rules.seconds("91 min"))
        assertNull(Rules.seconds("soon"))
    }

    @Test
    fun `download addresses encode the file's name`() {
        assertEquals(
            "https://archive.org/download/his_girl_friday/films/His%20Girl%20Friday%20%281940%29.mp4",
            Rules.downloadUrl("https://archive.org", "his_girl_friday", "films/His Girl Friday (1940).mp4"),
        )
    }

    @Test
    fun `credits never show an email address`() {
        val m: JsonObject = meta("""{"creator":["Howard Hawks","someone@example.org"]}""")
        assertEquals(
            "His Girl Friday (1940), Howard Hawks. CC BY-SA 4.0.",
            Rules.credit("His Girl Friday", 1940, m, "https://creativecommons.org/licenses/by-sa/4.0/"),
        )
    }

    @Test
    fun `the checked list is checked when it's read`() {
        fun refused(entry: String) = kotlin.test.assertFailsWith<StateException> { Checked.parse("""{"titles":[$entry]}""", "checked.json") }.message
        val pd = "https://creativecommons.org/publicdomain/mark/1.0/"
        val film = """"identifier":"a","kind":"film","name":"A","imdb":"tt0032599","licence":"$pd","credit":"A. PD.""""
        val show = """"identifier":"a","kind":"show","licence":"$pd","credit":"PD.""""
        assertEquals(1, Checked.parse("""{"titles":[{$film,"checked":"Not renewed."}]}""", "checked.json").size)
        assertEquals("checked.json: a is of kind \"movie\", neither \"film\" nor \"show\"", refused("""{${film.replace("\"film\"", "\"movie\"")},"checked":"x"}"""))
        assertEquals(
            "checked.json: a has the licence \"https://example.com/free\", neither Creative Commons nor public domain",
            refused("""{${film.replace(pd, "https://example.com/free")},"checked":"x"}"""),
        )
        assertEquals("checked.json: a doesn't say how its rights were checked", refused("""{$film,"checked":" "}"""))
        assertEquals("checked.json: a has no credit", refused("""{${film.replace("A. PD.", "")},"checked":"x"}"""))
        assertEquals("checked.json: a is a film without an IMDb id (\"imdb\": \"tt…\")", refused("""{${film.replace("\"imdb\":\"tt0032599\",", "")},"checked":"x"}"""))
        assertEquals("checked.json: a is a film without a name", refused("""{${film.replace("\"name\":\"A\",", "")},"checked":"x"}"""))
        assertEquals("checked.json: a is a film with episodes", refused("""{$film,"episodes":["S01E01"],"checked":"x"}"""))
        assertEquals("checked.json: a is a show with its own ids, name or overview: a show is named by shows.json", refused("""{$show,"imdb":"tt0052451","checked":"x"}"""))
        assertEquals("checked.json: a is a show with a file: its episodes' files are read from their names", refused("""{$show,"file":"x.mp4","checked":"x"}"""))
        assertEquals("checked.json: a lists the episode \"1x02\", not of the form S01E02", refused("""{$show,"episodes":["S01E01","1x02"],"checked":"x"}"""))
        // An empty list would read as all of the item's episodes.
        assertEquals("checked.json: a lists no episodes: leave \"episodes\" out to list all of the item's", refused("""{$show,"episodes":[],"checked":"x"}"""))
        assertEquals("checked.json: a is listed twice", refused("""{$show,"checked":"x"},{$show,"checked":"y"}"""))
        assertTrue(refused("""{"identifier":"a","kind":"film"}""")!!.startsWith("checked.json can't be read"), "licence, credit and checked are required")
        // A misspelt field is refused, not dropped: "episode" would otherwise list every episode of the item.
        assertTrue(refused("""{$show,"episode":["S01E02"],"checked":"x"}""")!!.startsWith("checked.json can't be read"))
        assertTrue(refused("""{$film,"files":"a.mp4","checked":"x"}""")!!.startsWith("checked.json can't be read"))
    }

    @Test
    fun `a data folder's checked entry takes the place of the shipped one for its identifier, and its leaveOut takes shipped ones away`() {
        val shipped = CheckedTitle("a", "show", licence = "https://creativecommons.org/publicdomain/mark/1.0/", credit = "PD.", checked = "shipped")
        val local = shipped.copy(episodes = listOf("S01E02", "S01E100"), checked = "local")
        val c = Checked(listOf(local, shipped, shipped.copy(identifier = "b")), leaveOut = setOf("b"))
        assertEquals("local", c.show("a")!!.checked)
        assertTrue(c.show("a")!!.hasEpisode(1, 2))
        assertTrue(c.show("a")!!.hasEpisode(1, 100))
        assertFalse(c.show("a")!!.hasEpisode(1, 3))
        assertTrue(shipped.hasEpisode(4, 7), "no episodes listed: all of them")
        assertNull(c.film("a"))
        assertNull(c.show("b"))
        assertEquals(1 to 5, CheckedTitle.episodeNumber("S01E005"), "three digits read as the number they are")
    }

    @Test
    fun `a data folder's leaveOut takes only shipped entries away, never an entry of its own`() {
        val dir = tempDataDir()
        java.nio.file.Files.writeString(
            dir.resolve(Checked.FILE),
            """{"leaveOut":["Sintel","Bonanza_pd"],"titles":[{"identifier":"Bonanza_pd","kind":"show","episodes":["S01E20"],
               "licence":"https://creativecommons.org/publicdomain/mark/1.0/","credit":"NBC.","checked":"its own"}]}""",
        )
        val c = Checked.load(DataDir(dir))
        assertNull(c.film("Sintel"), "a shipped entry left out")
        assertEquals("its own", c.show("Bonanza_pd")?.checked, "its own entry stays, though its identifier is left out")
        assertNotNull(c.film("BigBuckBunnyFULLHD60FPS"), "the rest of the shipped list stays")
    }

    @Test
    fun `the shipped checked list fills a demo's Home, and any show on it is in the curated show list`() {
        val checked = Checked.load(DataDir(tempDataDir()))
        val films = checked.filmIdentifiers.map { checked.film(it)!! }
        val shows = checked.showIdentifiers.map { checked.show(it)!! }
        assertTrue(films.distinctBy { it.imdb }.size + shows.size >= 25, "enough titles to fill a demo's Home")
        // Each film's file is chosen by hand, to play as it is.
        films.forEach { assertTrue(it.file?.endsWith(".mp4") == true, "${it.identifier} names its MP4") }
        (films + shows).forEach { assertTrue(it.credit != null && it.checked.length > 40, "${it.identifier} gives its credit and how it was checked") }
        val curated = Curated.load(DataDir(tempDataDir()))
        shows.forEach { assertTrue(curated.match(it.identifier) != null, "${it.identifier} is in shows.json") }
    }
}

