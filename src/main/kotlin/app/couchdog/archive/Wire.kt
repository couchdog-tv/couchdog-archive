package app.couchdog.archive

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * JSON as the spec reads it (§1): unknown fields ignored, optional fields left out rather than sent as `null`,
 * defaults (such as `wanted: false`) always written.
 */
val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** A time as the spec writes it (§1): RFC 3339 in UTC, `Z`, to the millisecond. */
fun Instant.wire(): String = truncatedTo(ChronoUnit.MILLIS).toString()

/** A time read from a query string: only RFC 3339 with `Z` (§1); anything else is `null`, which callers answer `bad_request`. */
fun parseTime(raw: String?): Instant? = raw?.takeIf { it.endsWith("Z") }?.let { runCatching { Instant.parse(it) }.getOrNull() }

@Serializable
data class Handshake(
    val protocol: List<Int>,
    val revision: Int,
    val instance: String,
    val name: String,
    val sources: List<SourceInfo>,
)

@Serializable
data class SourceInfo(
    val key: String,
    val kind: String,
    val name: String,
    val speed: String,
    val gives: String,
    val pieces: List<String>,
    val setup: List<JsonObject> = emptyList(),
)

@Serializable
data class ErrorBody(val error: String, val said: String? = null)

@Serializable
data class Said(val said: String)

@Serializable
data class Description(
    val name: String,
    val year: Int? = null,
    val overview: String? = null,
    val runtimeMinutes: Int? = null,
)

@Serializable
data class Playable(val version: String, val lengthMs: Long? = null)

@Serializable
data class Title(
    val id: Int,
    val kind: String = "movie",
    val ids: Map<String, String>,
    val wanted: Boolean = false,
    val hasFile: Boolean = true,
    val addedAt: String,
    val description: Description,
    /** What can be played now (§6.7): present while it can be. */
    val playable: Playable? = null,
)

@Serializable
data class TitlePage(val titles: List<Title>, val next: Int? = null)

@Serializable
data class Titles(val titles: List<Title>)

@Serializable
data class Play(
    val url: String,
    val form: String = "file",
    val version: String,
    val lengthMs: Long? = null,
    val sizeBytes: Long? = null,
    val credit: String? = null,
    val licence: String? = null,
    // No expiresIn: the Archive's download addresses don't expire.
)

@Serializable
data class Health(
    val state: String,
    val said: List<String>? = null,
    val reachesCouchdog: Boolean,
    val eventsSent: Map<String, Long>,
)

@Serializable
data class Event(val seq: Long, val at: String, val type: String, val title: Int? = null)

@Serializable
data class EventPage(val events: List<Event>, val next: Long? = null)

@Serializable
data class EventBatch(val stream: String, val events: List<Event>)

@Serializable
data class PairAnswer(val token: String, val sources: List<PairedSource>, val pairedAt: String)

@Serializable
data class PairedSource(val key: String, val stream: String, val roots: List<String> = emptyList())

@Serializable
data class UpcomingList(val upcoming: List<JsonObject> = emptyList())

/** An answer before it's sent: a status and a JSON body (none for a 204), and any headers. */
class Reply(val status: Int, val body: String?, val headers: Map<String, String> = emptyMap()) {
    companion object {
        inline fun <reified T> ok(value: T) = Reply(200, json.encodeToString(value))
        fun error(status: Int, error: String, said: String? = null, headers: Map<String, String> = emptyMap()) =
            Reply(status, json.encodeToString(ErrorBody(error, said)), headers)
        fun said(words: String) = ok(Said(words))
    }
}
