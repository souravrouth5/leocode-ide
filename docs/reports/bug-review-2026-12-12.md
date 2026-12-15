# Bug review — 2026-12-12

Read-only review of the tree at `28c124f` (branch `feat/dec-12`). Split across three parallel
sub-agents (Android core/services, Android bridge/handlers, web frontend), plus a direct review
of `scripts/`, `.github/workflows/ci.yml`, the native sources, and the Gradle/release config.
Every medium-and-up finding below was spot-checked against the code by the parent session before
inclusion; unconfirmed suspicions are listed separately and are **not** counted as findings.

Already-triaged items from `docs/REMAINING-WORK-PLAN.md` §4.2 (S-17…S-20, B-15/B-16, L-08, L-15,
L-24, W-25, W-30/W-31/W-33/W-38, PD-20, PD-25) are excluded unless noted as still present.

## Summary

| Severity | Count |
|---|---|
| Critical | 0 |
| High | 1 |
| Medium | 17 |
| Low | 12 |

No critical defects found. The dominant themes are (1) data loss on ordinary user actions,
(2) lifecycle/races around installs and bridge streams, and (3) missing bounds that turn a
large input into an OOM.

---

## High

### H-1 · "Create Python project" silently overwrites existing files
`web/src/features/python/pythonTemplate.ts:59-63`, caller `PythonProjectPanel.tsx:185-191`

The template writer loops over `main.py`, `requirements.txt`, `.gitignore`, `README.md` and
unconditionally `fs.write`s each one. No existence check, no confirmation. A user with a real
project who taps "Create Python project" once loses their `main.py` and pinned requirements.
The codebase already has the guard this flow skips (`entryExists`, used by Save-As/new-file in
`editorStore.ts`).

Fix: check each target first; skip or confirm before replacing.

---

## Medium — Android core / services / git

### M-1 · `MainActivity.onDestroy()` crashes on the startup-failure path it must survive
`MainActivity.kt:421` (`graphOrThrow()`), `LeoApp.kt` (`graph` null until init succeeds)

On a launch failure the activity starts `RecoveryActivity`, calls `finish()`, and returns — then
`onDestroy()` unconditionally calls `graphOrThrow()`, which throws `IllegalStateException`
because the graph was never built. The intended recovery screen becomes a crash.

Fix: in `onDestroy()`, use the nullable graph and skip bridge detach when there is none.

### M-2 · Runtime uninstall races an in-flight install/repair (reported independently by two reviewers)
`RuntimeHandler.kt:119,170,179-189`, `RuntimeInstaller.kt:141-155`

Installs are single-flighted per id via `jobs.putIfAbsent`, but `uninstall` never checks or
registers in `jobs` — it runs `installer.uninstall()` directly on the cached pool, which
`deleteRecursively()`s the live `usr` prefix and the shared download cache while the install
thread is writing them. Outcomes: corrupt half-installed tree, or the install's rollback
restores `usr.old` afterwards and the runtime the user just deleted silently reappears.

Fix: reject `uninstall` with `E_BUSY` while any job for that id (the download cache is shared,
so arguably any job at all) is in `jobs`, or take one installer-wide lock.

### M-3 · `TrustStore` grant/revoke is an unsynchronized load-modify-save — a revoke can be lost
`core/TrustStore.kt:58-71`

`grant` and `revoke` both do `load()` → filter → `save()` with no lock, while bridge calls run
concurrently on the cached pool (`BridgeHost.kt:123`). Two concurrent updates load the same
index and the later `save` wins: a just-revoked script/pip trust can silently resurrect (or a
fresh grant vanish). This is a security-relevant data race, not just lost bookkeeping.

Fix: `synchronized(lock)` around the whole load-modify-save in both `grant` and `revoke`.

### M-4 · Root orphan reaper deletes the pidfile even when the kill failed
`core/RootOrphanReaper.kt:51-58`

The KDoc states it plainly ("In every case when root can be used, the pidfile is deleted") and
the code ignores both `killSession` results, deleting the file in `finally`. If `su` times out
or the grant was lost between the liveness check and the kill, the orphaned root process is
leaked permanently — no later launch retries because the only record is gone.

Fix: delete the pidfile only after the pid is confirmed dead (or both kills returned success);
otherwise keep it for the next `reapPending()`.

### M-5 · Git diff buffers the entire diff in memory before applying the 256 KiB cap
`git/GitEngine.kt:96,190-205`

`val out = ByteArrayOutputStream()` collects the full JGit diff; only afterwards is the text
truncated to `MAX_DIFF_BYTES = 262_144`. A huge staged/working-tree change (minified bundle,
lockfile rewrite) materializes hundreds of MB on the heap and OOM-kills the app process —
terminals and all — instead of returning a truncated diff. Note the `truncated` flag also
compares against the unclamped `maxBytes` while the cap uses the clamped limit.

Fix: stream the diff through a capped `OutputStream` that stops/aborts past `limit + margin`
and reports `truncated`.

### M-6 · Git tokens are keyed by bare host and are sent to `http://` remotes
`git/GitEngine.kt:329-332,782,830-835`

Tokens are stored as `token:<host>` only — no scheme, port, or account — and the credentials
provider is attached to the transport regardless of scheme. A token saved for
`https://github.com` remote A is presented to any other same-host remote (different
account/port), and to the same host reconfigured as plain `http://`, in cleartext Basic auth.
This contradicts the HTTPS-only stance the runtime/update downloaders enforce.

Fix: key tokens by scheme+host+port, and refuse to send a token over `http://`.

---

## Medium — Android bridge

### M-7 · `term.open` resolves a relative `cwd` against the default workspace, not the active one
`bridge/TermHandler.kt:282` (`jail.resolve(raw, workspace.defaultWorkspace)`)

`TermHandler`'s constructor has no `activeRoot` supplier (unlike `ProcHandler`, fixed for
exactly this bug in Task 27 — see the comment at `ProcHandler.kt:131`). The web passes the
files store cwd, typically `"."`. Trigger: switch to workspace B, open a terminal → the shell
spawns in the default workspace A with A's `PWD`; commands and edits run in the wrong project.

Fix: inject `activeRoot: () -> File` into `TermHandler` as `ProcHandler` already receives, and
resolve against it.

### M-8 · Unbounded thread-per-request pool and unbounded main-thread reply queue
`BridgeHost.kt:123,161,277`

`Executors.newCachedThreadPool` grows one thread per in-flight request, and replies queue on
the main looper via `main.post` with no bound; the 8 MB message cap limits one message, not
concurrency. A web loop firing thousands of cheap requests exhausts threads/memory and janks
the UI with no `E_BUSY` backpressure. **This is the already-triaged B-15/B-16 item (§4.2,
deferred to 0.2) — confirmed still present unchanged**, listed here so the deferral is a
conscious one.

Fix (when 0.2 picks it up): bounded pool + capped queue, `E_BUSY` on rejection.

---

## Medium — Web frontend

### M-9 · Async format silently discards text typed while Prettier runs
`web/src/components/EditorPane.tsx:224-254`

`currentText` is captured before `await loadPrettier()` / `formatWithCursor`, then a wholesale
replace dispatch uses the stale range (`from: 0, to: currentText.length`) with no re-read of
the buffer. On a first format (chunks loading on-device) a user who keeps typing loses those
characters from the view, the store, and the next save. The `formatting` flag only disables
the toolbar button — keyboard/menu paths and format-on-save are unguarded, and
`handleSaveWithFormat` saves immediately after, persisting the loss.

Fix: re-read the doc after the await and bail/re-format if it changed; guard all format entry
points with the in-flight flag.

### M-10 · Traceback workspace containment is bypassed by `..` segments
`web/src/features/run/traceback.ts:64-98,124-140`

The depth counter only rejects paths whose running depth goes negative, and the absolute
branch is a raw prefix test on an unnormalized path. Verified by probe:
`${root}/../secret.py` → `"../secret.py"` with `isWorkspaceFile: true`;
`${root}/sub/../../evil.py` → `"sub/../../evil.py"`, true. A workspace script that crashes
inside a relative `../other-project/…` import produces a clickable RunSheet frame that opens a
file outside the active root — defeating the documented "only workspace files are jumpable"
guarantee (the open itself still goes through the host jail, so impact is a wrong-context
navigation, not a jail break).

Fix: normalize `.`/`..` before the prefix test in both helpers; reject anything escaping the
canonical root.

### M-11 · Dotted exception types are never summarized
`web/src/features/run/traceback.ts:274,286`

`ERROR_LINE_REGEX` matches only a bare class name. Verified: `parseTraceback` returns
`error: null` for `json.decoder.JSONDecodeError`, `urllib.error.URLError`,
`sqlite3.OperationalError`, `requests.exceptions.ConnectionError` — arguably the most common
stdlib failure modes on this app's Python. No friendly title/action card ever appears for
them; the fallback builder also mangles dotted names via `type.replace(/([A-Z])/g, " $1")`.

Fix: allow dotted names in the regex and strip the module prefix before summarising.

### M-12 · `else:` / `except:` / `case` typed into an empty block dedent to the wrong level
`web/src/features/editor/pythonIndent.ts:205-208`

The dedent rule runs before the "previous line ends with `:`" rule, so when the header itself
is the previous line it dedents *past* the header. Verified by probe: inside `def f():`, type
`if x:` ⟨Enter⟩ `else:` → indent 0 instead of 4; same for `try:`→`except:` and
`match:`→`case`. The clause lands at column 0 and the file is an `IndentationError` until hand
fixed. Existing tests pass only because they always type a body line first.

Fix: when the previous non-empty line ends with `:`, align `else/elif/except/finally` with the
header indent and put `case` one level in.

### M-13 · pipClassifier misses connection-reset failures and can name the wrong package
`web/src/features/python/pipClassifier.ts:113-118,169-193`

The OFFLINE branch keys on literal tokens; a retry burst ending in
`ProtocolError('Connection aborted.', ConnectionResetError(104, …))` matches none of them
(verified: classified `UNKNOWN`, so the user gets "inspect the log" instead of offline
guidance). Separately, the last-resort extractor returns the *first* `Collecting X` in the
log, so `package`/`suggestedAction` can name an innocent package when the failure is on a
later one.

Fix: add `ConnectionResetError` / `Connection aborted` / `Max retries exceeded` /
`Read timed out` to the OFFLINE test; extract the package from the last failing context.

### M-14 · Git network ops can double-start before `busy`/`opId` are set, orphaning the first op
`web/src/features/git/gitStore.ts:166-213,290-316`

`runNetwork` awaits `loadRemotes()` and possibly a passphrase prompt *before*
`set({busy: true, opId})`, and never checks `busy` on entry; `commit()` likewise has no
in-flight guard, and the Commit button (`GitView.tsx:338`) is disabled only by
`staged.length === 0 || !message.trim()`. Sequence: tap Fetch → passphrase prompt (busy still
false) → tap Pull → second op overwrites `opId`; the first op can no longer be cancelled, and
whichever finishes first clears the shared `busy/opId/progress` while the other still runs.
Double-tapping Commit fires duplicate `git.commit` calls.

Fix: set `busy`/`opId` synchronously at entry (before any await), return early if busy, and
disable commit/stage controls from `busy`.

### M-15 · One throwing stream handler permanently kills a bridge stream and hangs its promise
`web/src/bridge/android.ts:398-406`

```ts
try { handler(message.event, message.payload) } catch {
  this.streams.delete(message.id); this.streamFailures.delete(message.id)
}
```

A transient throw inside a run/terminal/install event callback deletes the stream *and* its
failure hook, so `bridge.run`'s exit promise and the runtime/update `done` promises never
settle: `runStore` stays `running: true`, RuntimeManager stays `installing`, and Stop/Cancel
events are dropped — recoverable only by reload.

Fix: catch per-event and continue (report the dropped event), reserving teardown for terminal
events; if the stream must die, invoke the failure callback instead of deleting it.

---

## Medium — scripts / CI / build

### M-16 · Nightly versionCode starts above the documented maximum; three different caps coexist
`.github/workflows/ci.yml:278`, `scripts/version-from-tag.sh:46`, `scripts/build-release.sh:28-32`, `android/app/build.gradle.kts:19-26`

Nightlies mint `2100000000 + GITHUB_RUN_NUMBER`. That is (a) above the documented maximum
versionCode of 2,100,000,000, and (b) inconsistent with the tag path, which rejects
`code >= 2100000000`, and the local script/Gradle path, which accept up to `Int.MAX_VALUE`.
Sideloaded APKs tolerate it, which is presumably why it works today — but the nightly channel
can never go to Play, and any consumer assuming the tag-path invariant breaks. `run_number`
also increments on *every* workflow run, burning the band faster than nightly-only use implies.

Fix: pick one cap, state it once, and derive all three paths from it (e.g. nightly band below
2,100,000,000 with the tag band under it).

### M-17 · The soak harness can report PASS without exercising the app's Python at all
`scripts/soak.sh:250-287,404-408`

`run_python_probe` falls through three paths and ends with a **host** `python3` fallback
(line 285): if every on-device path fails (app runtime missing, release build not debuggable
so `run-as` denied, no system python), the host's python prints `499500` and the cycle counts
as success. Path 3 (system `python3` via `adb shell`) likewise passes without touching the
bundled runtime. A soak "PASS" therefore does not prove the in-app runtime works — exactly the
false confidence Task 29 exists to avoid. (The dry-run path is labelled; the fallback is not.)

Fix: remove the host fallback (report failure), and require the app-prefix path specifically.

### M-18 · Committed web bundle can silently drift from `web/src` (no CI gate)
`scripts/sync-web.sh:5`, `.github/workflows/ci.yml:77-83,208-216`, contrast the drift check at `ci.yml:127-135`

Local `assembleDebug` packages the committed `android/app/src/main/assets/web`, while CI deletes
and replaces it with a fresh build — so a stale bundle ships locally and is invisible in CI.
CI already has a drift gate for `types.gen.ts` but none for the bundle `sync-web.sh` says must
be re-run "after any web/ change". (At this commit the bundle happens to be in sync: the only
`web/src` changes in `d60e85f` were test files.)

Fix: in CI, after the web build, fail if `git status --porcelain android/app/src/main/assets/web`
is non-empty — or stop committing the bundle and generate it in the Android build.

### M-19 · Python launcher `--check` is never run in CI; a stale native asset ships silently
`scripts/build-python-launcher.sh:51-57`, `android/app/src/main/assets/runtime/python3-launcher`, `RuntimeInstaller.kt:482`

`build-python-launcher.sh --check` exists precisely to fail when the committed ELF doesn't
match `python_launcher.c`, but nothing in `ci.yml` invokes it. Editing the C source and
forgetting to rebuild ships the old launcher in release APKs with no signal anywhere.

Fix: add the `--check` invocation to the `python-runtime` job (or the Android job).

---

## Low — Android

### L-1 · Post-signal liveness checks identify processes by pid existence only
`core/OrphanReaper.kt:125-141`, `core/Pty.kt:270-296`, native `killGroup` fallback in `pty.c`

After SIGTERM, escalation to SIGKILL re-checks `startTime(pid) != null` / existence, never
comparing against the start time recorded at spawn. If the pid is recycled within the
200 ms–1.5 s grace window under a fork-heavy workload, SIGKILL goes to an unrelated process
group. (The boot-id part of L-06 is fixed; this is the within-boot recycle residue.)

Fix: capture start time at spawn and re-verify equality before escalating.

### L-2 · Search checks file size, then loads the whole file with `readText`
`workspace/SearchEngine.kt:99-103`

`length() > maxFileBytes` (2 MiB) is checked, then `file.readText(...)` reads unboundedly. A
file being appended by a running process (dev-server log, build output) can grow between check
and read and OOM the process instead of being skipped.

Fix: bounded read at `maxFileBytes + 1`; skip when exceeded.

### L-3 · Stored SSH-key passphrase derivation has no upper bound on iteration count
`ssh/Crypto.kt:168-178`

`iterations` comes straight from the blob header; only `<= 0` is rejected. A corrupted/tampered
blob with a huge count spins PBKDF2 for minutes/hours on a bridge thread before any GCM check
can fail.

Fix: reject counts outside a sane range (e.g. `> 2_000_000`) before deriving.

### L-4 · `language.plan` bypasses the typed error mapping every other handler uses
`bridge/LanguageHandler.kt:36-38`

It's the only handler not using `decodePayload`, so malformed payloads surface as generic
`E_INTERNAL` instead of `E_BAD_ENVELOPE`; and `jail.resolve(req.project)` is unguarded, so an
out-of-jail project (`{"project":"/etc"}`) throws raw `SecurityException` → `E_INTERNAL`
instead of `E_PATH_OUTSIDE_ROOT`. It also resolves relative projects against `workspacesRoot`
rather than the active root, unlike `TrustHandler`/`PythonHandler`.

Fix: decode via `decodePayload`, map `SecurityException` like the other handlers, resolve
against `activeRoot()`.

### L-5 · Search cancel can delete a newer search's registry entry
`bridge/SearchHandler.kt:94,107-108`

`cancel` removes the entry immediately and the owner's `finally` removes by key only (not
`remove(key, value)`). With id reuse (the bundled web client uses monotonic ids, so this needs
a direct/buggy caller), the old search's `finally` deletes the new search's flag and the new
search can no longer be cancelled.

Fix: `active.remove(searchId, flag)` in `finally`; let the owner clean up in `cancel` too.

### L-6 · `eval` of version-script output in CI is safe today, fragile tomorrow
`.github/workflows/ci.yml:250-251`

`eval "$out"` executes `VERSION_NAME=…`/`VERSION_CODE=…` produced by `version-from-tag.sh`.
The script validates the tag strictly before printing, so this is not exploitable as written —
but the pattern means any future loosening of the validator becomes shell injection from a tag
name. Parse the two lines explicitly instead of evaluating.

---

## Low — Web

### L-7 · Store-graph listeners can never be removed; each graph creation leaks subscriptions
`web/src/features/search/searchStore.ts:233-238`, `web/src/app/stores.tsx:154-162`, `runStore.ts:119`, `rootStore.ts:26`

The workspace-switched listener is an anonymous arrow with no `dispose()` (git/find-replace
stores expose one, wired in `stores.tsx`), and the `onRootLost` unsubscribers from
`createRunStore`/`createRootStore` are discarded. Every `createAppStores` call (HMR, every
test building a graph) permanently adds listeners bound to dead stores.

Fix: name the handler, expose `dispose()` like the git store, stash the unsubscribers.

### L-8 · FileTree sort mode is an unchecked localStorage cast, disconnected from the settings schema
`web/src/components/FileTree.tsx:32-38,144-146`, `web/src/settings/userSettings.ts:26,56-64`

`localStorage.getItem("leocode.sortBy") as SortMode` asserts validity with no check, while
`UserSettings.sortBy` (which includes `"mtime-asc"`, a mode FileTree's switch doesn't handle)
is a second source of truth nothing reads. A legacy/corrupt value falls into the switch
`default` — the UI shows no ✓ for the sort it claims to apply, and the two settings drift.

Fix: validate against the known mode list; make FileTree consume `settings.sortBy` solely.

### L-9 · Terminal line-mode fallback splits commands on whitespace, breaking quoted arguments
`web/src/features/terminal/TerminalPane.tsx:183`

`trimmed.split(/\s+/)` turns `echo "hello world"` into args `"hello` and `world"` (and corrupts
any quoted path). Only reachable when the PTY is unavailable, hence low.

Fix: quote-aware tokenization, or strip surrounding quotes and document the limitation.

---

## Low — scripts / native

### L-10 · `build-python-launcher.sh` hardcodes the linux-x86_64 NDK prebuilt path
`scripts/build-python-launcher.sh:28,49`

`toolchains/llvm/prebuilt/linux-x86_64/bin/…` fails outright on macOS/ARM hosts. `host_tag()`
in `runtime-packaging/build_android_wheel.py:98-107` already solves this properly; reuse that
logic.

### L-11 · Wheel builder picks the Python headers lexicographically
`runtime-packaging/build_android_wheel.py` (`python_version`, `sorted(...)[-1]`)

`sorted(include.glob("python3.*"))` puts `python3.14` before `python3.9`; with multiple header
dirs present the builder compiles against the wrong (older) Python and mints a mistagged
wheel. Latent today (single-version prefixes), wrong when it matters.

Fix: sort by parsed minor version numerically.

### L-12 · Native `waitFor` has no pid guard; the ELF checker's directory mode misses extensionless binaries
`android/app/src/main/cpp/pty.c` (`Java_…_NativePty_waitFor`), `scripts/check-elf-alignment.sh:267-274`

`waitFor(-1)` would reap *any* child (Kotlin currently always passes a real session pid, so
this is hardening, not a live bug). Separately, `collect_elfs` in directory mode only matches
`*.so`, so an extensionless ELF (e.g. the python launcher) in a checked directory is silently
skipped — the APK mode does scan by magic, which is the path CI gates on.

Fix: reject `pid <= 0` in `waitFor`; scan directory targets by ELF magic like the APK path.

---

## Unconfirmed suspicions (needs a device run or deeper tracing — not counted above)

- **Clone-failure cleanup**: `GitEngine.kt:359-384` shows no partial-directory cleanup on clone
  error; whether a failed clone blocks retries with `E_EXISTS` depends on JGit's behavior.
- **SSH without a configured key**: `GitEngine.kt:822-826` (`factory = null`) falls back to
  JGit's default session factory/known-hosts handling; trust behavior unverified from this repo.
- **No transport allowlist on clone/fetch URLs**: whether `ext::`-style JGit transports are
  reachable depends on the bundled JGit's default transport registrations.
- **Concurrent `fs.write` to the same path** are not serialised in `FsHandler`; whether the
  `expectedHash` check-then-write can interleave depends on `AtomicWriter` internals.
- **TerminalPane mount-time capture**: `TerminalPane.tsx:131-350` captures `cwd`/`isRootSession`
  with deps `[bridge, generation]`; whether navigation/root-toggle without a generation bump
  spawns with stale values needs usage tracing.
- **`editorStore.saveAs`** writes the snapshot taken before the replace-confirm dialog
  (`editorStore.ts:291-351`); only a bug if keystrokes can reach CodeMirror while the modal is up.

## Method / coverage note

Areas covered: all of `core/**`, `git/**`, `ssh/**`, `workspace/**`, `bridge/**` + `BridgeHost`,
`MainActivity`/`LeoApp`/`SessionService`, the whole web `src/**`, `scripts/**`,
`runtime-packaging/**`, `.github/workflows/ci.yml`, Gradle + ProGuard config, `cpp/pty.c` +
`cpp/python_launcher.c`, and the manifest. The first three review agents (GLM 5.3 Flash) all
failed before returning findings (one permission denial, two run errors); the findings above
come from the relaunched general-model agents plus the parent's direct pass over
scripts/CI/native, with parent spot-checks on M-3…M-6, M-7, M-9, M-10, M-15, H-1.
