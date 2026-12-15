import { describe, expect, it } from "vitest"
// Raw imports avoid Node built-ins in the jsdom test environment (the module
// resolution would hand back empty browser stubs for `fs`/`path`).
import runCss from "../../styles/run.css?raw"
import drawerExplorerCss from "../../styles/drawer-explorer.css?raw"
import settingsDialogCss from "../../styles/settings-dialog.css?raw"

/**
 * Layout regressions found on device. These read the stylesheets directly
 * because the failures are pure CSS (class collisions and missing insets), and
 * jsdom does not compute layout.
 */
describe("app chrome layout", () => {
  it("keeps the header run button free of the Run sheet's padding", () => {
    const css = runCss
    // `.icon-btn.run` and the Run sheet container once shared the `.run` class,
    // so the sheet's `padding: 0 16px` pushed the play glyph to the right edge.
    expect(css).not.toMatch(/^\.run\s*\{/m)
    expect(css).toMatch(/\.icon-btn\.run\s*\{[^}]*\bpadding:\s*0;/)
    expect(css).toMatch(/\.run-panel\s*\{[^}]*\bpadding:\s*0 16px;/)
  })

  it("keeps the sidebar header and footer clear of the system bars", () => {
    const css = drawerExplorerCss
    expect(css).toMatch(/\.sidebar\s*\{[^}]*\bpadding-top:\s*var\(--inset-top\)/)
    expect(css).toMatch(/\.sidebar\s*\{[^}]*\bpadding-bottom:\s*var\(--inset-bottom\)/)
  })

  it("gives every settings tab the same height with a pinned tab strip", () => {
    const css = settingsDialogCss
    expect(css).toMatch(/\.sheet\.settings-sheet\s*\{[^}]*\bheight:\s*86%/)
    expect(css).toMatch(/\.settings-nav-tabs\s*\{[^}]*\bflex:\s*0 0 auto/)
    expect(css).toMatch(/\.settings-panel\s*\{[^}]*\bflex:\s*1 1 auto/)
    expect(css).toMatch(/\.settings-panel\s*\{[^}]*\boverflow-y:\s*auto/)
  })
})
