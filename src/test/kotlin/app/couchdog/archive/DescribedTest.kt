package app.couchdog.archive

import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DescribedTest {
    private val picture = """{"source":"https://a.example/p","licence":"https://creativecommons.org/licenses/by/3.0/","credit":"Its makers","changed":"Resized.","checked":"Its page says so."}"""
    private fun entry(rest: String, imdb: String = "tt1254207") = """[{"imdb":"$imdb","name":"Big Buck Bunny"$rest}]"""
    private fun refusal(text: String) = assertFailsWith<StateException> { Described.parse(text) }.message!!

    @Test
    fun `a title's description is ours first, else what was read of it`() {
        val said = Described(Described.parse(entry(""","overview":"Ours.","genres":["Animation"],"poster":$picture""")), "https://p.example") { byteArrayOf(1) }
        val known = said.of("tt1254207", "Big Buck Bunny", 2008, "The uploader's.", 10)
        assertEquals("Ours.", known.overview)
        assertEquals(listOf("Animation"), known.genres)
        assertTrue(known.poster!!.startsWith("https://p.example/tt1254207.jpg?v="))
        assertNull(known.backdrop, "only the pictures it has")
        assertEquals(Description("Another", 1950, "The uploader's.", 60), said.of("tt0000001", "Another", 1950, "The uploader's.", 60))
        // What the household's own list says of it comes before ours.
        assertEquals("The household's.", said.of("tt1254207", "Big Buck Bunny", 2008, "The uploader's.", 10, own = "The household's.").overview)
    }

    @Test
    fun `with no address for them, no pictures are given`() {
        val said = Described(Described.parse(entry(""","overview":"Ours.","poster":$picture,"wide":$picture""")), null) { byteArrayOf(1) }.of("tt1254207", "B", null, null)
        assertEquals("Ours.", said.overview)
        assertNull(said.poster)
        assertNull(said.backdrop)
    }

    @Test
    fun `PICTURES_BASE is an address, or off`() {
        fun base(value: String?) = Config.fromEnvironment(listOfNotNull(value?.let { "PICTURES_BASE" to it }).toMap()).picturesBase
        assertEquals("https://archive.couchdog.tv/pictures", base(null))
        assertEquals("http://192.0.2.4:8810/pictures", base("http://192.0.2.4:8810/pictures/"))
        assertNull(base("off"))
        assertFailsWith<ConfigException> { base("no") }
    }

    @Test
    fun `a picture's address changes with the picture`() {
        val titles = Described.parse(entry(""","poster":$picture"""))
        fun address(bytes: ByteArray) = Described(titles, "https://p.example") { bytes }.of("tt1254207", "B", null, null).poster
        assertNotEquals(address(byteArrayOf(1)), address(byteArrayOf(2)))
        assertEquals(address(byteArrayOf(1)), address(byteArrayOf(1)))
    }

    @Test
    fun `an entry that doesn't say what lets anyone show its picture is refused`() {
        assertTrue("neither Creative Commons nor public domain" in refusal(entry(""","poster":${picture.replace("https://creativecommons.org/licenses/by/3.0/", "https://example.com/mine")}""")))
        assertTrue("what was changed" in refusal(entry(""","poster":${picture.replace("Resized.", "")}""")))
        assertTrue("how it was checked" in refusal(entry(""","poster":${picture.replace("Its page says so.", " ")}""")))
        assertTrue("where it's from" in refusal(entry(""","poster":${picture.replace("https://a.example/p", "")}""")))
        assertTrue("isn't one" in refusal(entry("", imdb = "1254207")))
        assertTrue("can't be read" in refusal(entry(""","posters":$picture""")), "a misspelt field")
        assertFailsWith<StateException> { Described(Described.parse(entry(""","poster":$picture""")), "https://p.example") { null } }
    }

    /** Every title of the shipped checked list, so a Couchdog with no title source shows each whole. */
    @Test
    fun `the shipped file describes every checked title, its pictures of the shapes the apps draw`() {
        val titles = Described.parse(assertNotNull(javaClass.getResource("/${Described.FILE}")).readText()).associateBy { it.imdb }
        val checked = Checked.parse(assertNotNull(javaClass.getResource("/${Checked.FILE}")).readText(), "shipped")
        for (film in checked.filter { it.kind == CheckedTitle.FILM }) {
            val t = assertNotNull(titles[film.imdb], "${film.name} isn't described")
            assertEquals(film.name, t.name)
        }
        assertEquals(checked.size, titles.size, "and its shows")
        val said = Described.load("https://p.example")
        for (t in titles.values) {
            assertNotNull(t.overview, "${t.name} has no overview")
            assertTrue(t.genres.isNotEmpty(), "${t.name} has no genres")
            assertNotNull(t.wide, "${t.name} has no wide picture")
            // One that allows no derivatives is the whole frame, whatever its shape.
            if ("-nd/" in t.wide.licence) {
                assertNull(t.poster, "${t.name}'s would be cut to shape")
                continue
            }
            fun ratio(name: String) = ImageIO.read(ByteArrayInputStream(assertNotNull(said.picture(name), name).bytes)).let { it.width.toDouble() / it.height }
            assertEquals(16.0 / 9, ratio("${t.imdb}-wide.jpg"), 0.02, "${t.name}'s wide picture")
            assertNotNull(t.poster, "${t.name} has no poster")
            assertEquals(2.0 / 3, ratio("${t.imdb}.jpg"), 0.02, "${t.name}'s poster")
        }
    }

    @Test
    fun `its pictures are served to anyone, and nothing else is`(): Unit = runBlocking {
        val c = connector()
        testApplication {
            application { connector(c) }
            val address = c.described.of("tt1254207", "Big Buck Bunny", 2008, null).poster!!.substringAfter("/pictures/")
            val answer = client.get("/pictures/$address")
            assertEquals(HttpStatusCode.OK, answer.status)
            assertEquals("public, max-age=31536000, immutable", answer.headers[HttpHeaders.CacheControl])
            assertEquals("image/jpeg", answer.headers[HttpHeaders.ContentType])
            assertEquals("*", answer.headers[HttpHeaders.AccessControlAllowOrigin])
            assertContentEquals(c.described.picture("tt1254207.jpg")!!.bytes, answer.bodyAsBytes())
            // Another version's address, or none: this version's picture, never kept as that one.
            for (other in listOf("tt1254207.jpg", "tt1254207.jpg?v=00000000")) {
                val now = client.get("/pictures/$other")
                assertEquals(HttpStatusCode.OK, now.status, other)
                assertEquals("no-store", now.headers[HttpHeaders.CacheControl], other)
            }
            val head = client.head("/pictures/$address")
            assertEquals(HttpStatusCode.OK, head.status)
            assertEquals("image/jpeg", head.headers[HttpHeaders.ContentType])
            assertEquals(answer.bodyAsBytes().size.toString(), head.headers[HttpHeaders.ContentLength])
            assertEquals(0, head.bodyAsBytes().size)
            for (other in listOf("tt0000001.jpg", "..%2Fdescribed.json", "described.json")) {
                val refused = client.get("/pictures/$other")
                assertEquals(HttpStatusCode.NotFound, refused.status, other)
                assertTrue("not_found" in refused.bodyAsText())
            }
        }
    }

    /** What Creative Commons asks for, where anyone can read it: whose each picture is, its licence, and what was changed. */
    @Test
    fun `its pictures' page credits every one`(): Unit = runBlocking {
        val c = connector()
        testApplication {
            application { connector(c) }
            val page = client.get("/pictures").bodyAsText()
            for (t in c.described.titles) for (p in listOfNotNull(t.poster, t.wide)) {
                for (said in listOf(t.name, p.credit, p.licence, p.source, p.changed, p.checked)) assertTrue(esc(said) in page, "${t.name}: $said")
            }
            assertTrue("CC BY-ND 2.0" in page)
            assertTrue("Public domain" in page)
        }
    }
}
