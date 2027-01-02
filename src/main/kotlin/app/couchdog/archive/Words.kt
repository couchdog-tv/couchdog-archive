package app.couchdog.archive

import java.time.Duration

/**
 * What the connector says of its own problems to the people who read them (Couchdog shows them as they come, on
 * phones, the web and a TV): plain sentences, with no address, exception text or status code. The details go to its log.
 */
object Words {
    const val MOVIES = "movies"
    const val SHOWS = "shows"

    /** After a failed read, where an earlier one found titles. */
    const val STILL_PLAYS = "What was found before still plays."

    /** While [what] ([MOVIES] or [SHOWS]) is read for the first time: how many of the Archive's it has checked, of how many. */
    fun finding(what: String, progress: Pair<Int, Int>?): String =
        "Finding $what." + (progress?.takeIf { it.first > 0 }?.let { (done, of) -> " ${count(done)} of ${count(of)} checked." } ?: "")

    /** "1,200" */
    fun count(n: Int): String = String.format(java.util.Locale.US, "%,d", n)

    /** On its page, under a code about to change: "New code in 2 min". */
    fun newCodeIn(left: Duration): String = "New code in ${maxOf(1, (left.seconds + 59) / 60)} min"

    /** Why a read of the Archive failed, as a sentence: what the person can do about it is nothing, so it says so little. */
    fun readFailed(e: Exception): String = when {
        e is ArchiveException && e.slow -> "The Internet Archive took too long to answer."
        e is ArchiveException && e.noAnswer -> "The Internet Archive didn't answer."
        e is ArchiveException -> "The Internet Archive is having trouble."
        else -> "Something went wrong reading the Internet Archive."
    }

    /** When a failed read is tried again: the time left, or now when it already runs. */
    fun tryingAgain(left: Duration, running: Boolean): String = when {
        running || left <= Duration.ZERO -> "Trying again now."
        left < Duration.ofMinutes(1) -> "Trying again in under a minute."
        else -> "Trying again in ${until(left)}."
    }

    /** What's left of a wait, rounded up: "5 minutes", "3 hours". */
    private fun until(d: Duration): String {
        val minutes = (d.seconds + 59) / 60
        return if (minutes < 120) plural(minutes, "minute") else plural((minutes + 59) / 60, "hour")
    }

    /** A background job that failed in a way nobody expected, and when it tries again. */
    fun jobFailed(job: String, again: Duration): String {
        val what = if (job == "delivering events") "The connector couldn't send its events to Couchdog." else "Something went wrong in the connector."
        return "$what Trying again ${if (again < Duration.ofMinutes(1)) "in a moment" else "in " + wait(again)}."
    }

    /** "5 minutes", "1 minute", "2 hours": the wait as a person says it. */
    fun wait(d: Duration): String {
        val minutes = maxOf(1, d.toMinutes())
        return when {
            minutes < 60 -> plural(minutes, "minute")
            minutes % 60 == 0L -> plural(minutes / 60, "hour")
            else -> plural(minutes, "minute")
        }
    }

    private fun plural(n: Long, unit: String) = if (n == 1L) "1 $unit" else "$n ${unit}s"
}
