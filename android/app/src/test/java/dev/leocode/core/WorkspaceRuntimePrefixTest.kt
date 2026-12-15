package dev.leocode.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceRuntimePrefixTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun workspace(): Workspace = Workspace(temp.newFolder())

    @Test
    fun `python maps to the legacy usr prefix`() {
        val workspace = workspace()
        assertEquals(workspace.usr, workspace.runtimePrefix("python"))
        assertEquals("usr", workspace.runtimePrefix("python").name)
    }

    @Test
    fun `other runtimes map under runtimesRoot`() {
        val workspace = workspace()
        assertEquals(File(workspace.runtimesRoot, "node"), workspace.runtimePrefix("node"))
        assertEquals(File(workspace.runtimesRoot, "php"), workspace.runtimePrefix("php"))
        assertEquals(File(workspace.runtimesRoot, "java"), workspace.runtimePrefix("java"))
        assertEquals(File(workspace.runtimesRoot, "ruby-3"), workspace.runtimePrefix("ruby-3"))
    }

    @Test
    fun `invalid runtime ids are rejected`() {
        val workspace = workspace()
        for (id in listOf("", "a", "Python", "1node", "node_js", "../node", "node/x", "a".repeat(34))) {
            assertThrows(IllegalArgumentException::class.java) {
                workspace.runtimePrefix(id)
            }
        }
    }

    @Test
    fun `ensure creates the runtimes root`() {
        val workspace = workspace()
        workspace.ensure()
        assertTrue(workspace.runtimesRoot.isDirectory)
        assertTrue(workspace.usr.isDirectory)
    }

    @Test
    fun `childEnv PATH JAVA_HOME LD_LIBRARY_PATH PYTHONHOME and SSL cover every runtime`() {
        val workspace = workspace()
        val env = workspace.childEnv()

        val nodePrefix = File(workspace.runtimesRoot, "node")
        val phpPrefix = File(workspace.runtimesRoot, "php")
        val javaPrefix = File(workspace.runtimesRoot, "java")
        val javaHome = File(javaPrefix, "lib/jvm")

        assertEquals(
            listOf(
                File(workspace.usr, "bin").absolutePath,
                File(nodePrefix, "bin").absolutePath,
                File(phpPrefix, "bin").absolutePath,
                File(javaHome, "bin").absolutePath,
                File(javaPrefix, "bin").absolutePath,
                "/system/bin",
                "/system/xbin"
            ).joinToString(":"),
            env["PATH"]
        )
        assertEquals(javaHome.absolutePath, env["JAVA_HOME"])
        assertEquals(
            // Runtime libs come before usr/lib so Termux libsqlite3 shadows
            // CPython's stripped copy for Node/PHP (see Workspace.childEnv).
            listOf(
                File(nodePrefix, "lib").absolutePath,
                File(phpPrefix, "lib").absolutePath,
                File(javaPrefix, "lib").absolutePath,
                File(javaHome, "lib").absolutePath,
                File(javaHome, "lib/server").absolutePath,
                File(workspace.usr, "lib").absolutePath
            ).joinToString(":"),
            env["LD_LIBRARY_PATH"]
        )
        assertEquals(workspace.usr.absolutePath, env["PYTHONHOME"])
        assertEquals(
            File(workspace.usr, "etc/ca-certificates.pem").absolutePath,
            env["SSL_CERT_FILE"]
        )
        assertEquals("/dev/null", env["OPENSSL_CONF"])
    }
}
