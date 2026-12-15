import { describe, expect, it, vi } from "vitest"
import { MockBridge } from "../../bridge/mock"
import {
  createPythonProjectTemplate,
  PYTHON_TEMPLATE_FILES,
  type BridgeClient
} from "./pythonTemplate"

describe("pythonTemplate", () => {
  it("defines standard template files with expected contents", () => {
    expect(Object.keys(PYTHON_TEMPLATE_FILES)).toEqual([
      "main.py",
      "requirements.txt",
      ".gitignore",
      "README.md"
    ])

    expect(PYTHON_TEMPLATE_FILES["main.py"]).toContain('def main():\n    print("Hello from LeoCode Python!")')
    expect(PYTHON_TEMPLATE_FILES["main.py"]).toContain('if __name__ == "__main__":\n    main()')
    expect(PYTHON_TEMPLATE_FILES["requirements.txt"]).toBe("# Add project dependencies here\n")
    expect(PYTHON_TEMPLATE_FILES[".gitignore"]).toBe("__pycache__/\n*.py[cod]\n.venv/\n")
    expect(PYTHON_TEMPLATE_FILES["README.md"]).toBe("# Python Project\n\nCreated with LeoCode.\n")
  })

  it("writes all 4 template files into an empty directory using MockBridge", async () => {
    // A fresh subdir (the mock's workspace root is seeded with a demo
    // main.py/README.md/.gitignore, which the H-1 guard now preserves).
    const bridge = new MockBridge()
    const result = await createPythonProjectTemplate(bridge, "freshproj")

    expect(result.created).toEqual([
      "freshproj/main.py",
      "freshproj/requirements.txt",
      "freshproj/.gitignore",
      "freshproj/README.md"
    ])
    expect(result.skipped).toEqual([])

    for (const path of result.created) {
      const name = path.slice("freshproj/".length)
      const content = await bridge.read(path)
      expect(content).toBe(PYTHON_TEMPLATE_FILES[name])
    }
  })

  it("writes files into specified targetDir", async () => {
    const bridge = new MockBridge()
    const result = await createPythonProjectTemplate(bridge, "my_project")

    expect(result.created).toEqual([
      "my_project/main.py",
      "my_project/requirements.txt",
      "my_project/.gitignore",
      "my_project/README.md"
    ])
    expect(result.skipped).toEqual([])

    for (const [name, content] of Object.entries(PYTHON_TEMPLATE_FILES)) {
      const readContent = await bridge.read(`my_project/${name}`)
      expect(readContent).toBe(content)
    }
  })

  it("handles targetDir with trailing slash", async () => {
    const bridge = new MockBridge()
    const result = await createPythonProjectTemplate(bridge, "pkg/")

    expect(result.created).toEqual([
      "pkg/main.py",
      "pkg/requirements.txt",
      "pkg/.gitignore",
      "pkg/README.md"
    ])
    expect(result.skipped).toEqual([])
  })

  it("calls bridge.fs.write when provided, listing first so nothing is overwritten", async () => {
    const writeMock = vi.fn().mockResolvedValue(undefined)
    const listMock = vi.fn().mockResolvedValue([])
    const customBridge: BridgeClient = {
      fs: {
        write: writeMock,
        list: listMock
      }
    }

    const result = await createPythonProjectTemplate(customBridge, "custom_dir")

    expect(result.created).toHaveLength(4)
    expect(result.skipped).toEqual([])
    expect(writeMock).toHaveBeenCalledTimes(4)
    expect(writeMock).toHaveBeenCalledWith(
      "custom_dir/main.py",
      PYTHON_TEMPLATE_FILES["main.py"]
    )
    expect(writeMock).toHaveBeenCalledWith(
      "custom_dir/requirements.txt",
      PYTHON_TEMPLATE_FILES["requirements.txt"]
    )
    // Existence is checked (via a parent listing) before the first write.
    expect(listMock).toHaveBeenCalled()
    expect(Math.min(...listMock.mock.invocationCallOrder)).toBeLessThan(
      Math.min(...writeMock.mock.invocationCallOrder)
    )
  })

  it("skips targets the bridge already lists (write-only bridge shapes)", async () => {
    const writeMock = vi.fn().mockResolvedValue(undefined)
    const customBridge = {
      fs: {
        write: writeMock,
        list: async (path: string) =>
          path === "."
            ? [{ name: "main.py", path: "main.py", kind: "file" as const }]
            : []
      }
    } as unknown as BridgeClient

    const result = await createPythonProjectTemplate(customBridge)

    expect(result.skipped).toEqual(["main.py"])
    expect(result.created).toEqual(["requirements.txt", ".gitignore", "README.md"])
    expect(writeMock).not.toHaveBeenCalledWith("main.py", expect.anything())
  })

  it("never overwrites existing files; reports them as skipped (H-1)", async () => {
    const bridge = new MockBridge()
    // Pre-existing user files that a template run must not clobber. (The mock
    // workspace root is also seeded with main.py/.gitignore/README.md.)
    await bridge.write("main.py", "print('mine')\n")
    await bridge.write("requirements.txt", "requests==2.31.0\n")

    const result = await createPythonProjectTemplate(bridge)

    expect(result.created).toEqual([])
    expect(result.skipped).toEqual([
      "main.py",
      "requirements.txt",
      ".gitignore",
      "README.md"
    ])
    // The user's files survive untouched.
    expect(await bridge.read("main.py")).toBe("print('mine')\n")
    expect(await bridge.read("requirements.txt")).toBe("requests==2.31.0\n")
  })

  it("skips existing files under a targetDir too (H-1)", async () => {
    const bridge = new MockBridge()
    await bridge.write("pkg/main.py", "keep me\n")

    const result = await createPythonProjectTemplate(bridge, "pkg")

    expect(result.skipped).toEqual(["pkg/main.py"])
    expect(result.created).toEqual([
      "pkg/requirements.txt",
      "pkg/.gitignore",
      "pkg/README.md"
    ])
    expect(await bridge.read("pkg/main.py")).toBe("keep me\n")
  })

  it("throws error when bridge does not provide write or fs.write", async () => {
    const invalidBridge = {} as unknown as BridgeClient
    await expect(createPythonProjectTemplate(invalidBridge)).rejects.toThrow(
      "BridgeClient does not provide a write method"
    )
  })
})
