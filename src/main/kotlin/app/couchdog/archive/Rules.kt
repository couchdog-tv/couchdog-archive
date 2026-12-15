package app.couchdog.archive

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Year
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** One file of an Archive item, as its metadata lists it. */
@kotlinx.serialization.Serializable
data class ArchiveFile(
    val name: String,
    val format: String? = null,
    val size: Long? = null,
    val lengthSeconds: Double? = null,
    val width: Int? = null,
    val height: Int? = null,
    val md5: String? = null,
    val sha1: String? = null,
    val bitrateKbps: Double? = null,
)

/** An Archive item: its metadata (the uploader's fields, as given) and its files. */
@kotlinx.serialization.Serializable
data class ArchiveItem(val identifier: String, val metadata: JsonObject, val files: List<ArchiveFile>)

/** A metadata field's values: the Archive gives a field as a string, or as a list of them when there are several. */
fun JsonObject.strings(key: String): List<String> = when (val v = get(key)) {
    is JsonPrimitive -> listOfNotNull(v.contentOrNull)
    is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    else -> emptyList()
}.map { it.trim() }.filter { it.isNotEmpty() }

fun JsonObject.string(key: String): String? = strings(key).firstOrNull()

/**
 * Whether an item's rights let it be shared: a `licenseurl` naming a Creative Commons licence or public domain, by an
 * allow-list of the licences' addresses, and no `rights` field saying all rights are reserved. Both are the uploader's
 * own claim.
 */
object Rights {
    private val hosts = setOf("creativecommons.org", "www.creativecommons.org")

    /** The CC licences, any version: `/licenses/<slug>/…`, and the old public domain dedication `/licenses/publicdomain/`. */
    private val licences = setOf("by", "by-sa", "by-nc", "by-nd", "by-nc-sa", "by-nc-nd", "publicdomain")

    /** Public domain: CC0 (`/publicdomain/zero/…`) and the Public Domain Mark (`/publicdomain/mark/…`). */
    private val publicDomain = setOf("zero", "mark")

    fun shareable(licenseUrl: String?): Boolean {
        val uri = parse(licenseUrl) ?: return false
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host?.lowercase() !in hosts) return false
        val parts = uri.path.orEmpty().lowercase().split('/').filter { it.isNotEmpty() }
        return when (parts.getOrNull(0)) {
            "licenses" -> parts.getOrNull(1) in licences
            "publicdomain" -> parts.getOrNull(1) in publicDomain
            else -> false
        }
    }

    /** Whether the item's `rights` field says all rights are reserved, whatever its licence says. */
    fun reserved(metadata: JsonObject): Boolean = metadata.strings("rights").any { it.contains("all rights reserved", ignoreCase = true) }

    /** Why [licenseUrl] isn't one, in words for the log. */
    fun whyNot(licenseUrl: String?): String =
        if (licenseUrl.isNullOrBlank()) "no licence in its rights metadata" else "its licence ($licenseUrl) is neither Creative Commons nor public domain"

    /** The licence's name, for a title's credit: "CC BY-SA 4.0", "Public Domain Mark 1.0", "CC0 1.0". */
    fun name(licenseUrl: String): String {
        val parts = parse(licenseUrl)?.path.orEmpty().lowercase().split('/').filter { it.isNotEmpty() }
        val version = parts.getOrNull(2)
        val jurisdiction = parts.getOrNull(3)?.uppercase()
        return when {
            parts.getOrNull(0) == "publicdomain" && parts.getOrNull(1) == "mark" -> listOfNotNull("Public Domain Mark", version).joinToString(" ")
            parts.getOrNull(0) == "publicdomain" && parts.getOrNull(1) == "zero" -> listOfNotNull("CC0", version).joinToString(" ")
            parts.getOrNull(1) == null || parts[1] == "publicdomain" -> "Public domain"
            else -> listOfNotNull("CC " + parts[1].uppercase(), version, jurisdiction).joinToString(" ")
        }
    }

    private fun parse(url: String?): URI? = url?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { URI(it) }.getOrNull() }
}

/** How an item names its film in IMDb: one id, none, or several that disagree (left out: matching is never a guess). */
sealed interface Imdb {
    data class One(val id: String, val from: String) : Imdb
    data object None : Imdb
    data class Several(val ids: Set<String>) : Imdb
}

/** The rules for reading an item: its ids, its words, and which of its files to stream. */
object Rules {
    private val imdbUrn = Regex("""^urn:imdb:(tt\d{7,})$""", RegexOption.IGNORE_CASE)
    private val imdbId = Regex("""\btt\d{7,}\b""")
    private val imdbLink = Regex("""imdb\.com/title/(tt\d{7,})""", RegexOption.IGNORE_CASE)
    private val tmdbUrn = Regex("""^urn:tmdb:(?:movie:)?(\d+)$""", RegexOption.IGNORE_CASE)

    /**
     * The item's IMDb id, from `external-identifier` (`urn:imdb:tt0063350`) and the `imdb` field, or with
     * [fromDescription] (the default), a single IMDb title link in its description.
     */
    fun imdb(metadata: JsonObject, fromDescription: Boolean): Imdb {
        val ids = linkedMapOf<String, String>()
        metadata.strings("external-identifier").forEach { v -> imdbUrn.find(v)?.let { ids.putIfAbsent(it.groupValues[1], "external-identifier") } }
        metadata.strings("imdb").forEach { v -> imdbId.findAll(v).forEach { ids.putIfAbsent(it.value, "imdb") } }
        if (ids.isEmpty() && fromDescription) {
            metadata.strings("description").flatMap { d -> imdbLink.findAll(d).map { it.groupValues[1] } }.forEach { ids.putIfAbsent(it, "description") }
        }
        return when (ids.size) {
            0 -> Imdb.None
            1 -> ids.entries.first().let { Imdb.One(it.key, it.value) }
            else -> Imdb.Several(ids.keys)
        }
    }

    /** IMDb title links in the description, for the log when an item is left out for want of an id. */
    fun imdbLinksInDescription(metadata: JsonObject): Set<String> =
        metadata.strings("description").flatMap { d -> imdbLink.findAll(d).map { it.groupValues[1] } }.toSet()

    /** The item's TMDB id when it gives one (`tmdb`, or `urn:tmdb:movie:603` in `external-identifier`). */
    fun tmdb(metadata: JsonObject): String? {
        metadata.strings("tmdb").firstOrNull { it.matches(Regex("""[1-9]\d*""")) }?.let { return it }
        return metadata.strings("external-identifier").firstNotNullOfOrNull { tmdbUrn.find(it)?.groupValues?.get(1) }?.takeIf { !it.startsWith("0") }
    }

    /** An MP4: a `.mp4` file, or one in a format the Archive gives its MP4s. */
    fun isMp4(file: ArchiveFile): Boolean {
        val format = file.format?.lowercase().orEmpty()
        return file.name.lowercase().endsWith(".mp4") || "mpeg4" in format || "h.264" in format || "h264" in format
    }

    /**
     * Whether an MP4 is H.264, as far as its format says: "h.264", "h.264 IA", "h.264 HD", "h.264 MPEG4",
     * "512Kb MPEG4", "MPEG4", or none given. Only an MP4 named as something else (HEVC, say) is passed over.
     */
    fun isH264(file: ArchiveFile): Boolean {
        val format = file.format?.lowercase()?.trim() ?: return true
        return format.isEmpty() || "h.264" in format || "h264" in format || "mpeg4" in format || format == "mp4"
    }

    /** Within the files long enough to be the film: the highest resolution, then bitrate, then size. */
    private val ranking = compareBy<ArchiveFile>(
        { (it.width ?: 0).toLong() * (it.height ?: 0) },
        { bitrate(it) ?: 0.0 },
        { it.size ?: 0L },
    )

    /** What [chooseFile] found: the film's file, or why there's none. */
    sealed interface FileChoice {
        data class Chosen(val file: ArchiveFile, val lengthSeconds: Double) : FileChoice
        data class None(val why: String, val kind: String) : FileChoice
    }

    /** A file that's the film is at least this share of the longest one (or of the runtime the item gives). */
    const val FULL_LENGTH = 0.9

    /**
     * The item's file to stream. Length comes first, so an extra or a trailer can't win on resolution: only H.264 MP4s
     * (but [skip]) at least [FULL_LENGTH] of the longest of them, or of [runtimeSeconds] when the item gives it, and at
     * least [minSeconds] long unless the runtime says the film is shorter. Among those, the best by resolution, bitrate
     * and size.
     */
    fun chooseFile(files: List<ArchiveFile>, runtimeSeconds: Double?, minSeconds: Double, skip: (ArchiveFile) -> Boolean = { false }): FileChoice {
        val mp4s = files.filter { isMp4(it) && isH264(it) && !skip(it) }
        if (mp4s.isEmpty()) return FileChoice.None("no H.264 MP4 to stream", "no MP4")
        val longest = mp4s.mapNotNull { it.lengthSeconds }.maxOrNull()
        if (longest == null && runtimeSeconds == null) return FileChoice.None("no length for its MP4s", "no length")
        val reference = maxOf(runtimeSeconds ?: 0.0, longest ?: 0.0)
        val shortFilm = runtimeSeconds != null && runtimeSeconds < minSeconds
        if (reference < minSeconds && !shortFilm) {
            return FileChoice.None("too short to be a film (${minutes(reference)} min): an extra, a trailer or a short", "too short")
        }
        val full = mp4s.filter { f -> f.lengthSeconds?.let { it >= reference * FULL_LENGTH } == true }
        if (full.isEmpty()) return FileChoice.None("no MP4 as long as the film (${minutes(reference)} min)", "no full-length MP4")
        val best = full.maxWith(ranking.thenByDescending { it.name })
        return FileChoice.Chosen(best, best.lengthSeconds!!)
    }

    fun minutes(seconds: Double) = (seconds / 60).roundToInt()

    /** Which of two uploads of the same film is better, by the same ranking; ties go to the identifier first in order. */
    fun better(a: Pair<String, ArchiveFile>, b: Pair<String, ArchiveFile>): Pair<String, ArchiveFile> {
        val c = ranking.compare(a.second, b.second)
        return when {
            c > 0 -> a
            c < 0 -> b
            else -> if (a.first <= b.first) a else b
        }
    }

    private fun bitrate(f: ArchiveFile): Double? =
        f.bitrateKbps ?: if (f.size != null && f.lengthSeconds != null && f.lengthSeconds > 0) f.size * 8 / 1000.0 / f.lengthSeconds else null

    /** A file's version: its checksum, so it changes exactly when the file does; its name and size when there's none. */
    fun version(f: ArchiveFile): String = f.md5 ?: f.sha1 ?: "${f.name}:${f.size ?: 0}"

    /** A length as the Archive writes one: seconds ("5504.57"), or "1:31:44", "74:43", "91 min". */
    fun seconds(raw: String?): Double? {
        val s = raw?.trim()?.lowercase() ?: return null
        s.toDoubleOrNull()?.let { return it.takeIf { it > 0 } }
        if (Regex("""\d+(:\d{1,2}){1,2}(\.\d+)?""").matches(s)) {
            return s.split(':').fold(0.0) { acc, part -> acc * 60 + (part.toDoubleOrNull() ?: return null) }.takeIf { it > 0 }
        }
        Regex("""(\d+)\s*min""").find(s)?.let { return it.groupValues[1].toDouble() * 60 }
        return null
    }

    fun lengthMs(seconds: Double?): Long? = seconds?.let { (it * 1000).roundToLong() }

    fun runtimeMinutes(seconds: Double?): Int? = seconds?.let { (it / 60).roundToInt() }?.takeIf { it > 0 }

    /** The film's year: `year`, else the start of `date`, when it's a plausible one. */
    fun year(metadata: JsonObject): Int? {
        val raw = metadata.string("year") ?: metadata.string("date")
        val y = raw?.let { Regex("""^(\d{4})""").find(it)?.groupValues?.get(1)?.toInt() } ?: return null
        return y.takeIf { it in 1870..Year.now().value + 1 }
    }

    private const val OVERVIEW_MAX = 500

    /** The description as plain words: HTML taken out, spaces closed up, cut at a word near [OVERVIEW_MAX] characters. */
    fun overview(description: String?): String? {
        if (description.isNullOrBlank()) return null
        val text = description
            .replace(Regex("""(?i)<br\s*/?>|</p>|</div>|</li>"""), " ")
            .replace(Regex("""<[^>]*>"""), "")
            .let(::entities)
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (text.isEmpty()) return null
        if (text.length <= OVERVIEW_MAX) return text
        val cut = text.substring(0, OVERVIEW_MAX).substringBeforeLast(' ').trimEnd(',', ';', ':', '-', ' ')
        return "$cut…"
    }

    private fun entities(s: String): String = Regex("""&(#\d+|#x[0-9a-fA-F]+|[a-zA-Z]+);""").replace(s) { m ->
        val e = m.groupValues[1]
        when {
            e.startsWith("#x") || e.startsWith("#X") -> e.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
            e.startsWith("#") -> e.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
            else -> when (e.lowercase()) {
                "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> " "
                "mdash" -> "—"; "ndash" -> "–"; "hellip" -> "…"; "rsquo" -> "’"; "lsquo" -> "‘"; "rdquo" -> "”"; "ldquo" -> "“"
                else -> m.value
            }
        }
    }

    /**
     * The words a title's page shows: the film, who made it (never an email address) and its licence. Where it streams
     * from is the page's own line (the source's name), and the licence's address goes in the play's `licence`.
     */
    fun credit(name: String, year: Int?, metadata: JsonObject, licenseUrl: String): String {
        val by = metadata.strings("creator").filter { '@' !in it }.joinToString(", ").takeIf { it.isNotEmpty() }
        val film = if (year != null) "$name ($year)" else name
        return listOfNotNull(film + (by?.let { ", $it" } ?: ""), Rights.name(licenseUrl)).joinToString(". ") + "."
    }

    /** A file's download address: each segment of its name (which can hold folders) percent-encoded. */
    fun downloadUrl(base: String, identifier: String, file: String): String =
        "$base/download/${encode(identifier)}/" + file.split('/').joinToString("/") { encode(it) }

    private fun encode(segment: String) = URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20")
}
