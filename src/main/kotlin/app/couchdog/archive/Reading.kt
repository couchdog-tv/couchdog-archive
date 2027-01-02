package app.couchdog.archive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.slf4j.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * One read of the Archive: what it has looked at and found ([groups], by IMDb id), and where in the search it is. A read
 * the Archive cut off is kept, and the next one goes on from there ([ArchiveReader.goesOn]).
 */
internal class Reading<G : Any>(
    val started: Instant,
    /** The files and titles marked gone that this read acts on: marks made while it runs wait for the next. */
    val dead: Set<String>,
    val hidden: Set<Int>,
) {
    val groups = linkedMapOf<String, MutableList<G>>()
    /** The IMDb ids found, or found more of, since this read last listed what it found; and those it has listed itself. */
    val grown = linkedSetOf<String>()
    val listed = mutableSetOf<String>()
    var listedAt: Instant = started
    val seen = mutableSetOf<String>()
    /** Items not read: not left out, but asked for again at the end, when the read goes on, or at the next one. */
    val unreadable = mutableSetOf<String>()
    /** Those of them this read asked for, not put off from before. */
    val failed = mutableSetOf<String>()
    /** Items asked for, each counted once. */
    val asked = mutableSetOf<String>()
    val reasons = mutableMapOf<String, Int>()
    var lookedAt = 0
    /** How many rows the search has in all, once it has said. */
    var total: Long? = null
    /** How many it has given, of the pages looked at to their end. */
    var rows = 0L
    val metadataRead: Int get() = asked.size
    /** Rows it's done with: how far it has got. */
    val done: Int get() = lookedAt - unreadable.size
    var qualified = 0
    /** The search's page it's on. */
    var cursor: String? = null
    /** Whether the search ran out of rows before a cap: a short answer could make it end early. */
    var ranOut = false
    /** Whether it ended without having seen it all ([ArchiveReader.cutShort]): the next read starts again. */
    var short = false

    /** How many items were left out, by why, with those that couldn't be read. */
    fun leftOut(): Map<String, Int> = if (unreadable.isEmpty()) reasons else reasons + ("unreadable" to unreadable.size)
}

/**
 * Walks a [Reading] through the Archive, for the films and the shows alike: the rows of [query] (or the checked list,
 * [listed]), then the metadata of each item whose row has a shareable licence, at most two at once, each given to [judge].
 */
internal class ArchiveReader<G : Any>(
    private val archive: Archive,
    private val log: Logger,
    private val query: String,
    private val sort: String?,
    /** The checked list's identifiers: read in place of the search, with no cap. */
    private val listed: Collection<String>?,
    /** At most this many rows of the search looked at, and this many titles. */
    private val maxRows: Int,
    private val maxTitles: Int,
    /** Why each item was left out, so each is logged once (again only if the reason changes). */
    private val leftOut: MutableMap<String, String>,
    private val failing: Failing,
    private val clock: Clock,
    private val onProgress: (Pair<Int, Int>) -> Unit,
    /** Told every [LIST_EVERY] while a read goes on finding titles, so they needn't wait for its end. */
    private val onFound: (Reading<G>) -> Unit,
    /** The IMDb id an item is listed under, and what's kept of it; `null` once it has said why it's left out. */
    private val judge: suspend (Reading<G>, ArchiveItem) -> Pair<String, G>?,
) {
    /** How far [r] has got: the rows it has looked at, of the most it will. */
    fun progress(r: Reading<G>): Pair<Int, Int> =
        r.lookedAt to (listed?.size ?: minOf(maxRows.toLong(), r.total ?: Long.MAX_VALUE).toInt().coerceAtLeast(r.lookedAt))

    fun leaveOut(r: Reading<G>, identifier: String, reason: String, kind: String) {
        r.reasons.merge(kind, 1, Int::plus)
        if (leftOut[identifier] != reason) {
            leftOut[identifier] = reason
            log.info("Left out $identifier: $reason")
        }
    }

    /** Reads on from where [r] is, to its end; an [ArchiveException] leaves [r] where it got to. */
    suspend fun read(r: Reading<G>) {
        val patience = Patience()
        // Those waiting from before: asked for again only once everything new has been.
        val before = r.unreadable.toSet()
        try {
            if (listed != null) {
                // Only the checked list, read by identifier: no search, so nothing else is looked at.
                look(r, listed.map { it to null }, patience)
            } else while (!full(r)) {
                val page = archive.scrape(query, sort, listOf("licenseurl"), PAGE, r.cursor, nonce = r.started.wire(), patience)
                page.total?.let { r.total = maxOf(it, r.total ?: 0) }
                look(r, page.rows.mapNotNull { row -> row.rowString("identifier")?.let { it to row } }, patience)
                r.rows += page.rows.size
                val next = page.cursor
                if (next == null) {
                    r.ranOut = !full(r)
                    break
                }
                // The same cursor again would read the same page again: the answer can't be trusted.
                if (next == r.cursor) throw ArchiveException("the Archive's search gave the same page twice; keeping what was read before", soon = false)
                r.cursor = next
            }
            askAgain(r, r.unreadable.filter { (it in before || it !in r.failed) && !failing.putOff(it) })
            if (r.failed.isNotEmpty() && r.failed.size * 2 > r.metadataRead) {
                throw ArchiveException("couldn't read ${r.failed.size} of the ${r.metadataRead} items it looked at")
            }
            if (r.ranOut || listed != null) failing.keepOnly(r.seen)
            furthest = 0
        } finally {
            failing.save()
        }
    }

    /**
     * Asks again for [identifiers], which failed before: they may never answer, so however many do fail, the read still
     * ends well, with patience of their own.
     */
    private suspend fun askAgain(r: Reading<G>, identifiers: List<String>) {
        val patience = Patience()
        for (batch in identifiers.chunked(Archive.MAX_AT_ONCE)) {
            if (patience.out) return log.info("The items that couldn't be read before still can't: the rest of them wait for the next read")
            r.unreadable -= batch.toSet()
            r.failed -= batch.toSet()
            items(r, batch, patience)
        }
    }

    /**
     * Whether the next read goes on with [r], which ended with [e] and had [before] rows done when it began, instead of
     * starting again: when the Archive is in trouble, or this read got further. What it refused may be refused for good.
     */
    fun goesOn(r: Reading<G>, e: Exception, before: Int): Boolean = e is ArchiveException && e.soon && !r.short && (e.passing || r.done > before)

    /** The most rows any read has been done with since one last got to the end. */
    private var furthest = 0

    /**
     * Whether [r], cut off, got past where any read has since one last got to the end. One that started again only to stop
     * at the same place didn't, so a page that's always refused is asked for less and less often.
     */
    fun gotFurther(r: Reading<G>): Boolean = (!r.short && r.done > furthest).also { if (it) furthest = r.done }

    /**
     * Why [r], read to its end, can't be taken for everything by a connector that lost its list, which has nothing to keep
     * the rest from; `null` when it can. [before] are the ids listed the last time it was known, [now] those it would list.
     * It's short when many of those are missing and it ran out of rows, or couldn't read some items; or when the search
     * gave fewer rows than it says it has. The checked list is read by identifier, so it can't be short.
     */
    fun cutShort(r: Reading<G>, before: Collection<Int>, now: Set<Int>): String? {
        if (listed != null) return null
        val missing = before.count { it !in now }
        val total = r.total
        return when {
            (r.ranOut || r.unreadable.isNotEmpty()) && missing > before.size * Catalogue.MAX_DROPPED ->
                "the read found ${now.size} titles, without $missing of the ${before.size} listed before the list was lost"
            r.ranOut && (now.isEmpty() || total == null || r.rows < total - total / 100) ->
                "the Archive's search ended after ${r.rows} rows, of ${total ?: "an unknown number"}, and the list from before was lost"
            else -> null
        }?.also { r.short = true }
    }

    private fun full(r: Reading<G>) = listed == null && (r.groups.size >= maxTitles || r.lookedAt >= maxRows)

    /** Looks at the rows it hasn't yet; an item without a row (the checked list's) has no licence to check first. */
    private suspend fun look(r: Reading<G>, rows: List<Pair<String, kotlinx.serialization.json.JsonObject?>>, patience: Patience) {
        val pending = mutableListOf<String>()
        for ((identifier, row) in rows) {
            if (full(r)) break
            if (!r.seen.add(identifier)) continue
            r.lookedAt++
            onProgress(progress(r))
            // The licence as the search knows it spares reading items that can't qualify; the item's own metadata is checked again.
            val licence = row?.rowString("licenseurl")
            if (row != null && !Rights.shareable(licence)) {
                leaveOut(r, identifier, Rights.whyNot(licence), "rights")
                continue
            }
            // One that failed the last time waits for the end.
            if (identifier in failing) {
                r.unreadable += identifier
                continue
            }
            pending += identifier
            if (pending.size == Archive.MAX_AT_ONCE) itemsOrStop(r, pending.toList(), patience).also { pending.clear() }
        }
        if (pending.isNotEmpty()) itemsOrStop(r, pending, patience)
    }

    /** [items], ending the read once the Archive is in trouble rather than some items: the rest wait for the next read. */
    private suspend fun itemsOrStop(r: Reading<G>, identifiers: List<String>, patience: Patience) {
        items(r, identifiers, patience)
        if (!patience.out) return
        val last = patience.last
        val why = if (patience.waitedEnough) "the Internet Archive kept it waiting too long" else "the Internet Archive failed ${patience.inARow} requests in a row"
        throw ArchiveException("$why (${last?.message})", last, noAnswer = last?.noAnswer == true, slow = last?.slow == true, passing = true)
    }

    /** Reads the metadata of [identifiers], at once, and keeps what qualifies. */
    private suspend fun items(r: Reading<G>, identifiers: List<String>, patience: Patience) {
        val read = coroutineScope {
            identifiers.map { identifier ->
                async {
                    identifier to try {
                        Result.success(archive.item(identifier, fresh = r.dead.any { it.startsWith("$identifier/") }, patience = patience))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ArchiveException) {
                        Result.failure(e)
                    }
                }
            }.awaitAll()
        }
        for ((identifier, result) in read) {
            r.asked += identifier
            val item = result.onSuccess { failing.answered(identifier) }.getOrElse {
                r.unreadable += identifier
                r.failed += identifier
                // Cut short by a read out of patience, it says nothing of the item.
                if (!patience.waitedEnough) failing.failed(identifier)
                log.warn("Couldn't read $identifier: ${it.message}")
                continue
            }
            if (item == null) {
                leaveOut(r, identifier, "the Archive has no metadata for it", "no metadata")
                continue
            }
            val (imdb, kept) = try {
                judge(r, item)
            } catch (e: WikidataException) {
                // Any doubt is a no: not listed this time, and asked again at the next read.
                r.unreadable += identifier
                r.failed += identifier
                log.warn("Couldn't name $identifier: ${e.message}")
                null
            } ?: continue
            r.qualified++
            leftOut.remove(identifier)
            if (imdb !in r.groups && listed == null && r.groups.size >= maxTitles) continue
            r.groups.getOrPut(imdb) { mutableListOf() } += kept
            r.grown += imdb
        }
        if (r.grown.isNotEmpty() && Duration.between(r.listedAt, clock.instant()) >= LIST_EVERY) onFound(r)
    }

    companion object {
        private const val PAGE = 500
        /** How often a read lists what it has found so far: each time, Couchdog reads the new titles. */
        val LIST_EVERY: Duration = Duration.ofSeconds(20)
    }
}

/** Whether a read cut off is still worth going on with at [now]: not past [every], when everything is read afresh. */
internal fun Reading<*>.young(now: Instant, every: Duration): Boolean = Duration.between(started, now) < every
