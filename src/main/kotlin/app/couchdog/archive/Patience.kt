package app.couchdog.archive

import org.slf4j.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.Serializable

/**
 * How long one read puts up with an Archive in trouble: at most [limit] of waiting, added up over its requests (for
 * answers that didn't come, and before asking again), and [GIVE_UP_AFTER] failures in a row, of whatever kind.
 */
class Patience(private val limit: Duration = LIMIT) {
    private var waited: Duration = Duration.ZERO

    /** Failures since something was last read, from the Archive or the cache, with the last of them. */
    @get:Synchronized var inARow = 0
        private set
    @get:Synchronized var last: ArchiveException? = null
        private set

    /** No more waiting: the read ends here, and the next goes on from there. */
    val out: Boolean @Synchronized get() = waited >= limit || inARow >= GIVE_UP_AFTER
    val waitedEnough: Boolean @Synchronized get() = waited >= limit

    /** Counts [time] as waited, unless it would pass the limit: then it's used up, and `false`. */
    @Synchronized fun wait(time: Duration): Boolean {
        val fits = waited + time < limit
        waited = if (fits) waited + time else limit
        return fits
    }

    @Synchronized fun answered() { inARow = 0 }

    @Synchronized fun failed(e: ArchiveException) { inARow++; last = e }

    companion object {
        val LIMIT: Duration = Duration.ofMinutes(30)
        const val GIVE_UP_AFTER = 6
    }
}

/**
 * The items whose last request failed, kept in [file]. A read asks for them last, so they hold nothing else up, and one
 * that goes on failing is put off: 2 days, then 4, then 7.
 */
internal class Failing(private val data: DataDir, private val file: String, private val clock: Clock, private val log: Logger) {
    @Serializable
    private class Failed(val times: Int, val until: String)

    private val items: MutableMap<String, Failed> = data.read(file)?.let { text ->
        runCatching { json.decodeFromString<Map<String, Failed>>(text).toMutableMap() }.getOrElse {
            log.warn("$file can't be read (${it.message}): starting it afresh")
            null
        }
    } ?: mutableMapOf()
    private var changed = false

    operator fun contains(identifier: String) = identifier in items

    /** Whether [identifier] is put off for now. */
    fun putOff(identifier: String): Boolean =
        items[identifier]?.let { runCatching { Instant.parse(it.until) }.getOrNull() }?.isAfter(clock.instant()) == true

    fun failed(identifier: String) {
        val times = (items[identifier]?.times ?: 0) + 1
        val wait = if (times == 1) Duration.ZERO else Duration.ofDays(minOf(1L shl (times - 1).coerceAtMost(3), 7))
        items[identifier] = Failed(times, clock.instant().plus(wait).wire())
        changed = true
        if (times > 1) log.info("$identifier couldn't be read $times times: not asked for again for ${wait.toDays()} days")
    }

    fun answered(identifier: String) {
        if (items.remove(identifier) != null) changed = true
    }

    /** Forgets the items not in [seen]: the search no longer gives them. */
    fun keepOnly(seen: Set<String>) {
        if (items.keys.retainAll(seen)) changed = true
    }

    fun save() {
        if (!changed) return
        runCatching { data.write(file, json.encodeToString(items.toMap())) }
            .onSuccess { changed = false }
            .onFailure { log.error("Couldn't save $file", it) }
    }
}
