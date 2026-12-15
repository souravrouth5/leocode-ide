package dev.leocode.core.language

import dev.leocode.bridge.BridgeException
import dev.leocode.bridge.ErrorCode
import dev.leocode.core.Workspace
import java.io.File

/**
 * Java language provider backed by a JDK installed under the java runtime prefix.
 *
 * Runs use single-file source-code programs (JEP 330): `java Main.java` launches
 * the first top-level class in the file, which must declare `main`. The REPL is
 * JShell from the same JDK.
 */
class JavaLanguageProvider(
    private val workspace: Workspace,
    private val extraEnv: Map<String, String> = emptyMap()
) : LanguageProvider {

    override val id: String = "java"
    override val displayName: String = "Java"
    override val runtimeId: String = "java"
    override val extensions: List<String> = listOf("java")
    override val supportsRepl: Boolean = true
    override val trustTriggers: List<String> = listOf("script")
    override val requiresRuntime: Boolean = true

    private val prefix: File
        get() = workspace.runtimePrefix("java")

    private val jdkHome: File
        get() = File(prefix, "lib/jvm")

    private val javaExe: File
        get() = File(jdkHome, "bin/java")

    private val jshellExe: File
        get() = File(jdkHome, "bin/jshell")

    override fun buildRunCommand(projectDir: File, fileRelPath: String): RunCommandPlan {
        val java = javaExe
        if (!java.exists() || !java.canExecute()) {
            throw BridgeException(
                ErrorCode.E_NO_RUNTIME,
                "Java is not installed. Install it from the Runtimes tab to run .java files."
            )
        }
        return RunCommandPlan(
            argv = listOf(java.absolutePath, fileRelPath),
            env = childEnv(projectDir),
            cwd = projectDir,
            trustAction = "script"
        )
    }

    override fun buildReplCommand(projectDir: File): ReplCommandPlan {
        return ReplCommandPlan(
            argv = listOf(jshellExe.absolutePath),
            env = childEnv(projectDir)
        )
    }

    override fun childEnv(projectDir: File): Map<String, String> {
        val runtimePrefix = prefix
        val jdkDir = jdkHome
        val base = mapOf(
            "PATH" to listOf(
                File(jdkDir, "bin").absolutePath,
                File(runtimePrefix, "bin").absolutePath,
                "/system/bin",
                "/system/xbin"
            ).joinToString(":"),
            "JAVA_HOME" to jdkDir.absolutePath,
            "LD_LIBRARY_PATH" to listOf(
                File(runtimePrefix, "lib").absolutePath,
                File(jdkDir, "lib").absolutePath,
                File(jdkDir, "lib/server").absolutePath
            ).joinToString(":"),
            "TMPDIR" to workspace.tmp.absolutePath
        )
        return base + extraEnv
    }

    override fun projectTemplate(): ProjectTemplate = ProjectTemplate(
        name = "Java Project",
        files = listOf(
            ProjectTemplateFile(
                path = "Main.java",
                content = """
                    public class Main {
                        public static void main(String[] args) {
                            System.out.println("Hello from LeoCode Java!");
                        }
                    }
                """.trimIndent() + "\n"
            ),
            ProjectTemplateFile(
                path = "README.md",
                content = "# Java Project\n\nCreated with LeoCode.\n"
            ),
            ProjectTemplateFile(
                path = ".gitignore",
                content = "*.class\nout/\n"
            )
        )
    )

    override fun parseTraceback(output: String): List<TracebackFrame> {
        val regex = Regex(
            """^\s*at\s+([\w.$]+)\(([\w.$]+\.java):(\d+)\)""",
            RegexOption.MULTILINE
        )
        return regex.findAll(output).map { match ->
            TracebackFrame(
                file = match.groupValues[2],
                line = match.groupValues[3].toIntOrNull() ?: 1,
                function = match.groupValues[1]
            )
        }.toList()
    }

    override fun classifyError(output: String): ErrorSummary? {
        val compileRegex = Regex("""([\w./$-]+\.java):(\d+): error: (.+)""")
        compileRegex.find(output)?.let { match ->
            return ErrorSummary(
                kind = "CompileError",
                message = match.groupValues[3].trim()
            )
        }

        val exceptionRegex = Regex("""Exception in thread "[^"]*"\s+([\w.$]+)(?::\s*(.*))?""")
        exceptionRegex.find(output)?.let { match ->
            val type = match.groupValues[1]
            val simpleName = type.substringAfterLast('.')
            val message = match.groupValues.getOrNull(2)?.trim() ?: ""
            return if (simpleName == "ClassNotFoundException" || simpleName == "NoClassDefFoundError") {
                ErrorSummary(kind = "ClassNotFound", message = message)
            } else {
                ErrorSummary(kind = simpleName, message = message)
            }
        }

        if (output.contains("ClassNotFoundException") || output.contains("NoClassDefFoundError")) {
            val match = Regex("""(?:[\w.$]+\.)?(ClassNotFoundException|NoClassDefFoundError)(?::\s*(.*))?""")
                .find(output)
            val message = match?.groupValues?.getOrNull(2)?.trim().orEmpty()
            return ErrorSummary(
                kind = "ClassNotFound",
                message = message.ifEmpty { match?.groupValues?.get(1) ?: "ClassNotFoundException" }
            )
        }

        val causedByRegex = Regex(
            """^\s*Caused by:\s+([\w.$]+)(?::\s*(.*))?$""",
            RegexOption.MULTILINE
        )
        causedByRegex.find(output)?.let { match ->
            return ErrorSummary(
                kind = match.groupValues[1].substringAfterLast('.'),
                message = match.groupValues.getOrNull(2)?.trim() ?: ""
            )
        }

        val bareRegex = Regex(
            """^\s*([\w.$]+\w+(?:Exception|Error)):\s*(.*)$""",
            RegexOption.MULTILINE
        )
        bareRegex.find(output)?.let { match ->
            val type = match.groupValues[1]
            if (!type.contains('.')) return null
            return ErrorSummary(
                kind = type.substringAfterLast('.'),
                message = match.groupValues.getOrNull(2)?.trim() ?: ""
            )
        }

        return null
    }
}
