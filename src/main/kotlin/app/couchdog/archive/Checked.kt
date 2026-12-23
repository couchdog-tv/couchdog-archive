package app.couchdog.archive

import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

/**
 * An Archive item whose rights were checked by hand, beyond the uploader's own licence field (`checked.json`). Under
 * `CATALOGUE=checked` the connector lists only these. A film's entry names its film ([imdb], [tmdb]) and may name the
 * [file] to stream; a show's is named as any show is (usually by `shows.json`), and its [episodes], when given, are the
 * only ones of the item listed. [licence] and [credit] are what the check found, given in place of the uploader's.
 */
@Serializable
data class CheckedTitle(
    val identifier: String,
    val kind: String,
    val name: String? = null,
    val year: Int? = null,
    val imdb: String? = null,
    val tmdb: String? = null,
    /** The film's file, chosen by hand: it's streamed whatever its length. Without one, the file is chosen as usual. */
    val file: String? = null,
    /** The show's episodes checked, by the number in their files' names ("S01E02"); none: all of the item's. */
    val episodes: List<String> = emptyList(),
    val licence: String,
    /** The words a title's page shows: a film's whole credit, or what follows a show's episode ("Pioneer One S01E01 Earthfall."). */
    val credit: String? = null,
    /** How its rights were checked. */
    val checked: String,
) {
    /** Whether the episode its files' name puts at [season], [number] is one this entry lists. */
    fun hasEpisode(season: Int, number: Int) = episodes.isEmpty() || "S%02dE%02d".format(season, number) in episodes

    companion object {
        const val FILM = "film"
        const val SHOW = "show"
    }
}

@Serializable
private class CheckedFile(val titles: List<CheckedTitle> = emptyList())

/**
 * The checked list: the one shipped with the connector (`src/main/resources/checked.json`), and a `checked.json` in the
 * data folder, whose entries come first (one for an identifier the shipped list has takes its place).
 */
class Checked(titles: List<CheckedTitle>) {
    val titles: List<CheckedTitle> = titles.distinctBy { it.identifier }
    private val films = this.titles.filter { it.kind == CheckedTitle.FILM }.associateBy { it.identifier }
    private val shows = this.titles.filter { it.kind == CheckedTitle.SHOW }.associateBy { it.identifier }

    /** The films' and the shows' identifiers, in the list's order: what a read looks at, in place of a search. */
    val filmIdentifiers: List<String> get() = films.keys.toList()
    val showIdentifiers: List<String> get() = shows.keys.toList()

    fun film(identifier: String): CheckedTitle? = films[identifier]
    fun show(identifier: String): CheckedTitle? = shows[identifier]

    companion object {
        private val log = LoggerFactory.getLogger("checked")
        private val imdbId = Regex("^tt\\d{7,}$")
        private val digits = Regex("^[1-9]\\d*$")
        private val episodeKey = Regex("^S\\d{2}E\\d{2,3}$")

        fun parse(text: String, where: String): List<CheckedTitle> {
            val titles = runCatching { json.decodeFromString<CheckedFile>(text).titles }.getOrElse {
                throw StateException("$where can't be read (${it.message})", it)
            }
            titles.forEach { t ->
                val who = t.identifier.ifBlank { "an entry" }
                fun refuse(why: String): Nothing = throw StateException("$where: $who $why")
                if (t.identifier.isBlank()) refuse("has no identifier")
                if (t.kind != CheckedTitle.FILM && t.kind != CheckedTitle.SHOW) refuse("is of kind \"${t.kind}\", neither \"film\" nor \"show\"")
                if (!Rights.shareable(t.licence)) refuse("has the licence \"${t.licence}\", neither Creative Commons nor public domain")
                if (t.checked.isBlank()) refuse("doesn't say how its rights were checked")
                if (t.tmdb != null && !t.tmdb.matches(digits)) refuse("has the tmdb \"${t.tmdb}\", which isn't a number")
                if (t.kind == CheckedTitle.FILM) {
                    if (t.imdb == null || !t.imdb.matches(imdbId)) refuse("is a film without an IMDb id (\"imdb\": \"tt…\")")
                    if (t.episodes.isNotEmpty()) refuse("is a film with episodes")
                    if (t.file != null && t.file.isBlank()) refuse("names an empty file")
                } else {
                    if (t.imdb != null || t.tmdb != null || t.name != null || t.year != null) refuse("is a show with its own ids or name: a show is named by shows.json")
                    if (t.file != null) refuse("is a show with a file: its episodes' files are read from their names")
                    t.episodes.firstOrNull { !it.matches(episodeKey) }?.let { refuse("lists the episode \"$it\", not of the form S01E02") }
                }
            }
            titles.groupBy { it.identifier }.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
                throw StateException("$where: $it is listed twice")
            }
            return titles
        }

        /** The shipped list, then the data folder's own `checked.json` (its entries first). */
        fun load(data: DataDir): Checked {
            val shipped = Checked::class.java.getResource("/$FILE")?.readText()?.let { parse(it, "the shipped $FILE") }.orEmpty()
            val local = data.read(FILE)?.let { parse(it, "$FILE in ${data.root}") }.orEmpty()
            return Checked(local + shipped).also { c ->
                log.info(
                    "CATALOGUE=checked: only the checked list is listed, ${c.films.size} films and ${c.shows.size} shows " +
                        "(${local.size} from $FILE in ${data.root}); nothing else is read from the Archive",
                )
            }
        }

        const val FILE = "checked.json"
    }
}
