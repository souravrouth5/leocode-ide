/**
 * Traceback parsing and plain-language error summarisation for Python runs (Task 31),
 * extended to Node.js, Java and PHP run output with the same frame/summary shapes.
 */

export interface TracebackFrame {
  /** File path as reported in the traceback (relative or absolute). */
  file: string
  /** 1-based line number. */
  line: number
  /** Function or scope name, e.g. "<module>", "calculate", "main". */
  function?: string
  /** Source code line if printed beneath the frame. */
  code?: string
  /** Workspace-relative path to open in the editor, or null if outside workspace. */
  workspacePath: string | null
  /** True only if this file belongs to the active workspace. */
  isWorkspaceFile: boolean
  /** The exact raw text of the frame header. */
  raw: string
}

export interface ErrorAction {
  label: string
  command?: string
  module?: string
}

export interface ErrorSummary {
  /** Error class name, e.g. "SyntaxError", "ModuleNotFoundError". */
  type: string
  /** Full error message details, e.g. "No module named 'requests'". */
  message: string
  /** Human-friendly title. */
  title: string
  /** Plain-language explanation for users. */
  description: string
  /** Optional recommended action (e.g. `pip install requests`). */
  action?: ErrorAction
}

export interface ParsedTraceback {
  frames: TracebackFrame[]
  error: ErrorSummary | null
  raw: string
}

export interface TracebackOptions {
  workspaceRoot?: string
}

/**
 * Normalize Android app-private path aliases (`/data/user/<uid>/<pkg>` and `/data/data/<pkg>`)
 * so Python tracebacks match `AppInfo.workspaceRoot` regardless of which alias Python reports.
 */
function canonicalizeAndroidAppPath(path: string): string {
  return path.replace(/^\/data\/user\/\d+\//, "/data/data/")
}

/**
 * Resolve `.` and `..` segments lexically (no filesystem access). Returns null
 * when a `..` would climb above the starting directory: for an absolute path
 * that means escaping the filesystem root, for a relative path it means
 * escaping the directory the path is relative to (the workspace root).
 */
function normalizePathSegments(path: string): string | null {
  const absolute = path.startsWith("/")
  const out: string[] = []
  for (const seg of path.split("/")) {
    if (seg === "" || seg === ".") continue
    if (seg === "..") {
      if (out.length === 0) {
        if (absolute) continue
        return null
      }
      out.pop()
      continue
    }
    out.push(seg)
  }
  const joined = out.join("/")
  return absolute ? `/${joined}` : joined
}

/**
 * Determine whether a file path points to a file inside the workspace root.
 * Excludes system libraries, runtime internals (/system/, /data/.../usr/lib/python...),
 * and external or escaping paths.
 */
export function isInsideWorkspace(filePath: string, workspaceRoot?: string): boolean {
  if (!filePath) return false

  const clean = filePath.trim()
  // Python pseudo-files
  if (clean.startsWith("<") && clean.endsWith(">")) return false

  // Explicitly excluded system and runtime paths
  if (clean.startsWith("/system/")) return false
  if (clean.startsWith("/proc/") || clean.startsWith("/dev/")) return false
  if (clean.includes("/usr/lib/python") || clean.includes("/lib/python")) return false

  // Resolve `.`/`..` before any prefix test: a raw prefix test on an
  // unnormalized path lets `${root}/../secret.py` (or `sub/../../evil.py`)
  // pass as inside the workspace (M-10).
  const raw = clean.replace(/\\/g, "/")
  const normalized = normalizePathSegments(raw)
  if (normalized === null || normalized === "") return false

  if (workspaceRoot) {
    const canonRoot = canonicalizeAndroidAppPath(
      normalizePathSegments(
        canonicalizeAndroidAppPath(workspaceRoot.replace(/\\/g, "/").replace(/\/+$/, ""))
      ) ?? ""
    )
    if (raw.startsWith("/")) {
      const canonPath = canonicalizeAndroidAppPath(normalized)
      return canonPath === canonRoot || canonPath.startsWith(canonRoot + "/")
    }
    // Relative paths are resolved against the workspace root (normalizePathSegments
    // already rejected any that climb above it).
    return true
  }

  // When no workspaceRoot is provided, every absolute path is outside the
  // (unknown) workspace; relative paths that stayed inside their base are in.
  if (raw.startsWith("/")) return false
  return true
}

/**
 * Convert a file path to a clean workspace-relative path if inside the workspace.
 * Returns null if the path is outside the workspace.
 */
export function toWorkspacePath(filePath: string, workspaceRoot?: string): string | null {
  if (!isInsideWorkspace(filePath, workspaceRoot)) return null

  const raw = filePath.replace(/\\/g, "/").trim()
  const normalized = normalizePathSegments(raw)
  if (normalized === null || normalized === "") return null
  if (workspaceRoot) {
    const canonRoot = canonicalizeAndroidAppPath(
      normalizePathSegments(
        canonicalizeAndroidAppPath(workspaceRoot.replace(/\\/g, "/").replace(/\/+$/, ""))
      ) ?? ""
    )
    if (raw.startsWith("/")) {
      const canonPath = canonicalizeAndroidAppPath(normalized)
      if (canonPath === canonRoot) return "."
      if (canonPath.startsWith(canonRoot + "/")) {
        return canonPath.slice(canonRoot.length + 1)
      }
      return null
    }
  }

  return normalized
}

/** Bare npm package name for a Node module specifier (`@scope/pkg/sub` → `@scope/pkg`). */
function npmPackageName(specifier: string): string {
  const clean = specifier.trim()
  if (clean.startsWith("@")) {
    const parts = clean.split("/").filter(Boolean)
    return parts.length >= 2 ? `@${parts[0]}/${parts[1].split(".")[0]}` : clean
  }
  return clean.split("/")[0] || clean
}

/**
 * Generate a friendly, plain-language explanation for run errors (Python, Node.js,
 * Java and PHP). Python cases keep their original wording.
 */
export function summarizeError(errorType: string, message: string): ErrorSummary {
  // Tracebacks print dotted names (`json.decoder.JSONDecodeError`,
  // `urllib.error.URLError`); summarise by the bare class name (M-11).
  const trimmed = errorType.trim()
  const type = trimmed.slice(trimmed.lastIndexOf(".") + 1) || trimmed
  const msg = message.trim()

  // Node prints its missing-module failure as a plain `Error:` whose message is
  // "Cannot find module '…'"; surface it as a module summary with an npm action.
  const nodeModule = msg.match(/Cannot find module ['"]([^'"]+)['"]/)
  if (nodeModule) {
    const mod = nodeModule[1]
    const pkg = npmPackageName(mod)
    const installCommand = `npm install ${pkg}`
    return {
      type: type === "ModuleNotFound" ? "ModuleNotFound" : "ModuleNotFoundError",
      message: msg,
      title: `Module “${mod}” Not Found`,
      description: `The Node.js module “${mod}” is not installed. Install it with npm, then run the file again.`,
      action: {
        label: installCommand,
        command: installCommand,
        module: pkg
      }
    }
  }

  // PHP fatal errors for a missing function arrive as a FatalError whose message
  // names the undefined function.
  const undefinedFunction = msg.match(
    /Call to undefined function\s+([A-Za-z_][A-Za-z0-9_]*(?:\\[A-Za-z_][A-Za-z0-9_]*)*)\s*\(/
  )
  if (undefinedFunction) {
    const fn = undefinedFunction[1]
    const fnName = fn.split("\\").pop() ?? fn
    return {
      type:
        type === "UndefinedFunction" || type === "UndefinedFunctionError"
          ? type
          : "FatalError",
      message: msg,
      title: `Undefined Function “${fnName}”`,
      description: `Call to undefined function ${fnName}(): that function is not defined. Check the spelling, or define ${fnName}() before calling it.`
    }
  }

  switch (type) {
    case "SyntaxError": {
      return {
        type,
        message: msg,
        title: "Syntax Error",
        description:
          "Python encountered invalid syntax. Check for missing colons (:), unclosed quotes, mismatched brackets or parentheses, or typos in keywords."
      }
    }

    case "ModuleNotFoundError":
    case "ModuleNotFound": {
      const match = msg.match(/No module named ['"]([^'"]+)['"]/)
      const mod = match ? match[1].split(".")[0] : null
      const installCommand = mod ? `pip install ${mod}` : "pip install <module>"
      return {
        type,
        message: msg,
        title: mod ? `Module “${mod}” Not Found` : "Missing Module",
        description: mod
          ? `The Python module “${mod}” is not installed in this environment.`
          : "A required Python module is not installed.",
        action: {
          label: installCommand,
          command: installCommand,
          module: mod ?? undefined
        }
      }
    }

    case "FileNotFoundError": {
      const match = msg.match(/No such file or directory: ['"]([^'"]+)['"]/)
      const file = match ? match[1] : null
      return {
        type,
        message: msg,
        title: "File Not Found",
        description: file
          ? `The file or directory “${file}” could not be found. Check that the name and path are spelled correctly.`
          : "The requested file or directory does not exist. Check that the path is spelled correctly."
      }
    }

    case "IndentationError": {
      return {
        type,
        message: msg,
        title: "Indentation Error",
        description:
          "Python relies on consistent indentation to define code blocks. Check that you use 4 spaces per indent level and do not mix tabs and spaces."
      }
    }

    case "ZeroDivisionError": {
      return {
        type,
        message: msg,
        title: "Division by Zero",
        description:
          "A number was divided by zero. Ensure the divisor is checked before dividing."
      }
    }

    case "NameError": {
      const match = msg.match(/name ['"]([^'"]+)['"] is not defined/)
      const name = match ? match[1] : null
      return {
        type,
        message: msg,
        title: name ? `Undefined Name “${name}”` : "Undefined Name",
        description: name
          ? `The variable or function “${name}” is not defined. Check for spelling errors or make sure it is assigned or imported before use.`
          : "A variable or function was referenced before it was defined."
      }
    }

    case "TypeError": {
      return {
        type,
        message: msg,
        title: "Type Error",
        description: "An operation or function was applied to an object of inappropriate type."
      }
    }

    case "ReferenceError": {
      // Node prints `ReferenceError: greet is not defined`; Python's spelling is
      // `name 'greet' is not defined`.
      const match =
        msg.match(/name ['"]([^'"]+)['"] is not defined/) ??
        msg.match(/([A-Za-z_$][A-Za-z0-9_$]*) is not defined/)
      const name = match ? match[1] : null
      return {
        type,
        message: msg,
        title: name ? `Undefined Name “${name}”` : "Reference Error",
        description: name
          ? `The variable or function “${name}” is not defined. Check for spelling errors or make sure it is assigned or imported before use.`
          : "A variable or function was referenced before it was defined."
      }
    }

    case "CompileError": {
      return {
        type,
        message: msg,
        title: "Compile Error",
        description: msg
          ? `The Java compiler reported an error: ${msg}`
          : "The Java compiler reported an error. Check the line indicated in the output."
      }
    }

    case "ParseError": {
      return {
        type,
        message: msg,
        title: "Parse Error",
        description: msg
          ? `PHP encountered a parse error (invalid syntax): ${msg} Check for missing semicolons, unclosed quotes or braces, and mismatched brackets.`
          : "PHP encountered a parse error (invalid syntax). Check for missing semicolons, unclosed quotes or braces, and mismatched brackets."
      }
    }

    case "FatalError": {
      return {
        type,
        message: msg,
        title: "Fatal Error",
        description: msg || "PHP stopped because of a fatal error during execution."
      }
    }

    case "ValueError": {
      return {
        type,
        message: msg,
        title: "Value Error",
        description: "A function received an argument that has the right type but an invalid value."
      }
    }

    case "IndexError": {
      return {
        type,
        message: msg,
        title: "Index Out of Range",
        description: "The requested index is outside the bounds of the list or sequence."
      }
    }

    case "KeyError": {
      return {
        type,
        message: msg,
        title: "Key Error",
        description: `The dictionary key ${msg || "requested"} was not found.`
      }
    }

    case "AttributeError": {
      return {
        type,
        message: msg,
        title: "Attribute Error",
        description: "The object does not have the specified attribute or method."
      }
    }

    default: {
      const title = fallbackErrorTitle(type)
      return {
        type,
        message: msg,
        title,
        description: msg || "An unhandled exception occurred during execution."
      }
    }
  }
}

const FRAME_REGEX = /^\s*File "([^"]+)", line (\d+)(?:, in (.+))?/
// Allow dotted exception names (`json.decoder.JSONDecodeError`,
// `requests.exceptions.ConnectionError`): the module prefix is stripped in
// summarizeError (M-11).
const ERROR_LINE_REGEX =
  /^([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*?(?:Error|Exception)): ?(.*)$/

// Node.js frames: `at fn (/path/file.js:line:col)` and bare `at /path/file.js:line:col`.
// Only .js/.mjs/.cjs files count, so `node:internal/…` frames are dropped.
const NODE_FRAME_WITH_FN_REGEX =
  /^\s*at\s+(?:async\s+)?(.+?)\s+\(([^()]+\.(?:js|mjs|cjs)):(\d+):(\d+)\)\s*$/i
const NODE_FRAME_BARE_REGEX = /^\s*at\s+([^()\s]+\.(?:js|mjs|cjs)):(\d+):(\d+)\s*$/i
// Java frames: `at com.example.Main.main(Main.java:3)`.
const JAVA_FRAME_REGEX = /^\s*at\s+([\w.$]+)\(([^()\s]+\.java):(\d+)(?::\d+)?\)/
// Java compile errors: `Main.java:3: error: ';' expected`.
const JAVA_COMPILE_REGEX = /^\s*(\S+\.java):(\d+):\s*error:\s*(.*)$/
// Java uncaught exceptions: `Exception in thread "main" java.lang…Exception: msg`.
const JAVA_EXCEPTION_REGEX = /^\s*Exception in thread "[^"]*"\s+([\w.$]+)(?::\s*(.*))?$/
// PHP errors: `PHP Fatal error: … in /path/file.php on line 12` (also the bare
// `Fatal error:`/`Parse error:` spellings and the `file.php:12` variant).
const PHP_ERROR_REGEX =
  /^\s*(?:PHP\s+)?(Fatal error|Parse error):\s*(.*?)\s+in\s+(\S+)\s+(?:on line\s+(\d+)|:(\d+))\s*$/
// PHP stack lines: `#0 /path/file.php(12): foo()` (`#1 {main}` has no file and is skipped).
const PHP_STACK_FRAME_REGEX = /^\s*#\d+\s+(\S+\.php)\((\d+)\):\s*(.*)$/

/**
 * "JSONDecodeError" → "JSON Decode Error", "URLError" → "URL Error".
 * Splits only at lower→upper transitions and before a trailing capital that
 * starts a new word, so acronym runs stay intact (the old
 * `replace(/([A-Z])/g, " $1")` turned JSONDecodeError into "J S O N ...").
 */
function fallbackErrorTitle(type: string): string {
  return type
    .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
    .replace(/([A-Z]+)([A-Z][a-z])/g, "$1 $2")
    .trim()
}

/**
 * Parse Python, Node.js, Java and PHP tracebacks / error messages from run output
 * into structured frames and a summary. Python parsing is unchanged; the other
 * languages add their frame shapes and error lines on top of the same result type.
 */
export function parseTraceback(
  output: string,
  options?: TracebackOptions | string
): ParsedTraceback {
  const workspaceRoot = typeof options === "string" ? options : options?.workspaceRoot
  const frames: TracebackFrame[] = []
  let error: ErrorSummary | null = null

  if (!output) {
    return { frames, error: null, raw: output }
  }

  const pushFrame = (file: string, lineNum: number, func: string | undefined, raw: string) => {
    frames.push({
      file,
      line: lineNum,
      function: func,
      workspacePath: toWorkspacePath(file, workspaceRoot),
      isWorkspaceFile: isInsideWorkspace(file, workspaceRoot),
      raw: raw.trim()
    })
  }

  const lines = output.split(/\r?\n/)

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]
    const match = line.match(FRAME_REGEX)
    if (match) {
      const file = match[1]
      const lineNum = parseInt(match[2], 10)
      const func = match[3]?.trim()
      const isWorkspace = isInsideWorkspace(file, workspaceRoot)
      const workspacePath = toWorkspacePath(file, workspaceRoot)

      // Look ahead for code line
      let code: string | undefined
      if (i + 1 < lines.length) {
        const nextLine = lines[i + 1]
        if (
          nextLine.startsWith("    ") &&
          !nextLine.match(FRAME_REGEX) &&
          !nextLine.match(ERROR_LINE_REGEX) &&
          !nextLine.trim().startsWith("^")
        ) {
          code = nextLine.trim()
        }
      }

      frames.push({
        file,
        line: lineNum,
        function: func,
        code,
        workspacePath,
        isWorkspaceFile: isWorkspace,
        raw: line.trim()
      })
    } else {
      const nodeFn = line.match(NODE_FRAME_WITH_FN_REGEX)
      const nodeBare = nodeFn ? null : line.match(NODE_FRAME_BARE_REGEX)
      const javaFrame = nodeFn || nodeBare ? null : line.match(JAVA_FRAME_REGEX)
      const phpStack = nodeFn || nodeBare || javaFrame ? null : line.match(PHP_STACK_FRAME_REGEX)
      if (nodeFn) {
        pushFrame(nodeFn[2], parseInt(nodeFn[3], 10), nodeFn[1].trim() || undefined, line)
      } else if (nodeBare) {
        pushFrame(nodeBare[1], parseInt(nodeBare[2], 10), undefined, line)
      } else if (javaFrame) {
        pushFrame(javaFrame[2], parseInt(javaFrame[3], 10), javaFrame[1], line)
      } else if (phpStack) {
        pushFrame(phpStack[1], parseInt(phpStack[2], 10), phpStack[3]?.trim() || undefined, line)
      }
    }

    // Java compile errors carry both a frame location and the error itself.
    const javaCompile = line.match(JAVA_COMPILE_REGEX)
    if (javaCompile) {
      pushFrame(javaCompile[1], parseInt(javaCompile[2], 10), undefined, line)
      error = summarizeError("CompileError", javaCompile[3])
      continue
    }

    // PHP fatal/parse errors carry a frame location and the error itself.
    const phpError = line.match(PHP_ERROR_REGEX)
    if (phpError) {
      const file = phpError[3]
      const lineNum = parseInt(phpError[4] ?? phpError[5], 10)
      pushFrame(file, lineNum, undefined, line)
      const message = phpError[2]
        .trim()
        .replace(/^Uncaught\s+(?:Error|Exception):\s*/, "")
      error = summarizeError(phpError[1] === "Parse error" ? "ParseError" : "FatalError", message)
      continue
    }

    // Java uncaught exceptions print their type on the thread banner line; the
    // `at …(Main.java:3)` frames that follow are picked up above.
    const javaException = line.match(JAVA_EXCEPTION_REGEX)
    if (javaException) {
      error = summarizeError(javaException[1], javaException[2] ?? "")
      continue
    }

    if (/Cannot find module ['"]/.test(line)) {
      error = summarizeError(
        "ModuleNotFoundError",
        line.trim().replace(/^Error:\s*/, "")
      )
      continue
    }

    const errMatch = line.match(ERROR_LINE_REGEX)
    if (errMatch) {
      // Pick the last error matched (handles chained exceptions)
      error = summarizeError(errMatch[1], errMatch[2])
    }
  }

  return {
    frames,
    error,
    raw: output
  }
}
