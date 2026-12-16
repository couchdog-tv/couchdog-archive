// Pairing, events and idempotency follow the conformance kit's fake connector (FakeSource.kt in
// couchdog-tv/couchdog-source-protocol, MIT License, Copyright (c) 2026 Jacob Tabak).
package app.couchdog.archive

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** One source's event stream in a pairing (spec §7): its events, the last number written, and how far Couchdog took them. */
@Serializable
class StreamState(
    val id: String,
    val sourceId: String,
    val log: MutableList<Event> = mutableListOf(),
    var lastSeq: Long = 0,
    var taken: Long = 0,
    /** Couchdog answered `unknown_stream`: nothing more is sent on it. */
    var stopped: Boolean = false,
)

/** A pairing with one Couchdog (spec §5). */
@Serializable
class Pairing(
    val instance: String,
    val token: String,
    val eventsToken: String,
    val couchdog: String,
    val certificate: String? = null,
    val pairedAt: String,
    /** Couchdog's `SourceId` to the source's key. */
    val sources: Map<String, String>,
    /** The source's key to its stream. */
    val streams: Map<String, StreamState>,
)

@Serializable
private class PairingsFile(val pairings: List<Pairing> = emptyList())

/** A batch of events due to go to Couchdog. */
class Due(val pairing: Pairing, val stream: StreamState, val events: List<Event>)

/** How a delivery went. */
sealed interface Delivered {
    data class Taken(val taken: Long) : Delivered
    data object UnknownStream : Delivered
    data object Failed : Delivered
}

/**
 * The connector's pairings (spec §5), the event streams they hold (§7) and the idempotency keys of their actions
 * (§6.4). Pairings and their events are kept in `pairings.json`, readable by its owner alone where the OS allows.
 */
class Pairings(
    private val data: DataDir,
    private val clock: Clock,
    private val sourceKeys: Set<String>,
    /** Told each new code and until when it's good, for the log. */
    private val onNewCode: (String, Instant) -> Unit = { _, _ -> },
    private val random: SecureRandom = SecureRandom(),
    private val retry: Duration = Duration.ofSeconds(15),
    /** Where a pairing may send its events (§5, revision 5): back only to the Couchdog that paired. */
    private val eventsHost: EventsHost = EventsHost(),
) {
    private val lock = Any()
    private var pairings: MutableList<Pairing> = data.read(FILE)?.let { text ->
        runCatching { json.decodeFromString<PairingsFile>(text).pairings.toMutableList() }.getOrElse {
            // Its tokens can't be made again, so starting without them would leave every Couchdog paired with nothing.
            throw StateException(
                "$FILE in ${data.root} can't be read (${it.message}). Restore it from a backup, or remove it and pair each Couchdog again.", it,
            )
        }
    } ?: mutableListOf()

    // Pairing codes (§5).
    private var code = newCode()
    private var codeMadeAt = clock.instant()
    private var wrongCodes = 0
    private val wrongCodeTimes = ArrayDeque<Instant>()

    /** A used code's request and answer, so the same request again (an answer that was lost) gets it again. */
    private class Used(val code: String, val instance: String, val at: Instant, val request: JsonObject, val answer: String)
    private var used: Used? = null

    // Delivery's state, not kept: whether each stream's last delivery got through, and when one failed.
    private val reaches = mutableMapOf<String, Boolean>()
    private val failedAt = mutableMapOf<String, Instant>()

    init {
        if (data.read(FILE) != null) DataDir.ownerOnly(data.path(FILE))
    }

    val count: Int get() = synchronized(lock) { pairings.size }

    /** The code shown now, and until when; a new one once it has expired. */
    fun currentCode(): Pair<String, Instant> = synchronized(lock) {
        if (expired()) renewCode()
        code to codeMadeAt.plus(CODE_LIFE)
    }

    /** Shows a first code in the log. */
    fun announce() = synchronized(lock) {
        codesShown++
        onNewCode(code, codeMadeAt.plus(CODE_LIFE))
    }

    private fun expired() = !clock.instant().isBefore(codeMadeAt.plus(CODE_LIFE))

    /** How many codes it has shown, for the tests. */
    @Volatile var codesShown = 0
        private set

    private fun renewCode() {
        codesShown++
        code = newCode()
        codeMadeAt = clock.instant()
        wrongCodes = 0
        onNewCode(code, codeMadeAt.plus(CODE_LIFE))
    }

    private fun newCode() = random.nextInt(1_000_000).toString().padStart(6, '0')

    private fun newToken() = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private data class Request(
        val code: String,
        val instance: String,
        val address: String,
        val certificate: String?,
        val eventsToken: String,
        val sources: List<Asked>,
    )

    private class Asked(val key: String, val sourceId: String, val adopt: Boolean)

    /** `POST /couchdog/pair` (§5), a request that came [from] that address. */
    fun pair(text: String, from: String): Reply {
        val raw = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return Reply.error(400, "bad_request", "The body isn't a JSON object")
        val parsed = parse(raw).getOrElse { return Reply.error(400, "bad_request", it.message) }
        // Events go back only to the Couchdog that paired, checked before the code so a refusal neither uses it nor counts against it.
        val request = when (val checked = eventsHost.check(parsed.address, from)) {
            is EventsHost.Checked.Refused -> return Reply.error(400, "bad_request", checked.said)
            is EventsHost.Checked.To -> parsed.copy(address = checked.address)
        }
        val now = clock.instant()
        synchronized(lock) {
            used?.let { u ->
                if (u.code == request.code && u.instance == request.instance && now.isBefore(u.at.plus(CODE_LIFE)) && u.request == raw) {
                    return Reply(200, u.answer)
                }
            }
            while (wrongCodeTimes.isNotEmpty() && wrongCodeTimes.first().isBefore(now.minus(Duration.ofHours(1)))) wrongCodeTimes.removeFirst()
            if (wrongCodeTimes.size >= MAX_WRONG_AN_HOUR) {
                return Reply.error(429, "too_many", "Too many wrong codes: try again in an hour", mapOf("Retry-After" to "3600"))
            }
            if (request.code != code) {
                wrongCodeTimes.addLast(now)
                if (++wrongCodes >= WRONG_CODES) renewCode()
                return Reply.error(401, "wrong_code", "That isn't the code the connector shows")
            }
            if (expired()) {
                renewCode()
                return Reply.error(410, "code_expired", "That code has expired: use the new one the connector shows")
            }
            val unknown = request.sources.map { it.key }.filter { it !in sourceKeys }
            if (unknown.isNotEmpty()) return Reply.error(400, "unknown_source", "No source ${unknown.joinToString()} here")
            val old = pairings.firstOrNull { it.instance == request.instance }
            val cannot = request.sources.filter { it.adopt && old?.sources?.get(it.sourceId) != it.key }
            if (cannot.isNotEmpty()) {
                return Reply.error(409, "cannot_adopt", "This connector didn't keep ${cannot.joinToString { it.sourceId }} for this Couchdog, so it can't take it over")
            }
            // Pairing again from the same Couchdog replaces the old pairing: its tokens and streams end.
            pairings.removeAll { it.instance == request.instance }
            old?.streams?.values?.forEach { reaches -= it.id; failedAt -= it.id }
            val streams = request.sources.associate { it.key to StreamState(newStreamId(it.key), it.sourceId) }
            val pairing = Pairing(
                instance = request.instance,
                token = newToken(),
                eventsToken = request.eventsToken,
                couchdog = request.address.trimEnd('/'),
                certificate = request.certificate,
                pairedAt = now.wire(),
                sources = request.sources.associate { it.sourceId to it.key },
                streams = streams,
            )
            pairings += pairing
            save()
            // A stream source has no files, so no roots (§5).
            val answer = json.encodeToString(PairAnswer(pairing.token, streams.map { (key, s) -> PairedSource(key, s.id) }, pairing.pairedAt))
            used = Used(request.code, request.instance, now, raw, answer)
            renewCode()
            return Reply(200, answer)
        }
    }

    private fun newStreamId(key: String) = "$key-" + ByteArray(6).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private fun parse(o: JsonObject): Result<Request> = runCatching {
        fun s(e: JsonElement?) = (e as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val code = s(o["code"])?.takeIf { it.matches(Regex("[0-9]{6}")) } ?: fail("code must be 6 digits")
        val couchdog = o["couchdog"] as? JsonObject ?: fail("couchdog is missing")
        val instance = s(couchdog["instance"])?.takeIf { it.isNotEmpty() } ?: fail("couchdog.instance is missing")
        val address = s(couchdog["address"])?.takeIf { a ->
            (a.startsWith("http://") || a.startsWith("https://")) && runCatching { URI(a).host != null }.getOrDefault(false)
        } ?: fail("couchdog.address must be an http or https address")
        val certificate = s(couchdog["certificate"])
        if (certificate != null && !certificate.matches(Regex("[0-9a-f]{64}"))) fail("couchdog.certificate must be a SHA-256 in hex")
        if (address.startsWith("https://") && certificate == null) fail("couchdog.certificate is needed with an https address")
        val eventsToken = s(o["eventsToken"])?.takeIf { it.length >= 32 } ?: fail("eventsToken must be at least 32 characters")
        val sources = (o["sources"] as? JsonArray)?.map { e ->
            val a = e as? JsonObject ?: fail("each source must be an object")
            val key = s(a["key"])?.takeIf { it.matches(NAME) } ?: fail("a source's key is missing")
            val sourceId = s(a["sourceId"])?.takeIf { it.matches(NAME) } ?: fail("a source's sourceId is missing")
            Asked(key, sourceId, (a["adopt"] as? JsonPrimitive)?.booleanOrNull == true)
        }?.takeIf { it.isNotEmpty() } ?: fail("sources must name at least one source")
        if (sources.map { it.sourceId }.toSet().size != sources.size || sources.map { it.key }.toSet().size != sources.size) fail("a source is named twice")
        val space = o["space"] as? JsonObject ?: fail("space is missing")
        if (s(space["kind"]) !in setOf("library", "media_server")) fail("space.kind must be library or media_server")
        val roots = space["roots"] as? JsonArray
        if (roots == null || roots.isEmpty() || roots.any { s(it).isNullOrEmpty() }) fail("space.roots must list at least one folder")
        Request(code, instance, address, certificate, eventsToken, sources)
    }

    private fun fail(why: String): Nothing = throw IllegalArgumentException(why)

    /** `DELETE /couchdog/pair` (§5): forgets the pairing whose token it is. */
    fun unpair(token: String?): Boolean = synchronized(lock) {
        val p = byToken(token) ?: return false
        pairings.remove(p)
        p.streams.values.forEach { reaches -= it.id; failedAt -= it.id }
        keyed.keys.removeAll { k -> p.streams.values.any { k.startsWith("${it.id} ") } }
        save()
        true
    }

    fun byToken(token: String?): Pairing? {
        token ?: return null
        val asked = token.toByteArray()
        return synchronized(lock) { pairings.firstOrNull { MessageDigest.isEqual(it.token.toByteArray(), asked) } }
    }

    private fun save() = data.write(FILE, json.encodeToString(PairingsFile(pairings.toList())), private = true)

    // Events (§7).

    /** Writes an event to [key]'s stream in every pairing. */
    fun write(key: String, events: List<Pair<String, Int?>>): Unit = synchronized(lock) {
        if (events.isEmpty()) return
        val at = clock.instant().wire()
        pairings.mapNotNull { it.streams[key] }.forEach { s ->
            events.forEach { (type, title) -> s.lastSeq++; s.log += Event(s.lastSeq, at, type, title) }
        }
        prune()
        save()
    }

    /** Writes a `playable_changed` event to [key]'s stream in every pairing for each title, naming its episodes when given. */
    fun writePlayable(key: String, changes: List<Pair<Int, List<Int>?>>): Unit = synchronized(lock) {
        if (changes.isEmpty()) return
        val at = clock.instant().wire()
        pairings.mapNotNull { it.streams[key] }.forEach { s ->
            changes.forEach { (title, episodes) -> s.lastSeq++; s.log += Event(s.lastSeq, at, Connector.PLAYABLE_CHANGED, title, episodes) }
        }
        prune()
        save()
    }

    /** Writes one event to [stream] alone (a test event). */
    fun write(stream: StreamState, type: String) = synchronized(lock) {
        stream.lastSeq++
        stream.log += Event(stream.lastSeq, clock.instant().wire(), type)
        prune()
        save()
    }

    /** Forgets events older than 7 days (§7). */
    fun prune(): Unit = synchronized(lock) {
        val since = clock.instant().minus(KEEP_EVENTS)
        var pruned = false
        pairings.flatMap { it.streams.values }.forEach { s -> if (s.log.removeAll { Instant.parse(it.at).isBefore(since) }) pruned = true }
        if (pruned) save()
    }

    /** `GET events?stream=&after=` (§7). */
    fun events(pairing: Pairing, key: String, stream: String?, after: String?): Reply = synchronized(lock) {
        val s = pairing.streams.getValue(key)
        if (stream == null) return Reply.error(400, "bad_request", "stream is missing")
        if (stream != s.id) return Reply.error(409, "unknown_stream", "No stream $stream here")
        val from = if (after == null) 0 else after.toLongOrNull()?.takeIf { it >= 0 } ?: return Reply.error(400, "bad_request", "after isn't a number")
        val earliest = s.log.firstOrNull()?.seq ?: (s.lastSeq + 1)
        if (from + 1 < earliest) return Reply.error(410, "gone", "Events before $earliest are no longer kept")
        val rest = s.log.filter { it.seq > from }
        val page = rest.take(EVENTS_PAGE)
        Reply.ok(EventPage(page, if (rest.size > page.size) page.last().seq else null))
    }

    fun reachesCouchdog(pairing: Pairing, key: String): Boolean = synchronized(lock) { reaches[pairing.streams.getValue(key).id] ?: true }

    fun eventsSent(pairing: Pairing, key: String): Map<String, Long> = synchronized(lock) { pairing.streams.getValue(key).let { mapOf(it.id to it.lastSeq) } }

    /** The batches due now: each stream with events after what Couchdog took, unless its last try failed under [retry] ago. */
    fun due(): List<Due> = synchronized(lock) {
        val now = clock.instant()
        pairings.flatMap { p -> p.streams.values.map { p to it } }.filter { (_, s) ->
            !s.stopped && s.lastSeq > s.taken && failedAt[s.id]?.let { now.isAfter(it.plus(retry)) } != false
        }.mapNotNull { (p, s) ->
            // From the later of taken + 1 and the earliest event still kept (§7).
            val batch = s.log.filter { it.seq > s.taken }.take(EVENTS_PAGE)
            if (batch.isEmpty()) null else Due(p, s, batch)
        }
    }

    fun delivered(due: Due, outcome: Delivered): Unit = synchronized(lock) {
        val s = due.stream
        if (pairings.none { it.streams.values.any { it === s } }) return
        when (outcome) {
            is Delivered.Taken -> {
                // Taken can go back (Couchdog restored from a backup): it's sent again from there, or the earliest kept (§7).
                s.taken = outcome.taken.coerceIn(0, s.lastSeq)
                reaches[s.id] = true
                // Taken in part: what's left goes again within a minute, not at once.
                if (s.taken < due.events.last().seq) failedAt[s.id] = clock.instant() else failedAt -= s.id
            }
            Delivered.UnknownStream -> s.stopped = true
            Delivered.Failed -> {
                reaches[s.id] = false
                failedAt[s.id] = clock.instant()
            }
        }
        save()
    }

    // Idempotency keys (§6.4), kept 24 hours within a pairing, and test events at most 30 an hour.

    private class Keyed(val call: String, val body: JsonElement, val at: Instant, var answer: Reply?)
    private val keyed = mutableMapOf<String, Keyed>()
    private val testEvents = mutableMapOf<String, ArrayDeque<Instant>>()

    sealed interface Claim {
        data object Go : Claim
        class Answer(val reply: Reply) : Claim
    }

    /** Claims [key] for this call, or says how to answer: the first answer again, a conflict, or still running. */
    fun claim(stream: StreamState, key: String, call: String, body: JsonElement): Claim = synchronized(lock) {
        val now = clock.instant()
        keyed.values.removeAll { it.at.isBefore(now.minus(KEEP_KEYS)) }
        val id = "${stream.id} $key"
        val earlier = keyed[id] ?: run {
            keyed[id] = Keyed(call, body, now, null)
            return Claim.Go
        }
        when {
            earlier.call != call || earlier.body != body -> Claim.Answer(Reply.error(409, "idempotency_conflict", "That key was used for something else"))
            earlier.answer == null -> Claim.Answer(Reply.error(409, "in_progress", "Still at it"))
            else -> Claim.Answer(earlier.answer!!)
        }
    }

    fun answered(stream: StreamState, key: String, reply: Reply) = synchronized(lock) {
        keyed["${stream.id} $key"]?.answer = reply
    }

    /** Whether another test event may be written on [stream] this hour. */
    fun mayTest(stream: StreamState): Boolean = synchronized(lock) {
        val now = clock.instant()
        val times = testEvents.getOrPut(stream.id) { ArrayDeque() }
        while (times.isNotEmpty() && times.first().isBefore(now.minus(Duration.ofHours(1)))) times.removeFirst()
        if (times.size >= MAX_TESTS_AN_HOUR) return false
        times.addLast(now)
        true
    }

    companion object {
        const val FILE = "pairings.json"
        val CODE_LIFE: Duration = Duration.ofMinutes(10)
        const val WRONG_CODES = 5
        const val MAX_WRONG_AN_HOUR = 20
        const val EVENTS_PAGE = 100
        const val MAX_TESTS_AN_HOUR = 30
        val KEEP_EVENTS: Duration = Duration.ofDays(7)
        val KEEP_KEYS: Duration = Duration.ofHours(24)
        private val NAME = Regex("^[a-z0-9-]+$")
    }
}

/** A JSON body as a value, for comparing two of them whatever their fields' order and spacing (§6.4). */
fun bodyValue(text: String): JsonElement? = if (text.isBlank()) JsonObject(emptyMap()) else runCatching { json.parseToJsonElement(text) }.getOrNull()
