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

class JavaLanguageProviderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun stageFakeJdk(workspace: Workspace): Pair<File, File> {
        val jdkHome = File(workspace.runtimePrefix("java"), "lib/jvm")
        val bin = File(jdkHome, "bin").apply { mkdirs() }
        val java = File(bin, "java").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
        val jshell = File(bin, "jshell").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
        return java to jshell
    }

    @Test
    fun `descriptor adheres to contract`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = JavaLanguageProvider(workspace)

        val desc = provider.descriptor()
        assertEquals("java", desc.id)
        assertEquals("Java", desc.displayName)
        assertEquals(listOf("java"), desc.extensions)
        assertEquals("java", desc.runtimeId)
        assertTrue(desc.supportsRepl)
        assertTrue(desc.requiresRuntime)
        assertEquals(listOf("script"), desc.trustTriggers)
        assertTrue(desc.templateFiles?.contains("Main.java") == true)
    }

    @Test
    fun `project template creates standard files`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = JavaLanguageProvider(workspace)

        val template = provider.projectTemplate()
        assertNotNull(template)
        assertEquals("Java Project", template!!.name)
        val paths = template.files.map { it.path }
        assertTrue("Main.java in template", paths.contains("Main.java"))
        assertTrue("README.md in template", paths.contains("README.md"))
        assertTrue(".gitignore in template", paths.contains(".gitignore"))

        val main = template.files.first { it.path == "Main.java" }
        assertTrue(main.content.contains("public class Main"))
        assertTrue(main.content.contains("Hello from LeoCode Java!"))

        val gitignore = template.files.first { it.path == ".gitignore" }
        assertTrue(gitignore.content.contains("*.class"))
        assertTrue(gitignore.content.contains("out/"))
    }

    @Test
    fun `traceback parser extracts frames correctly`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = JavaLanguageProvider(workspace)

        val output = """
            Exception in thread "main" java.lang.RuntimeException: boom
                at com.example.Main.main(Main.java:3)
            Caused by: java.lang.IllegalStateException: bad state
                at com.example.Helper.run(Helper.java:7)
        """.trimIndent()

        val frames = provider.parseTraceback(output)
        assertEquals(2, frames.size)
        assertEquals("Main.java", frames[0].file)
        assertEquals(3, frames[0].line)
        assertEquals("com.example.Main.main", frames[0].function)

        assertEquals("Helper.java", frames[1].file)
        assertEquals(7, frames[1].line)
        assertEquals("com.example.Helper.run", frames[1].function)
    }

    @Test
    fun `classifyError extracts compile errors and runtime exceptions`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = JavaLanguageProvider(workspace)

        val compile = provider.classifyError(
            "Main.java:3: error: ';' expected\n" +
                "        System.out.println(\"hi\"\n" +
                "                           ^\n" +
                "1 error"
        )
        assertNotNull(compile)
        assertEquals("CompileError", compile!!.kind)
        assertEquals("';' expected", compile.message)
        assertNull(compile.actionHint)

        val runtime = provider.classifyError(
            "Exception in thread \"main\" java.lang.ArithmeticException: / by zero\n" +
                "\tat com.example.Main.main(Main.java:3)"
        )
        assertNotNull(runtime)
        assertEquals("ArithmeticException", runtime!!.kind)
        assertEquals("/ by zero", runtime.message)

        val notFound = provider.classifyError(
            "Exception in thread \"main\" java.lang.ClassNotFoundException: com.example.Missing"
        )
        assertNotNull(notFound)
        assertEquals("ClassNotFound", notFound!!.kind)
        assertEquals("com.example.Missing", notFound.message)

        val unknown = provider.classifyError("Everything finished normally.")
        assertNull(unknown)
    }

    @Test
    fun `buildRunCommand fails closed with E_NO_RUNTIME when runtime missing`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = JavaLanguageProvider(workspace)
        val project = temp.newFolder("project")

        try {
            provider.buildRunCommand(project, "Main.java")
            fail("expected BridgeException(E_NO_RUNTIME)")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_NO_RUNTIME, e.errorCode)
        }
    }

    @Test
    fun `buildRunCommand succeeds when runtime java is executable`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val (java, _) = stageFakeJdk(workspace)
        val provider = JavaLanguageProvider(workspace)
        val project = temp.newFolder("project")

        val plan = provider.buildRunCommand(project, "Main.java")
        assertEquals(listOf(java.absolutePath, "Main.java"), plan.argv)
        assertEquals(project, plan.cwd)
        assertEquals("script", plan.trustAction)
        assertTrue(
            "JAVA_HOME ends with lib/jvm",
            plan.env["JAVA_HOME"]?.endsWith(File("lib", "jvm").path) == true
        )
        assertEquals(workspace.tmp.absolutePath, plan.env["TMPDIR"])
        assertTrue(plan.env["PATH"]!!.contains(File("lib/jvm/bin").path))
        assertTrue(plan.env["LD_LIBRARY_PATH"]!!.contains(File("lib/jvm/lib/server").path))
    }

    @Test
    fun `buildReplCommand uses jshell from JDK`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val (_, jshell) = stageFakeJdk(workspace)
        val provider = JavaLanguageProvider(workspace)
        val project = temp.newFolder("project")

        val plan = provider.buildReplCommand(project)
        assertNotNull(plan)
        assertEquals(listOf(jshell.absolutePath), plan!!.argv)
        assertTrue(
            "JAVA_HOME ends with lib/jvm",
            plan.env["JAVA_HOME"]?.endsWith(File("lib", "jvm").path) == true
        )
    }

    @Test
    fun `childEnv merges extraEnv`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = JavaLanguageProvider(workspace, mapOf("EXTRA_FLAG" to "1"))
        val project = temp.newFolder("project")

        val env = provider.childEnv(project)
        assertEquals("1", env["EXTRA_FLAG"])
        assertTrue(
            "JAVA_HOME ends with lib/jvm",
            env["JAVA_HOME"]?.endsWith(File("lib", "jvm").path) == true
        )
    }
}
