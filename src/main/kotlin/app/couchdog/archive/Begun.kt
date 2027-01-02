package app.couchdog.archive

import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant

/**
 * When what's still going on began, by its name, in [FILE]: counted from there, a restart doesn't start it again. A full
 * disk stops nothing: it's kept as long as this runs, and saved once it can be ([saveIfDirty]).
 */
class Begun(private val data: DataDir, private val clock: Clock) {
    private val log = LoggerFactory.getLogger("begun")
    private val times: MutableMap<String, Instant> = data.read(FILE)?.let { text ->
        runCatching { json.decodeFromString<Map<String, String>>(text).mapValues { Instant.parse(it.value) }.toMutableMap() }.getOrElse {
            log.warn("$FILE can't be read (${it.message}): starting it afresh")
            null
        }
    } ?: mutableMapOf()
    private var dirty = false

    /** When [name] began: now, unless it's known already. One after now, from a clock that was wrong, is now too. */
    @Synchronized fun since(name: String): Instant {
        val now = clock.instant()
        times[name]?.takeIf { !it.isAfter(now) }?.let { return it }
        times[name] = now
        dirty = true
        saveIfDirty()
        return now
    }

    /** When [name] began, for one that only looks: now, if it ended meanwhile. */
    @Synchronized fun began(name: String): Instant = clock.instant().let { now -> times[name]?.takeIf { !it.isAfter(now) } ?: now }

    /** [name] is over. */
    @Synchronized fun over(name: String) {
        if (times.remove(name) == null) return
        dirty = true
        saveIfDirty()
    }

    @Synchronized fun saveIfDirty() {
        if (!dirty) return
        runCatching { data.write(FILE, json.encodeToString(times.mapValues { it.value.toString() })) }
            .onSuccess { dirty = false }
            .onFailure { log.warn("Couldn't save $FILE: ${it.message}") }
    }

    companion object {
        const val FILE = "begun.json"
    }
}
