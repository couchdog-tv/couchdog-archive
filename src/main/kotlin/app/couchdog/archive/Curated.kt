package app.couchdog.archive

import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

/**
 * A show in the curated list (`shows.json`): which Archive items are it, by identifier or identifier prefix, and its
 * ids, checked by hand. [singleSeason] lets absolute numbering ("Sherlock Holmes 01 …") be read as season 1.
 */
@Serializable
data class CuratedShow(
    val name: String,
    val year: Int? = null,
    val imdb: String,
    val tmdb: String? = null,
    val tvdb: String? = null,
    val identifiers: List<String> = emptyList(),
    val prefixes: List<String> = emptyList(),
    val singleSeason: Boolean = false,
    /** Other names its files use before the episode number ("The Adventures of Sherlock Holmes"). */
    val aliases: List<String> = emptyList(),
    /** The show's description, when Wikidata's won't do. */
    val overview: String? = null,
    /**
     * The show's own episodes' names, where the Archive's file names don't give them well, by the episode's place in
     * its file names ("S01E19"); they win over the words made of a file's name.
     */
    val episodeNames: Map<String, String> = emptyMap(),
    /**
     * Its files' numbers are the show's own episode numbers (a series uploaded whole, numbered as it aired), so they're
     * kept; without it, a season's episodes are numbered in order, 1 to n, whatever their files say.
     */
    val keepNumbers: Boolean = false,
    val note: String? = null,
)

@Serializable
private class CuratedFile(val shows: List<CuratedShow> = emptyList())

/**
 * The curated list: the one shipped with the connector (`src/main/resources/shows.json`), and a `shows.json` in the data
 * folder, whose entries come first. An item is matched by its exact identifier, else by the longest prefix.
 */
class Curated(val shows: List<CuratedShow>) {
    fun match(identifier: String): CuratedShow? =
        shows.firstOrNull { identifier in it.identifiers }
            ?: shows.flatMap { s -> s.prefixes.filter { identifier.startsWith(it) }.map { it to s } }.maxByOrNull { it.first.length }?.second

    companion object {
        private val log = LoggerFactory.getLogger("curated")
        private val imdbId = Regex("^tt\\d{7,}$")
        private val episodeKey = Regex("^S\\d{2}E\\d{2,3}$", RegexOption.IGNORE_CASE)
        private val digits = Regex("^[1-9]\\d*$")

        fun parse(text: String, where: String): List<CuratedShow> {
            val shows = runCatching { json.decodeFromString<CuratedFile>(text).shows }.getOrElse {
                throw StateException("$where can't be read (${it.message})", it)
            }
            shows.forEach { s ->
                if (!s.imdb.matches(imdbId)) throw StateException("$where: ${s.name}'s imdb \"${s.imdb}\" isn't an IMDb id")
                if (s.tmdb != null && !s.tmdb.matches(digits)) throw StateException("$where: ${s.name}'s tmdb \"${s.tmdb}\" isn't a number")
                if (s.tvdb != null && !s.tvdb.matches(digits)) throw StateException("$where: ${s.name}'s tvdb \"${s.tvdb}\" isn't a number")
                if (s.identifiers.isEmpty() && s.prefixes.isEmpty()) throw StateException("$where: ${s.name} names no identifiers or prefixes")
                if (s.prefixes.any { it.length < MIN_PREFIX }) throw StateException("$where: ${s.name} has a prefix shorter than $MIN_PREFIX characters")
            }
            // An identifier is one show's, and one IMDb id has one set of ids.
            shows.flatMap { s -> s.identifiers.map { it to s.name } }.groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }.entries.firstOrNull()?.let { (id, names) ->
                throw StateException("$where: $id is under ${names.joinToString(" and ")}")
            }
            shows.groupBy { it.imdb }.filterValues { g -> g.map { it.tmdb to it.tvdb }.distinct().size > 1 }.keys.firstOrNull()?.let { imdb ->
                throw StateException("$where: $imdb is given different TMDB or TheTVDB ids")
            }
            // An episodeNames key that isn't of the form S01E19 would never match an episode: said, and left out.
            return shows.map { s ->
                val (good, bad) = s.episodeNames.keys.partition { it.matches(episodeKey) }
                bad.forEach { log.warn("$where: ${s.name}'s episodeNames key \"$it\" isn't of the form S01E19, so it's left out") }
                if (bad.isEmpty()) s else s.copy(episodeNames = s.episodeNames.filterKeys { it in good }.mapKeys { it.key.uppercase() })
            }
        }

        /** The shipped list, then the data folder's own `shows.json` (its entries first). */
        fun load(data: DataDir): Curated {
            val shipped = Curated::class.java.getResource("/shows.json")?.readText()?.let { parse(it, "the shipped shows.json") }.orEmpty()
            val local = data.read(FILE)?.let { parse(it, "$FILE in ${data.root}") }.orEmpty()
            if (local.isNotEmpty()) log.info("${local.size} shows from $FILE in ${data.root}, beside the ${shipped.size} shipped")
            return Curated(local + shipped)
        }

        const val FILE = "shows.json"
        /** A prefix narrower than this would catch other series. */
        const val MIN_PREFIX = 10
    }
}
