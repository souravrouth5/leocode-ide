package dev.leocode.bridge

import dev.leocode.core.PathJail
import dev.leocode.core.Workspace
import dev.leocode.core.language.LanguageProvider
import dev.leocode.core.language.LanguageRegistry
import dev.leocode.core.language.PythonLanguageProvider
import dev.leocode.core.language.RunCommandPlan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LanguageHandlerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private class FakeProvider(
        override val id: String = "test-lang",
        override val displayName: String = "Test Language",
        override val runtimeId: String? = null,
        override val extensions: List<String> = listOf("test"),
        override val supportsRepl: Boolean = false,
        override val trustTriggers: List<String> = emptyList(),
        override val requiresRuntime: Boolean = false
    ) : LanguageProvider {
        override fun buildRunCommand(projectDir: File, fileRelPath: String): RunCommandPlan =
            RunCommandPlan(argv = listOf("test-runner", fileRelPath), env = mapOf("TEST" to "true"), cwd = projectDir)
    }

    @Test
    fun `language list returns registered descriptors`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val jail = PathJail(workspace.workspacesRoot)
        val registry = LanguageRegistry(listOf(PythonLanguageProvider(workspace), FakeProvider()))

        val handler = LanguageHandler(registry, { workspace.root }, jail, json)
        val result = handler.handle("language.list", buildJsonObject {})
        val reply = json.decodeFromJsonElement(LanguageListReply.serializer(), result)

        val languages = reply.languages ?: emptyList()
        assertEquals(2, languages.size)
        assertEquals("python", languages[0].id)
        assertEquals("test-lang", languages[1].id)
    }

    @Test
    fun `language list works when registry is empty`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val jail = PathJail(workspace.workspacesRoot)
        val registry = LanguageRegistry(emptyList())

        val handler = LanguageHandler(registry, { workspace.root }, jail, json)
        val result = handler.handle("language.list", buildJsonObject {})
        val reply = json.decodeFromJsonElement(LanguageListReply.serializer(), result)

        assertTrue((reply.languages ?: emptyList()).isEmpty())
    }

    @Test
    fun `language plan returns run plan for supported file`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val project = temp.newFolder("project")
        val jail = PathJail(workspace.workspacesRoot)
        val registry = LanguageRegistry(listOf(FakeProvider()))

        val handler = LanguageHandler(registry, { project }, jail, json)
        val req = buildJsonObject {
            put("file", "script.test")
        }
        val result = handler.handle("language.plan", req)
        val reply = json.decodeFromJsonElement(LanguagePlanReply.serializer(), result)

        assertEquals("test-lang", reply.languageId)
        assertEquals(listOf("test-runner", "script.test"), reply.argv)
        assertEquals("true", reply.env?.get("TEST"))
        assertEquals(project.absolutePath, reply.cwd)
    }

    @Test
    fun `language plan maps a malformed payload to E_BAD_ENVELOPE`() {
        // L-4: decode via decodePayload, like every other handler, so a
        // schema failure is a typed E_BAD_ENVELOPE instead of a raw
        // SerializationException surfacing as E_INTERNAL.
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val jail = PathJail(workspace.workspacesRoot)
        val handler = LanguageHandler(registry = LanguageRegistry(listOf(FakeProvider())), activeRoot = { workspace.root }, jail = jail, json = json)

        try {
            // `file` must be a string; a number is a malformed envelope.
            handler.handle("language.plan", buildJsonObject { put("file", 42) })
            fail("expected BridgeException(E_BAD_ENVELOPE)")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_BAD_ENVELOPE, e.errorCode)
        }
    }

    @Test
    fun `language plan maps an out-of-jail project to E_PATH_OUTSIDE_ROOT`() {
        // L-4: an absolute project outside the jail throws SecurityException
        // in PathJail; the handler must map it like the other handlers.
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val outside = temp.newFolder("outside")
        val jail = PathJail(workspace.workspacesRoot)
        val handler = LanguageHandler(registry = LanguageRegistry(listOf(FakeProvider())), activeRoot = { workspace.root }, jail = jail, json = json)

        try {
            handler.handle(
                "language.plan",
                buildJsonObject {
                    put("file", "script.test")
                    put("project", outside.absolutePath)
                }
            )
            fail("expected BridgeException(E_PATH_OUTSIDE_ROOT)")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_PATH_OUTSIDE_ROOT, e.errorCode)
        }
    }

    @Test
    fun `language plan resolves a relative project against the active root`() {
        // L-4: a relative project belongs to the active workspace, not the
        // jail's default root (workspacesRoot).
        val filesRoot = temp.newFolder("files")
        val workspace = Workspace(filesRoot)
        val active = temp.newFolder("active")
        val project = File(active, "proj").apply { mkdirs() }
        val jail = PathJail(workspaceRoot = temp.root)
        val handler = LanguageHandler(registry = LanguageRegistry(listOf(FakeProvider())), activeRoot = { active }, jail = jail, json = json)

        val result = handler.handle(
            "language.plan",
            buildJsonObject {
                put("file", "script.test")
                put("project", "proj")
            }
        )
        val reply = json.decodeFromJsonElement(LanguagePlanReply.serializer(), result)

        assertEquals(project.canonicalPath, reply.cwd)
    }

    @Test
    fun `language plan throws E_UNSUPPORTED for unregistered extension`() {
        val root = temp.newFolder("files")
        val workspace = Workspace(root)
        val jail = PathJail(workspace.workspacesRoot)
        val registry = LanguageRegistry(emptyList())

        val handler = LanguageHandler(registry, { workspace.root }, jail, json)
        val req = buildJsonObject {
            put("file", "unknown.xyz")
        }

        try {
            handler.handle("language.plan", req)
            fail("expected BridgeException(E_UNSUPPORTED)")
        } catch (e: BridgeException) {
            assertEquals(ErrorCode.E_UNSUPPORTED, e.errorCode)
        }
    }
}
