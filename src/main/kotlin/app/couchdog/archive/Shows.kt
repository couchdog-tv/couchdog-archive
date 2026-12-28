package app.couchdog.archive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** An episode of a show the connector lists, streamed from the best copy of it among the show's uploads. */
@Serializable
data class ShowEpisode(
    val id: Int,
    val season: Int,
    val number: Int,
    val name: String? = null,
    val identifier: String,
    val file: String,
    val lengthMs: Long? = null,
    val sizeBytes: Long? = null,
    val version: String,
    val licence: String,
    val credit: String,
    val addedAt: String,
    /** The number its file's name gives, when [number] was set in order instead (a season's episodes are 1 to n); the id goes by it. */
    val fileNumber: Int? = null,
) {
    /** Where its file's name puts it. */
    val inFiles get() = season to (fileNumber ?: number)
}

/** A show the connector lists: one per IMDb id, its episodes from every upload naming it. [route] says how it was named. */
@Serializable
data class Show(
    val id: Int,
    val imdb: String,
    val tmdb: String? = null,
    val tvdb: String? = null,
    val name: String,
    val year: Int? = null,
    val overview: String? = null,
    val route: String,
    val addedAt: String,
    val episodes: List<ShowEpisode>,
) {
    val ids: Map<String, String> get() = buildMap { put("imdb", imdb); tmdb?.let { put("tmdb", it) }; tvdb?.let { put("tvdb", it) } }
}

/** How a show was named: by the item's own IMDb id (confirmed as a series), the curated list, or Wikidata. */
object Route {
    const val ITEM = "item"
    const val LIST = "list"
    const val WIKIDATA = "wikidata"
}

/**
 * The shows the connector lists, read like the films: the rows of the TV query, each item's metadata, and only those
 * whose rights say they can be shared and that name their show without a guess. A show is named by the curated list,
 * by the item's own IMDb id when Wikidata knows it as a series of the title's name and year, or by the one Wikidata
 * series with the title's name whose run holds the title's year. Episodes come from file names, numbered by season and
 * episode (or, for a show the list marks as one season, by number). Show and episode ids are kept for good.
 */
class ShowCatalogue(
    private val data: DataDir,
    private val archive: Archive,
    private val wikidata: Wikidata,
    private val curated: Curated,
    private val config: Config,
    private val clock: Clock,
    /** Under `CATALOGUE=checked`, the only items listed (and of each, only its checked episodes): read by identifier, in place of the search. */
    private val checked: Checked? = null,
    private val described: Described? = null,
    /** Told the shows whose episodes came, went or changed (with the episodes, or `null` for all), before anything is saved. */
    private val onPlayableChanged: (List<Pair<Int, List<Int>?>>) -> Unit,
) {
    private val log = LoggerFactory.getLogger("shows")
    private val reading = Mutex()

    @Serializable
    private class Saved(val readAt: String? = null, val shows: List<Show> = emptyList())

    /** Shows whose episodes were taken out at start under the checked list: named in the first read's events. */
    private var unannounced: Set<Int> = emptySet()

    private val showIds: IdStore
    private val episodeIds: IdStore

    @Volatile
    var shows: List<Show>
        private set

    init {
        val catalogueText = data.read(CATALOGUE)
        if (catalogueText != null && (!data.exists(SHOW_IDS) || !data.exists(EPISODE_IDS))) {
            throw StateException(
                "$CATALOGUE is in ${data.root} without $SHOW_IDS or $EPISODE_IDS, so its ids can't be kept. Restore them from a backup, " +
                    "or remove $CATALOGUE to read the shows afresh (Couchdog would then see them under new ids).",
            )
        }
        showIds = IdStore(data, SHOW_IDS)
        episodeIds = IdStore(data, EPISODE_IDS)
        shows = catalogueText?.let { text ->
            runCatching { json.decodeFromString<Saved>(text).shows.sortedBy { it.id } }.getOrElse {
                log.warn("$CATALOGUE can't be read (${it.message}): reading the shows afresh")
                emptyList()
            }
        } ?: emptyList()
        showIds.past(shows.map { it.id })
        episodeIds.past(shows.flatMap { s -> s.episodes.map { it.id } })
        // Shows read before the list was turned on hold episodes it doesn't: they're never served, even before the first read.
        if (checked != null) {
            val kept = shows.mapNotNull { s -> s.episodes.filter { isChecked(it) && asChecked(it) }.takeIf { it.isNotEmpty() }?.let { s.copy(episodes = it) } }
            unannounced = shows.filter { s -> kept.none { it == s } }.map { it.id }.toSet()
            shows = kept
        }
    }

    @Volatile
    var state: ReadState = ReadState.Never
        private set

    private val leftOut: MutableMap<String, String> = data.read(LEFT_OUT)?.let { text ->
        runCatching { json.decodeFromString<Map<String, String>>(text).toMutableMap() }.getOrElse {
            log.warn("$LEFT_OUT can't be read (${it.message}): starting it afresh")
            null
        }
    } ?: mutableMapOf()

    private val dead: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val hidden: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    fun byId(id: Int): Show? = shows.firstOrNull { it.id == id }

    fun page(after: Int, limit: Int): Pair<List<Show>, Int?> {
        val rest = shows.filter { it.id > after }
        val page = rest.take(limit)
        return page to (if (rest.size > limit) page.last().id else null)
    }

    fun byIds(asked: Map<String, String>): List<Show> = shows.filter { s -> asked.any { (k, v) -> s.ids[k] == v } }

    /** An episode by its id, with its show. */
    fun episode(id: Int): Pair<Show, ShowEpisode>? = shows.firstNotNullOfOrNull { s -> s.episodes.firstOrNull { it.id == id }?.let { s to it } }

    fun playable(e: ShowEpisode) = e.id !in hidden

    /** Whether an episode may be listed: always, unless only the checked list is, and its item or number isn't on it. */
    private fun isChecked(e: ShowEpisode) = checked == null || checked.show(e.identifier)?.hasEpisode(e.inFiles.first, e.inFiles.second) == true

    /** Whether an episode read before carries its checked entry's licence and credit (an episode read without the list carries the uploader's). */
    private fun asChecked(e: ShowEpisode) = checked?.show(e.identifier)?.let { c -> e.licence == c.licence && e.credit.endsWith(". ${c.credit}") } ?: true

    /**
     * A show as a title. Its seasons' `aired` and `total` are the highest episode number it holds there, not how many it
     * holds, so a season of a show whose files carry its own numbers (`keepNumbers`), with gaps, doesn't read as complete.
     */
    fun title(show: Show): Title {
        val playable = show.episodes.filter(::playable)
        val seasons = show.episodes.groupBy { it.season }.toSortedMap()
        return Title(
            id = show.id,
            kind = "show",
            ids = show.ids,
            hasFile = playable.isNotEmpty(),
            files = playable.size,
            aired = seasons.values.sumOf { es -> es.maxOf { it.number } },
            seasons = seasons.map { (n, es) ->
                val highest = es.maxOf { it.number }
                Season(number = n, files = es.count(::playable), aired = highest, total = highest)
            },
            addedAt = show.addedAt,
            description = described?.of(show.imdb, show.name, show.year, show.overview, own = curated.shows.firstOrNull { it.imdb == show.imdb && it.overview != null }?.overview) ?: Description(show.name, show.year, show.overview),
        )
    }

    fun episodes(show: Show): List<Episode> = show.episodes.map { e ->
        Episode(
            id = e.id, title = show.id, season = e.season, number = e.number,
            description = EpisodeDescription(e.name, Rules.runtimeMinutes(e.lengthMs?.div(1000.0))),
            playable = if (playable(e)) Playable(e.version, e.lengthMs, e.credit, e.licence) else null,
        )
    }

    /** An episode whose file no longer answers: no playable at once (with an event), and its file passed over at the next read. */
    fun markGone(show: Show, e: ShowEpisode) {
        dead += "${e.identifier}/${e.file}"
        if (hidden.add(e.id)) onPlayableChanged(listOf(show.id to listOf(e.id)))
    }

    /** What an item names, once it's named: its show's ids, names, first year, description, episode length and languages. */
    private class Named(
        val imdb: String, val tmdb: String?, val tvdb: String?, val name: String, val aliases: Set<String>, val year: Int?,
        val description: String?, val durationMinutes: Double?, val languages: Set<String>, val route: String,
        val singleSeason: Boolean, val exact: Boolean,
    )

    private class Copy(
        val identifier: String, val number: EpisodeNumber, val file: ArchiveFile, val licence: String, val exact: Boolean,
        val metadata: kotlinx.serialization.json.JsonObject,
        /** The checked list's credit for its show, given after the episode in place of the uploader's creator and licence. */
        val credit: String? = null,
    )

    private class Upload(val item: ArchiveItem, val named: Named, val copies: List<Copy>)

    /** Reads the shows from the Archive; on any failure keeps what it had, and says why in [state]. */
    /** While a read runs: how many rows of the query it has looked at, of the most it will. */
    @Volatile var progress: Pair<Int, Int>? = null
        private set

    suspend fun read(): ReadReport? = reading.withLock {
        progress = 0 to rows()
        try {
            readNow().also { ended(ReadState.Read(clock.instant())) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ended(failedRead(state, e, config, clock.instant()))
            if (e is ArchiveException) log.warn("Couldn't read the shows: ${e.message}") else log.error("Couldn't read the shows", e)
            null
        } finally {
            progress = null
        }
    }

    /** A read over, as [now]: it stops running first, so health never says of one that failed that it's trying again now. */
    private fun ended(now: ReadState) {
        progress = null
        state = now
    }

    /** By which route each show listed was named, for the log and the README's numbers. */
    @Volatile var routes: Map<String, Int> = emptyMap()
        private set

    /** The most rows a read looks at: the checked list's shows, or [Config.maxShowCandidates] of the search. */
    private fun rows() = checked?.showIdentifiers?.size ?: config.maxShowCandidates

    private suspend fun readNow(): ReadReport {
        val started = clock.instant()
        val usedDead = dead.toSet()
        val usedHidden = hidden.toSet()
        val reasons = mutableMapOf<String, Int>()
        val groups = linkedMapOf<String, MutableList<Upload>>()
        var lookedAt = 0
        var metadataRead = 0
        var qualified = 0
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        val unreadable = mutableSetOf<String>()

        fun leaveOut(identifier: String, reason: String, kind: String) {
            reasons.merge(kind, 1, Int::plus)
            if (leftOut[identifier] != reason) {
                leftOut[identifier] = reason
                log.info("Left out $identifier: $reason")
            }
        }

        suspend fun readItems(identifiers: List<String>) {
            val read = coroutineScope {
                identifiers.map { identifier ->
                    async {
                        identifier to try {
                            Result.success(archive.item(identifier, fresh = usedDead.any { it.startsWith("$identifier/") }))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: ArchiveException) {
                            Result.failure(e)
                        }
                    }
                }.awaitAll()
            }
            for ((identifier, result) in read) {
                metadataRead++
                val item = result.getOrElse {
                    reasons.merge("unreadable", 1, Int::plus)
                    unreadable += identifier
                    log.warn("Couldn't read $identifier: ${it.message}")
                    continue
                }
                if (item == null) {
                    leaveOut(identifier, "the Archive has no metadata for it", "no metadata")
                    continue
                }
                val upload = try {
                    judge(item, usedDead, ::leaveOut)
                } catch (e: WikidataException) {
                    // Any doubt is a no: not listed this time, and asked again at the next read.
                    reasons.merge("unreadable", 1, Int::plus)
                    unreadable += identifier
                    log.warn("Couldn't name $identifier: ${e.message}")
                    null
                } ?: continue
                qualified++
                leftOut.remove(identifier)
                val group = groups[upload.named.imdb]
                if (group == null && checked == null && groups.size >= config.maxShows) continue
                (group ?: mutableListOf<Upload>().also { groups[upload.named.imdb] = it }) += upload
            }
        }

        val pending = mutableListOf<String>()
        // The checked list is its own cap: MAX_SHOWS and MAX_SHOW_CANDIDATES are for the search.
        fun full() = checked == null && (groups.size >= config.maxShows || lookedAt >= config.maxShowCandidates)
        var ranOut = false
        if (checked != null) {
            // Only the checked list, read by identifier: no search, so nothing else is looked at.
            for (identifier in checked.showIdentifiers) {
                if (full()) break
                if (!seen.add(identifier)) continue
                lookedAt++
                progress = lookedAt to rows()
                pending += identifier
                if (pending.size == Archive.MAX_AT_ONCE) readItems(pending.toList()).also { pending.clear() }
            }
            if (pending.isNotEmpty()) readItems(pending.toList()).also { pending.clear() }
        } else while (!full()) {
            val page = archive.scrape(config.tvQuery, config.sort, listOf("licenseurl"), PAGE, cursor, nonce = started.wire())
            for (row in page.rows) {
                if (full()) break
                val identifier = row.rowString("identifier") ?: continue
                if (!seen.add(identifier)) continue
                lookedAt++
                progress = lookedAt to rows()
                val licence = row.rowString("licenseurl")
                if (!Rights.shareable(licence)) {
                    leaveOut(identifier, Rights.whyNot(licence), "rights")
                    continue
                }
                pending += identifier
                if (pending.size == Archive.MAX_AT_ONCE) readItems(pending.toList()).also { pending.clear() }
            }
            if (pending.isNotEmpty()) readItems(pending.toList()).also { pending.clear() }
            val next = page.cursor
            if (next == null) {
                ranOut = !full()
                break
            }
            if (next == cursor) throw ArchiveException("the Archive's search gave the same page twice; keeping what was read before", soon = false)
            cursor = next
        }

        if (unreadable.size * 2 > metadataRead && unreadable.isNotEmpty()) {
            throw ArchiveException("couldn't read ${unreadable.size} of the $metadataRead items it looked at")
        }

        val now = clock.instant()
        val before = shows.associateBy { it.id }
        val byImdb = shows.associateBy { it.imdb }
        // Episodes from items this read didn't get to (a cap, or a blip) stay as they were, but never one marked gone.
        fun notRead(e: ShowEpisode) = isChecked(e) && (e.identifier !in seen || e.identifier in unreadable) && "${e.identifier}/${e.file}" !in usedDead
        val listed = mutableListOf<Show>()
        val routeCounts = mutableMapOf<String, Int>()
        for ((imdb, uploads) in groups) {
            val show = build(imdb, uploads, now, byImdb[imdb]?.episodes.orEmpty().filter(::notRead), ::leaveOut) ?: continue
            listed += show
            routeCounts.merge(show.route, 1, Int::plus)
        }
        val keptOver = shows.filter { it.imdb !in groups }.mapNotNull { s -> s.episodes.filter(::notRead).takeIf { it.isNotEmpty() }?.let { s.copy(episodes = it) } }
        val all = (listed + keptOver).sortedBy { it.id }

        val allIds = all.map { it.id }.toSet()
        val missing = before.values.filter { s -> s.id !in allIds && s.episodes.none { it.identifier in seen } }
        if (ranOut && before.isNotEmpty() && missing.size > before.size * Catalogue.MAX_DROPPED) {
            throw ArchiveException("the Archive's search ended after $lookedAt rows, which would drop ${missing.size} of the ${before.size} shows listed; keeping them", soon = false)
        }

        showIds.save()
        episodeIds.save()
        // Shows taken out at start are named whole, as Couchdog still has them as they were.
        val changes = (changes(before, all.associateBy { it.id }, usedHidden).filter { it.first !in unannounced } + unannounced.map { it to (null as List<Int>?) }).sortedBy { it.first }
        unannounced = emptySet()
        // Couchdog reads the shows again as soon as it hears of a change, so they're in place first.
        shows = all
        routes = routeCounts
        hidden.removeAll(usedHidden)
        dead.removeAll(usedDead)
        if (changes.isNotEmpty()) onPlayableChanged(changes)
        data.write(CATALOGUE, json.encodeToString(Saved(now.wire(), all)))
        data.write(LEFT_OUT, json.encodeToString(leftOut.toMap()))

        return ReadReport(lookedAt, metadataRead, qualified, all.size, reasons).also {
            log.info(
                "Read the shows: ${it.titles} shows (${all.sumOf { s -> s.episodes.size }} episodes) from ${it.qualified} items that qualified, " +
                    "out of ${it.lookedAt} looked at; named by ${routeCounts.entries.joinToString { (k, v) -> "$k: $v" }.ifEmpty { "none" }}" +
                    (if (keptOver.isNotEmpty()) ", and ${keptOver.size} kept from items not read this time" else "") + ". Left out: " +
                    it.leftOut.entries.joinToString { (k, v) -> "$v for $k" }.ifEmpty { "none" },
            )
        }
    }

    /** The shows and episodes whose playable came, went or got a new version: a show that came or went names no episodes. */
    private fun changes(before: Map<Int, Show>, after: Map<Int, Show>, usedHidden: Set<Int>): List<Pair<Int, List<Int>?>> =
        (before.keys + after.keys).sorted().mapNotNull { id ->
            val b = before[id]
            val a = after[id]
            if (b == null || a == null) return@mapNotNull id to null
            // What Couchdog shows of a playable: its version, and its credit and licence (which can change with the same file).
            val was = b.episodes.filter { it.id !in usedHidden }.associate { it.id to Triple(it.version, it.credit, it.licence) }
            val now = a.episodes.associate { it.id to Triple(it.version, it.credit, it.licence) }
            val changed = (was.keys + now.keys).filter { was[it] != now[it] || it in usedHidden && it in now }.sorted()
            if (changed.isEmpty()) null else id to changed
        }

    /** Whether an item qualifies: shareable, named without a guess, in the show's language, with episodes numbered from its file names. */
    private suspend fun judge(item: ArchiveItem, usedDead: Set<String>, leaveOut: (String, String, String) -> Unit): Upload? {
        val id = item.identifier
        // A checked item's rights are the check's, not the uploader's.
        val entry = checked?.show(id)
        val licence = entry?.licence ?: item.metadata.string("licenseurl")
        if (entry == null) {
            if (!Rights.shareable(licence)) return null.also { leaveOut(id, Rights.whyNot(licence), "rights") }
            if (Rights.reserved(item.metadata)) return null.also { leaveOut(id, "its rights field says all rights are reserved", "rights") }
        }
        val named = name(item) { why, kind -> leaveOut(id, why, kind) } ?: return null
        // A dubbed copy isn't the show as made.
        val spoken = item.metadata.strings("language").map { it.lowercase() }
        if (named.languages.isNotEmpty() && spoken.isNotEmpty() && spoken.none { it in named.languages }) {
            return null.also { leaveOut(id, "its audio is in ${spoken.joinToString()}, and ${named.name} was made in ${named.languages.joinToString()}", "language") }
        }
        val mp4s = item.files.filter { Rules.isMp4(it) && Rules.isH264(it) && "$id/${it.name}" !in usedDead }
        if (mp4s.isEmpty()) return null.also { leaveOut(id, "no H.264 MP4 to stream", "no MP4") }
        val title = item.metadata.string("title").orEmpty()
        val names = named.aliases + named.name
        val numbered = mutableListOf<Copy>()
        val passedOver = mutableListOf<String>()
        for (f in mp4s) {
            var n = EpisodeNames.numbered(f.name) ?: if (named.singleSeason) EpisodeNames.absolute(f.name) else null
            // A one-episode upload may give its number only in its title or identifier.
            if (n == null && mp4s.size == 1) {
                n = EpisodeNames.numbered(title) ?: EpisodeNames.numbered(id) ?: if (named.singleSeason) EpisodeNames.absolute(title) else null
            }
            when {
                n == null -> passedOver += "\"${f.name}\" has no episode number"
                n.refused != null -> passedOver += "\"${f.name}\": ${n.refused}"
                named.singleSeason && n.season != 1 -> passedOver += "\"${f.name}\" is numbered past the show's one season"
                !EpisodeNames.isShow(n.before, names) -> passedOver += "\"${f.name}\" names something other than ${named.name} before its number"
                entry != null && !entry.hasEpisode(n.season, n.number) -> passedOver += "\"${f.name}\" isn't among its checked episodes"
                else -> numbered += Copy(id, n, f, licence!!, named.exact, item.metadata, entry?.credit)
            }
        }
        // Two files of one upload with the same number that differ in length aren't two copies of one episode.
        val copies = numbered.groupBy { it.number.season to it.number.number }.flatMap { (key, cs) ->
            val lengths = cs.mapNotNull { it.file.lengthSeconds }
            if (cs.size > 1 && lengths.isNotEmpty() && lengths.max() > lengths.min() * SAME_LENGTH) {
                passedOver += "S%02dE%02d is on ${cs.size} files of different lengths".format(key.first, key.second)
                emptyList()
            } else cs
        }
        if (copies.isEmpty()) {
            val absoluteLike = !named.singleSeason && mp4s.any { EpisodeNames.absolute(it.name) != null && EpisodeNames.numbered(it.name) == null }
            val why = when {
                absoluteLike -> "its files are numbered from 1 with no season (\"${mp4s.first().name}\"), and shows.json doesn't mark ${named.name} as one season"
                else -> "none of its files is an episode it can number (${passedOver.first()})"
            }
            return null.also { leaveOut(id, why, if (absoluteLike) "absolute numbering" else "no episode numbers") }
        }
        if (passedOver.isNotEmpty()) log.info("$id: ${passedOver.size} of its files are passed over (${passedOver.first()})")
        return Upload(item, named, copies)
    }

    /** Names an item's show, by the curated list, the item's own IMDb id, or Wikidata; never a guess. */
    private suspend fun name(item: ArchiveItem, leaveOut: (String, String) -> Unit): Named? {
        val id = item.identifier
        val listed = curated.match(id)
        // A checked show is named by hand too: never by Wikidata or the item's own id.
        if (checked != null && listed == null) return null.also { leaveOut("it's on the checked list but not in shows.json, which names a checked show", "not in shows.json") }
        val (titleName, titleYear) = showName(item.metadata.string("title") ?: id)
        // A show's id never comes from a description: a link there can be to anything ("from the producer of Bonanza").
        val own = when (val i = Rules.imdb(item.metadata, fromDescription = false)) {
            is Imdb.Several -> return null.also { leaveOut("it names several IMDb ids (${i.ids.joinToString()})", "several IMDb ids") }
            is Imdb.One -> i.id
            Imdb.None -> null
        }
        if (listed != null) {
            if (own != null && own != listed.imdb && !wikidata.isPartOf(own, listed.imdb)) {
                return null.also { leaveOut("it names $own, and shows.json says it's ${listed.name} (${listed.imdb})", "ids disagree") }
            }
            // The list names it; Wikidata adds the series' year, description, episode length and language when it knows it.
            val s = wikidata.seriesWithImdb(listed.imdb).singleOrNull()
            return Named(
                listed.imdb, listed.tmdb, listed.tvdb, listed.name, (listed.aliases + listOf(listed.name) + s?.labels.orEmpty()).toSet(),
                s?.firstYear ?: listed.year, listed.overview ?: s?.description, s?.durationMinutes?.takeIf { it.isNotEmpty() }?.let(::median), s?.languages.orEmpty().toSet(),
                Route.LIST, listed.singleSeason, exact = id in listed.identifiers,
            )
        }
        if (titleName == null) return null.also { leaveOut("no show name in its title to look up", "no name") }
        if (own != null) {
            // An item's own id could be an episode's or a film's: it names a show only when it's a series of the title's name and year.
            val s = wikidata.seriesWithImdb(own).singleOrNull()
                ?: return null.also { leaveOut("its IMDb id $own isn't a television series on Wikidata (it may be an episode's or a film's)", "IMDb id not a series") }
            if (s.labels.none { EpisodeNames.key(it) == EpisodeNames.key(titleName) }) {
                return null.also { leaveOut("its IMDb id $own is the series ${s.labels.firstOrNull() ?: s.item}, not \"$titleName\"", "IMDb id another series") }
            }
            if (titleYear != null && !s.ran(titleYear)) {
                return null.also { leaveOut("its IMDb id $own is a series that didn't run in $titleYear", "IMDb id another series") }
            }
            return named(s, own, titleName, Route.ITEM)
        }
        // Wikidata gives one name to several series (an alias of "The Adventures of Sherlock Holmes" is the 1984 one),
        // so the year has to fall in the series' run, and without one there's nothing to tell them apart.
        if (titleYear == null) return null.also { leaveOut("no IMDb id, not in shows.json, and no year in its title to tell which \"$titleName\" it is", "no year") }
        val all = wikidata.seriesNamed(titleName)
        val undated = all.filter { it.firstYear == null }
        if (undated.isNotEmpty()) {
            return null.also { leaveOut("a television series on Wikidata named \"$titleName\" has no dates (${undated.joinToString { it.item }}), so which it is can't be told", "undated on Wikidata") }
        }
        val matches = all.filter { it.ran(titleYear) }
        if (matches.size != 1) {
            val why = if (matches.isEmpty()) "no television series on Wikidata named \"$titleName\" ran in $titleYear"
            else "${matches.size} television series on Wikidata named \"$titleName\" ran in $titleYear (${matches.joinToString { it.item }})"
            return null.also { leaveOut(why, if (matches.isEmpty()) "not on Wikidata" else "several on Wikidata") }
        }
        val s = matches.single()
        val imdb = s.imdb.singleOrNull() ?: return null.also {
            leaveOut("the Wikidata series ${s.item} for \"$titleName\" has ${if (s.imdb.isEmpty()) "no IMDb id" else "several IMDb ids (${s.imdb.joinToString()})"}", "Wikidata ids unclear")
        }
        return named(s, imdb, titleName, Route.WIKIDATA)
    }

    private fun named(s: Series, imdb: String, titleName: String, route: String) = Named(
        imdb, s.tmdb.singleOrNull(), s.tvdb.singleOrNull(), s.labels.firstOrNull { EpisodeNames.key(it) == EpisodeNames.key(titleName) } ?: titleName,
        (s.labels + titleName).toSet(), s.firstYear, s.description, s.durationMinutes.takeIf { it.isNotEmpty() }?.let(::median), s.languages.toSet(),
        route, singleSeason = false, exact = false,
    )

    /**
     * A show, from all the uploads naming it. Each episode is the best copy of a length that fits the show (Wikidata's
     * episode duration when it gives one, else near its season's median); where copies disagree on the episode's name,
     * the curated upload's, else the one most uploads give, else none.
     */
    private fun build(
        imdb: String, uploads: List<Upload>, now: Instant, carried: List<ShowEpisode>, leaveOut: (String, String, String) -> Unit,
    ): Show? {
        val first = uploads.firstOrNull { it.named.exact }?.named ?: uploads.first().named
        // What the list says of the show comes from its entry for this IMDb id, however each upload was named, so every read agrees.
        val entry = curated.shows.firstOrNull { it.imdb == imdb }
        // Under the checked list, episodes are the ones checked, by their files' numbers: never renumbered 1 to n.
        val keepNumbers = checked != null || entry?.keepNumbers == true
        val episodeNames = entry?.episodeNames.orEmpty().mapKeys { it.key.uppercase() }
        // Uploads naming the same show by different routes may disagree on its other ids: then those aren't passed on.
        val tmdb = uploads.mapNotNull { it.named.tmdb }.distinct().singleOrNull()
        val tvdb = uploads.mapNotNull { it.named.tvdb }.distinct().singleOrNull()
        val copies = uploads.flatMap { it.copies }
        val fits = fitting(imdb, copies, first.durationMinutes)
        val byEpisode = fits.groupBy { it.number.season to it.number.number }
        if (byEpisode.isEmpty() && carried.isEmpty()) {
            return null.also { uploads.forEach { u -> leaveOut(u.item.identifier, "none of its episodes' files is of a length that fits the show", "fragments") } }
        }
        val show = showIds.idOf(imdb, now)
        // The episodes whose copies agree on a name; the others are left out, and don't take a number.
        val settled = byEpisode.toSortedMap(compareBy({ it.first }, { it.second })).mapNotNull { (key, cs) ->
            val agreed = agreed(cs) ?: return@mapNotNull null.also {
                log.info("$imdb ${"S%02dE%02d".format(key.first, key.second)}: its copies disagree on its name (${cs.joinToString { "\"${it.number.name}\" in ${it.identifier}" }}), so it's left out")
            }
            key to agreed
        }
        val kept = carried.filter { e -> settled.none { it.first == e.inFiles } }
        // What each episode is numbered: in order, 1 to n, in its season, unless the list says its files' numbers are the show's.
        val shown: Map<Pair<Int, Int>, Int> = if (keepNumbers) emptyMap() else
            (settled.map { it.first } + kept.map { it.inFiles }).groupBy { it.first }.values.flatMap { season ->
                season.sortedBy { it.second }.mapIndexed { i, key -> key to i + 1 }
            }.toMap()
        val episodes = settled.map { (key, agreed) ->
            // Its place in its files' names (the list's names and the log go by it), and the one it's shown at.
            val label = "S%02dE%02d".format(key.first, key.second)
            val shownLabel = "S%02dE%02d".format(key.first, shown[key] ?: key.second)
            val best = agreed.reduce { a, b -> if (Rules.better(a.identifier to a.file, b.identifier to b.file).second === a.file) a else b }
            val assigned = episodeIds.idOf("$imdb/${key.first}/${key.second}", now)
            // The name and credit are the chosen copy's own.
            // The show's own name for it, when the list has one, else the words its file's name makes.
            val name = episodeNames[label] ?: best.number.name
            ShowEpisode(
                id = assigned.id, season = key.first, number = shown[key] ?: key.second, name = name,
                fileNumber = key.second.takeIf { shown[key] != null && shown[key] != key.second },
                identifier = best.identifier, file = best.file.name,
                lengthMs = Rules.lengthMs(best.file.lengthSeconds), sizeBytes = best.file.size,
                version = Rules.version(best.file), licence = best.licence,
                // The films' form: the episode, who made it (the uploader's creator), and its licence; where it streams from is the page's to say.
                credit = ("${first.name} $shownLabel" + (name?.let { " $it" } ?: "")).let { episode ->
                    best.credit?.let { "$episode. $it" } ?: Rules.credit(episode, null, best.metadata, best.licence)
                },
                addedAt = assigned.addedAt,
            )
        }.toMutableList()
        episodes += kept
        if (episodes.isEmpty()) return null
        // Carried episodes (not read this time) are numbered with the rest: 1 to n, or by their files' numbers when the list keeps them.
        val ordered = episodes.map { e ->
            val n = if (keepNumbers) e.inFiles.second else shown.getValue(e.inFiles)
            e.copy(number = n, fileNumber = e.inFiles.second.takeIf { it != n })
        }.sortedWith(compareBy({ it.season }, { it.number }))
        return Show(
            id = show.id, imdb = imdb, tmdb = tmdb, tvdb = tvdb, name = first.name, year = first.year,
            // The show's own description, never one upload's (often one episode's synopsis).
            overview = first.description,
            route = first.route, addedAt = show.addedAt,
            episodes = ordered,
        )
    }

    /** The copies whose length fits: within Wikidata's episode duration when known, else near their season's median and never a fragment. */
    private fun fitting(imdb: String, copies: List<Copy>, durationMinutes: Double?): List<Copy> {
        val all = copies.mapNotNull { it.file.lengthSeconds }.sorted()
        if (all.isEmpty()) return emptyList()
        val showMedian = median(all)
        val bySeason = copies.groupBy { it.number.season }.mapValues { (_, cs) -> cs.mapNotNull { it.file.lengthSeconds }.sorted().takeIf { it.isNotEmpty() }?.let(::median) }
        val fits = copies.filter { c ->
            val l = c.file.lengthSeconds ?: return@filter false
            if (l < config.minEpisodeMinutes * 60.0) return@filter false
            if (durationMinutes != null) return@filter l >= durationMinutes * 60 * DURATION_SHORTEST && l <= durationMinutes * 60 * DURATION_LONGEST
            val m = bySeason[c.number.season] ?: return@filter false
            l >= m * SHORTEST && l <= m * LONGEST && l >= showMedian * SHOW_SHORTEST
        }
        val dropped = copies.size - fits.size
        if (dropped > 0) {
            val by = durationMinutes?.let { "Wikidata's ${it.toInt()} min" } ?: "their seasons' typical lengths"
            log.info("$imdb: $dropped of ${copies.size} episode files are far from $by, and passed over")
        }
        return fits
    }

    /** The copies of one episode that agree on its name, by the rule in [build]; `null` when nothing settles it. */
    private fun agreed(cs: List<Copy>): List<Copy>? {
        fun key(c: Copy) = c.number.name?.let(EpisodeNames::key)?.takeIf { it.isNotEmpty() }
        val names = cs.mapNotNull(::key).distinct()
        if (names.size <= 1) return cs
        val exact = cs.filter { it.exact }
        if (exact.isNotEmpty() && exact.mapNotNull(::key).distinct().size <= 1) return exact
        val votes = cs.filter { key(it) != null }.groupBy(::key).mapValues { (_, v) -> v.map { it.identifier }.distinct().size }
        val top = votes.maxOf { it.value }
        val winners = votes.filterValues { it == top }.keys
        if (winners.size != 1) return null
        return cs.filter { key(it) == winners.single() || key(it) == null }
    }

    private fun median(xs: List<Double>): Double {
        require(xs.isNotEmpty()) { "no lengths to take a median of" }
        return xs.sorted()[xs.size / 2]
    }

    companion object {
        const val CATALOGUE = "shows-catalogue.json"
        const val SHOW_IDS = "show-ids.json"
        const val EPISODE_IDS = "episode-ids.json"
        const val LEFT_OUT = "shows-left-out.json"
        private const val PAGE = 500
        /** An episode's file is at least this share of its season's median length, and at most [LONGEST]: never a fragment. */
        const val SHORTEST = 0.7
        const val LONGEST = 1.6
        /** And never under this share of the show's median, so a season of one fragment doesn't pass. */
        const val SHOW_SHORTEST = 0.4
        /** With Wikidata's episode duration (often the time slot): at least half of it, at most 30% more. */
        const val DURATION_SHORTEST = 0.5
        const val DURATION_LONGEST = 1.3
        /** Two files of one upload with one number are copies when their lengths are within 5%. */
        const val SAME_LENGTH = 1.05

        private val episodeMark = Regex("""(?i)(?<![a-z0-9])s[\s._-]{0,2}\d{1,2}[\s._-]{0,2}e[\s._-]{0,2}\d{1,3}|(?<!\d)s\d{1,2}e\d{1,3}|\b\d{1,2}x\d{2,3}\b|season\s*\d+|\bep(isode)?\.?\s*\d+""")
        private val year = Regex("""(?<!\d)(19[2-9]\d|20[0-2]\d)(?!\d)""")
        /** A year in brackets: "(1954)", "(TV Series 1960)", "(1954-55)". */
        private val bracketYear = Regex("""\([^)]*?(?<!\d)(19[2-9]\d|20[0-2]\d)(?!\d)[^)]*\)""")

        /**
         * A show's name and year from an item's title: "Tate (TV Series 1960)" is Tate, 1960; "The Lone Ranger 1949
         * (S01E02) The Lone Ranger Fights On" is The Lone Ranger, 1949; "Bonanza - The Abduction Ep 2x08" is Bonanza.
         * A year in brackets is preferred to one in the words.
         */
        fun showName(title: String): Pair<String?, Int?> {
            var t = title.replace('_', ' ')
            val y = bracketYear.find(t)?.groupValues?.get(1)?.toInt()
            episodeMark.find(t)?.let { t = t.substring(0, it.range.first).replace(Regex("""\([^)]*$"""), " ") }
            val yy = y ?: year.find(t)?.value?.toInt()
            t = t.replace(Regex("""\([^)]*\)"""), " ").replace(year, " ")
            t = t.split(Regex("""\s+[-–—:;|]\s+|[:;|]""")).first()
            t = t.replace(Regex("""(?i)\b(tv series|tv show|television series|public domain|complete series|full series|episodes?|season)\b"""), " ")
            t = t.replace(Regex("""\s+"""), " ").trim().trim('-', '–', ',', '.', ' ', '"', '\'')
            return (t.takeIf { it.length >= 2 }) to yy
        }
    }
}
