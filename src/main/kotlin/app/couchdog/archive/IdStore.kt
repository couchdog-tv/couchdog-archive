package app.couchdog.archive

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Stable ids kept in the data folder by a key (a show's IMDb id, an episode's IMDb id, season and number): each key
 * keeps its id for good, and an id is never given to another key, even after its own went.
 */
class IdStore(private val data: DataDir, private val file: String) {
    @Serializable
    class Assigned(val id: Int, val addedAt: String)

    @Serializable
    private class IdFile(val next: Int = 1, val ids: Map<String, Assigned> = emptyMap())

    private var state: IdFile = data.read(file)?.let { text ->
        runCatching { json.decodeFromString<IdFile>(text) }.getOrElse {
            throw StateException("$file in ${data.root} can't be read (${it.message}). Restore it from a backup: without it, ids can't be kept.", it)
        }
    } ?: IdFile()

    val exists: Boolean get() = data.exists(file)

    /** Writes the file from the first start, so that one missing later was lost ([lostTitles]). */
    fun begin() {
        if (!exists) data.write(file, json.encodeToString(state))
    }

    /** Every id it has given. */
    val given: Collection<Int> get() = state.ids.values.map { it.id }

    /** Makes sure the next id is past [known], ids met elsewhere (a catalogue whose ids file was lost). */
    fun past(known: Collection<Int>) {
        val next = maxOf(state.next, (state.ids.values.maxOfOrNull { it.id } ?: 0) + 1, (known.maxOrNull() ?: 0) + 1)
        if (next != state.next) state = IdFile(next, state.ids)
    }

    private var pending = false

    /** [key]'s id, given now (at [at]) when it has none; saved by [save]. */
    fun idOf(key: String, at: Instant): Assigned = state.ids[key] ?: Assigned(state.next, at.wire()).also {
        check(state.next < Int.MAX_VALUE) { "No ids left in $file" }
        state = IdFile(state.next + 1, state.ids + (key to it))
        pending = true
    }

    /** Writes the ids given since the last save. */
    fun save() {
        if (!pending) return
        data.write(file, json.encodeToString(state))
        pending = false
    }
}

/**
 * Whether titles listed before were lost from [listed], what a connector never read to the end starts with: it has given
 * ids ([given]) to titles that aren't there, or its [idsFile] is gone too while a Couchdog is paired.
 */
internal fun lostTitles(data: DataDir, idsFile: String, given: Collection<Int>, listed: Collection<Int>): Boolean =
    (given - listed.toSet()).isNotEmpty() || (!data.exists(idsFile) && data.exists(Pairings.FILE))
