import { describe, expect, it } from "vitest"
import {
  isInsideWorkspace,
  toWorkspacePath,
  summarizeError,
  parseTraceback
} from "./traceback"

describe("traceback parser and error summarizer (Task 31)", () => {
  describe("workspace path filtering", () => {
    it("recognises relative paths within workspace", () => {
      expect(isInsideWorkspace("main.py")).toBe(true)
      expect(isInsideWorkspace("src/utils/calc.py")).toBe(true)
      expect(isInsideWorkspace("./app.py")).toBe(true)
    })

    it("rejects escaping relative paths", () => {
      expect(isInsideWorkspace("../sibling.py")).toBe(false)
      expect(isInsideWorkspace("foo/../../bar.py")).toBe(false)
    })

    it("rejects special Python non-file paths", () => {
      expect(isInsideWorkspace("<stdin>")).toBe(false)
      expect(isInsideWorkspace("<string>")).toBe(false)
      expect(isInsideWorkspace("<input>")).toBe(false)
    })

    it("rejects system and runtime paths", () => {
      expect(isInsideWorkspace("/system/bin/python")).toBe(false)
      expect(isInsideWorkspace("/system/lib/libpython.so")).toBe(false)
      expect(isInsideWorkspace("/data/user/0/dev.leocode/files/usr/lib/python3.11/os.py")).toBe(false)
      expect(isInsideWorkspace("/data/data/dev.leocode/files/usr/lib/python3.11/site-packages/pkg.py")).toBe(false)
      expect(isInsideWorkspace("/usr/lib/python3.11/json/decoder.py")).toBe(false)
    })

    it("handles absolute workspace roots correctly", () => {
      const root = "/data/user/0/dev.leocode/files/workspaces/project-1"

      expect(isInsideWorkspace(`${root}/main.py`, root)).toBe(true)
      expect(isInsideWorkspace(`${root}/src/math.py`, root)).toBe(true)
      expect(isInsideWorkspace("/data/user/0/dev.leocode/files/workspaces/other/main.py", root)).toBe(false)
      expect(isInsideWorkspace("/usr/lib/python3.11/os.py", root)).toBe(false)
    })

    it("converts paths to clean workspace-relative paths", () => {
      const root = "/data/user/0/dev.leocode/files/workspaces/project-1"

      expect(toWorkspacePath(`${root}/main.py`, root)).toBe("main.py")
      expect(toWorkspacePath(`${root}/src/nested/app.py`, root)).toBe("src/nested/app.py")
      expect(toWorkspacePath("./script.py")).toBe("script.py")
      expect(toWorkspacePath("script.py")).toBe("script.py")

      // External files return null
      expect(toWorkspacePath("/system/bin/sh", root)).toBeNull()
      expect(toWorkspacePath("/data/user/0/dev.leocode/files/usr/lib/python3.11/os.py", root)).toBeNull()
      expect(toWorkspacePath("../outside.py")).toBeNull()
    })

    it("rejects paths that escape the root via `..` segments (M-10)", () => {
      const root = "/data/user/0/dev.leocode/files/workspaces/project-1"

      // Absolute paths whose raw prefix matches the root but resolve outside it.
      expect(isInsideWorkspace(`${root}/../secret.py`, root)).toBe(false)
      expect(toWorkspacePath(`${root}/../secret.py`, root)).toBeNull()
      expect(isInsideWorkspace(`${root}/sub/../../evil.py`, root)).toBe(false)
      expect(toWorkspacePath(`${root}/sub/../../evil.py`, root)).toBeNull()
      expect(isInsideWorkspace(`${root}/sub/../../../etc/passwd.py`, root)).toBe(false)

      // Relative paths that climb out of the (implicit) workspace root.
      expect(isInsideWorkspace("sub/../../evil.py")).toBe(false)
      expect(toWorkspacePath("sub/../../evil.py")).toBeNull()
      expect(isInsideWorkspace("../other-project/main.py")).toBe(false)
      expect(isInsideWorkspace("./sub/../main.py")).toBe(true)

      // `..` that stays inside the root is fine and collapses.
      expect(isInsideWorkspace(`${root}/sub/../main.py`, root)).toBe(true)
      expect(toWorkspacePath(`${root}/sub/../main.py`, root)).toBe("main.py")
      expect(toWorkspacePath(`${root}/./main.py`, root)).toBe("main.py")
      expect(toWorkspacePath("sub/../main.py")).toBe("main.py")
    })

    it("matches /data/data/<pkg> traceback paths against /data/user/0/<pkg> workspaceRoot", () => {
      const root = "/data/user/0/dev.leocode/files/workspaces/default"
      const pyFile = "/data/data/dev.leocode/files/workspaces/default/m1/zero.py"
      expect(isInsideWorkspace(pyFile, root)).toBe(true)
      expect(toWorkspacePath(pyFile, root)).toBe("m1/zero.py")
    })
  })

  describe("error summarization", () => {
    it("summarizes SyntaxError with helpful guidance", () => {
      const summary = summarizeError("SyntaxError", "unexpected EOF while parsing")
      expect(summary.title).toBe("Syntax Error")
      expect(summary.description).toContain("invalid syntax")
      expect(summary.description).toContain("quotes")
    })

    it("summarizes ModuleNotFoundError and offers pip install", () => {
      const summary = summarizeError("ModuleNotFoundError", "No module named 'requests'")
      expect(summary.title).toContain("requests")
      expect(summary.description).toContain("requests")
      expect(summary.action).toBeDefined()
      expect(summary.action?.command).toBe("pip install requests")
      expect(summary.action?.label).toBe("pip install requests")
    })

    it("handles submodules in ModuleNotFoundError cleanly", () => {
      const summary = summarizeError("ModuleNotFoundError", "No module named 'urllib3.exceptions'")
      expect(summary.action?.command).toBe("pip install urllib3")
    })

    it("summarizes FileNotFoundError and extracts filename", () => {
      const summary = summarizeError("FileNotFoundError", "[Errno 2] No such file or directory: 'config.json'")
      expect(summary.title).toBe("File Not Found")
      expect(summary.description).toContain("config.json")
    })

    it("summarizes IndentationError", () => {
      const summary = summarizeError("IndentationError", "unexpected indent")
      expect(summary.title).toBe("Indentation Error")
      expect(summary.description).toContain("4 spaces")
    })

    it("summarizes ZeroDivisionError", () => {
      const summary = summarizeError("ZeroDivisionError", "division by zero")
      expect(summary.title).toBe("Division by Zero")
      expect(summary.description).toContain("divided by zero")
    })

    it("summarizes NameError and extracts name", () => {
      const summary = summarizeError("NameError", "name 'foo' is not defined")
      expect(summary.title).toContain("foo")
      expect(summary.description).toContain("foo")
    })

    it("strips the module prefix from dotted exception types (M-11)", () => {
      const decoded = summarizeError("json.decoder.JSONDecodeError", "Expecting value: line 1 column 1 (char 0)")
      expect(decoded.type).toBe("JSONDecodeError")
      expect(decoded.title).toBe("JSON Decode Error")

      const sqlite = summarizeError("sqlite3.OperationalError", "unable to open database file")
      expect(sqlite.type).toBe("OperationalError")
      expect(sqlite.title).toBe("Operational Error")
    })

    it("does not mangle acronyms in the fallback title (M-11)", () => {
      expect(summarizeError("URLError", "<urlopen error timed out>").title).toBe("URL Error")
      expect(summarizeError("json.decoder.JSONDecodeError", "bad").title).not.toContain("J S O N")
    })
  })

  describe("traceback parsing", () => {
    it("parses multi-frame nested traceback", () => {
      const output = `
Traceback (most recent call last):
  File "main.py", line 12, in <module>
    first_step()
  File "src/first.py", line 5, in first_step
    second_step()
  File "src/second.py", line 22, in second_step
    raise ZeroDivisionError("division by zero")
ZeroDivisionError: division by zero
`
      const parsed = parseTraceback(output)

      expect(parsed.frames).toHaveLength(3)

      expect(parsed.frames[0]).toEqual({
        file: "main.py",
        line: 12,
        function: "<module>",
        code: "first_step()",
        workspacePath: "main.py",
        isWorkspaceFile: true,
        raw: 'File "main.py", line 12, in <module>'
      })

      expect(parsed.frames[1]).toEqual({
        file: "src/first.py",
        line: 5,
        function: "first_step",
        code: "second_step()",
        workspacePath: "src/first.py",
        isWorkspaceFile: true,
        raw: 'File "src/first.py", line 5, in first_step'
      })

      expect(parsed.frames[2]).toEqual({
        file: "src/second.py",
        line: 22,
        function: "second_step",
        code: 'raise ZeroDivisionError("division by zero")',
        workspacePath: "src/second.py",
        isWorkspaceFile: true,
        raw: 'File "src/second.py", line 22, in second_step'
      })

      expect(parsed.error?.type).toBe("ZeroDivisionError")
      expect(parsed.error?.title).toBe("Division by Zero")
    })

    it("filters out external stdlib frames in mixed tracebacks", () => {
      const root = "/data/user/0/dev.leocode/files/workspaces/app"
      const output = `
Traceback (most recent call last):
  File "${root}/app.py", line 14, in <module>
    load_data()
  File "${root}/src/loader.py", line 8, in load_data
    json.loads("{")
  File "/data/user/0/dev.leocode/files/usr/lib/python3.11/json/decoder.py", line 355, in decode
    raise JSONDecodeError("Expecting value", s, err.value) from None
json.decoder.JSONDecodeError: Expecting value: line 1 column 1 (char 0)
`
      const parsed = parseTraceback(output, { workspaceRoot: root })

      expect(parsed.frames).toHaveLength(3)
      expect(parsed.frames[0].isWorkspaceFile).toBe(true)
      expect(parsed.frames[0].workspacePath).toBe("app.py")

      expect(parsed.frames[1].isWorkspaceFile).toBe(true)
      expect(parsed.frames[1].workspacePath).toBe("src/loader.py")

      expect(parsed.frames[2].isWorkspaceFile).toBe(false)
      expect(parsed.frames[2].workspacePath).toBeNull()

      // The dotted final line must produce a summary (M-11).
      expect(parsed.error?.type).toBe("JSONDecodeError")
      expect(parsed.error?.title).toBe("JSON Decode Error")
    })

    it("summarizes dotted exception types from parseTraceback (M-11)", () => {
      const urlError = parseTraceback(
        'Traceback (most recent call last):\n  File "net.py", line 3, in <module>\n    fetch()\nurllib.error.URLError: <urlopen error timed out>'
      )
      expect(urlError.error?.type).toBe("URLError")
      expect(urlError.error?.title).toBe("URL Error")

      const connError = parseTraceback(
        'Traceback (most recent call last):\n  File "net.py", line 3, in <module>\n    fetch()\nrequests.exceptions.ConnectionError: HTTPSConnectionPool: Max retries exceeded'
      )
      expect(connError.error?.type).toBe("ConnectionError")
      expect(connError.error?.title).toBe("Connection Error")

      // A frame whose path escapes the workspace via `..` is not jumpable (M-10).
      const root = "/data/user/0/dev.leocode/files/workspaces/project-1"
      const escaping = parseTraceback(
        `Traceback (most recent call last):\n  File "${root}/../secret.py", line 1, in <module>\n    boom()\nValueError: bad`
      , { workspaceRoot: root })
      expect(escaping.frames[0].isWorkspaceFile).toBe(false)
      expect(escaping.frames[0].workspacePath).toBeNull()
    })

    it("parses SyntaxError with code pointer", () => {
      const output = `
  File "syntax_bug.py", line 3
    print "hello"
          ^^^^^^^
SyntaxError: Missing parentheses in call to 'print'. Did you mean print(...)?
`
      const parsed = parseTraceback(output)

      expect(parsed.frames).toHaveLength(1)
      expect(parsed.frames[0].file).toBe("syntax_bug.py")
      expect(parsed.frames[0].line).toBe(3)
      expect(parsed.frames[0].code).toBe('print "hello"')
      expect(parsed.frames[0].isWorkspaceFile).toBe(true)

      expect(parsed.error?.type).toBe("SyntaxError")
      expect(parsed.error?.title).toBe("Syntax Error")
    })

    it("picks the final fatal exception in chained tracebacks", () => {
      const output = `
Traceback (most recent call last):
  File "test.py", line 2, in <module>
    1 / 0
ZeroDivisionError: division by zero

During handling of the above exception, another exception occurred:

Traceback (most recent call last):
  File "test.py", line 4, in <module>
    raise NameError("name 'x' is not defined")
NameError: name 'x' is not defined
`
      const parsed = parseTraceback(output)
      expect(parsed.frames).toHaveLength(2)
      expect(parsed.error?.type).toBe("NameError")
      expect(parsed.error?.title).toContain("x")
    })
  })

  describe("Node.js, Java and PHP output", () => {
    it("parses Node frames with and without a function name and summarises ReferenceError", () => {
      const root = "/data/user/0/dev.leocode/files/workspaces/default"
      const parsed = parseTraceback(
        [
          "ReferenceError: greet is not defined",
          `    at greet (${root}/main.js:12:34)`,
          `    at ${root}/main.mjs:20:5`,
          "    at node:internal/modules/run_main:164:12",
          "Node.js v26.15.0"
        ].join("\n"),
        { workspaceRoot: root }
      )

      expect(parsed.frames).toHaveLength(2)
      expect(parsed.frames[0].file).toBe(`${root}/main.js`)
      expect(parsed.frames[0].line).toBe(12)
      expect(parsed.frames[0].function).toBe("greet")
      expect(parsed.frames[0].workspacePath).toBe("main.js")
      expect(parsed.frames[1].file).toBe(`${root}/main.mjs`)
      expect(parsed.frames[1].line).toBe(20)
      expect(parsed.frames[1].function).toBeUndefined()
      expect(parsed.error?.type).toBe("ReferenceError")
      expect(parsed.error?.title).toContain("greet")
      expect(parsed.error?.description).toContain("greet")
    })

    it("offers npm install for Node Cannot find module", () => {
      const parsed = parseTraceback(
        [
          "Error: Cannot find module 'express'",
          "Require stack:",
          "- /workspace/main.js",
          "    at Module._resolveFilename (node:internal/modules/cjs/loader:1147:15)"
        ].join("\n")
      )

      expect(parsed.error?.type).toBe("ModuleNotFoundError")
      expect(parsed.error?.title).toContain("express")
      expect(parsed.error?.action?.command).toBe("npm install express")
    })

    it("parses Java frames and the Exception in thread summary", () => {
      const parsed = parseTraceback(
        [
          'Exception in thread "main" java.lang.ArithmeticException: / by zero',
          "\tat com.example.Main.main(Main.java:3)",
          "\tat com.example.Helper.run(Helper.java:7)"
        ].join("\n")
      )

      expect(parsed.frames).toHaveLength(2)
      expect(parsed.frames[0].file).toBe("Main.java")
      expect(parsed.frames[0].line).toBe(3)
      expect(parsed.frames[0].function).toBe("com.example.Main.main")
      expect(parsed.frames[0].workspacePath).toBe("Main.java")
      expect(parsed.error?.type).toBe("ArithmeticException")
      expect(parsed.error?.message).toBe("/ by zero")
    })

    it("parses Java compile errors into a frame and a CompileError summary", () => {
      const parsed = parseTraceback(
        ["Main.java:3: error: ';' expected", '        System.out.println("hi"', "                           ^", "1 error"].join(
          "\n"
        )
      )

      expect(parsed.frames).toHaveLength(1)
      expect(parsed.frames[0].file).toBe("Main.java")
      expect(parsed.frames[0].line).toBe(3)
      expect(parsed.error?.type).toBe("CompileError")
      expect(parsed.error?.message).toBe("';' expected")
    })

    it("parses PHP fatal undefined-function errors and stack frames", () => {
      const parsed = parseTraceback(
        [
          "PHP Fatal error:  Uncaught Error: Call to undefined function foo() in /path/index.php on line 2",
          "Stack trace:",
          "#0 /path/index.php(2): foo()",
          "#1 {main}"
        ].join("\n")
      )

      expect(parsed.frames).toHaveLength(2)
      expect(parsed.frames[0].file).toBe("/path/index.php")
      expect(parsed.frames[0].line).toBe(2)
      expect(parsed.frames[1].file).toBe("/path/index.php")
      expect(parsed.frames[1].function).toBe("foo()")
      expect(parsed.error?.type).toBe("FatalError")
      expect(parsed.error?.title).toContain("foo")
      expect(parsed.error?.description).toContain("undefined function")
      expect(parsed.error?.message).toContain("Call to undefined function foo()")
    })

    it("parses PHP parse errors", () => {
      const parsed = parseTraceback(
        "PHP Parse error:  syntax error, unexpected end of file in /path/index.php on line 3"
      )

      expect(parsed.frames).toHaveLength(1)
      expect(parsed.frames[0].file).toBe("/path/index.php")
      expect(parsed.frames[0].line).toBe(3)
      expect(parsed.error?.type).toBe("ParseError")
      expect(parsed.error?.title).toBe("Parse Error")
      expect(parsed.error?.message).toContain("syntax error")
    })
  })
})
