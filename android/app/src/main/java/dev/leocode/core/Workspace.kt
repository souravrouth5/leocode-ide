package dev.leocode.core

import java.io.File

/**
 * App-private storage layout. Nothing here is exposed to the WebView directly;
 * every access goes through the bridge with path-jail checks.
 *
 * root/
 *   workspaces/default/   project files (one workspace for phase 0)
 *   home/                 $HOME for shells and tooling
 *   usr/                  python runtime prefix (D-006, Track C2)
 *   runtimes/<id>/        per-runtime prefix for node/php/java (…)
 *   tmp/                  $TMPDIR (Android has no writable /tmp)
 */
class Workspace(rootDir: File) {

    val root: File = rootDir
    val workspacesRoot = File(rootDir, "workspaces")
    val defaultWorkspace = File(workspacesRoot, "default")
    val home = File(rootDir, "home")
    val usr = File(rootDir, "usr")
    val runtimesRoot = File(rootDir, "runtimes")
    val tmp = File(rootDir, "tmp")

    fun ensure() {
        listOf(root, workspacesRoot, defaultWorkspace, home, usr, runtimesRoot, tmp).forEach {
            if (!it.exists() && !it.mkdirs()) {
                throw IllegalStateException("cannot create ${it.absolutePath}")
            }
        }
    }

    /**
     * Install prefix for runtime [id]: the legacy `usr/` tree for python, and
     * `runtimes/<id>/` for every other runtime. [id] is validated because it
     * becomes a path segment.
     */
    fun runtimePrefix(id: String): File {
        require(ID_PATTERN.matches(id)) { "invalid runtime id: $id" }
        return if (id == "python") usr else File(runtimesRoot, id)
    }

    /** Resolve [path] inside [base] or throw. Canonicalises to defeat `..` and symlinks. */
    fun jail(base: File, path: String): File {
        val baseCanonical = base.canonicalFile
        val candidate = if (File(path).isAbsolute) File(path) else File(base, path)
        val resolved = candidate.canonicalFile
        val basePath = baseCanonical.path + File.separator
        if (resolved != baseCanonical && !resolved.path.startsWith(basePath)) {
            throw SecurityException("path outside root: $path")
        }
        return resolved
    }

    /** Environment for child processes: no app secrets, no bridge handles. */
    fun childEnv(): Map<String, String> {
        val nodePrefix = File(runtimesRoot, "node")
        val phpPrefix = File(runtimesRoot, "php")
        val javaPrefix = File(runtimesRoot, "java")
        val javaHome = File(javaPrefix, "lib/jvm")
        return mapOf(
            "HOME" to home.absolutePath,
            "TMPDIR" to tmp.absolutePath,
            "TMP" to tmp.absolutePath,
            "PATH" to listOf(
                File(usr, "bin").absolutePath,
                File(nodePrefix, "bin").absolutePath,
                File(phpPrefix, "bin").absolutePath,
                File(javaHome, "bin").absolutePath,
                File(javaPrefix, "bin").absolutePath,
                "/system/bin",
                "/system/xbin"
            ).joinToString(":"),
            // Installed runtimes (D-006): the launcher dlopen()s libpython from usr/lib
            // and OpenSSL reads the bundled CA file. Harmless when usr/ is empty.
            // The extra runtime lib dirs are likewise harmless while absent;
            // provider/manifest envs override these for per-runtime runs.
            "PYTHONHOME" to usr.absolutePath,
            "LD_LIBRARY_PATH" to listOf(
                File(usr, "lib").absolutePath,
                File(nodePrefix, "lib").absolutePath,
                File(phpPrefix, "lib").absolutePath,
                File(javaPrefix, "lib").absolutePath,
                File(javaHome, "lib").absolutePath,
                File(javaHome, "lib/server").absolutePath
            ).joinToString(":"),
            "SSL_CERT_FILE" to File(usr, "etc/ca-certificates.pem").absolutePath,
            "JAVA_HOME" to javaHome.absolutePath,
            "TERM" to "xterm-256color",
            "LANG" to "en_US.UTF-8",
            "PWD" to defaultWorkspace.absolutePath
        )
    }

    companion object {
        private val ID_PATTERN = Regex("^[a-z][a-z0-9-]{1,32}$")
    }
}
