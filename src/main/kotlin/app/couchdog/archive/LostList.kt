package app.couchdog.archive

import java.time.Duration
import java.time.Instant

/** The ids a source last listed, kept apart from its list: [Pairings] keeps them with the Couchdogs that have them. */
interface Listed {
    /** Empty when no Couchdog is paired, as none can lose a title. */
    fun read(): Set<Int>
    fun write(ids: Set<Int>)
}

/** Kept no longer than it runs. */
internal class NotKept : Listed {
    private var ids = emptySet<Int>()
    override fun read() = ids
    override fun write(ids: Set<Int>) {
        this.ids = ids
    }
}

/**
 * Keeps a source that lost its list from giving a paired Couchdog what it has found again as the whole, or Couchdog would
 * take the rest for gone. What's lost is only what was listed before ([listed]) and isn't there as it starts.
 */
internal class LostList(private val listed: Listed) {
    private var before = emptySet<Int>()
    /** What the last read that reached the end had, since this started; since when they've all had that; and whether it couldn't read some items. */
    private var lastEnd: Set<Int>? = null
    private var since: Instant = Instant.MIN
    private var missedSome = false

    /** Whether it's still finding what it lost: its lists answer `not_ready`. */
    @Volatile var catchingUp = false
        private set

    /** As it starts, with [now] listed; a list read [whole] has lost nothing. */
    fun start(now: Set<Int>, whole: Boolean) {
        before = listed.read()
        catchingUp = !whole && !now.containsAll(before)
        listing(now)
    }

    /** [now] is what's listed from here on. */
    fun listing(now: Set<Int>) {
        if (!catchingUp) listed.write(now)
    }

    /**
     * Whether [r], which ended with [now], found everything: it reached the end, and has as many as before, or the same as
     * the last read that did. So titles really gone are let go at the second read, however many they are. Where the
     * Archive refused some items, both may be missing the same ones: then only once they've had the same for [REFUSED_FOR].
     */
    fun isWhole(r: Reading<*>, now: Set<Int>): Boolean {
        if (!catchingUp) return true
        if (!r.reachedTheEnd) {
            lastEnd = null
            return false
        }
        val same = now == lastEnd
        val missed = missedSome || r.unreadable.isNotEmpty()
        if (!same) since = r.started
        lastEnd = now
        missedSome = r.unreadable.isNotEmpty()
        return now.size >= before.size || same && (!missed || Duration.between(since, r.started) >= REFUSED_FOR)
    }

    fun caughtUp() {
        catchingUp = false
    }

    companion object {
        /** Longer than an item that failed twice is put off ([Failing]), so each has been asked for again since. */
        val REFUSED_FOR: Duration = Duration.ofDays(3)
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
