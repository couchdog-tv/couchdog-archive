package app.couchdog.archive

import java.time.Clock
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
internal class LostList(private val listed: Listed, private val begun: Begun, private val clock: Clock, source: String) {
    private val name = "lost $source"
    private var before = emptySet<Int>()
    /** What the last read that reached the end had, since this started, unless the Archive refused it some items. */
    private var lastEnd: Set<Int>? = null

    /** Whether it's still finding what it lost: its lists answer `not_ready`. */
    @Volatile var catchingUp = false
        private set

    /** As it starts, with [now] listed; a list read [whole] has lost nothing. */
    fun start(now: Set<Int>, whole: Boolean) {
        before = listed.read()
        catchingUp = !whole && !now.containsAll(before)
        if (catchingUp) begun.since(name) else begun.over(name)
        listing(now)
    }

    /** [now] is what's listed from here on. */
    fun listing(now: Set<Int>) {
        if (!catchingUp) listed.write(now)
    }

    /**
     * Whether [r], which ended with [now], found everything: it reached the end, and has as many as before, or the same as
     * the last read that did, with nothing refused in either. So titles really gone are let go at the second read, however
     * many they are. And so that nothing holds it up for good, any read that reaches the end is enough [LONG_ENOUGH] after
     * the list was lost.
     */
    fun isWhole(r: Reading<*>, now: Set<Int>): Boolean {
        if (!catchingUp) return true
        val sure = now.takeIf { r.reachedTheEnd && r.unreadable.isEmpty() }
        val same = sure != null && sure == lastEnd
        lastEnd = sure
        return r.reachedTheEnd && (now.size >= before.size || same || Duration.between(begun.since(name), clock.instant()) >= LONG_ENOUGH)
    }

    fun caughtUp() {
        catchingUp = false
        begun.over(name)
    }

    companion object {
        /** Longer than an item that failed twice is put off ([Failing]), so each has been asked for again since. */
        val LONG_ENOUGH: Duration = Duration.ofDays(3)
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
