package dev.leocode.core.language

import dev.leocode.bridge.BridgeException
import dev.leocode.bridge.ErrorCode
import dev.leocode.core.Workspace
import java.io.File

class PhpLanguageProvider(
    private val workspace: Workspace,
    private val extraEnv: Map<String, String> = emptyMap()
) : LanguageProvider {

    override val id: String = "php"
    override val displayName: String = "PHP"
    override val runtimeId: String = "php"
    override val extensions: List<String> = listOf("php")
    override val supportsRepl: Boolean = true
    override val trustTriggers: List<String> = listOf("script")
    override val requiresRuntime: Boolean = true

    private val prefix: File
        get() = workspace.runtimePrefix("php")

    private val executable: File
        get() = File(prefix, "bin/php")

    override fun buildRunCommand(projectDir: File, fileRelPath: String): RunCommandPlan {
        val exe = executable
        if (!exe.exists() || !exe.canExecute()) {
            throw BridgeException(
                ErrorCode.E_NO_RUNTIME,
                "PHP is not installed. Install it from the Runtimes tab to run .php files."
            )
        }
        return RunCommandPlan(
            argv = listOf(exe.absolutePath, fileRelPath),
            env = childEnv(projectDir),
            cwd = projectDir,
            trustAction = "script"
        )
    }

    override fun buildReplCommand(projectDir: File): ReplCommandPlan {
        return ReplCommandPlan(
            argv = listOf(executable.absolutePath, "-a"),
            env = childEnv(projectDir)
        )
    }

    override fun childEnv(projectDir: File): Map<String, String> = mapOf(
        "PATH" to listOf(
            File(prefix, "bin").absolutePath,
            "/system/bin",
            "/system/xbin"
        ).joinToString(":"),
        "LD_LIBRARY_PATH" to File(prefix, "lib").absolutePath,
        "OPENSSL_CONF" to "/dev/null",
        "PHPRC" to File(File(prefix, "etc"), "php").absolutePath,
        "TMPDIR" to workspace.tmp.absolutePath
    ) + extraEnv

    override fun projectTemplate(): ProjectTemplate = ProjectTemplate(
        name = "PHP Project",
        files = listOf(
            ProjectTemplateFile(
                path = "index.php",
                content = """<?php echo "Hello from LeoCode PHP!\n";""" + "\n"
            ),
            ProjectTemplateFile(
                path = "README.md",
                content = "# PHP Project\n\nCreated with LeoCode.\n"
            ),
            ProjectTemplateFile(
                path = ".gitignore",
                content = "vendor/\n"
            )
        )
    )

    override fun parseTraceback(output: String): List<TracebackFrame> {
        val regex = Regex(
            """(?:PHP )?(?:Fatal error|Parse error|Warning):.*\s+in\s+(.+?)(?:\s+on line\s+(\d+)|:(\d+))\b"""
        )
        val frames = mutableListOf<TracebackFrame>()
        for (line in output.lines()) {
            for (match in regex.findAll(line)) {
                val file = match.groupValues[1].trim()
                val lineText = match.groupValues[2].ifEmpty { match.groupValues[3] }
                val lineNumber = lineText.toIntOrNull() ?: 1
                frames.add(TracebackFrame(file = file, line = lineNumber))
            }
        }
        return frames
    }

    override fun classifyError(output: String): ErrorSummary? {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val candidate = lines.asReversed().firstOrNull { line ->
            line.contains("Parse error:") || line.contains("Fatal error:")
        } ?: return null

        val message = Regex("""^(?:PHP )?(?:Fatal error|Parse error):\s*""")
            .replace(candidate, "")
            .trim()

        return when {
            candidate.contains("Parse error:") -> ErrorSummary(
                kind = "ParseError",
                message = message
            )
            candidate.contains("Call to undefined function") -> {
                val functionName = Regex(
                    """Call to undefined function\s+([A-Za-z_][A-Za-z0-9_]*(?:\\[A-Za-z_][A-Za-z0-9_]*)*)\s*\(?"""
                ).find(candidate)?.groupValues?.get(1)
                ErrorSummary(
                    kind = "UndefinedFunction",
                    message = message,
                    actionHint = functionName?.let {
                        "Function $it() is not defined. Check the spelling or define it before calling it."
                    }
                )
            }
            candidate.contains("Failed opening required") ||
                candidate.contains("No such file") -> ErrorSummary(
                kind = "FileNotFound",
                message = message
            )
            candidate.contains("Fatal error:") -> ErrorSummary(
                kind = "FatalError",
                message = message
            )
            else -> null
        }
    }
}
