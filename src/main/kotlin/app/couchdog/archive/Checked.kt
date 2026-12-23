package app.couchdog.archive

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * An Archive item whose rights were checked by hand, beyond the uploader's own licence field (`checked.json`). Under
 * `CATALOGUE=checked` the connector lists only these, and of each only what the check gives: a film's [name], [year],
 * [overview], ids ([imdb], [tmdb]), [licence] and [credit] are the entry's, never the uploader's, and it may name the
 * [file] to stream. A show is named by its `shows.json` entry, and its [episodes], when given, are the only ones of the
 * item listed.
 */
@Serializable
data class CheckedTitle(
    val identifier: String,
    val kind: String,
    val name: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val imdb: String? = null,
    val tmdb: String? = null,
    /** The film's file, chosen by hand: it's streamed whatever its length. Without one, the file is chosen as usual. */
    val file: String? = null,
    /** The show's episodes checked, by the number in their files' names ("S01E02"); left out: all of the item's. */
    val episodes: List<String>? = null,
    val licence: String,
    /** The words a title's page shows: a film's whole credit, or what follows a show's episode ("Show S01E01 Its Name. <credit>"). */
    val credit: String,
    /** How its rights were checked. */
    val checked: String,
) {
    private val numbers: Set<Pair<Int, Int>>? by lazy { episodes?.mapNotNull(::episodeNumber)?.toSet() }

    /** Whether the episode its files' name puts at [season], [number] is one this entry lists. */
    fun hasEpisode(season: Int, number: Int) = numbers?.contains(season to number) ?: true

    companion object {
        const val FILM = "film"
        const val SHOW = "show"
        private val episodeKey = Regex("^S(\\d{2})E(\\d{2,3})$")

        /** "S01E02" as its season and number; `null` for anything else. */
        fun episodeNumber(key: String): Pair<Int, Int>? = episodeKey.matchEntire(key)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
    }
}

/** A `checked.json`: its entries, and (in the data folder's) shipped identifiers to leave out. */
@Serializable
private class CheckedFile(val titles: List<CheckedTitle> = emptyList(), val leaveOut: List<String> = emptyList())

/**
 * The checked list: the one shipped with the connector (`src/main/resources/checked.json`), and a `checked.json` in the
 * data folder, whose entries come first (one for an identifier the shipped list has takes its place) and whose
 * `leaveOut` takes shipped entries away.
 */
class Checked(titles: List<CheckedTitle>, leaveOut: Collection<String> = emptyList()) {
    val titles: List<CheckedTitle> = titles.filter { it.identifier !in leaveOut }.distinctBy { it.identifier }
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

        /** Strict: a misspelt field ("episode" for "episodes") would otherwise be dropped, and list more than was checked. */
        private val strict = Json { ignoreUnknownKeys = false }

        private fun read(text: String, where: String): CheckedFile {
            val file = runCatching { strict.decodeFromString<CheckedFile>(text) }.getOrElse {
                throw StateException("$where can't be read (${it.message})", it)
            }
            file.titles.forEach { t ->
                val who = t.identifier.ifBlank { "an entry" }
                fun refuse(why: String): Nothing = throw StateException("$where: $who $why")
                if (t.identifier.isBlank()) refuse("has no identifier")
                if (t.kind != CheckedTitle.FILM && t.kind != CheckedTitle.SHOW) refuse("is of kind \"${t.kind}\", neither \"film\" nor \"show\"")
                if (!Rights.shareable(t.licence)) refuse("has the licence \"${t.licence}\", neither Creative Commons nor public domain")
                if (t.checked.isBlank()) refuse("doesn't say how its rights were checked")
                if (t.credit.isBlank()) refuse("has no credit")
                if (t.tmdb != null && !t.tmdb.matches(digits)) refuse("has the tmdb \"${t.tmdb}\", which isn't a number")
                if (t.kind == CheckedTitle.FILM) {
                    if (t.imdb == null || !t.imdb.matches(imdbId)) refuse("is a film without an IMDb id (\"imdb\": \"tt…\")")
                    if (t.name.isNullOrBlank()) refuse("is a film without a name")
                    if (t.episodes != null) refuse("is a film with episodes")
                    if (t.file != null && t.file.isBlank()) refuse("names an empty file")
                } else {
                    if (t.imdb != null || t.tmdb != null || t.name != null || t.year != null || t.overview != null) {
                        refuse("is a show with its own ids, name or overview: a show is named by shows.json")
                    }
                    if (t.file != null) refuse("is a show with a file: its episodes' files are read from their names")
                    if (t.episodes != null && t.episodes.isEmpty()) refuse("lists no episodes: leave \"episodes\" out to list all of the item's")
                    t.episodes?.firstOrNull { CheckedTitle.episodeNumber(it) == null }?.let { refuse("lists the episode \"$it\", not of the form S01E02") }
                }
            }
            file.titles.groupBy { it.identifier }.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
                throw StateException("$where: $it is listed twice")
            }
            return file
        }

        fun parse(text: String, where: String): List<CheckedTitle> = read(text, where).titles

        /**
         * The shipped list, then the data folder's own `checked.json`: its entries first, and its `leaveOut` taken from the
         * shipped entries only, so an entry of its own for an identifier it leaves out is still listed.
         */
        fun load(data: DataDir): Checked {
            val shipped = Checked::class.java.getResource("/$FILE")?.readText()?.let { read(it, "the shipped $FILE") }?.titles.orEmpty()
            val local = data.read(FILE)?.let { read(it, "$FILE in ${data.root}") } ?: CheckedFile()
            val leaveOut = local.leaveOut.toSet()
            (leaveOut - shipped.map { it.identifier }.toSet()).forEach {
                log.warn("$FILE in ${data.root} leaves out \"$it\", which isn't on the shipped list: nothing is left out for it")
            }
            val leftOut = shipped.count { it.identifier in leaveOut }
            return Checked(local.titles + shipped.filter { it.identifier !in leaveOut }).also { c ->
                log.info(
                    "CATALOGUE=checked: only the checked list is listed, ${c.films.size} films and ${c.shows.size} shows " +
                        "(${local.titles.size} from $FILE in ${data.root}, $leftOut shipped left out); nothing else is read from the Archive",
                )
            }
        }

        const val FILE = "checked.json"
    }
}
