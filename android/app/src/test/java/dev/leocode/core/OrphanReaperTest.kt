package dev.leocode.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrphanReaperTest {

    private fun tempStore(): PidFileStore =
        PidFileStore(Files.createTempDirectory("leocode-reap").toFile())

    private fun pidFile(store: PidFileStore, name: String, text: String): File {
        val dir = store.fileFor(name).parentFile!!
        dir.mkdirs()
        return File(dir, "$name.pid").apply { writeText(text) }
    }

    @Test
    fun `kills a matching orphan group and removes the pidfile`() {
        val store = tempStore()
        val file = pidFile(store, "term-1", "4242 777 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()
        var alive = true

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal ->
                signals += pid to signal
                if (signal == 15) alive = false
            },
            startTime = { if (alive) 777L else null },
            sleep = {}
        )

        assertEquals(1, reaper.reap())
        assertEquals(listOf(4242 to 15), signals)
        assertFalse(file.exists())
    }

    @Test
    fun `sends SIGKILL when SIGTERM is ignored`() {
        val store = tempStore()
        pidFile(store, "proc-1", "51 900 proc\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { 900L },
            sleep = {}
        )

        assertEquals(1, reaper.reap())
        assertEquals(listOf(51 to 15, 51 to 9), signals)
    }

    @Test
    fun `never kills a recycled pid`() {
        val store = tempStore()
        val file = pidFile(store, "term-2", "4242 777 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { 999L },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue(signals.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `deletes unreadable pidfiles`() {
        val store = tempStore()
        val file = pidFile(store, "broken", "not-a-pid\n")

        val reaper = OrphanReaper(store, kill = { _, _ -> }, startTime = { null }, sleep = {})

        assertEquals(0, reaper.reap())
        assertFalse(file.exists())
    }

    @Test
    fun `never signals pid 1, the app's own pid or its own group`() {
        val store = tempStore()
        pidFile(store, "one", "1 500 term\n")
        val (selfPid, selfGroup) = ProcessStartTime.selfIds() ?: (0 to 0)
        if (selfPid > 1) pidFile(store, "self", "$selfPid 500 term\n")
        if (selfGroup > 1) pidFile(store, "group", "$selfGroup 500 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { 500L },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue(signals.isEmpty())
    }

    @Test
    fun `an unknown start time is never treated as the orphan`() {
        val store = tempStore()
        pidFile(store, "zero", "4242 0 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { 777L },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue(signals.isEmpty())
    }

    @Test
    fun `root kinds are deleted with no kill call`() {
        val store = tempStore()
        val rootProc = pidFile(store, "root-p", "1234 500 root-proc\n")
        val rootTerm = pidFile(store, "root-t", "5678 600 root-term\n")
        val normalProc = pidFile(store, "normal-p", "9999 700 proc\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        var alive = true
        val reaper = OrphanReaper(
            store,
            kill = { pid, signal ->
                signals += pid to signal
                if (signal == 15) alive = false
            },
            startTime = { if (alive) 700L else null },
            sleep = {}
        )

        val killed = reaper.reap()
        assertEquals(1, killed)
        assertEquals(listOf(9999 to 15), signals)
        assertFalse("root-proc file must be deleted", rootProc.exists())
        assertFalse("root-term file must be deleted", rootTerm.exists())
        assertFalse("normal proc file must be deleted", normalProc.exists())
    }

    // --------------------------------------- leader already exited (L-06)

    @Test
    fun `kills the group when the leader exited but members remain`() {
        val store = tempStore()
        val file = pidFile(store, "term-3", "4242 777 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()
        var members = listOf(4300, 4301)

        val reaper = OrphanReaper(
            store,
            killGroupOnly = { pid, signal ->
                signals += pid to signal
                if (signal == 15) members = emptyList()
            },
            startTime = { null },
            groupMembers = { pgrp -> if (pgrp == 4242) members else emptyList() },
            leaderExists = { false },
            sleep = {}
        )

        assertEquals(1, reaper.reap())
        assertEquals(listOf(4242 to 15), signals)
        assertFalse(file.exists())
    }

    @Test
    fun `escalates to SIGKILL when the group outlives SIGTERM`() {
        val store = tempStore()
        pidFile(store, "term-4", "4242 777 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            killGroupOnly = { pid, signal -> signals += pid to signal },
            startTime = { null },
            groupMembers = { if (it == 4242) listOf(4300) else emptyList() },
            leaderExists = { false },
            sleep = {}
        )

        assertEquals(1, reaper.reap())
        assertEquals(listOf(4242 to 15, 4242 to 9), signals)
    }

    @Test
    fun `a gone leader with an empty group signals nothing`() {
        val store = tempStore()
        val file = pidFile(store, "term-5", "4242 777 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { null },
            groupMembers = { emptyList() },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue(signals.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `a recycled leader is never signalled even when its group id is live`() {
        val store = tempStore()
        val file = pidFile(store, "term-6", "4242 777 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { 999L },
            groupMembers = { listOf(5000) },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue(signals.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `a record from an earlier boot is dropped without a signal`() {
        val store = tempStore()
        val file = pidFile(store, "term-7", "4242 777 term boot-a\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { null },
            groupMembers = { listOf(5000) },
            currentBootId = { "boot-b" },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue("a pre-reboot pid means nothing now", signals.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `a same-boot record with no start time reaps its group`() {
        val store = tempStore()
        pidFile(store, "term-8", "4242 0 term boot-a\n")
        val signals = mutableListOf<Pair<Int, Int>>()
        var members = listOf(5000)

        val reaper = OrphanReaper(
            store,
            killGroupOnly = { pid, signal ->
                signals += pid to signal
                if (signal == 15) members = emptyList()
            },
            startTime = { null },
            groupMembers = { members },
            currentBootId = { "boot-a" },
            leaderExists = { false },
            sleep = {}
        )

        assertEquals(1, reaper.reap())
        assertEquals(listOf(4242 to 15), signals)
    }

    @Test
    fun `an unreadable current boot id never resurrects a recorded group`() {
        val store = tempStore()
        val file = pidFile(store, "term-9", "4242 777 term boot-a\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { null },
            groupMembers = { listOf(5000) },
            currentBootId = { null },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue(signals.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `a live leader with an unreadable stat is not treated as gone`() {
        val store = tempStore()
        pidFile(store, "term-10", "4242 777 term boot-a\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { null },
            groupMembers = { listOf(5000) },
            currentBootId = { "boot-a" },
            leaderExists = { true },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue("an unreadable stat is not proof the leader is gone", signals.isEmpty())
    }

    @Test
    fun `an ancient legacy pidfile is dropped without a signal`() {
        val store = tempStore()
        val file = pidFile(store, "term-11", "4242 777 term\n")
        val stale = System.currentTimeMillis() - 25L * 60 * 60 * 1000
        assertTrue(file.setLastModified(stale))
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            killGroupOnly = { pid, signal -> signals += pid to signal },
            startTime = { null },
            groupMembers = { listOf(5000) },
            leaderExists = { false },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue("a 25 h old pid cannot identify a live group", signals.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `a legacy record whose start time is after this boot is dropped`() {
        val store = tempStore()
        val file = pidFile(store, "term-12", "4242 999999999 term\n")
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            killGroupOnly = { pid, signal -> signals += pid to signal },
            startTime = { null },
            groupMembers = { listOf(5000) },
            uptimeTicks = { 1_000L },
            leaderExists = { false },
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue("a start time above the uptime predates this boot", signals.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `a pidfile this run just wrote is skipped and kept`() {
        val store = tempStore()
        val startedAt = System.currentTimeMillis()
        val file = pidFile(store, "term-13", "4242 777 term boot-a\n")
        assertTrue(file.setLastModified(startedAt))
        val signals = mutableListOf<Pair<Int, Int>>()

        val reaper = OrphanReaper(
            store,
            kill = { pid, signal -> signals += pid to signal },
            startTime = { 777L },
            currentBootId = { "boot-a" },
            skipPidFilesNewerThan = startedAt,
            sleep = {}
        )

        assertEquals(0, reaper.reap())
        assertTrue("a live session of this run must not be signalled", signals.isEmpty())
        assertTrue("the live session's pidfile must survive", file.exists())
    }

    @Test
    fun `an old boot-id record is still reaped`() {
        val store = tempStore()
        pidFile(store, "term-14", "4242 777 term boot-a\n").setLastModified(
            System.currentTimeMillis() - 25L * 60 * 60 * 1000
        )
        val signals = mutableListOf<Pair<Int, Int>>()
        var members = listOf(5000)

        val reaper = OrphanReaper(
            store,
            killGroupOnly = { pid, signal ->
                signals += pid to signal
                if (signal == 15) members = emptyList()
            },
            startTime = { null },
            groupMembers = { members },
            currentBootId = { "boot-a" },
            leaderExists = { false },
            sleep = {}
        )

        assertEquals("age must not apply to a boot-safe record", 1, reaper.reap())
        assertEquals(listOf(4242 to 15), signals)
    }
}
