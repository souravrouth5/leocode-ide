package dev.leocode.core

/**
 * Kills process groups left behind by a previous app process (Task 10).
 *
 * Terminals and `proc.run` jobs write a pidfile while they are alive. If LeoCode
 * is killed without waiting (low-memory kill, crash, force stop from the task
 * switcher) the children can be reparented and keep running. On the next start
 * [reap] sends SIGTERM to the old group, then SIGKILL, and deletes the file.
 *
 * Pid reuse is guarded by the start time captured in the pidfile. An orphan whose
 * pid now belongs to a different process is left alone. When the recorded leader
 * has already exited but its group members are still alive, `/proc` is scanned for
 * the group id and the group is signalled instead (L-06).
 *
 * Residual: a legacy record (written before boot ids existed) that is younger
 * than the age bound and whose low start tick survives a reboot can still name a
 * reused group; the uptime check closes the common case only.
 */
class OrphanReaper(
    private val store: PidFileStore,
    private val kill: (pid: Int, signal: Int) -> Unit = { pid, signal ->
        if (!NativePty.available()) throw IllegalStateException("native PTY unavailable")
        NativePty.killGroup(pid, signal)
    },
    private val killGroupOnly: (pid: Int, signal: Int) -> Unit = { pid, signal ->
        if (!NativePty.available()) throw IllegalStateException("native PTY unavailable")
        NativePty.killGroupOnly(pid, signal)
    },
    private val startTime: (pid: Int) -> Long? = ProcessStartTime::read,
    private val groupMembers: (pgrp: Int) -> List<Int> = ProcessStartTime::groupMembers,
    private val currentBootId: () -> String? = ProcessStartTime::bootId,
    private val uptimeTicks: () -> Long? = ProcessStartTime::uptimeTicks,
    /** `/proc/<pid>` exists even when its stat cannot be read: a live leader. */
    private val leaderExists: (pid: Int) -> Boolean = { pid -> java.io.File("/proc/$pid").exists() },
    private val now: () -> Long = System::currentTimeMillis,
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    /**
     * Pidfiles written at or after this wall-clock time belong to sessions this
     * process run just started (reap runs on a background thread, so a terminal
     * can be restored before it completes). Such a file is skipped, never deleted.
     */
    private val skipPidFilesNewerThan: Long = 0L,
    private val sleep: (millis: Long) -> Unit = { Thread.sleep(it) }
) {

    private companion object {
        const val SIGTERM = 15
        const val SIGKILL = 9
        const val GRACE_MS = 200L

        /** A pidfile older than this cannot be assumed to describe a live group. */
        const val DEFAULT_MAX_AGE_MS = 24L * 60 * 60 * 1000
    }

    /** Reaps every live orphan recorded in the store and returns how many were signalled. */
    fun reap(): Int {
        var killed = 0
        val (selfPid, selfGroup) = ProcessStartTime.selfIds() ?: (-1 to -1)
        val boot = currentBootId()
        for (file in store.list()) {
            val record = store.parse(file)
            if (record == null) {
                file.delete()
                continue
            }
            val modified = runCatching { file.lastModified() }.getOrDefault(0L)
            // Written by this process run: it describes a live session of ours.
            // Leave it for the next start instead of killing our own terminal.
            if (skipPidFilesNewerThan > 0L && modified >= skipPidFilesNewerThan) {
                continue
            }
            // Root orphans are handled lazily by RootOrphanReaper; normal reap cannot signal them (B3).
            if (record.kind == "root-proc" || record.kind == "root-term") {
                file.delete()
                continue
            }
            // Records written before L-06 have no boot id. A start time above the
            // current uptime cannot belong to this boot, so it proves a reboot.
            val legacyRecord = record.bootId == null
            if (legacyRecord && record.startTime > 0L) {
                val uptime = uptimeTicks()
                if (uptime != null && record.startTime > uptime) {
                    file.delete()
                    continue
                }
            }
            // A legacy pidfile older than the bound cannot be trusted to describe
            // a live group; a boot-id record is boot-safe, so age does not apply.
            if (legacyRecord && modified > 0L && now() - modified > maxAgeMs) {
                file.delete()
                continue
            }
            // `kill(-1)` and `kill(-ownPid)` are never valid (L-01).
            if (!isSafePid(record.pid, selfPid, selfGroup)) {
                file.delete()
                continue
            }
            // A record from another boot proves nothing: pids restart and the
            // recorded group id may now belong to an unrelated process (L-06).
            // If the current boot id is unreadable, do not signal either.
            if (record.bootId != null && boot != record.bootId) {
                file.delete()
                continue
            }
            // Past the check above, a non-null boot id on the record matches this boot.
            val sameBoot = record.bootId != null
            val current = startTime(record.pid)
            // A zero/unknown start time cannot prove identity, so keep the
            // process: pid reuse would otherwise target an unrelated one (L-07).
            val sameProcess = current != null &&
                record.startTime > 0L && current == record.startTime
            // The leader has exited. A process group keeps its id reserved while
            // any member is alive, so members prove the orphan is ours (L-06).
            // `current == null` also covers an unreadable stat, so require that
            // the leader's /proc entry is really gone. A legacy record with no
            // boot id additionally needs a start time.
            val members = if (!sameProcess && current == null &&
                !leaderExists(record.pid) && (sameBoot || record.startTime > 0L)
            ) {
                groupMembers(record.pid)
            } else {
                emptyList()
            }
            val groupAlive: (() -> Boolean)? = when {
                sameProcess -> ({ startTime(record.pid) != null })
                members.isNotEmpty() -> ({ groupMembers(record.pid).isNotEmpty() })
                else -> null
            }
            if (groupAlive != null) {
                // A group-only orphan must never be signalled through the bare
                // pid: the leader is gone and its number may be recycled.
                val signal: (Int) -> Unit = if (members.isNotEmpty()) {
                    { sig -> killGroupOnly(record.pid, sig) }
                } else {
                    { sig -> kill(record.pid, sig) }
                }
                runCatching {
                    signal(SIGTERM)
                    sleep(GRACE_MS)
                    if (groupAlive()) signal(SIGKILL)
                    killed++
                }
            }
            file.delete()
        }
        return killed
    }

    private fun isSafePid(pid: Int, selfPid: Int, selfGroup: Int): Boolean =
        pid > 1 && pid != selfPid && pid != selfGroup
}
