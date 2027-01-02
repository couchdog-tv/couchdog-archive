package app.couchdog.archive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** A film the connector lists: one per IMDb id, streamed from the best upload of it. */
@Serializable
data class Film(
    val id: Int,
    val imdb: String,
    val tmdb: String? = null,
    val identifier: String,
    val file: String,
    val name: String,
    val year: Int? = null,
    val overview: String? = null,
    val lengthMs: Long? = null,
    val sizeBytes: Long? = null,
    val version: String,
    val licence: String,
    val credit: String,
    val addedAt: String,
) {
    val ids: Map<String, String> get() = buildMap { put("imdb", imdb); tmdb?.let { put("tmdb", it) } }

    /** The film as a title; while [playable] is false (its file stopped answering) it says nothing can be played. */
    fun title(playable: Boolean = true, described: Described? = null, own: String? = null) = Title(
        id = id,
        ids = ids,
        hasFile = playable,
        addedAt = addedAt,
        description = Rules.runtimeMinutes(lengthMs?.div(1000.0)).let { minutes ->
            described?.of(imdb, name, year, overview, minutes, own) ?: Description(name, year, overview, minutes)
        },
        playable = if (playable) Playable(version, lengthMs, credit, licence) else null,
    )
}

/** What a read of the catalogue found, for the log (and the README's numbers). */
data class ReadReport(
    val lookedAt: Int,
    val metadataRead: Int,
    val qualified: Int,
    val titles: Int,
    val leftOut: Map<String, Int>,
)

sealed interface ReadState {
    data object Never : ReadState
    data class Read(val at: Instant) : ReadState
    /**
     * [why] is a plain sentence for people ([Words]); the details are in the log. It's read again at [retryAt]; [tries]
     * is how many reads in a row failed where trying again soon could help, which sets how long that wait is.
     */
    data class Failed(val at: Instant, val why: String, val lastRead: Instant?, val retryAt: Instant = at, val tries: Int = 1) : ReadState
}

/**
 * The state after a read failed with [e]. Where the Archive didn't answer or had trouble, it's read again after
 * [Config.retryEvery], then twice as long each time, never past [Config.refreshEvery], starting over once a read got
 * [further]; any other failure (a read
 * refused for what it found, a save that failed) waits for the normal refresh, since trying sooner won't change it.
 */
internal fun failedRead(before: ReadState, e: Exception, config: Config, now: Instant, further: Boolean = false): ReadState.Failed {
    val soon = e is ArchiveException && e.soon
    val earlier = before as? ReadState.Failed
    val tries = if (!soon) 0 else if (further) 1 else (earlier?.tries ?: 0) + 1
    val wait = if (soon) minOf(config.retryEvery.multipliedBy(1L shl (tries - 1).coerceAtMost(20)), config.refreshEvery) else config.refreshEvery
    val last = (before as? ReadState.Read)?.at ?: earlier?.lastRead
    return ReadState.Failed(now, Words.readFailed(e), last, now.plus(wait), tries)
}

/**
 * The films the connector lists, read from the Archive at start and then every day: the rows of the collection's query,
 * each item's metadata, and only those that name their film in IMDb, whose rights say they can be shared, and that have
 * a full-length MP4. Each film keeps its id for good, kept in the data folder by its IMDb id.
 */
class Catalogue(
    private val data: DataDir,
    private val archive: Archive,
    private val config: Config,
    private val clock: Clock,
    /** Under `CATALOGUE=checked`, the only items listed: read by identifier, in place of the search. */
    private val checked: Checked? = null,
    private val described: Described? = null,
    /** Told the ids of titles whose playable came, went or got a new version: written as events before anything else is saved. */
    private val onPlayableChanged: (List<Int>) -> Unit,
) {
    private val log = LoggerFactory.getLogger("catalogue")
    private val reading = Mutex()

    @Serializable
    private class Assigned(val id: Int, val addedAt: String)

    @Serializable
    private data class IdFile(
        val next: Int = 1,
        val titles: Map<String, Assigned> = emptyMap(),
        /** The ids the last whole read listed: what a list lost later had in it. */
        val listed: Set<Int>? = null,
        /** Whether it was written by a version that writes every ids file at its first start ([idsFromBefore]). */
        val fromFirstStart: Boolean = false,
    )

    @Serializable
    private class Saved(val readAt: String? = null, val films: List<Film> = emptyList(), val whole: Boolean = true, val catchingUp: Boolean = false)

    /** Films taken out at start under the checked list: named in the first read's events, which Couchdog hasn't heard of yet. */
    private var unannounced: Set<Int> = emptySet()

    private var idFile: IdFile

    @Volatile
    var films: List<Film>
        private set

    /** Whether it has ever been read to the end: until then, what's listed is what was found so far. */
    @Volatile var readWhole: Boolean = false
        private set

    /**
     * Whether it has listed titles before that it lost, and hasn't read to the end since ([lostTitles]): what it holds is
     * never given as the whole list, or a Couchdog paired before would take the rest for gone.
     */
    @Volatile var catchingUp: Boolean = false
        private set

    init {
        val idsText = data.read(IDS)
        val catalogueText = data.read(CATALOGUE)
        if (catalogueText != null && idsText == null) {
            throw StateException(
                "$CATALOGUE is in ${data.root} without $IDS, so its films' ids can't be kept. Restore $IDS from a backup, " +
                    "or remove $CATALOGUE to read the catalogue afresh (Couchdog would then see its films under new ids).",
            )
        }
        val ids = idsText?.let { text ->
            runCatching { json.decodeFromString<IdFile>(text) }.getOrElse {
                throw StateException("$IDS in ${data.root} can't be read (${it.message}). Restore it from a backup: without it, films' ids can't be kept.", it)
            }
        } ?: IdFile(next = firstId(data, IDS, clock.instant()), fromFirstStart = true)
        films = catalogueText?.let { text ->
            runCatching { json.decodeFromString<Saved>(text).also { readWhole = it.whole; catchingUp = it.catchingUp }.films.sortedBy { it.id } }.getOrElse {
                log.warn("$CATALOGUE can't be read (${it.message}): reading the catalogue afresh")
                emptyList()
            }
        } ?: emptyList()
        val lost = !readWhole && !catchingUp && lostTitles(data, IDS, ids.listed ?: ids.titles.values.map { it.id }, films.map { it.id })
        // Written from the first start, so that one missing later was lost.
        if (idsText == null) data.write(IDS, json.encodeToString(ids))
        if (lost) {
            catchingUp = true
            data.write(CATALOGUE, json.encodeToString(Saved(null, films, whole = false, catchingUp = true)))
        }
        // A catalogue read before the list was turned on (or changed) holds items, or words, it doesn't give: those films
        // aren't served, even before the first read, which tells Couchdog of them.
        if (checked != null) {
            val (kept, dropped) = films.partition { f -> checked.film(f.identifier)?.let { matches(f, it) } == true }
            films = kept
            unannounced = dropped.map { it.id }.toSet()
        }
        // The next id is past every id ever given, whatever the file says.
        val past = maxOf(ids.next, (ids.titles.values.maxOfOrNull { it.id } ?: 0) + 1, (films.maxOfOrNull { it.id } ?: 0) + 1)
        idFile = ids.copy(next = past)
    }

    /** Whether a film read before is as [entry] would list it now. */
    private fun matches(f: Film, e: CheckedTitle) =
        f.imdb == e.imdb && f.tmdb == e.tmdb && f.name == e.name && f.year == e.year && f.overview == e.overview &&
            f.licence == e.licence && f.credit == e.credit && (e.file == null || f.file == e.file)

    @Volatile
    var state: ReadState = ReadState.Never
        private set

    /** Why each item was left out, so each is logged once (again only if the reason changes). */
    private val leftOut: MutableMap<String, String> = data.read(LEFT_OUT)?.let { text ->
        runCatching { json.decodeFromString<Map<String, String>>(text).toMutableMap() }.getOrElse {
            log.warn("$LEFT_OUT can't be read (${it.message}): starting it afresh")
            null
        }
    } ?: mutableMapOf()

    /** Files whose download address stopped answering: passed over at the next read. */
    private val dead: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Films whose file stopped answering: listed without a playable until the next read. */
    private val hidden: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    fun byId(id: Int): Film? = films.firstOrNull { it.id == id }

    fun playable(film: Film) = film.id !in hidden

    /** On the checked list, a film's overview is its entry's own; else its uploader's. */
    fun title(film: Film) = film.title(playable(film), described, own = film.overview.takeIf { checked != null })

    fun page(after: Int, limit: Int): Pair<List<Film>, Int?> {
        val rest = films.filter { it.id > after }
        val page = rest.take(limit)
        return page to (if (rest.size > limit) page.last().id else null)
    }

    fun byIds(asked: Map<String, String>): List<Film> = films.filter { f -> asked.any { (k, v) -> f.ids[k] == v } }

    /**
     * A film whose file no longer answers: listed without a playable at once (with a `playable_changed` event), and at
     * the next read its file is passed over, so another of its files or uploads may take its place.
     */
    fun markGone(film: Film) {
        dead += "${film.identifier}/${film.file}"
        if (hidden.add(film.id)) onPlayableChanged(listOf(film.id))
    }

    private class Candidate(
        val identifier: String, val item: ArchiveItem, val file: ArchiveFile, val lengthSeconds: Double, val imdb: String, val licence: String,
        val entry: CheckedTitle? = null,
    ) {
        /** A checked film's ids are the entry's alone. */
        val tmdb: String? = if (entry != null) entry.tmdb else Rules.tmdb(item.metadata)
    }

    private val reader: ArchiveReader<Candidate> = ArchiveReader(
        archive, log, config.query, config.sort, checked?.filmIdentifiers, config.maxCandidates, config.maxTitles, leftOut,
        Failing(data, FAILING, clock, log), clock, { progress = it },
        // Once it has been read whole, a later read's new titles wait for its end, when they're sure.
        { r -> if (!readWhole) listFound(r) },
    ) { r, item -> judge(item, r.dead) { id, why, kind -> leaveOut(r, id, why, kind) }?.let { it.imdb to it } }

    /** A read the Archive cut off, for the next one to go on with. */
    private var unfinished: Reading<Candidate>? = null

    /** While a read runs: how many rows of the query it has looked at, of the most it will. */
    @Volatile var progress: Pair<Int, Int>? = null
        private set

    /** Reads the catalogue from the Archive; on any failure keeps what it had and what it found, and says why in [state]. */
    suspend fun read(): ReadReport? = reading.withLock {
        val r = unfinished?.takeIf { it.young(clock.instant(), config.refreshEvery) } ?: Reading(clock.instant(), dead.toSet(), hidden.toSet())
        unfinished = null
        val before = r.done
        progress = reader.progress(r)
        try {
            readNow(r).also { ended(ReadState.Read(clock.instant())) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is ArchiveException && e.soon) {
                // What it found isn't lost: it's listed now, and the next read goes on from here.
                if (reader.goesOn(r, e, before)) unfinished = r
                listFound(r)
            }
            ended(failedRead(state, e, config, clock.instant(), further = reader.gotFurther(r)))
            if (e is ArchiveException) log.warn("Couldn't read the catalogue: ${e.message}" + (unfinished?.let { ". It got to ${it.lookedAt} of ${reader.progress(it).second}, and goes on from there" } ?: "")) else log.error("Couldn't read the catalogue", e)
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

    private fun leaveOut(r: Reading<Candidate>, identifier: String, reason: String, kind: String) = reader.leaveOut(r, identifier, reason, kind)

    private suspend fun readNow(r: Reading<Candidate>): ReadReport {
        reader.read(r)
        val best = best(r) { identifier, reason, kind -> leaveOut(r, identifier, reason, kind) }

        val before = films.associateBy { it.id }
        // A film whose item couldn't be read this time stays as it was, rather than going for a blip.
        val keptOver = films.filter { it.identifier in r.unreadable && it.imdb !in best && it.imdb !in r.groups }
        val now = clock.instant()
        val (found, ids) = numbered(best, r, now)
        val listed = (found + keptOver).sortedBy { it.id }

        if (catchingUp) reader.cutShort(r, idFile.listed ?: idFile.titles.values.map { it.id }, listed.map { it.id }.toSet())?.let { throw ArchiveException(it) }

        // A search that ran out early, and didn't return many of the films listed, is taken for a short answer rather
        // than for films gone. (A film whose item it did return, and that no longer qualifies, is gone.)
        val listedIds = listed.map { it.id }.toSet()
        val missing = before.values.filter { it.id !in listedIds && it.identifier !in r.seen }
        if (r.ranOut && before.isNotEmpty() && missing.size > before.size * MAX_DROPPED) {
            throw ArchiveException(
                "the Archive's search ended after ${r.lookedAt} rows, which would drop ${missing.size} of the ${before.size} films listed; keeping them",
                soon = false,
            )
        }

        val after = listed.associateBy { it.id }
        // What Couchdog shows of a playable: its version, and its credit and licence (which can change with the same file).
        fun version(f: Film?) = f?.takeIf { it.id !in r.hidden }?.let { Triple(it.version, it.credit, it.licence) }
        // A title that came or went, or whose playable came back or got a new version.
        // All of them after catching up, as none was said while it did.
        val changed = ((before.keys + after.keys).filter { catchingUp || (it in before) != (it in after) || version(before[it]) != version(after[it]) || it in r.hidden } + unannounced)
            .distinct().sorted()
        unannounced = emptySet()
        readWhole = true
        catchingUp = false
        save(listed, ids, changed, now) {
            hidden.removeAll(r.hidden)
            dead.removeAll(r.dead)
        }

        return ReadReport(r.lookedAt, r.metadataRead, r.qualified, listed.size, r.leftOut()).also {
            log.info(
                "Read the catalogue: ${it.titles} films from ${it.qualified} items that qualified, out of ${it.lookedAt} looked at " +
                    "(${it.metadataRead} read in full, ${archive.fetched} fetched from the Archive since start). Left out: " +
                    it.leftOut.entries.joinToString { (k, v) -> "$v for $k" }.ifEmpty { "none" },
            )
        }
    }

    /**
     * Lists the films [r] has found so far beside those listed already. A read that isn't over takes nothing away and
     * changes nothing listed: an upload it hasn't got to may be the one a film is streamed from.
     */
    private fun listFound(r: Reading<Candidate>) {
        val have = films.map { it.imdb }.toSet()
        val room = if (checked != null) Int.MAX_VALUE else config.maxTitles - films.size
        val grown = r.grown.toSet()
        val now = clock.instant()
        r.grown.clear()
        r.listedAt = now
        val new = best(r) { _, _, _ -> }.filterKeys { it in grown && it !in have }.entries.take(room.coerceAtLeast(0)).associate { it.toPair() }
        if (new.isEmpty()) return
        // A disk that's full now may not be at the end of the read, which says so if it is.
        runCatching {
            val (found, ids) = numbered(new, r, now)
            save((films + found).sortedBy { it.id }, ids, if (catchingUp) emptyList() else found.map { it.id }.sorted(), now)
            log.info("Listed ${found.size} films found so far, ${films.size} in all")
        }.onFailure { log.error("Couldn't save the films found so far", it) }
    }

    /** The best upload of each film in [r], unless its uploads disagree on how long the film is: then which is the film is a guess. */
    private fun best(r: Reading<Candidate>, leaveOut: (String, String, String) -> Unit): Map<String, Candidate> = buildMap {
        for ((imdb, candidates) in r.groups) {
            val shortest = candidates.minOf { it.lengthSeconds }
            val longest = candidates.maxOf { it.lengthSeconds }
            if (longest > shortest * LENGTHS_AGREE) {
                val lengths = candidates.joinToString { "${Rules.minutes(it.lengthSeconds)} min in ${it.identifier}" }
                candidates.forEach { leaveOut(it.identifier, "its uploads of $imdb disagree on the film's length ($lengths)", "uploads disagree on length") }
                continue
            }
            put(imdb, candidates.reduce { a, b ->
                if (Rules.better(a.identifier to a.file, b.identifier to b.file).first == a.identifier) a else b
            })
        }
    }

    /** [best] as films, each with its id, and the ids with those given now. */
    private fun numbered(best: Map<String, Candidate>, r: Reading<Candidate>, now: Instant): Pair<List<Film>, IdFile> {
        var ids = idFile
        val found = best.values.map { c ->
            val assigned = ids.titles[c.imdb] ?: Assigned(ids.next, now.wire()).also {
                check(ids.next < Int.MAX_VALUE) { "No title ids left" }
                ids = ids.copy(next = ids.next + 1, titles = ids.titles + (c.imdb to it), fromFirstStart = true)
            }
            // The best upload may not give a TMDB id another does; uploads that disagree on it are a guess, and none is passed on.
            film(assigned, c, r.groups.getValue(c.imdb).mapNotNull { it.tmdb }.distinct().singleOrNull())
        }
        return found to ids
    }

    /** Lists [listed], saved in an order a crash can't spoil: ids first, then the events for [changed], then the catalogue. */
    private fun save(listed: List<Film>, ids: IdFile, changed: List<Int>, now: Instant, listedNow: () -> Unit = {}) {
        val kept = if (readWhole) ids.copy(listed = listed.map { it.id }.toSet(), fromFirstStart = true) else ids
        if (kept != idFile) {
            data.write(IDS, json.encodeToString(kept))
            idFile = kept
        }
        // Couchdog reads the films again as soon as it hears of a change, so they're in place first.
        films = listed
        listedNow()
        if (changed.isNotEmpty()) onPlayableChanged(changed)
        data.write(CATALOGUE, json.encodeToString(Saved(now.wire(), listed, readWhole, catchingUp)))
        data.write(LEFT_OUT, json.encodeToString(leftOut.toMap()))
    }

    /** Whether an item qualifies: shareable by its own metadata, named in IMDb, with a full-length MP4 not marked gone. */
    private fun judge(item: ArchiveItem, usedDead: Set<String>, leaveOut: (String, String, String) -> Unit): Candidate? {
        val id = item.identifier
        checked?.film(id)?.let { return judgeChecked(item, it, usedDead, leaveOut) }
        val licence = item.metadata.string("licenseurl")
        if (!Rights.shareable(licence)) return null.also { leaveOut(id, Rights.whyNot(licence), "rights") }
        if (Rights.reserved(item.metadata)) return null.also { leaveOut(id, "its rights field says all rights are reserved", "rights") }
        val imdb = when (val i = Rules.imdb(item.metadata, config.imdbFromDescription)) {
            is Imdb.One -> i.id
            is Imdb.Several -> return null.also { leaveOut(id, "it names several IMDb ids (${i.ids.joinToString()})", "several IMDb ids") }
            Imdb.None -> {
                val links = Rules.imdbLinksInDescription(item.metadata)
                val hint = if (links.size == 1) " (its description links to ${links.first()}, not taken with IMDB_FROM_DESCRIPTION=false)" else ""
                return null.also { leaveOut(id, "no IMDb id$hint", if (links.size == 1) "no IMDb id (one in the description, not taken)" else "no IMDb id") }
            }
        }
        val runtime = Rules.seconds(item.metadata.string("runtime"))
        return when (val choice = Rules.chooseFile(item.files, runtime, config.minMinutes * 60.0) { "$id/${it.name}" in usedDead }) {
            is Rules.FileChoice.None -> null.also { leaveOut(id, choice.why, choice.kind) }
            is Rules.FileChoice.Chosen -> Candidate(id, item, choice.file, choice.lengthSeconds, imdb, licence!!)
        }
    }

    /**
     * Whether a checked item qualifies: its rights are the check's, not the uploader's; its film is the entry's, unless
     * the item names another; its file is the entry's when it names one (whatever its length), else chosen as usual.
     */
    private fun judgeChecked(item: ArchiveItem, entry: CheckedTitle, usedDead: Set<String>, leaveOut: (String, String, String) -> Unit): Candidate? {
        val id = item.identifier
        val imdb = entry.imdb!!
        when (val own = Rules.imdb(item.metadata, config.imdbFromDescription)) {
            is Imdb.One -> if (own.id != imdb) return null.also { leaveOut(id, "it names ${own.id}, and ${Checked.FILE} says it's $imdb", "ids disagree") }
            is Imdb.Several -> return null.also { leaveOut(id, "it names ${own.ids.joinToString()}, and ${Checked.FILE} says it's $imdb", "ids disagree") }
            Imdb.None -> Unit
        }
        val file = entry.file ?: return when (val choice = Rules.chooseFile(item.files, Rules.seconds(item.metadata.string("runtime")), config.minMinutes * 60.0) { "$id/${it.name}" in usedDead }) {
            is Rules.FileChoice.None -> null.also { leaveOut(id, choice.why, choice.kind) }
            is Rules.FileChoice.Chosen -> Candidate(id, item, choice.file, choice.lengthSeconds, imdb, entry.licence, entry)
        }
        val f = item.files.firstOrNull { it.name == file }
        val why = when {
            f == null -> "its checked file \"$file\" isn't among its files"
            "$id/$file" in usedDead -> "its checked file \"$file\" stopped answering"
            !Rules.isMp4(f) || !Rules.isH264(f) -> "its checked file \"$file\" isn't an H.264 MP4"
            f.lengthSeconds == null || f.lengthSeconds <= 0 -> "its checked file \"$file\" has no length"
            else -> return Candidate(id, item, f, f.lengthSeconds, imdb, entry.licence, entry)
        }
        return null.also { leaveOut(id, why, "checked file") }
    }

    private fun film(assigned: Assigned, c: Candidate, tmdb: String?): Film {
        // A checked film's words are the entry's alone, never the uploader's.
        val name = c.entry?.name ?: c.item.metadata.string("title") ?: c.identifier
        val year = if (c.entry != null) c.entry.year else Rules.year(c.item.metadata)
        return Film(
            id = assigned.id,
            imdb = c.imdb,
            tmdb = tmdb,
            identifier = c.identifier,
            file = c.file.name,
            name = name,
            year = year,
            overview = if (c.entry != null) c.entry.overview else Rules.overview(c.item.metadata.strings("description").joinToString(" ")),
            lengthMs = Rules.lengthMs(c.lengthSeconds),
            sizeBytes = c.file.size,
            version = Rules.version(c.file),
            licence = c.licence,
            credit = c.entry?.credit ?: Rules.credit(name, year, c.item.metadata, c.licence),
            addedAt = assigned.addedAt,
        )
    }

    companion object {
        /** Whether the films' ids are there, as a version wrote them that wrote an ids file only with the first title it listed. */
        internal fun idsFromBefore(data: DataDir): Boolean =
            data.read(IDS)?.let { text -> runCatching { !json.decodeFromString<IdFile>(text).fromFirstStart }.getOrDefault(false) } ?: false

        const val IDS = "ids.json"
        const val CATALOGUE = "catalogue.json"
        const val LEFT_OUT = "left-out.json"
        const val FAILING = "failing.json"
        /** Uploads of one film agree on its length when the longest is at most this much longer than the shortest. */
        const val LENGTHS_AGREE = 1.1
        /** A search that ran out early may drop at most this share of the films listed before. */
        const val MAX_DROPPED = 0.2
    }
}
