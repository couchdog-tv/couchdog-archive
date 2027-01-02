package app.couchdog.archive

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/** A state file the connector can't start without, and can't use: startup stops with [message]. */
class StateException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The connector's data folder (`DATA_DIR`): its instance, pairings, title ids, the catalogue last read and a cache of
 * the Archive's metadata. Every file is written whole to a file beside it, flushed to the disk, and then moved into
 * place, so a crash never leaves half of one.
 */
open class DataDir(val root: Path) {
    init {
        Files.createDirectories(root)
    }

    fun path(name: String): Path = root.resolve(name)

    fun exists(name: String): Boolean = Files.isRegularFile(path(name))

    /** What's in [name], if it's there; stops startup if it isn't text. What can be done without is read with [readOr]. */
    fun read(name: String): String? = path(name).takeIf { Files.isRegularFile(it) }?.let {
        try {
            Files.readString(it)
        } catch (e: CharacterCodingException) {
            throw StateException("$name in $root can't be read, as it isn't text. Restore it from a backup.", e)
        }
    }

    /** [name] as [parse] reads it, if it's there; where that fails, as damaged or not even text, [damaged] hears why and it's as if it weren't there. */
    fun <T : Any> readOr(name: String, damaged: (Throwable) -> Unit, parse: (String) -> T): T? =
        runCatching { read(name)?.let(parse) }.onFailure(damaged).getOrNull()

    /** Writes [name] whole; [private] files (pairings, with their tokens) are made readable by their owner alone where the OS allows. */
    open fun write(name: String, text: String, private: Boolean = false) {
        val target = path(name)
        Files.createDirectories(target.parent)
        val temporary = target.resolveSibling("${target.fileName}.writing")
        Files.deleteIfExists(temporary)
        Files.createFile(temporary)
        if (private) ownerOnly(temporary)
        FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
            val bytes = ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
        try {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        /** Read and write for the file's owner alone: POSIX permissions, or on Windows an ACL naming only the owner. */
        fun ownerOnly(file: Path) {
            runCatching {
                val posix = Files.getFileAttributeView(file, PosixFileAttributeView::class.java)
                if (posix != null) {
                    posix.setPermissions(PosixFilePermissions.fromString("rw-------"))
                    return
                }
                val acl = Files.getFileAttributeView(file, AclFileAttributeView::class.java) ?: return
                val entry = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(acl.owner)
                    .setPermissions(AclEntryPermission.entries.toSet())
                    .build()
                acl.acl = listOf(entry)
            }
        }

        /** Whether [file] is readable by its owner alone, as [ownerOnly] leaves it. */
        fun isOwnerOnly(file: Path): Boolean {
            val posix = Files.getFileAttributeView(file, PosixFileAttributeView::class.java)
            if (posix != null) return PosixFilePermissions.toString(posix.readAttributes().permissions()) == "rw-------"
            val acl = Files.getFileAttributeView(file, AclFileAttributeView::class.java) ?: return false
            return acl.acl.map { it.principal() } == listOf(acl.owner)
        }
    }
}
