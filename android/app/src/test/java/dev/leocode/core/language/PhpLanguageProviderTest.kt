package dev.leocode.core.language

import dev.leocode.bridge.BridgeException
import dev.leocode.bridge.ErrorCode
import dev.leocode.core.Workspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PhpLanguageProviderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun createWorkspace(): Workspace {
        val root = temp.newFolder("files")
        return Workspace(root)
    }

    private fun installFakePhp(workspace: Workspace): File {
        val prefix = workspace.runtimePrefix("php")
        val bin = File(prefix, "bin").apply { mkdirs() }
        return File(bin, "php").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
    }

    @Test
    fun `descriptor adheres to contract`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)

        val desc = provider.descriptor()
        assertEquals("php", desc.id)
        assertEquals("PHP", desc.displayName)
        assertEquals(listOf("php"), desc.extensions)
        assertEquals("php", desc.runtimeId)
        assertTrue(desc.supportsRepl)
        assertTrue(desc.requiresRuntime)
        assertEquals(listOf("script"), desc.trustTriggers)
        assertTrue(desc.templateFiles.contains("index.php"))
        assertTrue(desc.templateFiles.contains("README.md"))
        assertTrue(desc.templateFiles.contains(".gitignore"))
    }

    @Test
    fun `project template creates standard files`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)

        val template = provider.projectTemplate()
        assertNotNull(template)
        assertEquals("PHP Project", template!!.name)
        val paths = template.files.map { it.path }
        assertTrue("index.php in template", paths.contains("index.php"))
        assertTrue("README.md in template", paths.contains("README.md"))
        assertTrue(".gitignore in template", paths.contains(".gitignore"))

        val index = template.files.first { it.path == "index.php" }
        assertTrue(index.content.contains("<?php"))
        assertTrue(index.content.contains("Hello from LeoCode PHP!"))

        val gitignore = template.files.first { it.path == ".gitignore" }
        assertTrue(gitignore.content.contains("vendor/"))
    }

    @Test
    fun `buildRunCommand fails closed with E_NO_RUNTIME when runtime missing`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)
        val project = temp.newFolder("project")

        try {
            provider.buildRunCommand(project, "index.php")
            fail("expected BridgeException(E_NO_RUNTIME)")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_NO_RUNTIME, e.errorCode)
        }
    }

    @Test
    fun `buildRunCommand fails closed when php is not executable`() {
        val workspace = createWorkspace()
        val prefix = workspace.runtimePrefix("php")
        val bin = File(prefix, "bin").apply { mkdirs() }
        File(bin, "php").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(false)
        }
        val provider = PhpLanguageProvider(workspace)
        val project = temp.newFolder("project")

        try {
            provider.buildRunCommand(project, "index.php")
            fail("expected BridgeException(E_NO_RUNTIME)")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_NO_RUNTIME, e.errorCode)
        }
    }

    @Test
    fun `buildRunCommand succeeds when php is executable`() {
        val workspace = createWorkspace()
        val fakePhp = installFakePhp(workspace)
        val provider = PhpLanguageProvider(workspace)
        val project = temp.newFolder("project")

        val plan = provider.buildRunCommand(project, "index.php")
        assertEquals(listOf(fakePhp.absolutePath, "index.php"), plan.argv)
        assertEquals(project, plan.cwd)
        assertEquals("script", plan.trustAction)

        val prefix = workspace.runtimePrefix("php")
        assertEquals(
            File(prefix, "bin").absolutePath + ":/system/bin:/system/xbin",
            plan.env["PATH"]
        )
        assertEquals(File(prefix, "lib").absolutePath, plan.env["LD_LIBRARY_PATH"])
        assertEquals(
            File(File(prefix, "etc"), "php").absolutePath,
            plan.env["PHPRC"]
        )
        assertEquals("/dev/null", plan.env["OPENSSL_CONF"])
        assertEquals(workspace.tmp.absolutePath, plan.env["TMPDIR"])
        assertNull(plan.env["PYTHONHOME"])
    }

    @Test
    fun `childEnv merges extraEnv over base env`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(
            workspace,
            extraEnv = mapOf("CUSTOM" to "1", "TMPDIR" to "/custom/tmp")
        )
        val project = temp.newFolder("project")

        val env = provider.childEnv(project)
        assertEquals("1", env["CUSTOM"])
        assertEquals("/custom/tmp", env["TMPDIR"])
        assertTrue(env.containsKey("PHPRC"))
    }

    @Test
    fun `buildReplCommand uses php dash a`() {
        val workspace = createWorkspace()
        val fakePhp = installFakePhp(workspace)
        val provider = PhpLanguageProvider(workspace)
        val project = temp.newFolder("project")

        val plan = provider.buildReplCommand(project)
        assertNotNull(plan)
        assertEquals(listOf(fakePhp.absolutePath, "-a"), plan!!.argv)
        assertEquals(workspace.tmp.absolutePath, plan.env["TMPDIR"])
    }

    @Test
    fun `buildReplCommand returns plan even when php is missing`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)
        val project = temp.newFolder("project")

        val plan = provider.buildReplCommand(project)
        assertNotNull(plan)
        val prefix = workspace.runtimePrefix("php")
        assertEquals(
            listOf(File(prefix, "bin/php").absolutePath, "-a"),
            plan!!.argv
        )
    }

    @Test
    fun `parseTraceback extracts frames from php error lines`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)

        val output = """
            PHP Warning: Undefined variable ${'$'}x in /data/app/index.php on line 5
            PHP Fatal error: Call to undefined function foo() in /data/app/index.php on line 12
            Parse error: syntax error, unexpected token "}" in /data/app/lib.php on line 3
            Warning: include(x.php): Failed to open stream in /data/app/main.php on line 7
        """.trimIndent()

        val frames = provider.parseTraceback(output)
        assertEquals(4, frames.size)

        assertEquals("/data/app/index.php", frames[0].file)
        assertEquals(5, frames[0].line)

        assertEquals("/data/app/index.php", frames[1].file)
        assertEquals(12, frames[1].line)

        assertEquals("/data/app/lib.php", frames[2].file)
        assertEquals(3, frames[2].line)

        assertEquals("/data/app/main.php", frames[3].file)
        assertEquals(7, frames[3].line)
    }

    @Test
    fun `parseTraceback returns empty list when no php errors`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)

        assertTrue(provider.parseTraceback("Hello from LeoCode PHP!").isEmpty())
    }

    @Test
    fun `classifyError extracts parse error`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)

        val summary = provider.classifyError(
            "PHP Parse error: syntax error, unexpected end of file in /path/index.php on line 3"
        )
        assertNotNull(summary)
        assertEquals("ParseError", summary!!.kind)
        assertEquals(
            "syntax error, unexpected end of file in /path/index.php on line 3",
            summary.message
        )

        val bare = provider.classifyError(
            "Parse error: syntax error, unexpected token in /path/index.php on line 1"
        )
        assertNotNull(bare)
        assertEquals("ParseError", bare!!.kind)
        assertEquals(
            "syntax error, unexpected token in /path/index.php on line 1",
            bare.message
        )
    }

    @Test
    fun `classifyError extracts undefined function`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)

        val summary = provider.classifyError(
            "PHP Fatal error: Call to undefined function foo() in /path/index.php on line 2"
        )
        assertNotNull(summary)
        assertEquals("UndefinedFunction", summary!!.kind)
        assertEquals(
            "Call to undefined function foo() in /path/index.php on line 2",
            summary.message
        )
        assertNotNull(summary.actionHint)
        assertTrue(summary.actionHint!!.contains("foo"))
    }

    @Test
    fun `classifyError extracts file not found and generic fatal errors`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)

        val missing = provider.classifyError(
            "PHP Fatal error: require(): Failed opening required '/path/missing.php' in /path/index.php on line 4"
        )
        assertNotNull(missing)
        assertEquals("FileNotFound", missing!!.kind)

        val noSuch = provider.classifyError(
            "PHP Fatal error: Failed opening required 'x.php': No such file or directory in /path/index.php on line 4"
        )
        assertNotNull(noSuch)
        assertEquals("FileNotFound", noSuch!!.kind)

        val generic = provider.classifyError(
            "PHP Fatal error: Allowed memory size exhausted in /path/index.php on line 9"
        )
        assertNotNull(generic)
        assertEquals("FatalError", generic!!.kind)
        assertEquals(
            "Allowed memory size exhausted in /path/index.php on line 9",
            generic.message
        )
    }

    @Test
    fun `classifyError returns null for non-error output`() {
        val workspace = createWorkspace()
        val provider = PhpLanguageProvider(workspace)

        assertNull(provider.classifyError("Hello from LeoCode PHP!"))
        assertNull(
            provider.classifyError(
                "PHP Warning: Undefined variable x in /path/index.php on line 5"
            )
        )
    }
}
