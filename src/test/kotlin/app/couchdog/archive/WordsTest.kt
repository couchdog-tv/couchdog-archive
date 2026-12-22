package app.couchdog.archive

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

class WordsTest {
    @Test
    fun `a read the Archive didn't answer says so, in plain words`() {
        assertEquals("The Internet Archive didn't answer.", Words.readFailed(ArchiveException("can't reach the Internet Archive (timeout)", null, noAnswer = true)))
    }

    @Test
    fun `a read the Archive answered badly says it's having trouble, without the status`() {
        assertEquals("The Internet Archive is having trouble right now.", Words.readFailed(ArchiveException("the Internet Archive answered 503 for https://archive.org/x")))
    }

    @Test
    fun `a read that couldn't be saved says that, without the exception's words`() {
        assertEquals("The connector couldn't save what it read.", Words.readFailed(java.io.IOException("No space left on device")))
    }

    @Test
    fun `a job that failed says what and when it tries again`() {
        assertEquals("The connector couldn't send its events to Couchdog. Trying again in a moment.", Words.jobFailed("delivering events", Duration.ofSeconds(5)))
        assertEquals("Something went wrong in the connector. Trying again in 1 minute.", Words.jobFailed("housekeeping", Duration.ofMinutes(1)))
    }

    @Test
    fun `a wait is said as a person says it`() {
        assertEquals("5 minutes", Words.wait(Duration.ofMinutes(5)))
        assertEquals("1 minute", Words.wait(Duration.ofSeconds(20)))
        assertEquals("2 hours", Words.wait(Duration.ofHours(2)))
        assertEquals("90 minutes", Words.wait(Duration.ofMinutes(90)))
    }
}
