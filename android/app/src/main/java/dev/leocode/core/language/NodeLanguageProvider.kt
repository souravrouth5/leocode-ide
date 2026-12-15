package dev.leocode.core.language

import dev.leocode.bridge.BridgeException
import dev.leocode.bridge.ErrorCode
import dev.leocode.core.Workspace
import java.io.File

class NodeLanguageProvider(
    private val workspace: Workspace,
    private val extraEnv: Map<String, String> = emptyMap()
) : LanguageProvider {

    override val id: String = "node"
    override val displayName: String = "Node.js"
    override val runtimeId: String = "node"
    override val extensions: List<String> = listOf("js", "mjs", "cjs")
    override val supportsRepl: Boolean = true
    override val trustTriggers: List<String> = listOf("script")
    override val requiresRuntime: Boolean = true

    private val prefix: File
        get() = workspace.runtimePrefix("node")

    private val executable: File
        get() = File(prefix, "bin/node")

    override fun buildRunCommand(projectDir: File, fileRelPath: String): RunCommandPlan {
        val exe = executable
        if (!exe.exists() || !exe.canExecute()) {
            throw BridgeException(
                ErrorCode.E_NO_RUNTIME,
                "Node.js is not installed. Install it from the Runtimes tab to run .js files."
            )
        }
        return RunCommandPlan(
            argv = listOf(exe.absolutePath, fileRelPath),
            env = childEnv(projectDir),
            cwd = projectDir,
            trustAction = "script"
        )
    }

    override fun buildReplCommand(projectDir: File): ReplCommandPlan =
        ReplCommandPlan(
            argv = listOf(executable.absolutePath),
            env = childEnv(projectDir)
        )

    override fun childEnv(projectDir: File): Map<String, String> {
        val prefixDir = prefix
        val lib = File(prefixDir, "lib")
        return mapOf(
            "PATH" to listOf(File(prefixDir, "bin").absolutePath, "/system/bin", "/system/xbin")
                .joinToString(":"),
            "LD_LIBRARY_PATH" to lib.absolutePath,
            "OPENSSL_CONF" to "/dev/null",
            "NODE_PATH" to File(lib, "node_modules").absolutePath,
            "TMPDIR" to workspace.tmp.absolutePath
        ) + extraEnv
    }

    override fun projectTemplate(): ProjectTemplate = ProjectTemplate(
        name = "Node.js Project",
        files = listOf(
            ProjectTemplateFile(
                path = "main.js",
                content = """
                    console.log("Hello from LeoCode Node.js!");
                """.trimIndent() + "\n"
            ),
            ProjectTemplateFile(
                path = "package.json",
                content = """
                    {
                      "name": "leocode-node-project",
                      "private": true,
                      "type": "module"
                    }
                """.trimIndent() + "\n"
            ),
            ProjectTemplateFile(
                path = "README.md",
                content = "# Node.js Project\n\nCreated with LeoCode.\n"
            ),
            ProjectTemplateFile(
                path = ".gitignore",
                content = "node_modules/\n"
            )
        )
    )

    override fun parseTraceback(output: String): List<TracebackFrame> {
        val regex = Regex(
            """^\s*at\s+(?:(.+?)\s+\()?([^()\s]+):(\d+):\d+\)?\s*$""",
            RegexOption.MULTILINE
        )
        return regex.findAll(output).mapNotNull { match ->
            val file = match.groupValues[2]
            if (!file.endsWith(".js") && !file.endsWith(".mjs") && !file.endsWith(".cjs")) {
                null
            } else {
                val line = match.groupValues[3].toIntOrNull() ?: 1
                val func = match.groupValues[1].trim()
                    .removePrefix("async ")
                    .trim()
                    .takeIf { it.isNotEmpty() }
                TracebackFrame(file = file, line = line, function = func)
            }
        }.toList()
    }

    override fun classifyError(output: String): ErrorSummary? {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val moduleRegex = Regex("""Cannot find module ['"]([^'"]+)['"]""")
        for (line in lines.asReversed()) {
            if (line.contains("Cannot find module")) {
                val module = moduleRegex.find(line)?.groupValues?.get(1)
                return ErrorSummary(
                    kind = "ModuleNotFound",
                    message = line.substring(line.indexOf("Cannot find module")).trim(),
                    actionHint = if (module != null) {
                        "Install it with npm after adding it to package.json, e.g. npm install $module"
                    } else {
                        "Install it with npm after adding it to package.json"
                    }
                )
            }
            when {
                line.startsWith("SyntaxError:") -> {
                    return ErrorSummary(
                        kind = "SyntaxError",
                        message = line.removePrefix("SyntaxError:").trim()
                    )
                }
                line.startsWith("ReferenceError:") -> {
                    return ErrorSummary(
                        kind = "ReferenceError",
                        message = line.removePrefix("ReferenceError:").trim()
                    )
                }
                line.startsWith("TypeError:") -> {
                    return ErrorSummary(
                        kind = "TypeError",
                        message = line.removePrefix("TypeError:").trim()
                    )
                }
            }
        }
        return null
    }
}
