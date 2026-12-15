package dev.leocode.core

import java.io.File

/**
 * Reaps root process groups left behind by a previous app process (B3, R-06).
 *
 * Root processes run under a different UID and cannot be signalled or inspected
 * by the normal [OrphanReaper]. This reaper inspects root pid files in [dir]
 * and kills surviving root groups using [rootManager].
 *
 * Startup must not run `su`, so this reaper is lazy: it runs only when
 * [RootManager.canUseRoot] is true (e.g. before the first root job/terminal
 * starts or after a successful root grant).
 *
 * Tick counts are boot-relative, so a record from another boot must never be
 * signalled: its pid may now belong to an unrelated process. A record with a
 * boot id is dropped (without signalling) when it differs from the host boot
 * id, and also when the host boot id is unreadable (fail closed). A legacy
 * 2-field record is dropped when its start time is above the current uptime,
 * which proves another boot — the same guard the non-root reaper uses.
 */
class RootOrphanReaper(
    private val dir: File,
    private val rootManager: RootManager,
    private val isActive: (id: String) -> Boolean = { false },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val log: (String) -> Unit = { msg -> println(msg) }
) {

    private companion object {
        const val SIGTERM = 15
        const val SIGKILL = 9
        const val GRACE_MS = 200L
    }

    /**
     * Reaps any pending root orphans recorded in [dir].
     *
     * If root cannot be used ([RootManager.canUseRoot] is false), does nothing
     * and keeps the files. Otherwise, checks each recorded root pid: if alive,
     * signals SIGTERM, waits [GRACE_MS], and signals SIGKILL if still alive.
     *
     * The pidfile is deleted only once there is nothing left to retry: the pid
     * parsed as dead/stale (or from another boot), the file was unparseable,
     * both kills succeeded, or a post-kill probe confirms the pid is dead
     * (M-4). When both kills fail and the pid is still alive the file is kept,
     * so the next [reapPending] retries instead of leaking the orphan forever.
     *
     * Returns the count of orphaned root processes confirmed reaped.
     */
    fun reapPending(): Int {
        if (!rootManager.canUseRoot()) return 0
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".pid") } ?: return 0
        var reaped = 0
        for (file in files) {
            val id = file.name.removeSuffix(".pid")
            if (isActive(id)) {
                continue
            }
            val text = runCatching { file.readText() }.getOrNull()
            val rootPid = text?.let { RootManager.parseRootPidFile(it) }
            // Cross-boot records are dropped without signalling (and without an
            // su call): isRootPidAlive would report them dead, but make the boot
            // guard explicit here so the reaper never depends on it alone.
            if (rootPid == null || !rootManager.isSameBoot(rootPid) || !rootManager.isRootPidAlive(rootPid)) {
                // Unparseable, other-boot, or known-dead/stale pid: nothing to
                // retry later, so the record can go.
                runCatching { file.delete() }
                continue
            }
            val termOk = rootManager.killSession(rootPid.pid, SIGTERM)
            sleep(GRACE_MS)
            val killOk = rootManager.killSession(rootPid.pid, SIGKILL)
            if ((termOk && killOk) || !rootManager.isRootPidAlive(rootPid)) {
                runCatching { file.delete() }
                reaped++
            } else {
                // su timed out, or the grant vanished between the probe and the
                // kill: keep the only record so a later reap retries (M-4)
                // instead of leaking a live root process with no trace.
                log(
                    "root orphan reaper: pid ${rootPid.pid} ($id) still alive " +
                        "after TERM/KILL (term=$termOk kill=$killOk); keeping ${file.name}"
                )
            }
        }
        return reaped
    }
}
