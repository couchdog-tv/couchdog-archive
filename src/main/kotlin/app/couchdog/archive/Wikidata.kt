package app.couchdog.archive

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * A television series on Wikidata, with what the connector reads of it: its English (and multilingual) labels and
 * aliases, its direct classes, every IMDb, TMDB (TV) and TheTVDB id, its run (start, end and publication years), its
 * episodes' duration in minutes, its English description, and its original languages (ISO codes and English names).
 */
@Serializable
data class Series(
    val item: String,
    val labels: List<String> = emptyList(),
    val classes: List<String> = emptyList(),
    val imdb: List<String> = emptyList(),
    val tmdb: List<String> = emptyList(),
    val tvdb: List<String> = emptyList(),
    val startYears: List<Int> = emptyList(),
    val endYears: List<Int> = emptyList(),
    val publishedYears: List<Int> = emptyList(),
    val durationMinutes: List<Double> = emptyList(),
    val description: String? = null,
    val languages: List<String> = emptyList(),
    /** Also an episode, a season or a film, by a class's subclass: never a series here. */
    val alsoNotASeries: Boolean = false,
) {
    /** Its first year: the start (P580), else first publication (P577); `null` when Wikidata gives neither. */
    val firstYear: Int? get() = (startYears + publishedYears).minOrNull()

    /** Whether [year] falls in its run (start to end, a year either side); a series with no end ran its first year. */
    fun ran(year: Int): Boolean {
        val first = firstYear ?: return false
        val last = endYears.maxOrNull() ?: first
        return year in (first - 1)..(last + 1)
    }

    /** Whether it's one of the classes real series use, directly, and nothing that isn't a series. */
    val isSeries: Boolean get() = !alsoNotASeries && classes.any { it in Wikidata.SERIES_CLASSES }
}

class WikidataException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Wikidata, free and keyless, asked by SPARQL alone: which television series have exactly a name as an English or
 * multilingual label or alias, which has an IMDb id, and whether an episode is part of a series. A series is an item
 * whose direct class is one real series use ([SERIES_CLASSES]) and that isn't also, by any subclass, an episode, a
 * season or a film. One request at a time, at least a second apart, with the connector's User-Agent; answers cached in
 * the data folder for [maxAge]. A timeout or an error is a [WikidataException]: the item waits for the next read. After
 * [GIVE_UP_AFTER] of them in a row it isn't asked for [REST], so the rest of a read doesn't wait for each.
 */
class Wikidata(
    private val http: HttpClient,
    private val data: DataDir,
    private val sparqlBase: String,
    private val userAgent: String,
    private val clock: Clock,
    private val maxAge: Duration = Duration.ofDays(30),
    private val wait: suspend (Duration) -> Unit = { delay(it.toMillis()) },
) {
    private val one = Mutex()
    private var last: Instant? = null
    private var failures = 0
    private var restingUntil: Instant? = null

    @Serializable
    private class Cached(val at: String, val series: List<Series>)

    @Serializable
    private class CachedAnswer(val at: String, val yes: Boolean)

    /** The series whose English or multilingual label or alias is exactly [name]. */
    suspend fun seriesNamed(name: String): List<Series> = cached("name2:$name") {
        val literal = literal(name)
        val items = candidates(
            """
            # candidates by name
            VALUES ?n { $literal@en $literal@mul }
            { ?item rdfs:label ?n } UNION { ?item skos:altLabel ?n }
            """,
        )
        details(items).filter { it.isSeries }
    }

    /** The series whose IMDb id is [imdb]: none when the id is an episode's, a film's or unknown. */
    suspend fun seriesWithImdb(imdb: String): List<Series> {
        require(imdb.matches(Regex("tt\\d+")))
        return cached("imdb2:$imdb") { details(candidates("# candidates by imdb\n?item wdt:P345 \"$imdb\" .")).filter { it.isSeries } }
    }

    /** Whether the item with IMDb id [episode] is part of (P179) the series with IMDb id [series]. */
    suspend fun isPartOf(episode: String, series: String): Boolean {
        require(episode.matches(Regex("tt\\d+")) && series.matches(Regex("tt\\d+")))
        val file = "wikidata/${Archive.sha256("partof:$episode:$series")}.json"
        data.read(file)?.let { text -> runCatching { json.decodeFromString<CachedAnswer>(text) }.getOrNull() }?.let { c ->
            if (young(c.at)) return c.yes
        }
        val answer = get("ASK {\n  # part of\n  ?e wdt:P345 \"$episode\" ; wdt:P179 ?s . ?s wdt:P345 \"$series\" .\n}")
        val yes = (answer["boolean"] as? JsonPrimitive)?.booleanOrNull ?: throw WikidataException("Wikidata's answer to an ASK had no boolean")
        data.write(file, json.encodeToString(CachedAnswer(clock.instant().wire(), yes)))
        return yes
    }

    private suspend fun candidates(where: String): List<String> {
        val classes = SERIES_CLASSES.joinToString(", ") { "wd:$it" }
        val query = """
            SELECT DISTINCT ?item WHERE {
              ${where.trimIndent()}
              ?item wdt:P31 ?class .
              FILTER(?class IN ($classes))
            } LIMIT 50
        """.trimIndent()
        return rows(get(query)).mapNotNull { it.v("item")?.substringAfterLast('/') }.filter { it.matches(Regex("Q\\d+")) }.distinct()
    }

    private suspend fun details(items: List<String>): List<Series> {
        if (items.isEmpty()) return emptyList()
        val notSeries = NOT_SERIES.joinToString(" ") { "wd:$it" }
        val query = """
            # details
            SELECT ?item ?class ?imdb ?tmdb ?tvdb ?start ?end ?pub ?minutes ?desc ?lang ?label ?bad WHERE {
              VALUES ?item { ${items.joinToString(" ") { "wd:$it" }} }
              { ?item wdt:P31 ?class }
              UNION { ?item wdt:P345 ?imdb } UNION { ?item wdt:P4983 ?tmdb } UNION { ?item wdt:P4835 ?tvdb }
              UNION { ?item wdt:P580 ?start } UNION { ?item wdt:P582 ?end } UNION { ?item wdt:P577 ?pub }
              UNION { ?item p:P2047/psv:P2047 [ wikibase:quantityAmount ?amount ; wikibase:quantityUnit ?unit ] .
                      FILTER(?unit IN (wd:Q7727, wd:Q25235)) BIND(IF(?unit = wd:Q25235, ?amount * 60, ?amount) AS ?minutes) }
              UNION { ?item schema:description ?desc FILTER(LANG(?desc) = "en") }
              UNION { ?item wdt:P364 ?l . { ?l wdt:P218 ?lang } UNION { ?l wdt:P219 ?lang } UNION { ?l rdfs:label ?lang FILTER(LANG(?lang) = "en") } }
              UNION { ?item rdfs:label ?label FILTER(LANG(?label) = "en" || LANG(?label) = "mul") }
              UNION { ?item skos:altLabel ?label FILTER(LANG(?label) = "en" || LANG(?label) = "mul") }
              UNION { ?item wdt:P31/wdt:P279* ?bad . VALUES ?bad { $notSeries } }
            }
        """.trimIndent()
        fun year(s: String?) = s?.let { Regex("^\\+?(\\d{4})").find(it)?.groupValues?.get(1)?.toInt() }
        return rows(get(query)).groupBy { it.v("item")?.substringAfterLast('/') }.mapNotNull { (item, rs) ->
            item ?: return@mapNotNull null
            fun all(k: String) = rs.mapNotNull { it.v(k) }.distinct().sorted()
            Series(
                item = item,
                labels = all("label"),
                classes = all("class").map { it.substringAfterLast('/') },
                imdb = all("imdb"),
                tmdb = all("tmdb"),
                tvdb = all("tvdb"),
                startYears = all("start").mapNotNull(::year).distinct(),
                endYears = all("end").mapNotNull(::year).distinct(),
                publishedYears = all("pub").mapNotNull(::year).distinct(),
                durationMinutes = all("minutes").mapNotNull { it.toDoubleOrNull() }.distinct(),
                description = rs.firstNotNullOfOrNull { it.v("desc") },
                languages = all("lang").map { it.lowercase() }.distinct(),
                alsoNotASeries = rs.any { it.v("bad") != null },
            )
        }.sortedBy { it.item }
    }

    private fun rows(answer: JsonObject) = ((answer["results"] as? JsonObject)?.get("bindings") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    private fun JsonObject.v(k: String) = ((this[k] as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull

    /** [s] as a SPARQL string literal. */
    private fun literal(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""

    private fun young(at: String) = runCatching { Instant.parse(at) }.getOrNull()?.isAfter(clock.instant().minus(maxAge)) == true

    private suspend fun cached(key: String, fetch: suspend () -> List<Series>): List<Series> {
        val file = "wikidata/${Archive.sha256(key)}.json"
        data.read(file)?.let { text -> runCatching { json.decodeFromString<Cached>(text) }.getOrNull() }?.let { c ->
            if (young(c.at)) return c.series
        }
        val series = fetch()
        data.write(file, json.encodeToString(Cached(clock.instant().wire(), series)))
        return series
    }

    private suspend fun get(query: String): JsonObject = one.withLock {
        restingUntil?.let { if (clock.instant() < it) throw WikidataException("Wikidata isn't answering: not asked again until ${it.wire()}") }
        try {
            ask(query).also { failures = 0 }
        } catch (e: WikidataException) {
            if (++failures >= GIVE_UP_AFTER) {
                failures = 0
                restingUntil = clock.instant().plus(REST)
            }
            throw e
        }
    }

    private suspend fun ask(query: String): JsonObject {
        last?.let { l ->
            val gap = Duration.between(l, clock.instant())
            if (gap < SPACING) wait(SPACING - gap)
        }
        return try {
            val response = http.get("$sparqlBase?format=json&query=${encode(query)}") {
                header(HttpHeaders.UserAgent, userAgent)
                header(HttpHeaders.Accept, "application/sparql-results+json")
            }
            if (!response.status.isSuccess()) throw WikidataException("Wikidata answered ${response.status.value}")
            runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrElse { throw WikidataException("Wikidata answered something that isn't JSON") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: WikidataException) {
            throw e
        } catch (e: Exception) {
            throw WikidataException("can't reach Wikidata (${e.message ?: e::class.simpleName})", e)
        } finally {
            last = clock.instant()
        }
    }

    private fun encode(v: String) = URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20")

    companion object {
        val SPACING: Duration = Duration.ofSeconds(1)
        const val GIVE_UP_AFTER = 3
        val REST: Duration = Duration.ofMinutes(4)

        /**
         * The direct classes (P31) real series use: television series, miniseries, anthology series, television serial,
         * animated and anime series, sitcom, soap opera, telenovela, and the drama, comedy, children's, documentary,
         * reality and puppet series. Episode classes hang under television series too ("three-part episode"), so the
         * class is matched directly, never through a subclass.
         */
        val SERIES_CLASSES = setOf(
            "Q5398426", "Q1259759", "Q23653", "Q7724161", "Q117467246", "Q581714", "Q63952888", "Q170238", "Q23739",
            "Q23745", "Q1366112", "Q9335576", "Q1273568", "Q133731271", "Q137613441", "Q21232614", "Q140159753",
        )

        /** Episode (Q1983062), season (Q3464665) and film (Q11424): an item that's also one of these, by any subclass, is no series. */
        val NOT_SERIES = setOf("Q1983062", "Q3464665", "Q11424")
    }
}
