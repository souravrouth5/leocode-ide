package dev.leocode.bridge

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeHandlerTest {

    @Test
    fun `uninstall is busy while its own install is in flight`() {
        val jobs = RuntimeJobRegistry()
        val flag = AtomicBoolean(false)
        assertNull(jobs.tryRegister("python", flag))

        // Same id: a job is already running under this key.
        assertEquals("python", jobs.busyIdForUninstall("python"))
        // A different id: the download cache is shared, so any job blocks it.
        assertEquals("python", jobs.busyIdForUninstall("other"))
        assertTrue(jobs.isBusy())
        assertTrue(jobs.isBusy("python"))

        jobs.unregister("python", flag)
        assertNull(jobs.busyIdForUninstall("python"))
        assertFalse(jobs.isBusy())
    }

    @Test
    fun `uninstall is allowed when no job is in flight`() {
        val jobs = RuntimeJobRegistry()
        assertNull(jobs.busyIdForUninstall("python"))
        assertFalse(jobs.isBusy("python"))
    }

    @Test
    fun `a second install for the same id is rejected while the first runs`() {
        val jobs = RuntimeJobRegistry()
        val first = AtomicBoolean(false)
        val second = AtomicBoolean(false)
        assertNull(jobs.tryRegister("python", first))
        assertEquals("python", jobs.tryRegister("python", second))
        jobs.unregister("python", first)
        assertNull(jobs.tryRegister("python", second))
    }
}
