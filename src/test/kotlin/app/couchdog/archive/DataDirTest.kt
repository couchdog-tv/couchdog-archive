package app.couchdog.archive

import java.nio.file.Files
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals

class DataDirTest {
    @Test
    fun `private files are for their owner alone`() {
        val data = DataDir(tempDataDir())
        data.write("secret.json", "{}", private = true)
        val file = data.path("secret.json")
        assertEquals("{}", data.read("secret.json"))
        val posix = Files.getFileAttributeView(file, PosixFileAttributeView::class.java)
        if (posix != null) {
            assertEquals("rw-------", PosixFilePermissions.toString(posix.readAttributes().permissions()))
        } else {
            val acl = Files.getFileAttributeView(file, AclFileAttributeView::class.java)
            assertEquals(listOf(acl.owner), acl.acl.map { it.principal() })
        }
    }
}
