package dev.leocode.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RootOrphanReaperTest {

    private class FakeRootPrefs(private var enabled: Boolean = true) : RootManager.RootPrefs {
        override fun isEnabled(): Boolean = enabled
        override fun setEnabled(enabled: Boolean) {
            this.enabled = enabled
        }
    }

    private class FakeShellRunner(
        val onRun: (command: List<String>) -> RootManager.ShellResult = { RootManager.ShellResult(0, "", "") }
    ) : RootManager.ShellRunner {
        override fun run(command: List<String>, timeoutMs: Long): RootManager.ShellResult = onRun(command)
    }

    private fun tempDir(): File = Files.createTempDirectory("leocode-root-reap").toFile()

    private fun rootedManager(
        shellRunner: RootManager.ShellRunner,
        bootId: () -> String?,
        uptimeTicks: () -> Long?
    ): RootManager {
        val fakeSu = File.createTempFile("fake_su_reap", "").apply { deleteOnExit() }
        return RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = shellRunner,
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = "",
            bootId = bootId,
            uptimeTicks = uptimeTicks
        ).apply { markGranted() }
    }

    /** A su runner that reports [liveStartTime] for the pid, and records every command. */
    private fun recordingRunner(
        liveStartTime: String,
        commands: MutableList<String>,
        signals: MutableList<String>
    ): RootManager.ShellRunner = FakeShellRunner { cmd ->
        val cmdStr = cmd.joinToString(" ")
        commands += cmdStr
        when {
            cmdStr.contains("cut -d' ' -f22") -> RootManager.ShellResult(0, "$liveStartTime\n", "")
            cmdStr.contains("kill -15") -> {
                signals += "TERM"
                RootManager.ShellResult(0, "", "")
            }
            cmdStr.contains("kill -9") -> {
                signals += "KILL"
                RootManager.ShellResult(0, "", "")
            }
            else -> RootManager.ShellResult(0, "", "")
        }
    }

    @Test
    fun `canUseRoot false does not make shell calls and keeps files`() {
        val dir = tempDir()
        val pidFile = File(dir, "root-1.pid").apply { writeText("4242 777\n") }
        var shellCalled = false

        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = false),
            shellRunner = FakeShellRunner {
                shellCalled = true
                RootManager.ShellResult(0, "", "")
            },
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        // Root is disabled so canUseRoot() is false
        assertFalse(manager.canUseRoot())

        val reaper = RootOrphanReaper(dir, manager, sleep = {})
        val reaped = reaper.reapPending()

        assertEquals(0, reaped)
        assertFalse("shell was called when canUseRoot is false", shellCalled)
        assertTrue("pidfile should be kept when canUseRoot is false", pidFile.exists())
    }

    @Test
    fun `stale start time does not kill and deletes file`() {
        val dir = tempDir()
        val pidFile = File(dir, "root-2.pid").apply { writeText("4242 777\n") }
        val signals = mutableListOf<Pair<Int, Int>>()

        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner { cmd ->
                val cmdStr = cmd.joinToString(" ")
                if (cmdStr.contains("cut -d' ' -f22")) {
                    // Return different start time (888 != 777)
                    RootManager.ShellResult(0, "888\n", "")
                } else if (cmdStr.contains("kill -")) {
                    signals += 4242 to 15
                    RootManager.ShellResult(0, "", "")
                } else {
                    RootManager.ShellResult(0, "", "")
                }
            },
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()
        assertTrue(manager.canUseRoot())

        val reaper = RootOrphanReaper(dir, manager, sleep = {})
        val reaped = reaper.reapPending()

        assertEquals(0, reaped)
        assertTrue("no signals should be sent for stale start time", signals.isEmpty())
        assertFalse("pidfile should be deleted", pidFile.exists())
    }

    @Test
    fun `alive and matching process is killed with TERM then KILL and deletes file`() {
        val dir = tempDir()
        val pidFile = File(dir, "root-3.pid").apply { writeText("4242 777\n") }
        val signals = mutableListOf<String>()

        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner { cmd ->
                val cmdStr = cmd.joinToString(" ")
                if (cmdStr.contains("cut -d' ' -f22")) {
                    // Still alive and matching
                    RootManager.ShellResult(0, "777\n", "")
                } else if (cmdStr.contains("kill -15")) {
                    signals += "TERM"
                    RootManager.ShellResult(0, "", "")
                } else if (cmdStr.contains("kill -9")) {
                    signals += "KILL"
                    RootManager.ShellResult(0, "", "")
                } else {
                    RootManager.ShellResult(0, "", "")
                }
            },
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()
        assertTrue(manager.canUseRoot())

        val reaper = RootOrphanReaper(dir, manager, sleep = {})
        val reaped = reaper.reapPending()

        assertEquals(1, reaped)
        assertEquals(listOf("TERM", "KILL"), signals)
        assertFalse("pidfile should be deleted", pidFile.exists())
    }

    @Test
    fun `unparseable file is deleted with no kill`() {
        val dir = tempDir()
        val pidFile = File(dir, "root-broken.pid").apply { writeText("garbage\n") }
        var shellCalled = false

        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner {
                shellCalled = true
                RootManager.ShellResult(0, "", "")
            },
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()

        val reaper = RootOrphanReaper(dir, manager, sleep = {})
        val reaped = reaper.reapPending()

        assertEquals(0, reaped)
        assertFalse("shell should not be called for unparseable pidfile", shellCalled)
        assertFalse("unparseable file should be deleted", pidFile.exists())
    }

    @Test
    fun `failed kills with pid still alive keep pidfile for next reap`() {
        val dir = tempDir()
        val pidFile = File(dir, "root-fail.pid").apply { writeText("4242 777\n") }
        val signals = mutableListOf<String>()
        var killsSucceed = false

        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner { cmd ->
                val cmdStr = cmd.joinToString(" ")
                if (cmdStr.contains("cut -d' ' -f22")) {
                    // Always alive and matching, including the post-kill probe.
                    RootManager.ShellResult(0, "777\n", "")
                } else if (cmdStr.contains("kill -15")) {
                    signals += "TERM"
                    RootManager.ShellResult(if (killsSucceed) 0 else 1, "", "")
                } else if (cmdStr.contains("kill -9")) {
                    signals += "KILL"
                    RootManager.ShellResult(if (killsSucceed) 0 else 1, "", "")
                } else {
                    RootManager.ShellResult(0, "", "")
                }
            },
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()

        val reaper = RootOrphanReaper(dir, manager, sleep = {})
        val reaped = reaper.reapPending()

        assertEquals(0, reaped)
        assertEquals(listOf("TERM", "KILL"), signals)
        assertTrue(
            "pidfile must survive failed kills so the next reap retries",
            pidFile.exists()
        )

        // Once su/kill works again, the retained record is reaped and deleted.
        killsSucceed = true
        assertEquals(1, reaper.reapPending())
        assertFalse("pidfile deleted after a successful retry", pidFile.exists())
    }

    @Test
    fun `failed kills but pid confirmed dead still deletes pidfile`() {
        val dir = tempDir()
        val pidFile = File(dir, "root-dead.pid").apply { writeText("4242 777\n") }
        var aliveChecks = 0

        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner { cmd ->
                val cmdStr = cmd.joinToString(" ")
                if (cmdStr.contains("cut -d' ' -f22")) {
                    aliveChecks++
                    // First check: alive. The post-kill probe: gone.
                    if (aliveChecks == 1) {
                        RootManager.ShellResult(0, "777\n", "")
                    } else {
                        RootManager.ShellResult(1, "", "")
                    }
                } else if (cmdStr.contains("kill -")) {
                    RootManager.ShellResult(1, "", "")
                } else {
                    RootManager.ShellResult(0, "", "")
                }
            },
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()

        val reaper = RootOrphanReaper(dir, manager, sleep = {})
        val reaped = reaper.reapPending()

        assertEquals(1, reaped)
        assertFalse("pidfile deleted once the pid is confirmed dead", pidFile.exists())
    }

    @Test
    fun `active id is never signalled and its file is kept while stale id is reaped`() {
        val dir = tempDir()
        val activeFile = File(dir, "active-job.pid").apply { writeText("4242 777\n") }
        val staleFile = File(dir, "stale-job.pid").apply { writeText("5353 888\n") }
        val signals = mutableListOf<Pair<Int, Int>>()

        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner { cmd ->
                val cmdStr = cmd.joinToString(" ")
                if (cmdStr.contains("cut -d' ' -f22")) {
                    RootManager.ShellResult(0, "888\n", "")
                } else if (cmdStr.contains("kill -15")) {
                    signals += 5353 to 15
                    RootManager.ShellResult(0, "", "")
                } else if (cmdStr.contains("kill -9")) {
                    signals += 5353 to 9
                    RootManager.ShellResult(0, "", "")
                } else {
                    RootManager.ShellResult(0, "", "")
                }
            },
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()

        val reaper = RootOrphanReaper(
            dir = dir,
            rootManager = manager,
            isActive = { id -> id == "active-job" },
            sleep = {}
        )
        val reaped = reaper.reapPending()

        assertEquals(1, reaped)
        assertEquals(listOf(5353 to 15, 5353 to 9), signals)
        assertTrue("active pidfile must be kept", activeFile.exists())
        assertFalse("stale pidfile must be deleted", staleFile.exists())
    }

    @Test
    fun `cross-boot 3-field record is dropped with zero signals`() {
        val dir = tempDir()
        // Recorded before a reboot: boot id differs from the host boot id. Even
        // though the pid is now alive with a matching start time, it must not be signalled.
        val pidFile = File(dir, "root-old.pid").apply { writeText("4242 777 boot-other\n") }
        val commands = mutableListOf<String>()
        val signals = mutableListOf<String>()
        val manager = rootedManager(
            shellRunner = recordingRunner("777", commands, signals),
            bootId = { "boot-current" },
            uptimeTicks = { 1_000_000L }
        )

        val reaped = RootOrphanReaper(dir, manager, sleep = {}).reapPending()

        assertEquals(0, reaped)
        assertTrue("cross-boot record must send 0 signals", signals.isEmpty())
        assertTrue("cross-boot record must not even probe su", commands.isEmpty())
        assertFalse("cross-boot pidfile must be deleted", pidFile.exists())
    }

    @Test
    fun `unreadable host boot id drops a 3-field record with zero signals`() {
        val dir = tempDir()
        val pidFile = File(dir, "root-unknown.pid").apply { writeText("4242 777 boot-record\n") }
        val commands = mutableListOf<String>()
        val signals = mutableListOf<String>()
        val manager = rootedManager(
            shellRunner = recordingRunner("777", commands, signals),
            bootId = { null },
            uptimeTicks = { 1_000_000L }
        )

        val reaped = RootOrphanReaper(dir, manager, sleep = {}).reapPending()

        assertEquals(0, reaped)
        assertTrue("fail-closed record must send 0 signals", signals.isEmpty())
        assertTrue("fail-closed record must not probe su", commands.isEmpty())
        assertFalse("fail-closed pidfile must be deleted", pidFile.exists())
    }

    @Test
    fun `legacy record with start above uptime is dropped from another boot`() {
        val dir = tempDir()
        // Legacy 2-field record: start tick 5000 exceeds current uptime 4000, so it
        // cannot belong to this boot even though the live pid reports the same start.
        val pidFile = File(dir, "root-legacy.pid").apply { writeText("4242 5000\n") }
        val commands = mutableListOf<String>()
        val signals = mutableListOf<String>()
        val manager = rootedManager(
            shellRunner = recordingRunner("5000", commands, signals),
            bootId = { "boot-current" },
            uptimeTicks = { 4_000L }
        )

        val reaped = RootOrphanReaper(dir, manager, sleep = {}).reapPending()

        assertEquals(0, reaped)
        assertTrue("another-boot legacy record must send 0 signals", signals.isEmpty())
        assertTrue("another-boot legacy record must not probe su", commands.isEmpty())
        assertFalse("another-boot legacy pidfile must be deleted", pidFile.exists())
    }

    @Test
    fun `same-boot 3-field record is still killed`() {
        val dir = tempDir()
        val pidFile = File(dir, "root-same.pid").apply { writeText("4242 777 boot-current\n") }
        val commands = mutableListOf<String>()
        val signals = mutableListOf<String>()
        val manager = rootedManager(
            shellRunner = recordingRunner("777", commands, signals),
            bootId = { "boot-current" },
            uptimeTicks = { 1_000_000L }
        )

        val reaped = RootOrphanReaper(dir, manager, sleep = {}).reapPending()

        assertEquals(1, reaped)
        assertEquals(listOf("TERM", "KILL"), signals)
        assertFalse("same-boot pidfile must be deleted", pidFile.exists())
    }

    @Test
    fun `legacy same-boot record is still killed`() {
        val dir = tempDir()
        // Legacy 2-field record within this boot: start 777 is below uptime 1000000.
        val pidFile = File(dir, "root-legacy-same.pid").apply { writeText("4242 777\n") }
        val commands = mutableListOf<String>()
        val signals = mutableListOf<String>()
        val manager = rootedManager(
            shellRunner = recordingRunner("777", commands, signals),
            bootId = { "boot-current" },
            uptimeTicks = { 1_000_000L }
        )

        val reaped = RootOrphanReaper(dir, manager, sleep = {}).reapPending()

        assertEquals(1, reaped)
        assertEquals(listOf("TERM", "KILL"), signals)
        assertFalse("same-boot legacy pidfile must be deleted", pidFile.exists())
    }
}
