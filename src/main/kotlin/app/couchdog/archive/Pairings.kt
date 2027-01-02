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
import org.slf4j.LoggerFactory
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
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
    /** Hosted, the day it was last called with its token, so one left unused is forgotten (`null`: since [pairedAt]). */
    var lastUsed: String? = null,
    /** Made for Couchdog to read its events (§7, revision 6): nothing is ever sent on it, as its address wasn't checked. */
    val read: Boolean = false,
    /** Hosted, a salted hash of the network it was paired from ([addressBucket]), so one network holds only so many. */
    val bucket: String? = null,
    /** Hosted, the same for the wider network it was paired from (`addressBucket(wide = true)`). */
    val wideBucket: String? = null,
)

@Serializable
internal class PairingsFile(
    val pairings: List<Pairing> = emptyList(),
    /** The ids each source last listed, by its key ([Listed]). */
    val listed: Map<String, Set<Int>> = emptyMap(),
)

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
    /**
     * Run for anyone on the internet (README, "Hosted"): Couchdog reads its events, so a pairing's address isn't
     * checked; each visitor of the page gets a code of their own; a pairing never replaces another, and one left unused
     * for [UNUSED_FOR] is forgotten.
     */
    private val hosted: Boolean = false,
) {
    private val log = LoggerFactory.getLogger("pairings")
    private val lock = Any()
    private val kept: PairingsFile = data.read(FILE)?.let { text ->
        runCatching { json.decodeFromString<PairingsFile>(text) }.getOrElse {
            // Its tokens can't be made again, so starting without them would leave every Couchdog paired with nothing.
            throw StateException(
                "$FILE in ${data.root} can't be read (${it.message}). Restore it from a backup, or remove it and pair each Couchdog again.", it,
            )
        }
    } ?: PairingsFile()
    private var pairings: MutableList<Pairing> = kept.pairings.toMutableList()
    private val listed: MutableMap<String, Set<Int>> = kept.listed.toMutableMap()

    /** What [key]'s source has listed, kept with the Couchdogs that have it. */
    fun listed(key: String): Listed = object : Listed {
        override fun read() = synchronized(lock) { if (pairings.isEmpty()) emptySet() else listed[key].orEmpty() }

        override fun write(ids: Set<Int>): Unit = synchronized(lock) {
            if (ids == listed[key].orEmpty()) return
            listed[key] = ids
            // A full disk stops nothing here, least of all the connector starting: it's saved with the next save, or within a minute.
            dirty = true
            runCatching { save() }.onFailure { log.warn("Couldn't save what's listed: ${it.message}") }
        }
    }

    // Pairing codes (§5).
    private var code = newCode()
    private var codeMadeAt = clock.instant()
    private var wrongCodes = 0
    private val wrongCodeTimes = ArrayDeque<Instant>()

    /** A used code's request and answer, so the same request again (an answer that was lost) gets it again. */
    private class Used(val instance: String, val at: Instant, val request: JsonObject, val answer: String)
    private val used = mutableMapOf<String, Used>()

    // Hosted: each visitor's own code, by the visit it was made for, and the codes made and wrong codes by network
    // and by wider network ([addressBucket]), each holding the MAX_NETWORKS last seen.
    private class VisitorCode(val code: String, val madeAt: Instant)
    private val visitorCodes = mutableMapOf<String, VisitorCode>()
    private val codesMade = LinkedHashMap<String, ArrayDeque<Instant>>()
    private val wideCodesMade = LinkedHashMap<String, ArrayDeque<Instant>>()
    private val wrongFrom = LinkedHashMap<String, ArrayDeque<Instant>>()
    private val wideWrongFrom = LinkedHashMap<String, ArrayDeque<Instant>>()
    private var forgotAt: Instant = Instant.MIN
    /** Written to `pairings.json` by the next save, at most a minute on ([saveIfDirty]). */
    private var dirty = false

    /** The salt [Pairing.bucket]'s hash is made with, kept with the pairings. */
    private val salt: String by lazy {
        data.read(SALT)?.trim()?.takeIf { it.isNotEmpty() } ?: newToken().also { data.write(SALT, it, private = true) }
    }

    private fun bucketHash(from: String, wide: Boolean = false): String =
        MessageDigest.getInstance("SHA-256").digest("$salt ${addressBucket(from, wide)}".toByteArray()).joinToString("") { "%02x".format(it) }.take(32)

    /** [times] for [from]'s network (or wider network): the oldest network seen is let go to hold a new one past MAX_NETWORKS. */
    private fun timesFor(times: LinkedHashMap<String, ArrayDeque<Instant>>, from: String, wide: Boolean = false): ArrayDeque<Instant> {
        val key = addressBucket(from, wide)
        times[key]?.let { return it }
        if (times.size >= MAX_NETWORKS) times.remove(times.keys.first())
        return ArrayDeque<Instant>().also { times[key] = it }
    }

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

    /** What a visit to the hosted page gets. */
    sealed interface Visit {
        /** Its own [code], good until [until], kept for the visit [id] (the page's cookie). */
        data class Code(val id: String, val code: String, val until: Instant) : Visit

        /** Its address has had [CODES_AN_HOUR] codes this hour. */
        data object TooMany : Visit

        /** It holds as many codes, or pairings, as it takes just now. */
        data object Full : Visit
    }

    /** Hosted: the code the visit [id] has, while it's good: never a new one, and nothing counted. */
    fun codeOf(id: String): Visit.Code? = synchronized(lock) {
        visitorCodes[id]?.let { Visit.Code(id, it.code, it.madeAt.plus(CODE_LIFE)) }?.takeIf { clock.instant().isBefore(it.until) }
    }

    /** Hosted: the code for the visit [id] (none, or one that has expired: a new one), for a visitor at [from]. */
    fun visitorCode(id: String?, from: String): Visit = synchronized(lock) {
        val now = clock.instant()
        forgetExpired(now)
        id?.let { visitorCodes[it] }?.takeIf { now.isBefore(it.madeAt.plus(CODE_LIFE)) }?.let { return Visit.Code(id, it.code, it.madeAt.plus(CODE_LIFE)) }
        if (visitorCodes.size >= MAX_CODES) forgetExpired(now, always = true)
        if (visitorCodes.size >= MAX_CODES || pairings.size >= MAX_PAIRINGS) return Visit.Full
        val made = timesFor(codesMade, from)
        val wideMade = timesFor(wideCodesMade, from, wide = true)
        if (made.size >= CODES_AN_HOUR || wideMade.size >= CODES_AN_HOUR * WIDER) return Visit.TooMany
        var code: String
        do code = newCode() while (visitorCodes.values.any { it.code == code } || code in used)
        val visit = newToken()
        visitorCodes[visit] = VisitorCode(code, now)
        made.addLast(now)
        wideMade.addLast(now)
        Visit.Code(visit, code, now.plus(CODE_LIFE))
    }

    /**
     * Hosted, a code asked for by a Couchdog at [from] (§5, revision 8), as a visit to the page gets one, with the same
     * limits. Only a request of JSON ([contentType]), which no page on another site can send without the browser asking
     * first, and nothing here answers that: so no web page takes a visitor's codes, or counts them against their address.
     */
    fun codeOnRequest(contentType: String?, body: String, from: String): Reply {
        if (contentType?.substringBefore(';')?.trim()?.equals("application/json", ignoreCase = true) != true) {
            return Reply.error(400, "bad_request", "Ask for a code with a body of JSON")
        }
        val revision = runCatching { (json.parseToJsonElement(body) as? JsonObject)?.get("revision") as? JsonPrimitive }.getOrNull()?.contentOrNull?.toIntOrNull()
            ?: return Reply.error(400, "bad_request", "Ask for a code with Couchdog's revision")
        if (revision < 8) return Reply.error(400, "bad_request", "Asking for a code comes in revision 8 of the source protocol")
        return when (val v = visitorCode(null, from)) {
            is Visit.Code -> Reply.ok(CodeAnswer(v.code, v.until.wire()))
            Visit.TooMany -> Reply.error(429, "too_many", "This address has been given as many codes as it can have this hour: try again in an hour", mapOf("Retry-After" to "3600"))
            Visit.Full -> Reply.error(503, "not_ready", "This connector is giving out as many codes as it can just now: try again in a few minutes", mapOf("Retry-After" to "300"))
        }
    }

    /** Forgets codes past their life, used codes' answers past it, and what each network did over an hour ago: once a minute. */
    private fun forgetExpired(now: Instant, always: Boolean = false) {
        if (!always && now.isBefore(forgotAt.plusSeconds(60))) return
        forgotAt = now
        visitorCodes.values.removeAll { !now.isBefore(it.madeAt.plus(CODE_LIFE)) }
        used.values.removeAll { !now.isBefore(it.at.plus(CODE_LIFE)) }
        for (times in listOf(codesMade, wideCodesMade, wrongFrom, wideWrongFrom)) {
            times.values.forEach { t -> while (t.isNotEmpty() && t.first().isBefore(now.minus(Duration.ofHours(1)))) t.removeFirst() }
            times.values.removeAll { it.isEmpty() }
        }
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
        // Hosted, Couchdog reads them (§7, revision 6), so there's nothing to check; but only a Couchdog that knows it
        // does (§5, an open connector).
        if (hosted && ((raw["revision"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0) < 6) {
            return Reply.error(400, "bad_request", "This connector needs a Couchdog that speaks revision 6 of the source protocol")
        }
        val request = if (hosted) parsed else when (val checked = eventsHost.check(parsed.address, from)) {
            is EventsHost.Checked.Refused -> return Reply.error(400, "bad_request", checked.said)
            is EventsHost.Checked.To -> parsed.copy(address = checked.address)
        }
        val now = clock.instant()
        synchronized(lock) {
            used[request.code]?.let { u ->
                if (u.instance == request.instance && now.isBefore(u.at.plus(CODE_LIFE)) && u.request == raw) return Reply(200, u.answer)
            }
            if (hosted) forgetExpired(now)
            else while (wrongCodeTimes.isNotEmpty() && wrongCodeTimes.first().isBefore(now.minus(Duration.ofHours(1)))) wrongCodeTimes.removeFirst()
            val wrong = if (hosted) timesFor(wrongFrom, from) else wrongCodeTimes
            val wideWrong = if (hosted) timesFor(wideWrongFrom, from, wide = true) else null
            if (wrong.size >= MAX_WRONG_AN_HOUR || (wideWrong != null && wideWrong.size >= MAX_WRONG_AN_HOUR * WIDER)) {
                return Reply.error(429, "too_many", "Too many wrong codes: try again in an hour", mapOf("Retry-After" to "3600"))
            }
            val visit = if (hosted) {
                visitorCodes.entries.firstOrNull { it.value.code == request.code && now.isBefore(it.value.madeAt.plus(CODE_LIFE)) }
            } else null
            if (if (hosted) visit == null else request.code != code) {
                wrong.addLast(now)
                wideWrong?.addLast(now)
                if (!hosted && ++wrongCodes >= WRONG_CODES) renewCode()
                return Reply.error(401, "wrong_code", "That isn't the code the connector shows")
            }
            if (!hosted && expired()) {
                renewCode()
                return Reply.error(410, "code_expired", "That code has expired: use the new one the connector shows")
            }
            val unknown = request.sources.map { it.key }.filter { it !in sourceKeys }
            if (unknown.isNotEmpty()) return Reply.error(400, "unknown_source", "No source ${unknown.joinToString()} here")
            if (hosted && pairings.size >= MAX_PAIRINGS) return Reply.error(503, "not_ready", "This connector has as many Couchdogs as it takes just now: try again later")
            val bucket = if (hosted) bucketHash(from) else null
            val wideBucket = if (hosted) bucketHash(from, wide = true) else null
            if (bucket != null && (pairings.count { it.bucket == bucket } >= MAX_PAIRINGS_PER_NETWORK ||
                    pairings.count { it.wideBucket == wideBucket } >= MAX_PAIRINGS_PER_NETWORK * WIDER)
            ) {
                return Reply.error(429, "too_many", "This network has as many pairings as it may have: unpair one, or wait for an unused one to go", mapOf("Retry-After" to "86400"))
            }
            // Hosted, pairing again never ends another pairing, which would let anyone who knows a Couchdog's instance
            // end that household's; a pairing it already has may still be adopted from.
            val earlier = pairings.filter { it.instance == request.instance }
            val cannot = request.sources.filter { s -> s.adopt && earlier.none { it.sources[s.sourceId] == s.key } }
            if (cannot.isNotEmpty()) {
                return Reply.error(409, "cannot_adopt", "This connector didn't keep ${cannot.joinToString { it.sourceId }} for this Couchdog, so it can't take it over")
            }
            // At home, pairing again from the same Couchdog replaces the old pairing: its tokens and streams end.
            if (!hosted) {
                pairings.removeAll { it.instance == request.instance }
                earlier.flatMap { it.streams.values }.forEach { reaches -= it.id; failedAt -= it.id }
            }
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
                read = hosted,
                bucket = bucket,
                wideBucket = wideBucket,
            )
            pairings += pairing
            save()
            // A stream source has no files, so no roots (§5).
            val answer = json.encodeToString(PairAnswer(pairing.token, streams.map { (key, s) -> PairedSource(key, s.id) }, pairing.pairedAt))
            used[request.code] = Used(request.instance, now, raw, answer)
            if (visit != null) visitorCodes.remove(visit.key) else renewCode()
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
        return synchronized(lock) {
            pairings.firstOrNull { MessageDigest.isEqual(it.token.toByteArray(), asked) }?.also { p ->
                // Kept by the day, so a Couchdog reading every minute writes the file once a day.
                val today = clock.instant().truncatedTo(ChronoUnit.DAYS).wire()
                if (hosted && p.lastUsed != today) {
                    p.lastUsed = today
                    dirty = true
                }
            }
        }
    }

    /** Hosted: forgets each pairing no call has used for [UNUSED_FOR], as a Couchdog gone without unpairing leaves it. */
    fun forgetUnused(): Unit = synchronized(lock) {
        if (!hosted) return
        val since = clock.instant().minus(UNUSED_FOR)
        val gone = pairings.filter { Instant.parse(it.lastUsed ?: it.pairedAt).isBefore(since) }
        if (gone.isEmpty()) return
        gone.forEach { p ->
            pairings.remove(p)
            keyed.keys.removeAll { k -> p.streams.values.any { k.startsWith("${it.id} ") } }
            p.streams.values.forEach { testEvents -= it.id }
        }
        save()
    }

    private fun save() {
        data.write(FILE, json.encodeToString(PairingsFile(pairings.toList(), listed.toMap())), private = true)
        dirty = false
    }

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

    /** Writes one event to [stream] alone (a test event); hosted, saved with the next write, or within a minute. */
    fun write(stream: StreamState, type: String) = synchronized(lock) {
        stream.lastSeq++
        stream.log += Event(stream.lastSeq, clock.instant().wire(), type)
        prune()
        if (hosted) dirty = true else save()
    }

    /** Saves what [write] left unsaved. */
    fun saveIfDirty(): Unit = synchronized(lock) { if (dirty) save() }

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
        // Revision 6: `from`, the earliest kept, so Couchdog reads on from there.
        if (from + 1 < earliest) return Reply.gone(earliest, "Events before $earliest are no longer kept")
        val rest = s.log.filter { it.seq > from }
        val page = rest.take(EVENTS_PAGE)
        Reply.ok(EventPage(page, if (rest.size > page.size) page.last().seq else null))
    }

    /** Whether its events reach Couchdog: always, hosted, where Couchdog reads them (§8, revision 6). */
    fun reachesCouchdog(pairing: Pairing, key: String): Boolean = hosted || synchronized(lock) { reaches[pairing.streams.getValue(key).id] ?: true }

    fun eventsSent(pairing: Pairing, key: String): Map<String, Long> = synchronized(lock) { pairing.streams.getValue(key).let { mapOf(it.id to it.lastSeq) } }

    /** The batches due now: each stream with events after what Couchdog took, unless its last try failed under [retry] ago. */
    fun due(): List<Due> = synchronized(lock) {
        val now = clock.instant()
        pairings.filter { !it.read }.flatMap { p -> p.streams.values.map { p to it } }.filter { (_, s) ->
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
        if (times.size >= (if (hosted) HOSTED_TESTS_AN_HOUR else MAX_TESTS_AN_HOUR)) return false
        times.addLast(now)
        true
    }

    companion object {
        const val FILE = "pairings.json"
        val CODE_LIFE: Duration = Duration.ofMinutes(10)
        const val WRONG_CODES = 5
        const val MAX_WRONG_AN_HOUR = 20
        /** Hosted: codes one address may be given in an hour (a visit keeps its code while it's good). */
        const val CODES_AN_HOUR = 10
        /** Hosted: codes waiting to be used at once, so a guess finds one at most once in 1,000. */
        const val MAX_CODES = 1000
        /** Hosted: pairings it holds, each kept in `pairings.json` with its events, written whole. */
        const val MAX_PAIRINGS = 2000
        /** Hosted: pairings one network ([addressBucket]) may hold, so a few can't fill [MAX_PAIRINGS]. */
        const val MAX_PAIRINGS_PER_NETWORK = 20
        /** Hosted: networks whose codes and wrong codes it counts at once, the oldest let go past it. */
        const val MAX_NETWORKS = 10_000
        /** Hosted: a wider network (an IPv6 /48, an IPv4 /24) may have this many times a network's codes, wrong codes and pairings. */
        const val WIDER = 5
        /** Hosted: test events a stream may have an hour (Couchdog asks for one as it pairs), as each stays 7 days. */
        const val HOSTED_TESTS_AN_HOUR = 4
        const val SALT = "pairing-salt"
        /** Hosted: how long a pairing no call uses is kept. */
        val UNUSED_FOR: Duration = Duration.ofDays(30)
        const val EVENTS_PAGE = 100
        const val MAX_TESTS_AN_HOUR = 30
        val KEEP_EVENTS: Duration = Duration.ofDays(7)
        val KEEP_KEYS: Duration = Duration.ofHours(24)
        private val NAME = Regex("^[a-z0-9-]+$")
    }
}

/** A JSON body as a value, for comparing two of them whatever their fields' order and spacing (§6.4). */
fun bodyValue(text: String): JsonElement? = if (text.isBlank()) JsonObject(emptyMap()) else runCatching { json.parseToJsonElement(text) }.getOrNull()
