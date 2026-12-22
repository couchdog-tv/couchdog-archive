package app.couchdog.archive

import java.time.Duration

/**
 * What the connector says of its own problems to the people who read them (Couchdog shows them as they come, on
 * phones, the web and a TV): plain sentences, with no address, exception text or status code. The details go to its log.
 */
object Words {
    /** Why a read of the Archive failed, as a sentence: what the person can do about it is nothing, so it says so little. */
    fun readFailed(e: Exception): String = when {
        e is ArchiveException && e.noAnswer -> "The Internet Archive didn't answer."
        e is ArchiveException -> "The Internet Archive is having trouble right now."
        else -> "The connector couldn't save what it read."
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
