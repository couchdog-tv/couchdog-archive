package app.couchdog.archive

import io.ktor.client.request.get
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
    private val picture = """{"source":"https://a.example/p","licence":"https://creativecommons.org/licenses/by/3.0/","credit":"Its makers","checked":"Its page says so."}"""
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
            if ("-nd/" in t.wide.licence) continue
            fun ratio(name: String) = ImageIO.read(ByteArrayInputStream(assertNotNull(said.read(name), name))).let { it.width.toDouble() / it.height }
            assertEquals(16.0 / 9, ratio("${t.imdb}-wide.jpg"), 0.02, "${t.name}'s wide picture")
            if (t.poster != null) assertEquals(2.0 / 3, ratio("${t.imdb}.jpg"), 0.02, "${t.name}'s poster")
        }
    }

    @Test
    fun `its pictures are served to anyone, and nothing else is`(): Unit = runBlocking {
        val c = connector()
        testApplication {
            application { connector(c) }
            val answer = client.get("/pictures/tt1254207.jpg")
            assertEquals(HttpStatusCode.OK, answer.status)
            assertEquals("image/jpeg", answer.headers[HttpHeaders.ContentType])
            assertEquals("*", answer.headers[HttpHeaders.AccessControlAllowOrigin])
            assertContentEquals(c.described.read("tt1254207.jpg"), answer.bodyAsBytes())
            for (other in listOf("tt0000001.jpg", "..%2Fdescribed.json", "described.json")) {
                val refused = client.get("/pictures/$other")
                assertEquals(HttpStatusCode.NotFound, refused.status, other)
                assertTrue("not_found" in refused.bodyAsText())
            }
        }
    }
}
