package app.couchdog.archive

import java.nio.file.Path
import java.time.Duration

/** A setting that can't be used: startup stops with [message]. */
class ConfigException(message: String) : Exception(message)

/** The connector's settings, from environment variables (README, "Configuration"). */
data class Config(
    val host: String = "0.0.0.0",
    /** Plain HTTP's default port: the second of the spec's default pairs (§5), so it can share a machine with a connector on the first (8789; 8811 is for HTTPS). */
    val port: Int = 8810,
    /** The port stayed 8789 (the first default pair's, which earlier versions used) because `PORT` isn't set and Couchdogs are already paired at it. */
    val keptOldPort: Boolean = false,
    /** Announce the connector by mDNS/DNS-SD: `null` (unset) announces only when it runs in a container. */
    val announce: Boolean? = null,
    /** Couchdog addresses that may be paired with wherever the pairing came from, each a whole scheme, host and port (spec §5). */
    val couchdogAddresses: List<java.net.URI> = emptyList(),
    /**
     * Whether every request comes through port forwarding or a proxy, so where one came from says nothing of who sent
     * it: `null` (unset) when it comes from one of the container's default gateways, in a container. Behind any other
     * forwarder (a reverse proxy on this machine or beside it), it must be set.
     */
    val behindForwarding: Boolean? = null,
    /**
     * Run for anyone on the internet (README, "Hosted"): Couchdog reads its events, so it sends none and checks no
     * pairing's address; its page gives each visitor a code of their own; it never updates itself.
     */
    val hosted: Boolean = false,
    val dataDir: Path = Path.of("data"),
    /**
     * List only the items in the hand-checked list (`CATALOGUE=checked`, README "The checked list"), read by their
     * identifiers in place of the searches; off (`all`), every item whose own rights qualify.
     */
    val checkedOnly: Boolean = false,
    /** The Archive's search query the catalogue is read from. */
    val query: String = "collection:feature_films AND mediatype:movies",
    /** The order rows come in (the scrape API's `sorts`), so a capped catalogue holds the most-watched films; blank for the Archive's own. */
    val sort: String? = "downloads desc",
    /** At most this many films listed. */
    val maxTitles: Int = 500,
    /** At most this many rows of the query looked at in one read, however few of them qualify. */
    val maxCandidates: Int = 5000,
    val refreshEvery: Duration = Duration.ofHours(24),
    /** How soon a read that failed is tried again. */
    val retryEvery: Duration = Duration.ofMinutes(5),
    /** How long an item's metadata is used from the cache before it's fetched again (each item's within ±10% of it). */
    val metadataMaxAge: Duration = Duration.ofDays(7),
    /** Also take an IMDb id from a single IMDb title link in an item's description (on unless turned off). */
    val imdbFromDescription: Boolean = true,
    /** A film's file is at least this long, unless the item's runtime says the film is shorter. */
    val minMinutes: Int = 40,
    /** The Archive's search query the shows are read from. */
    val tvQuery: String = "collection:classic_tv AND mediatype:movies",
    /** At most this many shows listed. */
    val maxShows: Int = 100,
    /** At most this many rows of the TV query looked at in one read. */
    val maxShowCandidates: Int = 5000,
    /** An episode's file is at least this long, whatever the show's typical length. */
    val minEpisodeMinutes: Int = 5,
    val wikidataSparql: String = "https://query.wikidata.org/sparql",
    val archiveBase: String = "https://archive.org",
    /** Where Couchdog's apps load the titles' pictures from ([Described]): the hosted connector, reached from anywhere. Null (`off`): none are given. */
    val picturesBase: String? = "https://archive.couchdog.tv/pictures",
    val userAgent: String = USER_AGENT,
    /** Read its own releases once a day, and update itself at night while unpaired (README, "Updating it"). */
    val releaseCheck: Boolean = true,
) {
    companion object {
        private val build: java.util.Properties by lazy {
            java.util.Properties().apply { Config::class.java.getResourceAsStream("/couchdog-archive.properties")?.use { load(it) } }
        }

        /** This build's version, as its build put it in `couchdog-archive.properties`: 0.1.<code> for a release's. */
        val VERSION: String by lazy { build.getProperty("version")?.takeIf { it.isNotBlank() && '$' !in it } ?: "0.1.0" }

        /**
         * This build's version code: a release's from 1 (`-Parchive.code`, the count of main's commits); 0 for any other
         * build, which any release is newer than; null when the build didn't say.
         */
        val CODE: Int? by lazy { build.getProperty("code")?.trim()?.toIntOrNull() }

        val USER_AGENT: String by lazy { "couchdog-archive/$VERSION (+https://github.com/couchdog-tv/couchdog-archive)" }

        /**
         * The settings of an install whose owner has no environment to put them in (`LAUNCHER_ENV_FILE`, Windows'
         * `connector.env`): its `NAME=value` lines, under [env], which wins. The launcher and the starter read its port
         * there too.
         */
        fun withFile(env: Map<String, String>): Map<String, String> {
            val file = env["LAUNCHER_ENV_FILE"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: return env
            val lines = try {
                java.nio.file.Files.readAllLines(file)
            } catch (_: java.nio.file.NoSuchFileException) {
                return env
            } catch (e: java.io.IOException) {
                throw ConfigException("$file can't be read: $e")
            }
            val said = lines.map { it.removePrefix("\uFEFF").trim() }.filter { '=' in it && !it.startsWith("#") }.associate { line ->
                val value = line.substringAfter('=').trim()
                val quoted = value.length >= 2 && value.first() == value.last() && value.first() in "\"'"
                line.substringBefore('=').trim() to if (quoted) value.substring(1, value.length - 1) else value
            }
            return said + env
        }

        /** The port before 8810 became the default. */
        const val OLD_PORT = 8789

        /** Whether [dataDir] already holds a Couchdog's pairing. */
        private fun hasPairings(dataDir: Path): Boolean = runCatching {
            val file = dataDir.resolve(Pairings.FILE)
            java.nio.file.Files.isRegularFile(file) && json.decodeFromString<PairingsFile>(java.nio.file.Files.readString(file)).pairings.isNotEmpty()
        }.getOrDefault(false)

        fun fromEnvironment(env: Map<String, String> = System.getenv()): Config {
            fun v(name: String) = env[name]?.trim()?.takeIf { it.isNotEmpty() }
            fun int(name: String, default: Int, range: IntRange): Int {
                val raw = v(name) ?: return default
                val n = raw.toIntOrNull() ?: throw ConfigException("$name must be a whole number, not \"$raw\"")
                if (n !in range) throw ConfigException("$name must be from ${range.first} to ${range.last}, not $n")
                return n
            }
            fun bool(name: String, default: Boolean): Boolean = when (v(name)?.lowercase()) {
                null -> default
                "1", "true", "yes", "on" -> true
                "0", "false", "no", "off" -> false
                else -> throw ConfigException("$name must be true or false, not \"${v(name)}\"")
            }
            val d = Config()
            val dataDir = v("DATA_DIR")?.let { Path.of(it) } ?: d.dataDir
            // Couchdogs paired with an earlier version keep the address they paired at: without PORT, it keeps listening where it did.
            val keepsOld = v("PORT") == null && hasPairings(dataDir)
            val base = (v("ARCHIVE_BASE") ?: d.archiveBase).trimEnd('/')
            if (!base.startsWith("https://") && !base.startsWith("http://")) throw ConfigException("ARCHIVE_BASE must be an http or https address, not \"$base\"")
            return Config(
                host = v("HOST") ?: d.host,
                port = if (keepsOld) OLD_PORT else int("PORT", d.port, 1..65535),
                keptOldPort = keepsOld,
                announce = v("ANNOUNCE")?.let { bool("ANNOUNCE", false) },
                couchdogAddresses = EventsHost.parseAllowed(v("COUCHDOG_ADDRESSES")),
                behindForwarding = v("BEHIND_FORWARDING")?.let { bool("BEHIND_FORWARDING", false) },
                hosted = bool("HOSTED", d.hosted),
                dataDir = dataDir,
                checkedOnly = when (v("CATALOGUE")?.lowercase()) {
                    null, "all" -> false
                    "checked" -> true
                    else -> throw ConfigException("CATALOGUE must be all or checked, not \"${v("CATALOGUE")}\"")
                },
                query = v("ARCHIVE_QUERY") ?: d.query,
                sort = if (env.containsKey("ARCHIVE_SORT")) v("ARCHIVE_SORT") else d.sort,
                maxTitles = int("MAX_TITLES", d.maxTitles, 1..100_000),
                maxCandidates = int("MAX_CANDIDATES", d.maxCandidates, 1..1_000_000),
                refreshEvery = Duration.ofHours(int("REFRESH_HOURS", 24, 1..24 * 365).toLong()),
                metadataMaxAge = Duration.ofDays(int("METADATA_MAX_AGE_DAYS", 7, 1..3650).toLong()),
                imdbFromDescription = bool("IMDB_FROM_DESCRIPTION", d.imdbFromDescription),
                minMinutes = int("MIN_MINUTES", d.minMinutes, 0..600),
                tvQuery = v("ARCHIVE_TV_QUERY") ?: d.tvQuery,
                maxShows = int("MAX_SHOWS", d.maxShows, 1..100_000),
                maxShowCandidates = int("MAX_SHOW_CANDIDATES", d.maxShowCandidates, 1..1_000_000),
                minEpisodeMinutes = int("MIN_EPISODE_MINUTES", d.minEpisodeMinutes, 0..600),
                archiveBase = base,
                picturesBase = (v("PICTURES_BASE") ?: d.picturesBase)?.takeUnless { it.equals("off", ignoreCase = true) }?.trimEnd('/')?.also {
                    if (!it.startsWith("https://") && !it.startsWith("http://")) throw ConfigException("PICTURES_BASE must be an http or https address, or off, not \"$it\"")
                },
                releaseCheck = bool("RELEASE_CHECK", d.releaseCheck) && !bool("HOSTED", d.hosted),
            )
        }
    }
}
