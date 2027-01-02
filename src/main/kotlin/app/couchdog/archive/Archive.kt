package app.couchdog.archive

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** A page of the scrape API: its rows (the fields asked for) and the cursor for the next, while there are more. */
class ScrapePage(val rows: List<JsonObject>, val cursor: String?, val total: Long?)

/**
 * The Archive couldn't be read; [noAnswer] when it didn't answer at all, or [slow], not in time (the message is for the log: people are told [Words]'s).
 * [soon] says trying again soon may help (the Archive didn't answer or had trouble); a read that was refused for what it
 * found (a search that would drop most of what's listed, or gave the same page twice) is read again at the normal refresh.
 * [passing] says it's the Archive's trouble just now, not anything about what was asked for.
 */
class ArchiveException(
    message: String, cause: Throwable? = null, val noAnswer: Boolean = false, val soon: Boolean = true, val slow: Boolean = false,
    val passing: Boolean = noAnswer,
) : Exception(message, cause)

/** What a check of a download address found. */
sealed interface Reachable {
    data object Yes : Reachable
    /** 403, 404 or 410: the file is gone. */
    data object Gone : Reachable
    /** Anything else (408, 429, 5xx, no answer): the Archive isn't answering now; [retryAfter] as it said, when it did. */
    data class NotAnswering(val retryAfter: String?) : Reachable
}

/**
 * The Internet Archive, called gently: at most two requests at a time while reading the catalogue (plays have a permit
 * of their own), backing off when it says it's busy, a User-Agent naming the connector, and each item's metadata cached
 * in the data folder so a restart doesn't fetch it all again.
 */
class Archive(
    private val http: HttpClient,
    private val data: DataDir,
    private val base: String,
    private val userAgent: String,
    private val metadataMaxAge: Duration,
    private val clock: Clock,
    /** How it waits before asking again after a 429 or 503 (the tests' doesn't). */
    private val wait: suspend (Duration) -> Unit = { delay(it.toMillis()) },
    /** Plays' HEAD requests at once, shared by every Couchdog it's paired with. */
    playsAtOnce: Int = PLAYS_AT_ONCE,
) {
    private val log = LoggerFactory.getLogger("archive")
    private val gate = Semaphore(MAX_AT_ONCE)
    private val plays = Semaphore(playsAtOnce)

    /** Metadata fetched from the Archive (not the cache) since start, for the log. */
    @Volatile var fetched = 0
        private set

    /** One page of [query]. `title` is always among the fields: the scrape API ignores the query when asked for `identifier` alone. */
    suspend fun scrape(query: String, sort: String?, fields: List<String>, count: Int, cursor: String?, nonce: String = "", patience: Patience = Patience()): ScrapePage {
        // The scrape API caches its answers by `fields` and `count`, ignoring `q`, `sorts` and `cursor`: a field named
        // after the query, order, cursor and read (one no item has) keeps each query's pages apart, and each read fresh.
        val key = "q" + sha256(listOf(query, sort.orEmpty(), cursor.orEmpty(), nonce).joinToString("|")).take(12)
        val asked = (listOf("identifier", "title") + fields + key).distinct()
        val params = buildList {
            add("q" to query)
            add("fields" to asked.joinToString(","))
            add("count" to count.toString())
            if (!sort.isNullOrBlank()) add("sorts" to sort)
            if (cursor != null) add("cursor" to cursor)
        }
        val url = "$base/services/search/v1/scrape?" + params.joinToString("&") { (k, v) -> "$k=${encode(v)}" }
        // Without its page a read can't go on, and a page that was slow once is often quick the next time.
        val body = request(url, "a page of the search", PAGE_TRIES, patience)
        val answer = runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse { throw ArchiveException("the Archive's search answered something that isn't JSON") }
        answer["error"]?.let { throw ArchiveException("the Archive's search refused: ${(it as? JsonPrimitive)?.contentOrNull ?: it}") }
        val rows = (answer["items"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: throw ArchiveException("the Archive's search answered without items")
        patience.answered()
        return ScrapePage(rows, (answer["cursor"] as? JsonPrimitive)?.contentOrNull, (answer["total"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull())
    }

    @Serializable
    private class Cached(val fetchedAt: String, val item: ArchiveItem)

    /** An item's cache file: named by a hash of its exact identifier, so identifiers differing only in case never share one. */
    private fun cacheFile(identifier: String) = "metadata/" + sha256(identifier) + ".json"

    /** An item's cache age, jittered within ±10% by its identifier so the cache doesn't all expire at once. */
    private fun maxAge(identifier: String): Duration {
        val spread = (sha256(identifier).take(8).toLong(16).toDouble() / 0xFFFFFFFFL) * 0.2 - 0.1
        return Duration.ofMillis((metadataMaxAge.toMillis() * (1 + spread)).toLong())
    }

    /**
     * An item's metadata: from the cache while it's young enough (or when [fresh] is false and fetching fails), else
     * from the Archive. `null` when the Archive has no such item. A cache entry that can't be read is fetched again.
     */
    suspend fun item(identifier: String, fresh: Boolean = false, patience: Patience = Patience()): ArchiveItem? {
        val file = cacheFile(identifier)
        val cached = data.read(file)?.let { text ->
            runCatching { json.decodeFromString<Cached>(text) }.getOrNull()?.takeIf { it.item.identifier == identifier }
                ?: null.also { log.warn("The cached metadata for $identifier can't be used: fetching it again") }
        }
        val young = cached != null && runCatching { Instant.parse(cached.fetchedAt) }.getOrNull()?.isAfter(clock.instant().minus(maxAge(identifier))) == true
        if (cached != null && young && !fresh) return cached.item.also { patience.answered() }
        return try {
            fetch(identifier, file, patience).also { patience.answered() }
        } catch (e: ArchiveException) {
            patience.failed(e)
            if (cached != null && !fresh) return cached.item
            throw e
        }
    }

    private suspend fun fetch(identifier: String, file: String, patience: Patience): ArchiveItem? {
        val body = request("$base/metadata/${encode(identifier)}", identifier, ITEM_TRIES, patience)
        fetched++
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse { throw ArchiveException("$identifier's metadata isn't JSON") }
        val metadata = root["metadata"] as? JsonObject ?: return null
        val item = ArchiveItem(identifier, trim(metadata), (root["files"] as? JsonArray).orEmpty().mapNotNull { file(it as? JsonObject) })
        data.write(file, json.encodeToString(Cached(clock.instant().wire(), item)))
        return item
    }

    /**
     * Whether [url] still answers: a HEAD request, following the Archive's redirect to the server holding the file,
     * with a permit of its own and at most [HEAD_TIMEOUT], as someone is waiting.
     */
    suspend fun reachable(url: String): Reachable = plays.withPermit {
        val response = try {
            withTimeoutOrNull(HEAD_TIMEOUT.toMillis()) { http.head(url) { header(HttpHeaders.UserAgent, userAgent) } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return@withPermit Reachable.NotAnswering(null)
        val status = response.status.value
        when {
            response.status.isSuccess() -> Reachable.Yes
            status == 403 || status == 404 || status == 410 -> Reachable.Gone
            else -> Reachable.NotAnswering(response.headers[HttpHeaders.RetryAfter])
        }
    }

    /**
     * A GET for [what]: asked again after a 429 or 503 as the Archive's `Retry-After` says (a few times), and up to
     * [times] in all when it's too slow to answer, can't be reached or has trouble (another 5xx); else refused. All of
     * it waits no longer than [patience] has left.
     */
    private suspend fun request(url: String, what: String, times: Int, patience: Patience): String {
        var busy = 0
        var asked = 0
        while (true) {
            if (patience.waitedEnough) throw waitedEnough()
            var since = clock.instant()
            val response: HttpResponse? = try {
                gate.withPermit {
                    since = clock.instant()
                    http.get(url) { header(HttpHeaders.UserAgent, userAgent) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                patience.wait(Duration.between(since, clock.instant()))
                val slow = tookTooLong(e)
                val why = if (slow) "the Internet Archive was too slow to answer" else "can't reach the Internet Archive"
                if (++asked >= times) throw ArchiveException("$why for $what, asked $asked times (${e.message ?: e::class.simpleName})", e, noAnswer = true, slow = slow)
                askAgain("$why for $what", asked, patience)
                null
            }
            if (response == null) continue
            val status = response.status.value
            if ((status == 429 || status == 503) && busy < BUSY_TRIES) {
                busy++
                val after = backoff(response.headers[HttpHeaders.RetryAfter], busy)
                log.info("The Internet Archive answered $status: asking again in ${after.seconds} s")
                pause(after, patience)
                continue
            }
            if (status >= 500 && status != 503 && ++asked < times) {
                askAgain("the Internet Archive answered $status for $what", asked, patience)
                continue
            }
            if (!response.status.isSuccess()) throw ArchiveException("the Internet Archive answered $status for $url", passing = status == 429 || status >= 500)
            return response.bodyAsText()
        }
    }

    private suspend fun askAgain(why: String, asked: Int, patience: Patience) {
        val after = AGAIN.multipliedBy(asked.toLong())
        log.info("${why.replaceFirstChar(Char::uppercase)}: asking again in ${after.seconds} s")
        pause(after, patience)
    }

    private suspend fun pause(time: Duration, patience: Patience) {
        if (!patience.wait(time)) throw waitedEnough()
        wait(time)
    }

    private fun waitedEnough() = ArchiveException("the Internet Archive kept the read waiting ${Patience.LIMIT.toMinutes()} minutes in all", passing = true)

    /** Whether a request failed because its answer didn't come in time (one that couldn't connect has an exception of its own). */
    private fun tookTooLong(e: Exception) = e is HttpRequestTimeoutException || e is SocketTimeoutException

    /** How long to wait: the `Retry-After` seconds when given (at most [MAX_WAIT]), else 30 s, doubling with each try. */
    private fun backoff(retryAfter: String?, tries: Int): Duration {
        val said = retryAfter?.trim()?.toLongOrNull()?.let { Duration.ofSeconds(it) }
        return (said ?: Duration.ofSeconds(30L shl (tries - 1))).coerceAtMost(MAX_WAIT)
    }

    /** The metadata fields the connector reads, so the cache stays small. */
    private fun trim(metadata: JsonObject) = JsonObject(metadata.filterKeys { it in KEPT })

    private fun file(f: JsonObject?): ArchiveFile? {
        f ?: return null
        fun s(k: String) = (f[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        // A file's name is kept exactly as the Archive gives it: its download address is made from it.
        val name = (f["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return null
        return ArchiveFile(
            name = name,
            format = s("format"),
            size = s("size")?.toLongOrNull(),
            lengthSeconds = Rules.seconds(s("length")),
            width = s("width")?.toDoubleOrNull()?.toInt(),
            height = s("height")?.toDoubleOrNull()?.toInt(),
            md5 = s("md5"),
            sha1 = s("sha1"),
            bitrateKbps = s("bitrate")?.let { Regex("""[\d.]+""").find(it)?.value?.toDoubleOrNull() },
        )
    }

    private fun encode(v: String) = URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20")

    companion object {
        const val MAX_AT_ONCE = 2
        const val PLAYS_AT_ONCE = 2
        /** Hosted, for many households, each network at most [PLAYS_PER_NETWORK] of them. */
        const val HOSTED_PLAYS_AT_ONCE = 8
        const val PLAYS_PER_NETWORK = 2
        val HEAD_TIMEOUT: Duration = Duration.ofSeconds(5)
        const val BUSY_TRIES = 3
        /** How often a page of the search, and an item, are asked for in all before giving up on them. */
        const val PAGE_TRIES = 4
        const val ITEM_TRIES = 2
        /** The wait before asking again the first time; twice that the second, and so on. */
        val AGAIN: Duration = Duration.ofSeconds(5)
        val MAX_WAIT: Duration = Duration.ofMinutes(5)
        private val KEPT = setOf(
            "identifier", "title", "year", "date", "description", "creator", "runtime", "licenseurl", "rights", "language",
            "external-identifier", "imdb", "tmdb", "mediatype", "collection",
        )

        fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

/** The value of a metadata field kept in a scrape row, for the licence prefilter. */
fun JsonObject.rowString(key: String): String? = when (val v = get(key)) {
    is JsonPrimitive -> v.contentOrNull
    is JsonArray -> v.firstOrNull()?.jsonPrimitive?.contentOrNull
    else -> null
}
