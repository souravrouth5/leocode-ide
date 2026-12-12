package dev.leocode.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Gate 9: paths the JVM cannot exercise — a real `/system/bin/sh` child with a
 * real-time timeout (R-01) and a real directory fsync behind `AtomicWriter`
 * (S-15) on Android's ext4/f2fs.
 */
@RunWith(AndroidJUnit4::class)
class ProcessAndDiskInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private val shell = if (File("/system/bin/sh").canExecute()) {
        "/system/bin/sh"
    } else {
        "/bin/sh"
    }

    @Test
    fun shell_runner_executes_a_real_command() {
        val runner = RootManager.ProcessShellRunner()

        val result = runner.run(listOf(shell, "-c", "id"), timeoutMs = 10_000)

        assertEquals(0, result.exitCode)
        assertTrue("unexpected output: '${result.stdout}'", result.stdout.contains("uid="))
    }

    @Test
    fun shell_runner_times_out_a_real_hanging_command() {
        val runner = RootManager.ProcessShellRunner()

        val started = System.currentTimeMillis()
        val result = runner.run(listOf(shell, "-c", "sleep 5"), timeoutMs = 300)
        val elapsed = System.currentTimeMillis() - started

        assertEquals(-1, result.exitCode)
        assertTrue("expected a timeout notice, got '${result.stderr}'", result.stderr.contains("timeout"))
        assertTrue("returned after ${elapsed}ms, timeout was ignored", elapsed < 3_000)
    }

    @Test
    fun atomic_write_syncs_the_parent_directory_on_device() {
        val dir = File(context.filesDir, "atomic-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        try {
            val target = File(dir, "notes.txt")

            AtomicWriter.write(target, "hello".toByteArray())

            assertArrayEquals("hello".toByteArray(), target.readBytes())
            // Run the production fsync itself: a mount that refuses a directory
            // fsync would make the S-15 durability claim false on this device.
            AtomicWriter.syncDirectoryNow(dir)
            assertTrue("no temp file may be left", dir.listFiles()!!.none { it.name.endsWith(".tmp") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
