package app.couchdog.archive

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import app.couchdog.archive.update.SelfUpdate
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The connector: one source, `films`, giving streams of the Internet Archive's public-domain and Creative Commons
 * films (spec §6.7). It holds the catalogue, the pairings, and the jobs that read the one and deliver the other's events.
 */
class Connector(
    val config: Config,
    archiveHttp: HttpClient,
    /** A client for delivering events to a Couchdog, given the SHA-256 of its certificate when it's reached over HTTPS. */
    private val couchdogHttp: (String?) -> HttpClient,
    val clock: Clock = Clock.systemUTC(),
    random: SecureRandom = SecureRandom(),
    retry: Duration = Duration.ofSeconds(15),
    val data: DataDir = DataDir(config.dataDir),
    private val deliveryTick: Duration = Duration.ofSeconds(1),
    private val housekeepingTick: Duration = Duration.ofMinutes(1),
    archiveWait: (suspend (Duration) -> Unit)? = null,
    wikidataHttp: HttpClient = archiveHttp,
    wikidataWait: (suspend (Duration) -> Unit)? = null,
    /** Its own update (§9), which Couchdog reads and asks for at `/couchdog/v1/update`; null: it doesn't answer it (404). */
    val selfUpdate: SelfUpdate? = null,
    eventsHost: EventsHost = eventsHostFor(config),
) {
    private val log = LoggerFactory.getLogger("connector")

    /** Made once, when the connector first starts with this data folder, and kept for good (§2). */
    val instance: String = data.read(INSTANCE)?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString().also { data.write(INSTANCE, it) }

    /** Where the connector's own page is, for the log; set once it's serving. */
    @Volatile var address: String? = null

    private val playsAtOnce = if (config.hosted) Archive.HOSTED_PLAYS_AT_ONCE else Archive.PLAYS_AT_ONCE
    val archive = if (archiveWait == null) Archive(archiveHttp, data, config.archiveBase, config.userAgent, config.metadataMaxAge, clock, playsAtOnce = playsAtOnce)
        else Archive(archiveHttp, data, config.archiveBase, config.userAgent, config.metadataMaxAge, clock, archiveWait, playsAtOnce)
    val pairings = Pairings(
        data, clock, setOf(KEY, SHOWS), onNewCode = { code, until -> showCode(code, until) }, random = random, retry = retry,
        eventsHost = eventsHost, hosted = config.hosted,
    )
    /** The hand-checked list, read only under `CATALOGUE=checked`: then nothing else is listed. */
    val checked: Checked? = if (config.checkedOnly) Checked.load(data) else null
    /** What it says of its titles itself, with their pictures. */
    val described = Described.load(config.picturesBase)
    private val begun = Begun(data, clock)
    val catalogue = Catalogue(data, archive, config, clock, checked, described, pairings.listed(KEY), begun) { ids -> pairings.write(KEY, ids.map { PLAYABLE_CHANGED to it }) }
    val wikidata = if (wikidataWait == null) Wikidata(wikidataHttp, data, config.wikidataSparql, config.userAgent, clock)
        else Wikidata(wikidataHttp, data, config.wikidataSparql, config.userAgent, clock, wait = wikidataWait)
    val curated = Curated.load(data)
    val showCatalogue = ShowCatalogue(data, archive, wikidata, curated, config, clock, checked, described, pairings.listed(SHOWS), begun) { changes -> pairings.writePlayable(SHOWS, changes) }

    private fun showCode(code: String, until: java.time.Instant) {
        val time = DateTimeFormatter.ofPattern("HH:mm 'UTC'").withZone(ZoneOffset.UTC).format(until)
        log.info("Pairing code: $code (good until $time${address?.let { "; a fresh one at $it/" } ?: ""})")
    }

    fun handshake() = Handshake(
        protocol = listOf(1),
        revision = 11,
        instance = instance,
        name = NAME,
        // Its page is on the address Couchdog calls, so no port or tls (§5).
        // Hosted, it also gives a Couchdog that asks a code of its own (revision 8), so pairing takes one tap.
        pairing = PairingPage(page = "/", said = "Open $NAME's page and enter the code it shows.", onRequest = if (config.hosted) true else null),
        sources = listOf(
            SourceInfo(KEY, "movie", "Movies", "right_away", "stream", listOf("reads_ahead")),
            SourceInfo(SHOWS, "show", "Shows", "right_away", "stream", listOf("reads_ahead")),
        ),
        // Under the launcher, Couchdog decides when it updates; run from source, it only says where it stands.
        update = selfUpdate?.let { if (it.canUpdateItself) "updates_itself" else "reports" },
        events = if (config.hosted) "read" else null,
    )

    /** What went wrong in each background job's last run, by job, for health; gone once a run succeeds. Since when is in [begun]. */
    private val jobProblems = ConcurrentHashMap<String, String>()

    /**
     * Starts reading the catalogue (now and every [Config.refreshEvery]), delivering events, and housekeeping (pruning
     * events, showing a fresh code while unpaired). Each job has its own supervision: a failure in one is logged and
     * shown in health, and neither stops it nor the others.
     */
    fun start(scope: CoroutineScope): Job {
        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        val jobs = CoroutineScope(scope.coroutineContext + supervisor)
        // Hosted, each visitor gets their own code on the page, and Couchdog reads the events.
        if (!config.hosted) pairings.announce()
        // A read that failed where trying again soon may help is tried again with a growing wait (failedRead), not after a whole refresh.
        jobs.loop(READING_FILMS, config.refreshEvery, next = { nextRead(catalogue.state) }) { catalogue.read() }
        jobs.loop(READING_SHOWS, config.refreshEvery, next = { nextRead(showCatalogue.state) }) { showCatalogue.read() }
        if (!config.hosted) jobs.loop("delivering events", deliveryTick) { deliverDue() }
        jobs.loop("housekeeping", housekeepingTick, first = housekeepingTick) {
            pairings.prune()
            pairings.forgetUnused()
            pairings.saveIfDirty()
            begun.saveIfDirty()
            // While nothing is paired, a code that has expired is replaced, and the new one shown in the log.
            if (pairings.count == 0 && !config.hosted) pairings.currentCode()
        }
        return supervisor
    }

    /** How long until the read whose state is [state] runs again. */
    private fun nextRead(state: ReadState): Duration =
        if (state is ReadState.Failed) maxOf(Duration.ZERO, Duration.between(clock.instant(), state.retryAt)) else config.refreshEvery

    private fun CoroutineScope.loop(name: String, every: Duration, first: Duration = Duration.ZERO, next: () -> Duration = { every }, run: suspend () -> Unit) = launch {
        delay(first.toMillis())
        while (isActive) {
            try {
                run()
                jobProblems.remove(name)
                begun.over(name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.error("Failed $name", e)
                begun.since(name)
                jobProblems[name] = Words.jobFailed(name, next())
            }
            delay(next().toMillis())
        }
    }

    /** Sends each stream's due events to its Couchdog, at most 100 at a time, in order (§7). */
    suspend fun deliverDue() {
        for (due in pairings.due()) {
            val body = json.encodeToString(EventBatch(due.stream.id, due.events))
            val outcome = runCatching {
                val response = couchdogHttp(due.pairing.certificate).post("${due.pairing.couchdog}/couchdog/v1/sources/${due.stream.sourceId}/events") {
                    header(HttpHeaders.Authorization, "Bearer ${due.pairing.eventsToken}")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                val answer = runCatching { json.parseToJsonElement(response.bodyAsText()) as? JsonObject }.getOrNull()
                val taken = (answer?.get("taken") as? JsonPrimitive)?.longOrNull
                val error = (answer?.get("error") as? JsonPrimitive)?.contentOrNull
                when {
                    response.status.value == 200 && taken != null -> Delivered.Taken(taken)
                    error == "unknown_stream" -> Delivered.UnknownStream
                    else -> Delivered.Failed
                }
            }.getOrElse { Delivered.Failed }
            if (outcome == Delivered.UnknownStream) log.info("Couchdog no longer knows stream ${due.stream.id}: no more events on it")
            pairings.delivered(due, outcome)
        }
    }

    /** Hosted, the pairings with a play under way, and how many each wider network has: so none holds every household's. */
    private val playing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val playingFrom = ConcurrentHashMap<String, Int>()

    /**
     * [play] for [pairing], asked from [from]: hosted, refused `not_ready` while that pairing already has one under way,
     * or its wider network ([addressBucket]) has [Archive.PLAYS_PER_NETWORK].
     */
    private suspend fun oneAtATime(pairing: Pairing?, from: String?, play: suspend () -> Reply): Reply {
        if (!config.hosted || pairing == null) return play()
        val busy = Reply.error(503, "not_ready", "Another play is being found for this Couchdog", mapOf("Retry-After" to "1"))
        val network = addressBucket(from ?: "", wide = true)
        if (!playing.add(pairing.token)) return busy
        var counted = false
        try {
            if (playingFrom.merge(network, 1, Int::plus)!! > Archive.PLAYS_PER_NETWORK) return busy.also { playingFrom.computeIfPresent(network) { _, n -> (n - 1).takeIf { it > 0 } } }
            counted = true
            return play()
        } finally {
            if (counted) playingFrom.computeIfPresent(network) { _, n -> (n - 1).takeIf { it > 0 } }
            playing.remove(pairing.token)
        }
    }

    /** `GET titles/{id}/play` (§6.7): the file's download address, once a HEAD request finds it still answers. */
    suspend fun play(film: Film, pairing: Pairing? = null, from: String? = null): Reply = oneAtATime(pairing, from) { playFilm(film) }

    private suspend fun playFilm(film: Film): Reply {
        if (!catalogue.playable(film)) return Reply.error(404, "not_found", "${film.name} is no longer at the Internet Archive")
        val url = Rules.downloadUrl(config.archiveBase, film.identifier, film.file)
        return when (val r = archive.reachable(url)) {
            Reachable.Yes -> Reply.ok(
                Play(url = url, version = film.version, lengthMs = film.lengthMs, sizeBytes = film.sizeBytes, credit = film.credit, licence = film.licence),
            )
            Reachable.Gone -> {
                // Hosted, a play leaves nothing behind: no log, and no event telling every household it was asked for;
                // the next read finds the file gone.
                if (!config.hosted) {
                    log.info("${film.identifier}/${film.file} is gone: ${film.name} can't be played until the next read")
                    catalogue.markGone(film)
                }
                Reply.error(404, "not_found", "${film.name} is no longer at the Internet Archive")
            }
            is Reachable.NotAnswering -> Reply.error(
                503, "not_ready", "The Internet Archive isn't answering just now",
                r.retryAfter?.let { mapOf("Retry-After" to it) } ?: emptyMap(),
            )
        }
    }

    /** `GET episodes/{id}/play` (§6.7): the episode's file, as for a film. */
    suspend fun play(show: Show, e: ShowEpisode, pairing: Pairing? = null, from: String? = null): Reply = oneAtATime(pairing, from) { playEpisode(show, e) }

    private suspend fun playEpisode(show: Show, e: ShowEpisode): Reply {
        val label = "${show.name} S%02dE%02d".format(e.season, e.number)
        if (!showCatalogue.playable(e)) return Reply.error(404, "not_found", "$label is no longer at the Internet Archive")
        val url = Rules.downloadUrl(config.archiveBase, e.identifier, e.file)
        return when (val r = archive.reachable(url)) {
            Reachable.Yes -> Reply.ok(Play(url = url, version = e.version, lengthMs = e.lengthMs, sizeBytes = e.sizeBytes, credit = e.credit, licence = e.licence))
            Reachable.Gone -> {
                if (!config.hosted) {
                    log.info("${e.identifier}/${e.file} is gone: $label can't be played until the next read")
                    showCatalogue.markGone(show, e)
                }
                Reply.error(404, "not_found", "$label is no longer at the Internet Archive")
            }
            is Reachable.NotAnswering -> Reply.error(
                503, "not_ready", "The Internet Archive isn't answering just now",
                r.retryAfter?.let { mapOf("Retry-After" to it) } ?: emptyMap(),
            )
        }
    }

    /** `GET health` (§8) for [key]'s source in [pairing]. */
    fun health(pairing: Pairing, key: String = KEY): Health {
        // Each looked at once: a read may end meanwhile.
        val reads = listOf(
            SourceRead(KEY, catalogue.state, catalogue.progress, Catalogue.FAILS), SourceRead(SHOWS, showCatalogue.state, showCatalogue.progress, ShowCatalogue.FAILS),
        )
        val (_, state, progress) = reads.first { it.key == key }
        val readWhole = if (key == SHOWS) showCatalogue.readWhole else catalogue.readWhole
        val what = if (key == SHOWS) Words.SHOWS else Words.MOVIES
        val job = if (key == SHOWS) READING_SHOWS else READING_FILMS
        val other = if (key == SHOWS) READING_FILMS else READING_SHOWS
        val problems = buildList {
            if (state is ReadState.Failed) add(readProblem(reads))
            // A failed read is already said above; the other source's read is its own.
            jobProblems.filterKeys { it != other && (it != job || state !is ReadState.Failed) }.toSortedMap()
                .forEach { (name, it) -> add(problem(name.replace(' ', '-'), it, begun.began(name))) }
        }
        val said = problems.map { it.said }.distinct()
        // Never yet read to its end: it can't tell yet, and says how far it is, so it doesn't read as a fault; what it has
        // found so far is offered meanwhile. Once it has been, it's fine while it reads again.
        val first = state == ReadState.Never && !readWhole
        val words = when {
            said.isNotEmpty() -> "problems"
            first -> "cannot_tell"
            else -> "fine"
        }
        val doing = if (first) Words.finding(what, progress) else null
        val shown = said.ifEmpty { listOfNotNull(doing) }.ifEmpty { null }
        val got = if (key == SHOWS) showCatalogue.got else catalogue.got
        // How many there are is known once the search has answered.
        val reading = if (readWhole) null else got?.takeIf { it.first > 0 }?.let { (done, of) -> ReadingSoFar(done, of) } ?: ReadingSoFar(0)
        return Health(
            words, shown, problems.ifEmpty { null }, reading,
            pairings.reachesCouchdog(pairing, key), pairings.eventsSent(pairing, key),
        )
    }

    /**
     * Why the Archive couldn't be read: one problem, in the same words, when both the movies and the shows couldn't be.
     * Said by the one that's tried again first.
     */
    private fun readProblem(reads: List<SourceRead>): Problem {
        val failed = reads.filter { it.state is ReadState.Failed }
        val (first, running) = failed.map { it.state as ReadState.Failed to (it.progress != null) }.minBy { (it, running) -> if (running) Instant.MIN else it.retryAt }
        val said = "${first.why} ${Words.tryingAgain(Duration.between(clock.instant(), first.retryAt), running)}"
        return problem("reading-the-archive", said, failed.minOf { begun.began(it.fails) })
    }

    /** How [key]'s last read went, and how far one that's running has got, as health saw them; [fails] is its failure's name in [begun]. */
    private data class SourceRead(val key: String, val state: ReadState, val progress: Pair<Int, Int>?, val fails: String)

    /** All it can have wrong it tries again by itself; someone should look once that has gone on for [LOOK_AFTER]. */
    private fun problem(id: String, said: String, since: Instant) =
        Problem(id, said, retrying = true.takeIf { Duration.between(since, clock.instant()) < LOOK_AFTER })

    /** What its pairing page shows now: the code that's good now (a fresh one once it has expired), and how it's doing. */
    fun pageState(): PageState {
        val (code, until) = pairings.currentCode()
        return pageState(code, until)
    }

    /** The page with [code], good until [until]; hosted, the visitor's own, and nothing of anyone else's pairings. */
    fun pageState(code: String, until: java.time.Instant): PageState {
        val shows = showCatalogue.shows
        return PageState(
            code, until, if (config.hosted) null else pairings.count,
            movies = Finding(catalogue.films.size, catalogue.state, catalogue.readWhole, catalogue.progress),
            shows = Finding(shows.size, showCatalogue.state, showCatalogue.readWhole, showCatalogue.progress),
            episodes = shows.sumOf { it.episodes.size }, now = clock.instant(),
        )
    }

    companion object {
        const val NAME = "Internet Archive"
        const val KEY = "films"
        const val SHOWS = "shows"
        private const val READING_FILMS = "reading the catalogue"
        private const val READING_SHOWS = "reading the shows"
        const val PLAYABLE_CHANGED = "playable_changed"
        private const val INSTANCE = "instance"
        /** Shorter than this, the Internet Archive being away is nobody's to do anything about: what was found still plays. */
        val LOOK_AFTER: Duration = Duration.ofDays(1)
    }
}

/**
 * Where its pairings may send events, from its settings: [Config.couchdogAddresses], and with
 * [Config.behindForwarding] unset, a request from one of the container's default gateways (IPv4 or IPv6) taken as one that came through port
 * forwarding (in a container alone).
 */
fun eventsHostFor(config: Config, container: Boolean = inContainer(), gateways: () -> List<java.net.InetAddress> = { defaultGateways() }): EventsHost {
    val forwarded: (java.net.InetAddress) -> Boolean = when (config.behindForwarding) {
        true -> { _ -> true }
        false -> { _ -> false }
        null -> if (!container) { _ -> false } else gateways().let { g -> { a -> a in g } }
    }
    return EventsHost(config.couchdogAddresses, forwarded)
}
