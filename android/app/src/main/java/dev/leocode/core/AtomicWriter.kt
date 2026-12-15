package dev.leocode.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Crash-safe replacement for workspace files.
 *
 * The bytes go to a unique temp file in the target's own directory, are fsynced,
 * and the temp file is then renamed over the target in one step. A reader sees
 * either the old file or the new one, never a truncated file; a failed write
 * leaves the old target intact and removes the temp file. The caller owns
 * directory creation: a missing parent is an error, never a silent mkdir.
 *
 * The temp file is a new inode, so the target's POSIX mode is copied onto it
 * before the move: saving an executable script keeps `+x`, and a `600` file stays
 * `600` (S-07).
 *
 * The rename is made durable by syncing the parent directory after the move
 * (S-15). That step is best effort: a mount that refuses to open a directory
 * leaves the file's own bytes synced and the rename atomic, but a power loss
 * could then lose the renamed entry.
 */
object AtomicWriter {

    /** Suffix of the unique temp file written next to the target. */
    const val TEMP_SUFFIX = ".tmp"

    /** Canonical lowercase UUID shape, so the matchers cannot over-claim other tools' files. */
    private const val UUID_PATTERN =
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

    private val TEMP_NAME = Regex("""^\.(.+)\.$UUID_PATTERN\.tmp$""")
    private val RENAME_ASIDE = Regex("""^\.(.+)\.$UUID_PATTERN\.rename$""")

    /**
     * Name of the temp file [write] uses for [targetName]. One producer, so the
     * matcher below and the startup sweep cannot drift from it (S-16).
     */
    fun tempName(targetName: String, uuid: UUID = UUID.randomUUID()): String =
        ".$targetName.$uuid$TEMP_SUFFIX"

    /**
     * Name of the intermediate entry `fs.rename` uses for a case-only rename, so
     * the listing and the producer share one definition (S-16).
     */
    fun renameAsideName(targetName: String, uuid: UUID = UUID.randomUUID()): String =
        ".$targetName.$uuid.rename"

    /**
     * True for a name [write] could have left behind after a crash. Only safe to
     * delete when a later write replaced the target: the temp then holds an
     * older attempt, never the newest bytes.
     */
    fun isTempName(name: String): Boolean = TEMP_NAME.matches(name)

    /** True for a crashed case-only rename's intermediate entry. */
    fun isRenameAside(name: String): Boolean = RENAME_ASIDE.matches(name)

    /** Original file name encoded in a temp name, or null when [name] is not one. */
    fun tempTargetName(name: String): String? =
        TEMP_NAME.matchEntire(name)?.groupValues?.get(1)

    /** Original file name encoded in a rename aside, or null when it is not one. */
    fun renameAsideTargetName(name: String): String? =
        RENAME_ASIDE.matchEntire(name)?.groupValues?.get(1)

    /**
     * Writes [bytes] to [target], replacing any existing file atomically.
     *
     * [syncDirectory] is injectable so tests can observe that the parent is
     * synced after the rename; the default is a best-effort directory fsync.
     */
    fun write(
        target: File,
        bytes: ByteArray,
        syncDirectory: (File) -> Unit = ::defaultSyncDirectory
    ) {
        val destination = target.absoluteFile
        val parent = destination.parentFile
            ?: throw IOException("no parent directory for ${target.path}")
        if (!parent.isDirectory) {
            throw IOException("parent directory does not exist: ${parent.path}")
        }

        // Unique per writer: concurrent writes to the same target never share a temp path.
        val tmp = File(parent, tempName(destination.name))
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            copyPermissions(destination, tmp)
            moveReplacing(tmp, destination)
            syncParent(parent, syncDirectory)
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    /**
     * Best effort: a mount that refuses a directory fsync must not fail a write
     * whose bytes are already on disk. A closed-by-interrupt failure also clears
     * the thread's interrupt flag, so restore it for the caller.
     */
    private fun syncParent(parent: File, syncDirectory: (File) -> Unit) {
        try {
            syncDirectory(parent)
        } catch (e: Exception) {
            if (e is ClosedByInterruptException) Thread.currentThread().interrupt()
        }
    }

    /**
     * Makes the rename durable by fsyncing the directory that now holds the
     * entry. A filesystem that refuses to open a directory for reading (some
     * FUSE mounts) still keeps the process-crash guarantee.
     *
     * Public so the gate-9 device test can prove the call works on Android's
     * filesystems; [write] is the production entry point.
     */
    fun syncDirectoryNow(dir: File) {
        defaultSyncDirectory(dir)
    }

    private fun defaultSyncDirectory(dir: File) {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    /**
     * Copies the target's POSIX mode onto [tmp] so the replacement keeps `+x` and
     * restrictive modes. Best effort: a filesystem without POSIX modes (FAT, some
     * FUSE mounts) keeps the default rather than failing the write.
     */
    private fun copyPermissions(target: File, tmp: File) {
        try {
            if (!Files.isRegularFile(target.toPath())) return
            Files.setPosixFilePermissions(tmp.toPath(), Files.getPosixFilePermissions(target.toPath()))
        } catch (e: UnsupportedOperationException) {
            // No POSIX permissions here; nothing to preserve.
        }
    }

    private fun moveReplacing(tmp: File, target: File) {
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: AtomicMoveNotSupportedException) {
            // Some filesystems cannot rename atomically; replace in one call anyway.
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
