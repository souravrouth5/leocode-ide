package dev.leocode.core

import dev.leocode.bridge.BridgeException
import dev.leocode.bridge.ErrorCode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RootManagerTest {

    private class FakeRootPrefs(private var enabled: Boolean = false) : RootManager.RootPrefs {
        override fun isEnabled(): Boolean = enabled
        override fun setEnabled(enabled: Boolean) {
            this.enabled = enabled
        }
    }

    private class FakeShellRunner : RootManager.ShellRunner {
        var nextExitCode = 0
        var nextStdout = "uid=0(root) gid=0(root)"
        var nextStderr = ""
        val executedCommands = mutableListOf<List<String>>()

        override fun run(command: List<String>, timeoutMs: Long): RootManager.ShellResult {
            executedCommands.add(command)
            return RootManager.ShellResult(nextExitCode, nextStdout, nextStderr)
        }
    }

    @Test
    fun `su unavailable when no su binary exists`() {
        val prefs = FakeRootPrefs()
        val runner = FakeShellRunner()
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf("/nonexistent/bin/su"),
            pathEnv = ""
        )

        assertNull(manager.findSuBinary())
        assertFalse(manager.isAvailable())
        assertFalse(manager.isEnabled())
        assertFalse(manager.isGranted())

        val status = manager.status()
        assertEquals(false, status.available)
        assertEquals(false, status.granted)
        assertEquals(false, status.enabled)

        try {
            manager.requestGrant()
            fail("expected E_ROOT_UNAVAILABLE")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_ROOT_UNAVAILABLE, e.errorCode)
        }

        try {
            manager.setEnabled(true)
            fail("expected E_ROOT_UNAVAILABLE")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_ROOT_UNAVAILABLE, e.errorCode)
        }

        // Never invoked su
        assertTrue(runner.executedCommands.isEmpty())
    }

    @Test
    fun `su available but not enabled never prompts`() {
        val tempSu = File.createTempFile("fake_su", "")
        tempSu.deleteOnExit()

        val prefs = FakeRootPrefs(enabled = false)
        val runner = FakeShellRunner()
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )

        assertEquals(tempSu.absolutePath, manager.findSuBinary())
        assertTrue(manager.isAvailable())
        assertFalse(manager.isEnabled())
        assertFalse(manager.isGranted())

        val status = manager.status()
        assertEquals(true, status.available)
        assertEquals(false, status.granted)
        assertEquals(false, status.enabled)

        // Strict requirement: status and checks must NEVER execute su when disabled
        assertTrue(runner.executedCommands.isEmpty())
        tempSu.delete()
    }

    @Test
    fun `requestGrant denied throws E_ROOT_DENIED and keeps disabled`() {
        val tempSu = File.createTempFile("fake_su", "")
        tempSu.deleteOnExit()

        val prefs = FakeRootPrefs(enabled = false)
        val runner = FakeShellRunner().apply { nextExitCode = 1 }
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )

        try {
            manager.requestGrant()
            fail("expected E_ROOT_DENIED")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_ROOT_DENIED, e.errorCode)
        }

        assertEquals(1, runner.executedCommands.size)
        assertEquals(listOf(tempSu.absolutePath, "-c", "id"), runner.executedCommands.first())
        assertFalse(manager.isEnabled())
        assertFalse(prefs.isEnabled())
        tempSu.delete()
    }

    @Test
    fun `requestGrant approved enables root mode`() {
        val tempSu = File.createTempFile("fake_su", "")
        tempSu.deleteOnExit()

        val prefs = FakeRootPrefs(enabled = false)
        val runner = FakeShellRunner().apply { nextExitCode = 0 }
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )

        val granted = manager.requestGrant()
        assertTrue(granted)
        assertTrue(manager.isEnabled())
        assertTrue(prefs.isEnabled())

        val status = manager.status()
        assertEquals(true, status.available)
        assertEquals(true, status.granted)
        assertEquals(true, status.enabled)

        // Toggling off
        manager.setEnabled(false)
        assertFalse(manager.isEnabled())
        assertFalse(prefs.isEnabled())
        tempSu.delete()
    }

    @Test
    fun `kill invokes su with kill command`() {
        val tempSu = File.createTempFile("fake_su", "")
        tempSu.deleteOnExit()

        val prefs = FakeRootPrefs(enabled = true)
        val runner = FakeShellRunner()
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )

        val ok = manager.kill(4567, 15)
        assertTrue(ok)
        assertEquals(1, runner.executedCommands.size)
        assertEquals(
            listOf(tempSu.absolutePath, "-c", "kill -15 -4567 2>/dev/null || kill -15 4567 2>/dev/null"),
            runner.executedCommands.first()
        )
        tempSu.delete()
    }

    @Test
    fun `buildSessionKillCommand produces exact string and validates arguments`() {
        val expected = "for p in /proc/[0-9]*; do s=\$(sed 's/.*) //' \"\$p/stat\" 2>/dev/null | cut -d' ' -f4); [ \"\$s\" = \"1234\" ] && kill -15 \"\${p#/proc/}\" 2>/dev/null; done; true"
        val actual = RootManager.buildSessionKillCommand(1234, 15)
        assertEquals(expected, actual)

        // Validation guards: sid > 1, signal in 1..64
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            RootManager.buildSessionKillCommand(1, 15)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            RootManager.buildSessionKillCommand(0, 15)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            RootManager.buildSessionKillCommand(-5, 15)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            RootManager.buildSessionKillCommand(1234, 0)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            RootManager.buildSessionKillCommand(1234, 65)
        }
    }

    @Test
    fun `killSession makes no shell call when canUseRoot is false or sid le 1`() {
        val tempSu = File.createTempFile("fake_su", "")
        tempSu.deleteOnExit()

        val runner = FakeShellRunner()
        val disabledManager = RootManager(
            prefs = FakeRootPrefs(enabled = false),
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )
        assertFalse(disabledManager.canUseRoot())
        assertFalse(disabledManager.killSession(4567, 15))
        assertTrue(runner.executedCommands.isEmpty())

        val enabledManager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )
        enabledManager.markGranted()
        assertTrue(enabledManager.canUseRoot())

        assertFalse(enabledManager.killSession(1, 15))
        assertFalse(enabledManager.killSession(0, 15))
        assertFalse(enabledManager.killSession(-10, 15))
        assertTrue(runner.executedCommands.isEmpty())
        tempSu.delete()
    }

    @Test
    fun `killSession with canUseRoot true makes exactly one su call`() {
        val tempSu = File.createTempFile("fake_su", "")
        tempSu.deleteOnExit()

        val runner = FakeShellRunner()
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()
        assertTrue(manager.canUseRoot())

        val ok = manager.killSession(4567, 9)
        assertTrue(ok)
        assertEquals(1, runner.executedCommands.size)
        val expectedCmd = RootManager.buildSessionKillCommand(4567, 9)
        assertEquals(
            listOf(tempSu.absolutePath, "-c", expectedCmd),
            runner.executedCommands.first()
        )
        tempSu.delete()
    }

    @Test
    fun `quoteArg handles spaces quotes dollars backticks newlines and empty`() {
        // Simple
        assertEquals("'hello'", RootManager.quoteArg("hello"))
        // Spaces
        assertEquals("'hello world'", RootManager.quoteArg("hello world"))
        // Single quote
        assertEquals("'it'\\''s'", RootManager.quoteArg("it's"))
        // Double quotes
        assertEquals("'\"quoted\"'", RootManager.quoteArg("\"quoted\""))
        // Dollar variable
        assertEquals("'\$HOME'", RootManager.quoteArg("\$HOME"))
        // Backticks
        assertEquals("'`whoami`'", RootManager.quoteArg("`whoami`"))
        // Newline
        assertEquals("'line1\nline2'", RootManager.quoteArg("line1\nline2"))
        // Empty string
        assertEquals("''", RootManager.quoteArg(""))
    }

    @Test
    fun `buildShellCommand constructs safe command with cd and exec`() {
        val cmd = RootManager.buildShellCommand(
            argv = listOf("python3", "script.py", "arg with space", "quote'test", "\$VAR"),
            cwd = File("/data/user/0/dev.leocode/files/workspaces/default")
        )
        assertEquals(
            "cd '/data/user/0/dev.leocode/files/workspaces/default' && exec 'python3' 'script.py' 'arg with space' 'quote'\\''test' '\$VAR'",
            cmd
        )
    }

    @Test
    fun `ProcessShellRunner timeout destroys process forcibly and returns timeout result`() {
        var destroyed = false
        val finished = java.util.concurrent.CountDownLatch(1)
        val blockingIn = object : java.io.InputStream() {
            @Volatile var closed = false
            override fun read(): Int {
                while (!closed) {
                    try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                }
                return -1
            }
            override fun close() {
                closed = true
            }
        }
        val fakeProcess = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = blockingIn
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
            // Regression guard: the untimed wait blocks for up to 5 s, so a runner
            // that forgets `waitFor(timeout)` blows the elapsed bound instead of
            // silently passing this test (R-01).
            override fun waitFor(): Int {
                finished.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return -1
            }
            override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean {
                Thread.sleep(unit.toMillis(timeout))
                return false
            }
            override fun exitValue(): Int = 0
            override fun destroy() {}
            override fun destroyForcibly(): Process {
                destroyed = true
                blockingIn.close()
                finished.countDown()
                return this
            }
        }

        val runner = RootManager.ProcessShellRunner(start = { fakeProcess })
        val start = System.currentTimeMillis()
        val result = runner.run(listOf("su"), timeoutMs = 300)
        val elapsed = System.currentTimeMillis() - start

        assertTrue("Execution took ${elapsed}ms, expected < 1500ms", elapsed < 1500)
        assertEquals(-1, result.exitCode)
        assertEquals("timeout after 300ms", result.stderr)
        assertTrue(destroyed)
    }

    @Test
    fun `ProcessShellRunner caps output to 64 KiB without blocking full pipe`() {
        val oneMb = ByteArray(1024 * 1024) { 'b'.code.toByte() }
        val fakeProcess = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(oneMb)
            override fun waitFor(): Int = 42
            override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean = true
            override fun exitValue(): Int = 42
            override fun destroy() {}
            override fun destroyForcibly(): Process = this
        }

        val runner = RootManager.ProcessShellRunner(start = { fakeProcess })
        val result = runner.run(listOf("su"), timeoutMs = 5_000)

        assertEquals(42, result.exitCode)
        assertEquals(64 * 1024, result.stderr.toByteArray(Charsets.UTF_8).size)
        assertTrue(result.stderr.all { it == 'b' })
    }

    @Test
    fun `ProcessShellRunner start throws returns exit minus one and does not escape`() {
        val runner = RootManager.ProcessShellRunner(start = {
            throw java.io.IOException("spawn failure")
        })
        val result = runner.run(listOf("su"), timeoutMs = 1_000)
        assertEquals(-1, result.exitCode)
        assertEquals("", result.stdout)
        assertEquals("spawn failure", result.stderr)
    }

    @Test
    fun `status and isGranted make zero shell calls and use grant cache`() {
        val tempSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val prefs = FakeRootPrefs(enabled = true)
        val runner = FakeShellRunner().apply { nextExitCode = 0 }
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )

        // Before any request: status granted is false, zero shell calls
        val initialStatus = manager.status()
        assertTrue(initialStatus.available)
        assertTrue(initialStatus.enabled)
        assertFalse(initialStatus.granted)
        assertFalse(manager.isGranted())
        assertTrue(runner.executedCommands.isEmpty())

        // Request grant
        val granted = manager.requestGrant()
        assertTrue(granted)
        assertEquals(1, runner.executedCommands.size)

        // After successful requestGrant: status granted is true, isGranted is true, still 1 shell call
        val postStatus = manager.status()
        assertTrue(postStatus.granted)
        assertTrue(manager.isGranted())
        assertEquals(1, runner.executedCommands.size)

        tempSu.delete()
    }

    @Test
    fun `requestGrant timeout or denial updates cache and canUseRoot`() {
        val tempSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val prefs = FakeRootPrefs(enabled = true)
        val runner = FakeShellRunner()
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )

        // Timeout case
        runner.nextExitCode = -1
        runner.nextStderr = "timeout after 30000ms"
        try {
            manager.requestGrant()
            fail("expected E_ROOT_DENIED on timeout")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_ROOT_DENIED, e.errorCode)
            assertTrue("Expected message to mention timeout: ${e.message}", e.message.contains("timed out") || e.message.contains("timeout"))
        }
        assertFalse(manager.canUseRoot())
        assertFalse(prefs.isEnabled())

        // Mark granted restores canUseRoot if enabled
        prefs.setEnabled(true)
        manager.markGranted()
        assertTrue(manager.canUseRoot())

        // Mark lost keeps prefs enabled but disables canUseRoot
        manager.markLost()
        assertTrue(prefs.isEnabled())
        assertFalse(manager.canUseRoot())

        // setEnabled(false) resets grant cache to null
        manager.setEnabled(false)
        assertFalse(prefs.isEnabled())
        // canUseRoot is false now only because prefs is disabled (not because grantCache == false)
        prefs.setEnabled(true)
        assertTrue(manager.canUseRoot())

        tempSu.delete()
    }

    @Test
    fun `default su paths include debug_ramdisk and system_ext but not data adb`() {
        assertTrue(RootManager.DEFAULT_SU_PATHS.contains("/debug_ramdisk/su"))
        assertTrue(RootManager.DEFAULT_SU_PATHS.contains("/system_ext/bin/su"))
        assertFalse(RootManager.DEFAULT_SU_PATHS.any { it.startsWith("/data/adb") })
    }

    @Test
    fun `buildRootCommand and buildRootShell construct expected commands with quoting`() {
        val pidFile = File("/tmp/test.pid")
        val cwd = File("/data/work")
        val simpleCmd = RootManager.buildRootCommand(listOf("sh", "run.sh"), cwd, pidFile)
        assertEquals(
            "echo \"\$\$ \$(cut -d' ' -f22 /proc/\$\$/stat)\" > '/tmp/test.pid' && chmod 0644 '/tmp/test.pid' && cd '/data/work' && exec 'sh' 'run.sh'",
            simpleCmd
        )

        val shellCmd = RootManager.buildRootShell(pidFile)
        assertEquals(
            "echo \"\$\$ \$(cut -d' ' -f22 /proc/\$\$/stat)\" > '/tmp/test.pid' && chmod 0644 '/tmp/test.pid' && exec /system/bin/sh -i",
            shellCmd
        )

        val complexCmd = RootManager.buildRootCommand(
            listOf("tool", "arg with space", "quote'test", "\$VAR", "`whoami`", "a;b"),
            File("/path with space"),
            File("/pid's dir/test.pid")
        )
        assertEquals(
            "echo \"\$\$ \$(cut -d' ' -f22 /proc/\$\$/stat)\" > '/pid'\\''s dir/test.pid' && chmod 0644 '/pid'\\''s dir/test.pid' && cd '/path with space' && exec 'tool' 'arg with space' 'quote'\\''test' '\$VAR' '`whoami`' 'a;b'",
            complexCmd
        )
    }

    @Test
    fun `parseRootPidFile parses valid text and rejects invalid`() {
        // Legacy 2-field line: bootId stays null.
        assertEquals(RootManager.RootPid(1234, 56789L), RootManager.parseRootPidFile("1234 56789"))
        assertEquals(RootManager.RootPid(1234, 56789L), RootManager.parseRootPidFile("1234 56789\n"))
        assertEquals(RootManager.RootPid(1234, 56789L), RootManager.parseRootPidFile("  1234   56789  \r\n"))
        assertNull(RootManager.parseRootPidFile("1234 56789").let { it?.bootId })

        // Current 3-field line: "<pid> <startTime> <bootId>".
        assertEquals(
            RootManager.RootPid(1234, 56789L, "boot-abc"),
            RootManager.parseRootPidFile("1234 56789 boot-abc")
        )
        assertEquals(
            RootManager.RootPid(1234, 56789L, "boot-abc"),
            RootManager.parseRootPidFile("1234 56789 boot-abc\n")
        )
        assertEquals(
            RootManager.RootPid(1234, 56789L, "c6e7a3d6-55fe-406e-b11a-bbdca9b13788"),
            RootManager.parseRootPidFile("  1234   56789   c6e7a3d6-55fe-406e-b11a-bbdca9b13788  \r\n")
        )

        assertNull(RootManager.parseRootPidFile(""))
        assertNull(RootManager.parseRootPidFile("   "))
        assertNull(RootManager.parseRootPidFile("1234"))
        assertNull(RootManager.parseRootPidFile("abc 56789"))
        assertNull(RootManager.parseRootPidFile("1234 abc"))
        assertNull(RootManager.parseRootPidFile("0 56789"))
        assertNull(RootManager.parseRootPidFile("1 56789"))
        assertNull(RootManager.parseRootPidFile("-5 56789"))
        assertNull(RootManager.parseRootPidFile("1234 56789 extra more"))
        assertNull(RootManager.parseRootPidFile("1234 56789 -"))
        assertNull(RootManager.parseRootPidFile("1234 -56789"))
        assertNull(RootManager.parseRootPidFile("1234 -56789 boot-abc"))

        // formatRootPidFile round-trips through parseRootPidFile.
        val withBoot = RootManager.RootPid(1234, 56789L, "boot-abc")
        assertEquals("1234 56789 boot-abc\n", RootManager.formatRootPidFile(withBoot))
        assertEquals(withBoot, RootManager.parseRootPidFile(RootManager.formatRootPidFile(withBoot)))
        val legacy = RootManager.RootPid(1234, 56789L)
        assertEquals("1234 56789\n", RootManager.formatRootPidFile(legacy))
        assertEquals(legacy, RootManager.parseRootPidFile(RootManager.formatRootPidFile(legacy)))
    }

    @Test
    fun `stampBootId stamps only a missing boot id`() {
        val legacy = RootManager.RootPid(1234, 56789L)
        assertEquals(
            RootManager.RootPid(1234, 56789L, "boot-host"),
            RootManager.stampBootId(legacy, "boot-host")
        )
        // Unreadable host boot id: record stays legacy (guarded by the uptime check).
        assertEquals(legacy, RootManager.stampBootId(legacy, null))
        assertEquals(legacy, RootManager.stampBootId(legacy, ""))
        // An existing boot id is never overwritten.
        val stamped = RootManager.RootPid(1234, 56789L, "boot-record")
        assertEquals(stamped, RootManager.stampBootId(stamped, "boot-host"))
    }

    @Test
    fun `isSameBoot matches boot id and fails closed when host boot id unreadable`() {
        fun manager(boot: String?, uptime: Long?) = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner(),
            pathCandidates = emptyList(),
            pathEnv = "",
            bootId = { boot },
            uptimeTicks = { uptime }
        )

        assertTrue(manager("boot-a", 1_000L).isSameBoot(RootManager.RootPid(42, 10L, "boot-a")))
        assertFalse(manager("boot-b", 1_000L).isSameBoot(RootManager.RootPid(42, 10L, "boot-a")))
        // Unreadable host boot id fails closed for a non-null record boot id.
        assertFalse(manager(null, 1_000L).isSameBoot(RootManager.RootPid(42, 10L, "boot-a")))
    }

    @Test
    fun `isSameBoot legacy record uses uptime check`() {
        fun manager(uptime: Long?) = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner(),
            pathCandidates = emptyList(),
            pathEnv = "",
            bootId = { "boot-a" },
            uptimeTicks = { uptime }
        )

        // Start above uptime proves another boot.
        assertFalse(manager(4_000L).isSameBoot(RootManager.RootPid(42, 5_000L)))
        // Start within this boot stays trusted.
        assertTrue(manager(4_000L).isSameBoot(RootManager.RootPid(42, 3_999L)))
        assertTrue(manager(4_000L).isSameBoot(RootManager.RootPid(42, 4_000L)))
        // Unreadable uptime proves nothing: same guard as the non-root reaper.
        assertTrue(manager(null).isSameBoot(RootManager.RootPid(42, 5_000L)))
    }

    @Test
    fun `isRootPidAlive rejects cross-boot and unreadable-host-boot records without su`() {
        val tempSu = File.createTempFile("fake_su_boot", "").apply { deleteOnExit() }
        var hostBoot: String? = "boot-current"
        var hostUptime: Long? = 1_000_000L
        val runner = object : RootManager.ShellRunner {
            val commands = mutableListOf<List<String>>()
            override fun run(command: List<String>, timeoutMs: Long): RootManager.ShellResult {
                commands.add(command)
                return RootManager.ShellResult(0, "777", "")
            }
        }
        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = "",
            bootId = { hostBoot },
            uptimeTicks = { hostUptime }
        )
        manager.markGranted()

        // Cross-boot record: never alive, and no su call is made.
        assertFalse(manager.isRootPidAlive(RootManager.RootPid(4242, 777L, "boot-other")))
        assertTrue("cross-boot record must not reach su", runner.commands.isEmpty())

        // Unreadable host boot id fails closed for a stamped record.
        hostBoot = null
        assertFalse(manager.isRootPidAlive(RootManager.RootPid(4242, 777L, "boot-current")))
        assertTrue("fail-closed record must not reach su", runner.commands.isEmpty())
        hostBoot = "boot-current"

        // Legacy record from another boot (start above uptime): never alive, no su.
        hostUptime = 4_000L
        assertFalse(manager.isRootPidAlive(RootManager.RootPid(4242, 5_000L)))
        assertTrue("another-boot legacy record must not reach su", runner.commands.isEmpty())

        // Same-boot stamped record is still probed and reported alive.
        hostUptime = 1_000_000L
        assertTrue(manager.isRootPidAlive(RootManager.RootPid(4242, 777L, "boot-current")))
        assertEquals(1, runner.commands.size)

        tempSu.delete()
    }

    @Test
    fun `awaitRootPid stamps host boot id and rewrites pidfile in 3-field format`() {
        val tempPidFile = File.createTempFile("await_pid_boot", ".tmp")
        tempPidFile.writeText("4321 98765\n")

        val manager = RootManager(
            prefs = FakeRootPrefs(enabled = true),
            shellRunner = FakeShellRunner(),
            pathCandidates = emptyList(),
            pathEnv = "",
            bootId = { "boot-host" },
            uptimeTicks = { 1_000_000L }
        )

        val found = manager.awaitRootPid(tempPidFile, timeoutMs = 2_000, pollMs = 25)
        assertEquals(RootManager.RootPid(4321, 98765L, "boot-host"), found)
        assertEquals("4321 98765 boot-host\n", tempPidFile.readText())
        tempPidFile.delete()
    }

    @Test
    fun `awaitRootPid returns when file appears and null on timeout`() {
        val tempPidFile = File.createTempFile("await_pid", ".tmp")
        tempPidFile.delete()

        val manager = RootManager(
            prefs = FakeRootPrefs(),
            shellRunner = FakeShellRunner(),
            pathCandidates = emptyList()
        )

        // Delayed file appearance
        val writerThread = Thread {
            Thread.sleep(100)
            tempPidFile.writeText("4321 98765\n")
        }
        writerThread.start()

        val found = manager.awaitRootPid(tempPidFile, timeoutMs = 2_000, pollMs = 25)
        // A legacy two-field pid file gains the current boot id in memory (L-06).
        assertEquals(4321, found?.pid)
        assertEquals(98765L, found?.startTime)
        assertTrue("boot id should be filled from the current boot", !found?.bootId.isNullOrEmpty())
        tempPidFile.delete()

        // Never appears
        val nonExistent = File("/tmp/nonexistent_${System.currentTimeMillis()}.pid")
        val start = System.currentTimeMillis()
        val notFound = manager.awaitRootPid(nonExistent, timeoutMs = 150, pollMs = 25)
        val elapsed = System.currentTimeMillis() - start
        assertNull(notFound)
        assertTrue("Elapsed was ${elapsed}ms, expected >= 100ms", elapsed >= 100)
    }

    @Test
    fun `isRootPidAlive verifies process existence and start time matching`() {
        val tempSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val prefs = FakeRootPrefs(enabled = true)
        val runner = object : RootManager.ShellRunner {
            var exitCode = 0
            // Start time 100 ticks: safely below any plausible host uptime, so the
            // legacy-record boot guard in isSameBoot cannot reject it on a fresh CI runner.
            var output = "100"
            val commands = mutableListOf<List<String>>()

            override fun run(command: List<String>, timeoutMs: Long): RootManager.ShellResult {
                commands.add(command)
                return RootManager.ShellResult(exitCode, output, "")
            }
        }

        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(tempSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()

        val rp = RootManager.RootPid(1234, 100L)

        // Matching start time and alive: exactly one su command
        assertTrue(manager.isRootPidAlive(rp))
        assertEquals(1, runner.commands.size)
        assertEquals(
            listOf(tempSu.absolutePath, "-c", "kill -0 1234 2>/dev/null && cut -d' ' -f22 /proc/1234/stat"),
            runner.commands.last()
        )

        // Process dead (exitCode non-zero): exactly one call
        runner.commands.clear()
        runner.exitCode = 1
        runner.output = ""
        assertFalse(manager.isRootPidAlive(rp))
        assertEquals(1, runner.commands.size)

        // Process alive but start time differs (pid recycled)
        runner.commands.clear()
        runner.exitCode = 0
        runner.output = "99999"
        assertFalse(manager.isRootPidAlive(rp))
        assertEquals(1, runner.commands.size)

        // canUseRoot false: 0 su commands
        manager.markLost()
        runner.commands.clear()
        assertFalse(manager.isRootPidAlive(rp))
        assertTrue(runner.commands.isEmpty())

        tempSu.delete()
    }

    @Test
    fun `buildSessionKillCommand matches expected shell script`() {
        val cmd = RootManager.buildSessionKillCommand(1234, 15)
        assertEquals(
            "for p in /proc/[0-9]*; do s=\$(sed 's/.*) //' \"\$p/stat\" 2>/dev/null | cut -d' ' -f4); [ \"\$s\" = \"1234\" ] && kill -15 \"\${p#/proc/}\" 2>/dev/null; done; true",
            cmd
        )
    }

    @Test
    fun `killSession makes no shell call when sid is invalid or canUseRoot is false`() {
        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val prefs = FakeRootPrefs(enabled = false)
        val runner = FakeShellRunner()
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        assertFalse(manager.killSession(1234, 15))
        assertTrue(runner.executedCommands.isEmpty())

        prefs.setEnabled(true)
        manager.markGranted()
        assertTrue(manager.canUseRoot())

        assertFalse(manager.killSession(1, 15))
        assertFalse(manager.killSession(0, 15))
        assertFalse(manager.killSession(-1, 15))
        assertFalse(manager.killSession(1234, 0))
        assertFalse(manager.killSession(1234, 65))
        assertTrue(runner.executedCommands.isEmpty())
        fakeSu.delete()
    }

    @Test
    fun `killSession issues exactly one su command with valid sid and signal`() {
        val fakeSu = File.createTempFile("fake_su", "").apply { deleteOnExit() }
        val prefs = FakeRootPrefs(enabled = true)
        val runner = FakeShellRunner()
        val manager = RootManager(
            prefs = prefs,
            shellRunner = runner,
            pathCandidates = listOf(fakeSu.absolutePath),
            pathEnv = ""
        )
        manager.markGranted()
        assertTrue(manager.canUseRoot())

        val result = manager.killSession(4242, 15)
        assertTrue(result)
        assertEquals(1, runner.executedCommands.size)
        assertEquals(
            listOf(
                fakeSu.absolutePath,
                "-c",
                "for p in /proc/[0-9]*; do s=\$(sed 's/.*) //' \"\$p/stat\" 2>/dev/null | cut -d' ' -f4); [ \"\$s\" = \"4242\" ] && kill -15 \"\${p#/proc/}\" 2>/dev/null; done; true"
            ),
            runner.executedCommands[0]
        )
        fakeSu.delete()
    }

    @Test
    fun `PTY root destroy sends TERM session then polls then sends KILL session even if shell exited`() {
        val signals = mutableListOf<Pair<Int, Int>>()
        var pollCount = 0
        var isAlive = true

        val session = PtySession(
            descriptor = null,
            pid = 1111,
            isRoot = true,
            awaitRootPid = { PtySession.RootPid(2222, 1000L) },
            onKillRootSession = { sid, sig -> signals += sid to sig },
            isRootPidAlive = { _, _ ->
                pollCount++
                if (pollCount >= 2) {
                    isAlive = false
                }
                isAlive
            }
        )

        session.destroy()

        assertEquals(listOf(2222 to 15, 2222 to 9), signals)
        assertTrue("isRootPidAlive should have been polled", pollCount >= 2)
    }

    @Test
    fun `PTY root destroy sends KILL session even if shell is already dead on first poll`() {
        val signals = mutableListOf<Pair<Int, Int>>()
        var pollCount = 0

        val session = PtySession(
            descriptor = null,
            pid = 1111,
            isRoot = true,
            awaitRootPid = { PtySession.RootPid(3333, 1000L) },
            onKillRootSession = { sid, sig -> signals += sid to sig },
            isRootPidAlive = { _, _ ->
                pollCount++
                false
            }
        )

        session.destroy()

        assertEquals(listOf(3333 to 15, 3333 to 9), signals)
        assertEquals(1, pollCount)
    }
}

