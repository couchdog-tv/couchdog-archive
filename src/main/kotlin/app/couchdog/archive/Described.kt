package app.couchdog.archive

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.HexFormat

/**
 * What this connector says of a title itself (`described.json`), so its page is whole in a Couchdog with no title source to
 * ask: an [overview] in our own words, its [genres], and pictures whose rights were checked by hand, the [poster] (2:3)
 * and the [wide] one behind the words, each with where it's from and what lets anyone show it.
 */
@Serializable
data class DescribedTitle(
    val imdb: String,
    val name: String,
    val overview: String? = null,
    val genres: List<String> = emptyList(),
    val poster: Picture? = null,
    val wide: Picture? = null,
) {
    /**
     * [source]: the page it's from, or for a frame the Archive's item. [licence]: a Creative Commons licence's or a public
     * domain mark's address. [changed]: what was done to it, which Creative Commons asks to be said. [checked]: how its
     * rights were checked, in a sentence or two.
     */
    @Serializable
    data class Picture(val source: String, val licence: String, val credit: String, val changed: String, val checked: String)
}

/**
 * The titles this connector describes ([DescribedTitle]), and their pictures, shipped with it
 * (`src/main/resources/pictures/`: `<IMDb id>.jpg`, and `<IMDb id>-wide.jpg`). Couchdog's apps load a picture from its
 * address themselves, so it has to be one they reach from anywhere: [base], by default the hosted connector's, which
 * serves the same files, as a household's own connector is often reached by its Couchdog alone. Null: no pictures are given.
 */
class Described(val titles: List<DescribedTitle>, private val base: String?, file: (String) -> ByteArray?) {
    /** What's said of a title, its pictures as their addresses. */
    data class Of(val overview: String?, val genres: List<String>, val poster: String?, val wide: String?)

    /** A picture, and [version]: what its address says of what's in it. */
    class File(val bytes: ByteArray) {
        val version: String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).take(8)
    }

    /** Every picture by its name, kept in memory: a few MB in all, and anyone may ask for one. */
    private val files: Map<String, File> = titles.flatMap { t -> listOfNotNull(t.poster?.let { "${t.imdb}.jpg" }, t.wide?.let { "${t.imdb}-wide.jpg" }) }
        .associateWith { File(file(it) ?: throw StateException("$FILE names $it, which isn't in pictures/")) }

    private val byImdb: Map<String, Of> = titles.associate { t ->
        t.imdb to Of(t.overview, t.genres, t.poster?.let { address("${t.imdb}.jpg") }, t.wide?.let { address("${t.imdb}-wide.jpg") })
    }

    /** A title's description: the household's [own] overview first (its lists' entry gives one), then ours, else what was read of it. */
    fun of(imdb: String, name: String, year: Int?, overview: String?, runtimeMinutes: Int? = null, own: String? = null): Description =
        byImdb[imdb].let { d -> Description(name, year, own ?: d?.overview ?: overview, runtimeMinutes, d?.genres.orEmpty().ifEmpty { null }, d?.poster, d?.wide) }

    /** The picture called [name] (`tt0020640.jpg`); null for any name that isn't one of these. */
    fun picture(name: String): File? = files[name]

    /** Its address, with what's in it, so an app that kept the one before a change loads the new one. */
    private fun address(name: String): String? = base?.let { "$it/$name?v=${files.getValue(name).version}" }

    companion object {
        const val FILE = "described.json"

        /** Strict, as the checked list is: a misspelt field would otherwise be dropped unseen. */
        private val strict = Json { ignoreUnknownKeys = false }
        private val imdbId = Regex("^tt\\d{7,}$")

        fun parse(text: String): List<DescribedTitle> {
            val titles = runCatching { strict.decodeFromString<List<DescribedTitle>>(text) }.getOrElse { throw StateException("$FILE can't be read (${it.message})", it) }
            titles.forEach { t ->
                fun refuse(why: String): Nothing = throw StateException("$FILE: ${t.name.ifBlank { t.imdb }} $why")
                if (!t.imdb.matches(imdbId)) refuse("has the IMDb id \"${t.imdb}\", which isn't one")
                if (t.overview?.isBlank() == true || t.genres.any { it.isBlank() }) refuse("has an empty overview or genre")
                listOfNotNull(t.poster, t.wide).forEach { p ->
                    if (!p.source.startsWith("https://")) refuse("has a picture that doesn't say where it's from")
                    if (!Rights.shareable(p.licence)) refuse("has a picture with the licence \"${p.licence}\", neither Creative Commons nor public domain")
                    if (p.credit.isBlank() || p.changed.isBlank() || p.checked.isBlank()) refuse("has a picture without its credit, what was changed, or how it was checked")
                }
            }
            titles.groupBy { it.imdb }.filterValues { it.size > 1 }.keys.firstOrNull()?.let { throw StateException("$FILE: $it is listed twice") }
            return titles
        }

        /** The shipped ones, at [base]. */
        fun load(base: String?): Described {
            val text = Described::class.java.getResource("/$FILE")?.readText() ?: throw StateException("$FILE isn't in this build")
            return Described(parse(text), base) { name -> Described::class.java.getResource("/pictures/$name")?.readBytes() }
        }
    }
}
