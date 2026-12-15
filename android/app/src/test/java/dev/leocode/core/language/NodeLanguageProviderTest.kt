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

class NodeLanguageProviderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun stageFakeNode(workspace: Workspace): File {
        val prefix = workspace.runtimePrefix("node")
        val bin = File(prefix, "bin").apply { mkdirs() }
        return File(bin, "node").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
    }

    @Test
    fun `descriptor adheres to contract`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = NodeLanguageProvider(workspace)

        val desc = provider.descriptor()
        assertEquals("node", desc.id)
        assertEquals("Node.js", desc.displayName)
        assertEquals(listOf("js", "mjs", "cjs"), desc.extensions)
        assertTrue(desc.extensions!!.containsAll(listOf("js", "mjs", "cjs")))
        assertEquals("node", desc.runtimeId)
        assertTrue(desc.supportsRepl ?: false)
        assertTrue(desc.requiresRuntime ?: false)
        assertEquals(listOf("script"), desc.trustTriggers)
        assertTrue(desc.templateFiles?.contains("main.js") == true)
        assertTrue(desc.templateFiles?.contains("package.json") == true)
    }

    @Test
    fun `buildRunCommand fails closed with E_NO_RUNTIME when runtime missing`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = NodeLanguageProvider(workspace)
        val project = temp.newFolder("project")

        try {
            provider.buildRunCommand(project, "main.js")
            fail("expected BridgeException(E_NO_RUNTIME)")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_NO_RUNTIME, e.errorCode)
            assertEquals(
                "Node.js is not installed. Install it from the Runtimes tab to run .js files.",
                e.message
            )
        }
    }

    @Test
    fun `buildRunCommand fails closed with E_NO_RUNTIME when node is not executable`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val prefix = workspace.runtimePrefix("node")
        val bin = File(prefix, "bin").apply { mkdirs() }
        File(bin, "node").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(false)
        }
        val provider = NodeLanguageProvider(workspace)
        val project = temp.newFolder("project")

        try {
            provider.buildRunCommand(project, "main.js")
            fail("expected BridgeException(E_NO_RUNTIME)")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_NO_RUNTIME, e.errorCode)
        }
    }

    @Test
    fun `buildRunCommand succeeds when runtime node is executable`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val fakeNode = stageFakeNode(workspace)
        val prefix = workspace.runtimePrefix("node")
        val provider = NodeLanguageProvider(workspace, extraEnv = mapOf("EXTRA" to "1"))
        val project = temp.newFolder("project")

        val plan = provider.buildRunCommand(project, "main.js")
        assertEquals(listOf(fakeNode.absolutePath, "main.js"), plan.argv)
        assertEquals(project, plan.cwd)
        assertEquals("script", plan.trustAction)
        assertEquals(
            "${File(prefix, "bin").absolutePath}:/system/bin:/system/xbin",
            plan.env["PATH"]
        )
        assertEquals(File(prefix, "lib").absolutePath, plan.env["LD_LIBRARY_PATH"])
        assertEquals(
            File(File(prefix, "lib"), "node_modules").absolutePath,
            plan.env["NODE_PATH"]
        )
        assertEquals(workspace.tmp.absolutePath, plan.env["TMPDIR"])
        assertEquals("/dev/null", plan.env["OPENSSL_CONF"])
        assertEquals("1", plan.env["EXTRA"])
    }

    @Test
    fun `buildReplCommand runs node with no arguments`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val fakeNode = stageFakeNode(workspace)
        val prefix = workspace.runtimePrefix("node")
        val provider = NodeLanguageProvider(workspace)
        val project = temp.newFolder("project")

        val plan = provider.buildReplCommand(project)
        assertNotNull(plan)
        assertEquals(listOf(fakeNode.absolutePath), plan!!.argv)
        assertEquals(
            "${File(prefix, "bin").absolutePath}:/system/bin:/system/xbin",
            plan.env["PATH"]
        )
        assertEquals(File(prefix, "lib").absolutePath, plan.env["LD_LIBRARY_PATH"])
        assertEquals(
            File(File(prefix, "lib"), "node_modules").absolutePath,
            plan.env["NODE_PATH"]
        )
        assertEquals(workspace.tmp.absolutePath, plan.env["TMPDIR"])
    }

    @Test
    fun `traceback parser extracts frames correctly`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = NodeLanguageProvider(workspace)

        val output = """
            ReferenceError: greet is not defined
                at greet (/data/user/0/app/files/workspaces/default/main.js:12:34)
                at /data/user/0/app/files/workspaces/default/main.mjs:20:5
                at node:internal/modules/run_main:164:12
            Node.js v22.0.0
        """.trimIndent()

        val frames = provider.parseTraceback(output)
        assertEquals(2, frames.size)
        assertEquals("/data/user/0/app/files/workspaces/default/main.js", frames[0].file)
        assertEquals(12, frames[0].line)
        assertEquals("greet", frames[0].function)

        assertEquals("/data/user/0/app/files/workspaces/default/main.mjs", frames[1].file)
        assertEquals(20, frames[1].line)
        assertNull(frames[1].function)
    }

    @Test
    fun `classifyError extracts common node errors`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = NodeLanguageProvider(workspace)

        val syntax = provider.classifyError(
            "/data/app/main.js:1\nconst x = ;\n          ^\nSyntaxError: Unexpected token ';'\n" +
                "    at greet (/data/app/main.js:12:34)\nNode.js v22.0.0"
        )
        assertNotNull(syntax)
        assertEquals("SyntaxError", syntax!!.kind)
        assertEquals("Unexpected token ';'", syntax.message)

        val reference = provider.classifyError("ReferenceError: greet is not defined")
        assertNotNull(reference)
        assertEquals("ReferenceError", reference!!.kind)
        assertEquals("greet is not defined", reference.message)

        val type = provider.classifyError("TypeError: greet is not a function")
        assertNotNull(type)
        assertEquals("TypeError", type!!.kind)
        assertEquals("greet is not a function", type.message)

        val module = provider.classifyError(
            "Error: Cannot find module 'lodash'\nRequire stack:\n- /data/app/main.js\n" +
                "    at Module._resolveFilename (node:internal/modules/cjs/loader:1147:15)\nNode.js v22.0.0"
        )
        assertNotNull(module)
        assertEquals("ModuleNotFound", module!!.kind)
        assertEquals("Cannot find module 'lodash'", module.message)
        assertEquals(
            "Install it with npm after adding it to package.json, e.g. npm install lodash",
            module.actionHint
        )

        assertNull(provider.classifyError("Everything finished normally."))
    }

    @Test
    fun `project template creates standard files`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val provider = NodeLanguageProvider(workspace)

        val template = provider.projectTemplate()
        assertNotNull(template)
        assertEquals("Node.js Project", template!!.name)
        val paths = template.files.map { it.path }
        assertTrue("main.js in template", paths.contains("main.js"))
        assertTrue("package.json in template", paths.contains("package.json"))
        assertTrue("README.md in template", paths.contains("README.md"))
        assertTrue(".gitignore in template", paths.contains(".gitignore"))

        val mainJs = template.files.first { it.path == "main.js" }
        assertTrue(mainJs.content.contains("console.log"))

        val packageJson = template.files.first { it.path == "package.json" }
        assertTrue(packageJson.content.contains("\"name\": \"leocode-node-project\""))
        assertTrue(packageJson.content.contains("\"private\": true"))
        assertTrue(packageJson.content.contains("\"type\": \"module\""))

        val gitignore = template.files.first { it.path == ".gitignore" }
        assertTrue(gitignore.content.contains("node_modules/"))
    }
}
