package app.couchdog.archive

import kotlinx.serialization.SerialName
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
    /** Revision 4 (§9): `updates_itself` under the launcher, `reports` without it. */
    val update: String? = null,
    /** Revision 5: where the pairing code is shown (§5). */
    val pairing: PairingPage? = null,
    /** Revision 6 (§2): `read` when Couchdog reads its events; absent, it sends them. */
    val events: String? = null,
)

/**
 * The handshake's `pairing` (§5, revision 5): its page's path, and a sentence on how to get the code; `port` and `tls`
 * only when the page isn't on the address Couchdog calls; `on_request` (revision 8) when it gives a Couchdog that asks a
 * code of its own (`POST /couchdog/pair/code`), as it does hosted.
 */
@Serializable
data class PairingPage(
    val page: String,
    val said: String,
    val port: Int? = null,
    val tls: Boolean? = null,
    @SerialName("on_request") val onRequest: Boolean? = null,
)

/** A code on request's answer (§5, revision 8): the code, and when it stops being good. */
@Serializable
data class CodeAnswer(val code: String, val until: String)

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
data class ErrorBody(val error: String, val said: String? = null, val from: Long? = null)

@Serializable
data class Said(val said: String)

@Serializable
data class Description(
    val name: String,
    val year: Int? = null,
    val overview: String? = null,
    val runtimeMinutes: Int? = null,
    val genres: List<String>? = null,
    /** Whole addresses the apps load themselves ([Described]). */
    val poster: String? = null,
    val backdrop: String? = null,
)

@Serializable
data class Playable(
    val version: String,
    val lengthMs: Long? = null,
    /** Revision 3: the credit and licence its Play gives, so a title's page can show them without asking for a Play. */
    val credit: String? = null,
    val licence: String? = null,
)

@Serializable
data class Title(
    val id: Int,
    val kind: String = "movie",
    val ids: Map<String, String>,
    val wanted: Boolean = false,
    val hasFile: Boolean = true,
    /** A show's playable episodes. */
    val files: Int? = null,
    /** A show's episodes listed. */
    val aired: Int? = null,
    val seasons: List<Season>? = null,
    val addedAt: String,
    val description: Description,
    /** What can be played now (§6.7): present while it can be. */
    val playable: Playable? = null,
)

/** A show's season (§6.1): never wanted; `files` counts its playable episodes, `aired` and `total` the episodes listed. */
@Serializable
data class Season(val number: Int, val wanted: Boolean = false, val files: Int, val aired: Int, val total: Int)

@Serializable
data class EpisodeDescription(val name: String? = null, val runtimeMinutes: Int? = null)

@Serializable
data class Episode(
    val id: Int,
    val title: Int,
    val season: Int,
    val number: Int,
    val wanted: Boolean = false,
    val description: EpisodeDescription,
    val playable: Playable? = null,
)

@Serializable
data class Episodes(val episodes: List<Episode>)

@Serializable
data class ShowOf(val title: Int)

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
    /** The same as [said], for a Couchdog of revision 11. */
    val problems: List<Problem>? = null,
    /** How far its first read has got, until it's done (revision 11). */
    val reading: ReadingSoFar? = null,
    val reachesCouchdog: Boolean,
    val eventsSent: Map<String, Long>,
)

/** What's wrong (§8): [id] the same for as long as it lasts, and in both sources when it's the same for both. */
@Serializable
data class Problem(
    val id: String,
    val said: String,
    /** It's being put right without anyone: gone once it has lasted ([Connector.LOOK_AFTER]). */
    val retrying: Boolean? = null,
)

@Serializable
data class ReadingSoFar(val done: Int, val total: Int? = null)

@Serializable
data class Event(val seq: Long, val at: String, val type: String, val title: Int? = null, val episodes: List<Int>? = null)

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
        /** `410 gone` for events (§7), with `from`, the earliest event still kept (revision 6). */
        fun gone(from: Long, said: String) = Reply(410, json.encodeToString(ErrorBody("gone", said, from)))
    }
}
