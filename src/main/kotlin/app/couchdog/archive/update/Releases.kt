package app.couchdog.archive.update

import app.couchdog.archive.json
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * The connector's own releases: its update list ([UpdateList], `couchdog-archive.json` on the latest release of [REPO]
 * on GitHub, or the launcher's `LAUNCHER_RELEASES`), read once a day with no account and nothing about the household
 * sent: one anonymous request, saying only that it's this connector and which version (its `User-Agent`). What it last
 * heard is [latest]. Reading fetches nothing else: updating is [SelfUpdate]'s. Off while [enabled] says so
 * (`RELEASE_CHECK=off`).
 */
class Releases(
    private val http: HttpClient,
    /** This version, as people read it. */
    val version: String,
    /**
     * This version's code: a release's from 1; 0 for a build that isn't a release's (from source), which any release is
     * newer than; null when it doesn't know (never said to be behind).
     */
    val code: Int?,
    private val enabled: () -> Boolean = { true },
    private val every: Duration = 24.hours,
    /** The update list's address, when not the repository's latest release's (`LAUNCHER_RELEASES`, a test's). */
    listUrl: String? = null,
) {
    private val listAt: String = listUrl?.takeIf { it.isNotBlank() }?.let { given ->
        given.takeIf { runCatching { java.net.URI(it).let { uri -> uri.scheme in setOf("http", "https") && uri.rawAuthority != null } }.getOrDefault(false) }
            ?: null.also { log.warn("LAUNCHER_RELEASES isn't an http or https address ({}): reading the releases on GitHub", given) }
    } ?: "https://github.com/$REPO/releases/latest/download/$LIST"

    /** Where the update list's paths are: its bundle's `path` is on the list's own host. */
    val base: String = java.net.URI(listAt).let { "${it.scheme}://${it.rawAuthority}" }

    /** How many times the list has been read (or found not published): a later read than one that failed. */
    @Volatile
    var reads: Long = 0
        private set

    /** The update list as last heard, or null before it has (or while none is published). */
    @Volatile
    var latest: UpdateList? = null
        private set

    /** Whether [list]'s release is newer than this one, by code. */
    fun isNewer(list: UpdateList): Boolean = code != null && list.versionCode > code

    sealed interface Heard {
        data class List(val list: UpdateList) : Heard
        data object None : Heard
        data class Failed(val why: String) : Heard
    }

    /** Reads the update list now (an update asked for reads it afresh, whether or not looking is on), keeping it in [latest]. */
    suspend fun read(): Heard = try {
        val response = http.get(listAt) {
            header("User-Agent", USER_AGENT_PREFIX + version)
            header("Accept", "application/json")
        }
        when (response.status) {
            // None yet, or none to be seen: nothing to say.
            HttpStatusCode.NotFound -> Heard.None.also {
                latest = null
                reads++
            }
            HttpStatusCode.OK -> Heard.List(json.decodeFromString(UpdateList.serializer(), response.bodyAsText())).also {
                latest = it.list
                reads++
            }
            else -> Heard.Failed("its releases answered ${response.status.value}")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Heard.Failed(e.message ?: e::class.simpleName.orEmpty())
    }

    /** Looks once, while it's on, saying a newer release in the log. */
    suspend fun look() {
        if (!enabled()) return
        when (val heard = read()) {
            is Heard.List -> if (isNewer(heard.list)) log.info("Internet Archive connector {} is out (this is {})", heard.list.versionName, version)
            Heard.None -> Unit
            is Heard.Failed -> log.info("Couldn't read the connector's releases ({}): reading them again in {}", heard.why, every)
        }
    }

    /** Looks now, then once every [every], while [scope] lasts. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (true) {
            look()
            delay(every)
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(Releases::class.java)
        const val REPO = "couchdog-tv/couchdog-archive"

        /** The update list's name among each release's files. */
        const val LIST = "couchdog-archive.json"
        const val USER_AGENT_PREFIX = "couchdog-archive/"
    }
}
