import type { Bridge } from "../../bridge/types"
import { entryExists } from "../editor/model"

export interface BridgeWithFs {
  fs: {
    write: (path: string, content: string) => Promise<unknown>
    /** Listing used by `entryExists` so existing files are never overwritten. */
    list?: (path: string) => Promise<Array<{ name: string }>>
  }
}

export interface BridgeWithWrite {
  write: (path: string, content: string) => Promise<unknown>
  list?: (path: string) => Promise<Array<{ name: string }>>
}

/** Outcome of a template creation: what was written and what was left alone. */
export interface PythonTemplateResult {
  /** Files created by this run. */
  created: string[]
  /** Files that already existed and were deliberately not overwritten (H-1). */
  skipped: string[]
}

/**
 * Bridge client interface supporting either `bridge.fs.write` or `bridge.write`.
 */
export type BridgeClient = BridgeWithFs | BridgeWithWrite | Bridge

/**
 * Standard template files for a New Python Project.
 */
export const PYTHON_TEMPLATE_FILES: Record<string, string> = {
  "main.py": `def main():
    print("Hello from LeoCode Python!")

if __name__ == "__main__":
    main()
`,
  "requirements.txt": "# Add project dependencies here\n",
  ".gitignore": "__pycache__/\n*.py[cod]\n.venv/\n",
  "README.md": "# Python Project\n\nCreated with LeoCode.\n"
}

/**
 * Creates standard Python project template files in targetDir (or root if not provided).
 * Uses `bridge.fs.write` (or `bridge.write` when direct write is supported).
 *
 * Every target is checked with `entryExists` first: a file that already
 * exists is skipped (and reported in `skipped`), never overwritten — tapping
 * "Create Python project" in a real project must not destroy its `main.py`
 * or pinned requirements (H-1).
 *
 * @param bridge Bridge client instance
 * @param targetDir Destination directory (optional, defaults to root)
 * @returns Created and skipped file paths
 */
export async function createPythonProjectTemplate(
  bridge: BridgeClient,
  targetDir?: string
): Promise<PythonTemplateResult> {
  const writeFn =
    "fs" in bridge && bridge.fs && typeof bridge.fs.write === "function"
      ? (path: string, content: string) => bridge.fs.write(path, content)
      : "write" in bridge && typeof (bridge as BridgeWithWrite).write === "function"
        ? (path: string, content: string) => (bridge as BridgeWithWrite).write(path, content)
        : null

  if (!writeFn) {
    throw new Error("BridgeClient does not provide a write method (expected fs.write or write)")
  }

  // `entryExists` needs a `list`; the full Bridge exposes it at the top level,
  // write-only shapes may nest it under `fs`. Bridges without a listing
  // cannot answer "exists", so every target is treated as new (legacy path).
  const listFn =
    "list" in bridge && typeof (bridge as Bridge).list === "function"
      ? (path: string) => (bridge as Bridge).list(path)
      : "fs" in bridge && bridge.fs && typeof bridge.fs.list === "function"
        ? (path: string) => bridge.fs.list!(path)
        : null
  const existsBridge = listFn
    ? ({ list: listFn } as unknown as Bridge)
    : null

  const base = targetDir && targetDir !== "." ? targetDir.replace(/\/+$/, "") : ""
  const result: PythonTemplateResult = { created: [], skipped: [] }

  for (const [name, content] of Object.entries(PYTHON_TEMPLATE_FILES)) {
    const fullPath = base.length > 0 ? `${base}/${name}` : name
    if (existsBridge && (await entryExists(existsBridge, fullPath))) {
      result.skipped.push(fullPath)
      continue
    }
    await writeFn(fullPath, content)
    result.created.push(fullPath)
  }

  return result
}
