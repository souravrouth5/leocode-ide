package dev.leocode.core

import java.io.File

/**
 * Records the pid, `/proc` start time and boot id of a child process group
 * (Task 10).
 *
 * A pid alone is not enough to identify an orphan: Android reuses pids, so a
 * stale file could otherwise kill an unrelated process. The start time (field 22
 * of `/proc/<pid>/stat`) makes the identity stable across pid reuse, and the boot
 * id makes it stable across a reboot, where pids restart and a recorded group id
 * may belong to an unrelated process (L-06).
 */
class PidFileStore(
    private val dir: File,
    private val bootId: () -> String? = ProcessStartTime::bootId,
    private val log: (String) -> Unit = {}
) {

    data class Record(
        val id: String,
        val pid: Int,
        val startTime: Long,
        val kind: String,
        val bootId: String?
    )

    fun write(id: String, pid: Int, kind: String) {
        if (pid <= 1) return
        // Never record an unknown start time: a zero cannot prove identity and
        // would let pid reuse target an unrelated process later (L-07).
        val start = ProcessStartTime.read(pid) ?: run {
            log("pidfile $id skipped: no /proc start time")
            return
        }
        // Fail closed without a boot id: a record that cannot be told apart
        // across a reboot must not be able to signal anything (L-06).
        val boot = bootId() ?: run {
            log("pidfile $id skipped: no boot id (orphan cleanup disabled for it)")
            return
        }
        runCatching {
            dir.mkdirs()
            val target = fileFor(id)
            val temp = File(dir, "$id.pid.tmp")
            temp.writeText("$pid $start $kind $boot\n")
            if (!temp.renameTo(target)) {
                target.delete()
                temp.delete()
            }
        }
    }

    fun remove(id: String) {
        runCatching { fileFor(id).delete() }
    }

    fun fileFor(id: String): File = File(dir, "$id.pid")

    /** Existing pidfiles, newest or oldest order is unspecified. */
    fun list(): List<File> =
        dir.listFiles { file -> file.isFile && file.name.endsWith(".pid") }?.toList()
            ?: emptyList()

    fun parse(file: File): Record? = runCatching {
        val parts = file.readText().trim().split(Regex("\\s+"))
        if (parts.size < 2) return@runCatching null
        val pid = parts[0].toIntOrNull() ?: return@runCatching null
        if (pid <= 1) return@runCatching null
        val start = parts[1].toLongOrNull() ?: 0L
        val kind = parts.getOrNull(2) ?: "unknown"
        // A pre-L-06 record has no boot field; treat it as unknown, never as a match.
        val boot = parts.getOrNull(3)?.takeIf { it != "-" }
        Record(file.nameWithoutExtension, pid, start, kind, boot)
    }.getOrNull()
}
