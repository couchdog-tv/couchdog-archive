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
) {
    private val log = LoggerFactory.getLogger("connector")

    /** Made once, when the connector first starts with this data folder, and kept for good (§2). */
    val instance: String = data.read(INSTANCE)?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString().also { data.write(INSTANCE, it) }

    /** Where the connector's own page is, for the log; set once it's serving. */
    @Volatile var address: String? = null

    val archive = if (archiveWait == null) Archive(archiveHttp, data, config.archiveBase, config.userAgent, config.metadataMaxAge, clock)
        else Archive(archiveHttp, data, config.archiveBase, config.userAgent, config.metadataMaxAge, clock, archiveWait)
    val pairings = Pairings(data, clock, setOf(KEY, SHOWS), onNewCode = { code, until -> showCode(code, until) }, random = random, retry = retry)
    val catalogue = Catalogue(data, archive, config, clock) { ids -> pairings.write(KEY, ids.map { PLAYABLE_CHANGED to it }) }
    val wikidata = if (wikidataWait == null) Wikidata(wikidataHttp, data, config.wikidataSparql, config.userAgent, clock)
        else Wikidata(wikidataHttp, data, config.wikidataSparql, config.userAgent, clock, wait = wikidataWait)
    val curated = Curated.load(data)
    val showCatalogue = ShowCatalogue(data, archive, wikidata, curated, config, clock) { changes -> pairings.writePlayable(SHOWS, changes) }

    private fun showCode(code: String, until: java.time.Instant) {
        val time = DateTimeFormatter.ofPattern("HH:mm 'UTC'").withZone(ZoneOffset.UTC).format(until)
        log.info("Pairing code: $code (good until $time${address?.let { "; a fresh one at $it/" } ?: ""})")
    }

    fun handshake() = Handshake(
        protocol = listOf(1),
        revision = 4,
        instance = instance,
        name = NAME,
        sources = listOf(
            SourceInfo(KEY, "movie", "Films", "right_away", "stream", listOf("reads_ahead")),
            SourceInfo(SHOWS, "show", "Shows", "right_away", "stream", listOf("reads_ahead")),
        ),
        // Under the launcher, Couchdog decides when it updates; run from source, it only says where it stands.
        update = selfUpdate?.let { if (it.canUpdateItself) "updates_itself" else "reports" },
    )

    /** What went wrong in each background job's last run, by job, for health; gone once a run succeeds. */
    private val jobProblems = ConcurrentHashMap<String, String>()

    /**
     * Starts reading the catalogue (now and every [Config.refreshEvery]), delivering events, and housekeeping (pruning
     * events, showing a fresh code while unpaired). Each job has its own supervision: a failure in one is logged and
     * shown in health, and neither stops it nor the others.
     */
    fun start(scope: CoroutineScope): Job {
        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        val jobs = CoroutineScope(scope.coroutineContext + supervisor)
        pairings.announce()
        jobs.loop(READING_FILMS, config.refreshEvery) { catalogue.read() }
        jobs.loop(READING_SHOWS, config.refreshEvery) { showCatalogue.read() }
        jobs.loop("delivering events", deliveryTick) { deliverDue() }
        jobs.loop("housekeeping", housekeepingTick, first = housekeepingTick) {
            pairings.prune()
            // While nothing is paired, a code that has expired is replaced, and the new one shown in the log.
            if (pairings.count == 0) pairings.currentCode()
        }
        return supervisor
    }

    private fun CoroutineScope.loop(name: String, every: Duration, first: Duration = Duration.ZERO, run: suspend () -> Unit) = launch {
        delay(first.toMillis())
        while (isActive) {
            try {
                run()
                jobProblems.remove(name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.error("Failed $name", e)
                jobProblems[name] = "Failed $name: ${e.message ?: e::class.simpleName}"
            }
            delay(every.toMillis())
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

    /** `GET titles/{id}/play` (§6.7): the file's download address, once a HEAD request finds it still answers. */
    suspend fun play(film: Film): Reply {
        if (!catalogue.playable(film)) return Reply.error(404, "not_found", "${film.name} is no longer at the Internet Archive")
        val url = Rules.downloadUrl(config.archiveBase, film.identifier, film.file)
        return when (val r = archive.reachable(url)) {
            Reachable.Yes -> Reply.ok(
                Play(url = url, version = film.version, lengthMs = film.lengthMs, sizeBytes = film.sizeBytes, credit = film.credit, licence = film.licence),
            )
            Reachable.Gone -> {
                log.info("${film.identifier}/${film.file} is gone: ${film.name} can't be played until the next read")
                catalogue.markGone(film)
                Reply.error(404, "not_found", "${film.name} is no longer at the Internet Archive")
            }
            is Reachable.NotAnswering -> Reply.error(
                503, "not_ready", "The Internet Archive isn't answering just now",
                r.retryAfter?.let { mapOf("Retry-After" to it) } ?: emptyMap(),
            )
        }
    }

    /** `GET episodes/{id}/play` (§6.7): the episode's file, as for a film. */
    suspend fun play(show: Show, e: ShowEpisode): Reply {
        val label = "${show.name} S%02dE%02d".format(e.season, e.number)
        if (!showCatalogue.playable(e)) return Reply.error(404, "not_found", "$label is no longer at the Internet Archive")
        val url = Rules.downloadUrl(config.archiveBase, e.identifier, e.file)
        return when (val r = archive.reachable(url)) {
            Reachable.Yes -> Reply.ok(Play(url = url, version = e.version, lengthMs = e.lengthMs, sizeBytes = e.sizeBytes, credit = e.credit, licence = e.licence))
            Reachable.Gone -> {
                log.info("${e.identifier}/${e.file} is gone: $label can't be played until the next read")
                showCatalogue.markGone(show, e)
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
        val state = if (key == SHOWS) showCatalogue.state else catalogue.state
        val held = if (key == SHOWS) showCatalogue.shows.isNotEmpty() else catalogue.films.isNotEmpty()
        val progress = if (key == SHOWS) showCatalogue.progress else catalogue.progress
        val what = if (key == SHOWS) "shows" else "films"
        val job = if (key == SHOWS) READING_SHOWS else READING_FILMS
        val other = if (key == SHOWS) READING_FILMS else READING_SHOWS
        val said = buildList {
            (state as? ReadState.Failed)?.let { s ->
                add("Can't read the Internet Archive: ${s.why}" + (s.lastRead?.let { "; still offering what was read at ${it.wire()}" } ?: ""))
            }
            // A failed read is already said above; the other source's read is its own.
            jobProblems.filterKeys { it != other && (it != job || state !is ReadState.Failed) }.values.sorted().forEach(::add)
        }
        // Not yet read, with nothing to offer: it can't tell yet, and says what it's doing, so it doesn't read as a fault.
        // With a catalogue already there (a restart, a later read), it's fine while it reads again.
        val first = state == ReadState.Never && !held
        val words = when {
            said.isNotEmpty() -> "problems"
            first -> "cannot_tell"
            else -> "fine"
        }
        val doing = if (first) {
            progress?.let { (done, of) -> "Reading the Archive's $what for the first time: ${count(done)} of ${count(of)} looked at." }
                ?: "Starting to read the Archive's $what for the first time."
        } else null
        val shown = said.ifEmpty { listOfNotNull(doing) }.ifEmpty { null }
        return Health(words, shown, pairings.reachesCouchdog(pairing, key), pairings.eventsSent(pairing, key))
    }

    /**
     * The connector's own page: how it's doing, and its pairing code when [showCode] (asked from this machine or a
     * private network; the code is always in the log). Plain text.
     */
    fun page(showCode: Boolean): String {
        val codeLines = if (showCode) {
            val (code, until) = pairings.currentCode()
            val time = DateTimeFormatter.ofPattern("HH:mm 'UTC'").withZone(ZoneOffset.UTC).format(until)
            "Pairing code: $code (good until $time)\nEnter it in Couchdog with this connector's address to pair."
        } else {
            "The pairing code is shown here only from this machine or a private network, and always in the connector's log."
        }
        val read = when (val s = catalogue.state) {
            ReadState.Never -> "being read for the first time"
            is ReadState.Read -> "read at ${s.at.wire()}"
            is ReadState.Failed -> "couldn't be read at ${s.at.wire()}: ${s.why}"
        }
        return """
            |$NAME: a Couchdog connector
            |
            |$codeLines
            |
            |Paired with: ${pairings.count} Couchdog${if (pairings.count == 1) "" else "s"}
            |Films: ${catalogue.films.size}, $read
            |Shows: ${showCatalogue.shows.size} (${showCatalogue.shows.sumOf { it.episodes.size }} episodes), ${describe(showCatalogue.state)}
            |
            |Only films whose rights metadata names a Creative Commons licence or public domain, and that name their film
            |in IMDb, are offered.
            |""".trimMargin()
    }

    private fun count(n: Int) = String.format(java.util.Locale.US, "%,d", n)

    private fun describe(s: ReadState) = when (s) {
        ReadState.Never -> "being read for the first time"
        is ReadState.Read -> "read at ${s.at.wire()}"
        is ReadState.Failed -> "couldn't be read at ${s.at.wire()}: ${s.why}"
    }

    companion object {
        const val NAME = "Internet Archive"
        const val KEY = "films"
        const val SHOWS = "shows"
        private const val READING_FILMS = "reading the catalogue"
        private const val READING_SHOWS = "reading the shows"
        const val PLAYABLE_CHANGED = "playable_changed"
        private const val INSTANCE = "instance"
    }
}

/**
 * Whether the page shows the pairing code to [address]: only to this machine (the code is always in the log). Anyone
 * else who could read it while it's good could pair.
 */
fun codeVisibleTo(address: String): Boolean =
    runCatching { java.net.InetAddress.getByName(address.trim().removePrefix("[").removeSuffix("]")).isLoopbackAddress }.getOrDefault(false)

/** Whether [address] is this machine or a private network (RFC 1918, link-local, IPv6 unique local, or a tailnet's 100.64.0.0/10). */
fun isPrivateAddress(address: String): Boolean {
    val ip = runCatching { java.net.InetAddress.getByName(address.trim().removePrefix("[").removeSuffix("]")) }.getOrNull() ?: return false
    if (ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isLinkLocalAddress) return true
    val b = ip.address
    return when (b.size) {
        4 -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
        16 -> (b[0].toInt() and 0xFE) == 0xFC
        else -> false
    }
}
