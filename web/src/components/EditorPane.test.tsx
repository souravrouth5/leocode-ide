import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { cleanup, render, waitFor } from "@testing-library/react"
import { EditorPane } from "./EditorPane"

/**
 * Prettier is faked with controllable gates so a test can type into the
 * editor *while* a format is in flight — the M-9 race. The fake formatter
 * upper-cases its input, so a stale-buffer replace is easy to spot.
 */
const hoisted = vi.hoisted(() => ({
  loadGate: null as Promise<void> | null,
  formatGate: null as Promise<void> | null,
  formatCalls: [] as string[]
}))

vi.mock("prettier/standalone", async () => {
  if (hoisted.loadGate) await hoisted.loadGate
  return {
    formatWithCursor: async (text: string) => {
      hoisted.formatCalls.push(text)
      if (hoisted.formatGate) await hoisted.formatGate
      return { formatted: text.toUpperCase(), cursorOffset: 0 }
    }
  }
})
vi.mock("prettier/plugins/babel", () => ({}))
vi.mock("prettier/plugins/estree", () => ({}))
vi.mock("prettier/plugins/html", () => ({}))
vi.mock("prettier/plugins/postcss", () => ({}))
vi.mock("prettier/plugins/markdown", () => ({}))

function deferred() {
  let resolve: () => void = () => {}
  const promise = new Promise<void>((done) => {
    resolve = done
  })
  return { promise, resolve }
}

function command(detail: { action: string; value?: unknown }) {
  window.dispatchEvent(new CustomEvent("leocode:editor-command", { detail }))
}

function renderPane() {
  const changes: string[] = []
  const onNotification = vi.fn()
  render(
    <EditorPane
      path="a.json"
      initialContent='{"a":1}'
      dark={false}
      onChange={(content) => changes.push(content)}
      onSave={() => {}}
      onNotification={onNotification}
    />
  )
  return { changes, onNotification }
}

describe("EditorPane async format (M-9)", () => {
  beforeEach(() => {
    hoisted.formatCalls.length = 0
    hoisted.loadGate = null
    hoisted.formatGate = null
  })

  afterEach(() => {
    cleanup()
  })

  it("does not discard text typed while Prettier is loading", async () => {
    const gate = deferred()
    hoisted.loadGate = gate.promise
    const { changes } = renderPane()
    await waitFor(() => expect(document.querySelector(".cm-editor")).not.toBeNull())

    command({ action: "format" })
    // Type while the (fake) chunk load is still pending.
    command({ action: "insert", value: "XYZ" })
    gate.resolve()

    await waitFor(() =>
      expect(changes[changes.length - 1]).toContain("XYZ")
    )
    // The format ran on the text that includes the keystrokes, not the stale copy.
    expect(hoisted.formatCalls[0]).toContain("XYZ")
  })

  it("bails instead of replacing the buffer when it changes mid-format", async () => {
    const gate = deferred()
    hoisted.formatGate = gate.promise
    const { changes, onNotification } = renderPane()
    await waitFor(() => expect(document.querySelector(".cm-editor")).not.toBeNull())

    command({ action: "format" })
    await waitFor(() => expect(hoisted.formatCalls).toHaveLength(1))

    command({ action: "insert", value: "typed-late" })
    gate.resolve()

    await waitFor(() =>
      expect(onNotification).toHaveBeenCalledWith(
        expect.stringContaining("changed while formatting")
      )
    )
    expect(changes[changes.length - 1]).toContain("typed-late")
  })

  it("ignores a second format while one is already in flight", async () => {
    const gate = deferred()
    hoisted.formatGate = gate.promise
    const { onNotification } = renderPane()
    await waitFor(() => expect(document.querySelector(".cm-editor")).not.toBeNull())

    command({ action: "format" })
    await waitFor(() => expect(hoisted.formatCalls).toHaveLength(1))

    // Keyboard/menu paths must not start a concurrent format.
    command({ action: "format" })
    command({ action: "format" })
    gate.resolve()

    await waitFor(() => expect(onNotification).toHaveBeenCalled())
    expect(hoisted.formatCalls).toHaveLength(1)
  })
})
