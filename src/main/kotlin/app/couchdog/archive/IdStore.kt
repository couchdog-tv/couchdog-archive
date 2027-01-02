package app.couchdog.archive

import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant

/**
 * Stable ids kept in the data folder by a key (a show's IMDb id, an episode's IMDb id, season and number): each key
 * keeps its id for good, and an id is never given to another key, even after its own went.
 */
class IdStore(private val data: DataDir, private val file: String) {
    @Serializable
    class Assigned(val id: Int, val addedAt: String)

    @Serializable
    private data class IdFile(val next: Int = 1, val ids: Map<String, Assigned> = emptyMap(), val listed: Set<Int>? = null)

    private var state: IdFile = data.read(file)?.let { text ->
        runCatching { json.decodeFromString<IdFile>(text) }.getOrElse {
            throw StateException("$file in ${data.root} can't be read (${it.message}). Restore it from a backup: without it, ids can't be kept.", it)
        }
    } ?: IdFile()

    val exists: Boolean get() = data.exists(file)

    /** The ids the last whole read listed: what a list lost later had in it. Saved by [save]. */
    var listed: Set<Int>?
        get() = state.listed
        set(ids) {
            if (ids == state.listed) return
            state = state.copy(listed = ids)
            pending = true
        }

    /** Writes the file from the first start, so that one missing later was lost ([lostTitles]). */
    fun begin(now: Instant) {
        if (exists) return
        state = state.copy(next = maxOf(state.next, firstId(data, file, now)))
        data.write(file, json.encodeToString(state))
    }

    /** Every id it has given. */
    val given: Collection<Int> get() = state.ids.values.map { it.id }

    /** Makes sure the next id is past [known], ids met elsewhere (a catalogue whose ids file was lost). */
    fun past(known: Collection<Int>) {
        val next = maxOf(state.next, (state.ids.values.maxOfOrNull { it.id } ?: 0) + 1, (known.maxOrNull() ?: 0) + 1)
        if (next != state.next) state = state.copy(next = next)
    }

    private var pending = false

    /** [key]'s id, given now (at [at]) when it has none; saved by [save]. */
    fun idOf(key: String, at: Instant): Assigned = state.ids[key] ?: Assigned(state.next, at.wire()).also {
        check(state.next < Int.MAX_VALUE) { "No ids left in $file" }
        state = state.copy(next = state.next + 1, ids = state.ids + (key to it))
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
 * The first id to give when there's no [idsFile]: 1, unless a Couchdog is paired, which may know titles by ids that were
 * lost. Then it's far past any given before, and by the clock, so past those of an earlier loss too: an id never comes to
 * mean another title.
 */
internal fun firstId(data: DataDir, idsFile: String, now: Instant): Int =
    if (data.exists(idsFile) || !data.exists(Pairings.FILE)) 1
    else (1_000_000 + Duration.between(IDS_AFTER_A_LOSS_SINCE, now).seconds.coerceAtLeast(0)).coerceAtMost(Int.MAX_VALUE / 2L).toInt()

private val IDS_AFTER_A_LOSS_SINCE: Instant = Instant.parse("2025-01-01T00:00:00Z")

/**
 * Whether titles listed before were lost from [listed], what a connector never read to the end starts with: it has given
 * ids ([given]) to titles that aren't there, or its [idsFile] is gone too while a Couchdog is paired.
 */
internal fun lostTitles(data: DataDir, idsFile: String, given: Collection<Int>, listed: Collection<Int>): Boolean =
    (given - listed.toSet()).isNotEmpty() || (!data.exists(idsFile) && data.exists(Pairings.FILE))
