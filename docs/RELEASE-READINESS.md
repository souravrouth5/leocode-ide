# Release readiness — LeoCode

Every gate below is stated as something that can be checked, with its status as measured on
2026-12-12. Nothing here is estimated in time; the point is to make the remaining distance
auditable instead of a feeling. Update this file when a gate changes state.

**Summary:** Phases A–D, F, G, H, and Phase E (root mode) are implemented and backed by tests and device runs:
- Phase F Git/SSH closed on both D1 and D2 (settling D-016).
- Python runtime packaging & integration (Tasks 25–26) verified on D1 and D2.
- Tasks 30–33 implemented, with Tasks 31–33 device-verified on D2 (D1 parity pending).
- Onboarding and diagnostics (Task 27) verified on both D1 and D2.
- Signed release builds and self-update (Task 28) verified on both D1 and D2.
- Phase E root mode (Tasks 17–18) rebuilt and verified on D2 (Magisk 31.1, rc10/rc11) and D1 (unrooted).
- Hardening, automated a11y, and 25-cycle soak (Task 29) executed. Note: `docs/reports/task29-hardening-report.md` "GO" verdict (2026-11-23) predates the Phase E rebuild and the open items below.

**Before v0.1.0:**
1. **D1 parity for Tasks 31–33** on a release candidate build (M-1).
2. ~~**Task 24 signed Python runtime release**~~ — **done 2026-12-15**: `RUNTIME_SIGNING_KEY` set in the `python-runtime` environment; CI run [49518242364](https://github.com/souravrouth5/leocode-ide/actions/runs/49518242364) fully green and the signed `python-runtime` prerelease published (tarball/manifest/sig/wheel/`SHA256SUMS`).
3. **Offline backup of release keys** (`release.jks`, `release-signing.pem`, owner action, M-2).
4. **GitHub PAT rotation** in `.git/config` to credential helper (owner action, M-4).
5. **CI evidence on the release commit** (M-5): the Phase G merge is already on `main` (`feabc30`). CI is green on `d60e85f` (`feat/dec-12`) via a manual `workflow_dispatch` — run [48976052319](https://github.com/souravrouth5/leocode-ide/actions/runs/48976052319), all jobs green, the signed release job skipped by design — but no PR exists for that branch, because `gh` is not installed and the fine-grained PAT lacks `Pull requests: write` (GitHub API 403 `Resource not accessible by personal API token`). Merged to `main` 2026-12-15 (PR #4, `3f9d8eb`); CI on `main` green (run 49520802518) and tag `v0.1.0` release run 49522862392 published the stable channel. **M-6 done** (phones updated manually — rc16 versionCode 1016 > 0.1.0's 1009, so no in-app offer; D1 fresh release install + runtimes reinstalled, cold start 3548 ms).
6. **Accepted standing gap:** Gate 12 (Android 10–14 no hardware, accepted per D-014). Gate 9 (instrumented on-device tests) now **passes on D1** — 9 tests, 0 failures on 2026-12-12 — and is no longer an accepted gap, only a manual gate: CI compiles the source set, but running it needs hardware.

The Phase F API 28 gap closed on 2026-11-21: D1 passes T10–T14 and the extra Git/SSH rows, settling D-016.

## 1. Gate status at a glance

| # | Gate | Status | Evidence |
|---|---|---|---|
| 1 | Debug build produces an installable APK | **PASS** | `app-debug.apk`, 40,307,170 bytes, installs on D2 |
| 2 | Android unit tests | **PASS** | 547 tests, 0 failures, 1 skipped, `:app:testDebugUnitTest` (2026-12-12) |
| 3 | Android lint | **PASS** (baseline) | `lintDebug`; 0 errors, 19 warnings (12 filtered by `lint-baseline.xml`) |
| 4 | Web unit tests | **PASS** | 508 tests in 64 files (2026-12-12) |
| 5 | Web typecheck / lint / build | **PASS** | `tsc --noEmit`, ESLint, Vite build |
| 6 | Bridge type drift | **PASS** | `generateBridgeTypes` + coverage test; CI drift step passed in run 44884113986 |
| 7 | 16 KB page alignment | **PASS** (static) | `scripts/check-elf-alignment.sh`, passed locally and in CI run 44884113986 |
| 8 | CI runs green on GitHub | **PASS** (three runs; none on `main` / the release commit) | Runs [44884113986](https://github.com/souravrouth5/leocode-ide/actions/runs/44884113986) (dispatch, `7e62c71`) and [44888183932](https://github.com/souravrouth5/leocode-ide/actions/runs/44888183932) (PR, `53274ea`): `web` + `android` green, artifacts uploaded. Third run [48976052319](https://github.com/souravrouth5/leocode-ide/actions/runs/48976052319) (manual `workflow_dispatch`, `feat/dec-12`, `d60e85f`): Web (lint + tests + build), Python runtime artifact, signed Python runtime release and Android (tests + lint + assemble + 16 KB) all green; the signed release job was **skipped by design** (it only runs on schedule/`main`/`v*` refs). Fourth run [49518242364](https://github.com/souravrouth5/leocode-ide/actions/runs/49518242364) (dispatch, `feat/dec-12` `e290703`): **all jobs green** incl. the signed Python runtime publish. A green run on the merged release/`main` commit is still pending (M-5) |
| 9 | Instrumented (on-device) tests | **PASS (D1, 2026-12-12)** | `android/app/src/androidTest/java/dev/leocode/**`: Keystore AES-GCM round-trip + `FileSecretStore` ciphertext-only, SSH provider identity/SHA-256 + Ed25519 fingerprint + passphrase, real `/system/bin/sh` execution, real timeout, real directory fsync. 9 tests, 0 failures, 0 errors, 0 skipped on D1 (Android 9 / API 28). Evidence: `docs/device-reports/20261212-gate9-instrumented-D1-11f98015.txt`. CI compiles the source set (`assembleDebugAndroidTest`); running it needs hardware, so it is a manual pre-release gate |
| 10 | Device matrix: D2 (Android 15) | **PARTIAL** | Phases B–F verified; Tasks 25–26 and 31–33 verified; Task 27, Task 28, Task 29 soak, and Phase E root mode (E-00…E-19, rc10/rc11) verified. Kept PARTIAL pending M-1 D1 parity |
| 11 | Device matrix: D1 (Android 9 / API 28) | **PARTIAL** | Phases B–F verified (D-016 settled); Tasks 25–26, 27, 28, and Task 29 soak verified; Phase E unrooted rows (E-02, E-10) verified. Kept PARTIAL pending Tasks 31–33 parity on release build (M-1) |
| 12 | Device matrix: Android 10–14 | **NO HARDWARE** | D-014 accepts the gap; it cannot be closed by effort alone |
| 13 | Runtime/Python works on a device | **PASS** | Tasks 24–26 on D1+D2 (signed `python-runtime` prerelease published, CI run 49518242364); 30–33 verified on D1+D2 (M-1 closed 2026-11-28). Node.js/PHP/Java (D-019) installed in-app and executed on D2 2026-12-15 (`docs/device-reports/20261215-runtimes-poco.txt`) and on D1 2026-12-15 incl. terminal runs + Termux-coexistence fixes (`docs/device-reports/20261215-runtimes-d1.txt`); D2 release build, D1 debug build of the same tree |
| 14 | Release signing | **PASS** | Release keystore (RSA 4096, cert `2b294e12…bdaf`); `LEOCODE_REQUIRE_RELEASE_SIGNING=1` fails closed, the debug fallback needs an explicit opt-in. All five secrets (`RELEASE_STORE_BASE64`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`, `RELEASE_SIGNING_KEY`) are in the protected `release` environment, restricted to `main` + `v*`; rc1/rc4/rc5 built and published from it. Only an offline keystore backup stays owner-side |
| 15 | R8 / shrinking | **PASS** | `isMinifyEnabled` + `proguard-rules.pro` (JGit, SSHD, BouncyCastle, kotlinx-serialization, eddsa); rc3 passes `smoke.sh` on D1 (3 175 ms) and D2 (686 ms) |
| 16 | SBOM | **PASS** | `scripts/make-sbom.py` → CycloneDX 1.5 JSON (Maven + npm, dev deps dropped, deduplicated) published per release and nightly |
| 17 | Onboarding + Diagnostics screens | **PASS** | Implemented and gated 2026-11-22 (Android 425 tests, web 300); D1 and D2 PASS (onboarding, trust gate, Copy, Share, redaction). Evidence: `docs/device-reports/20261122-task27-D1-D2.txt` |
| 18 | Accessibility audit | **PASS** | Automated audit in `web/src/features/a11y/a11yAudit.test.tsx` (20 tests, 100% passing); touch targets ≥ 48dp, WCAG AAA contrast (> 14:1), landmarks, roles, Escape dismissal |
| 19 | Performance budgets | **PARTIAL** | All budgets met except D1 cold start (3.0–3.17 s vs 2.5 s budget; evaluated on D1 and D2 in `docs/reports/task29-hardening-report.md`); keystroke-to-glyph 18–46 ms, editor RSS ~68–82 MB, cold start 3.0–3.17 s (D1) / 400–686 ms (D2); the 2026-12-12 debug-tree S-15/S-16/L-06 smoke measured 3666 ms on D1 (`docs/device-reports/20261212-175302-smoke-11f98015.txt`, debug/non-minified) |
| 20 | Soak / long-run stability | **PASS** | Multi-cycle lifecycle, tab cycling, and Python execution soak via `scripts/soak.sh` on D1 and D2 (25 executions per device in `20261123-*-soak-*.txt`, zero leaks, zero crashes, zero ANRs); functional feature test passes were single runs per device prior to soak |
| 21 | Self-update | **PASS** | Ed25519-signed manifest + APK signer/size/version check, then the system installer; D1 rc2→rc3→rc4→rc5 and D2 rc1→rc2→rc3→rc5 in-app (2026-11-22/23), the last hop on each fetched from the public `rc` channel with no token. Evidence: `docs/device-reports/20261123-task28-D1-D2.txt` |
| 22 | Root mode (Tasks 17–18) | **PASS** | Rebuilt in B1–B6 (safe timeouts, zero-prompt status, root.lost, session kill, lazy reaper, phantom option); verified on D2 (Magisk 31.1, rc10/rc11) and D1 2026-11-24. Evidence: `docs/device-reports/20261124-phaseE-D2-e76846f.txt`, `docs/agent-briefs/reports/B6.md`, `docs/agent-briefs/reports/B6-followup.md` |
| 23 | Crash recovery / redaction | **PASS** | `CrashStore` + `Redactor` + `RecoveryActivity`; device demo on D1 and D2 2026-11-21 (renderer loss, escalation, forced crash, back order) |
| 24 | Secrets never reach the WebView | **PASS** | `PhaseFHandlerTest` asserts token stored-but-never-returned; `ssh-key-logcat.sh` clean on D2 |

## 2. What "production grade" actually requires here

### 2.1 The runtime layer is verified end to end on devices

LeoCode is sold as "an Android coding IDE with on-demand language runtimes".
The Python runtime layer (CPython 3.14.10) is fully implemented and verified on physical hardware:
- The initial prototype defects (P-01…P-10) were replaced task by task across Tasks 24–26 and Tasks 30–33.
- Official python.org Android CPython 3.14.10 artifact with verified Ed25519 signature, safe tar extraction, NDK launcher, pip, venvs, and Android wheels (`markupsafe`, `requests`, `pygments`) verified on both D1 and D2.
- Interactive Python REPL, CodeMirror Python indentation and snippets, new project template, error classifications, and tappable tracebacks verified on device.
- Shipped manifest (`assets/runtime/python.json`) pins `python-3.14.10-aarch64-linux-android.tar.gz` (byte size 23,027,305, `sha256 423c80b9…569b`).

### 2.2 Release engineering exists, and the first signed build already found a device defect

Gates 14–16 and 21 closed in Task 28 (2026-11-23). A tag now produces a signed, R8-minified APK
with a signed manifest, `SHA256SUMS` and a CycloneDX SBOM, and the nightly is a signed prerelease on
its own channel instead of a debug APK. R8 needed the expected keep rules — JGit, MINA SSHD and
Bouncy Castle are reflection-heavy — and the first device run of the minified build surfaced a real
defect the debug build could not: on API 28 the updater's `getPackageArchiveInfo` call collected no
archive certificates, so the signer check rejected a legitimate download until rc2 added
`GET_SIGNATURES` and a `PackageInfo.signatures` fallback.

The pipeline is now proven end to end against the real service: `v0.1.0-rc1`, `v0.1.0-rc4` and
`v0.1.0-rc5` are public GitHub releases, their manifests verify against the committed Ed25519 key,
and both phones updated from the public `rc` channel (D1 rc4→rc5, D2 rc3→rc5) with anonymous
downloads. That exercise also forced two operational fixes: the release job's JVM was too small for
a 3.7 GB dev machine's `gradle.properties` (now separate gates with a CI-sized JVM, commit 778e697),
and a private repository answers release-asset requests with 404, which the app reports as
`E_OFFLINE` — hence the repository is public and the caveat is in `docs/RELEASING.md`.

What is still open here is operational, not code: back the keystore up offline and treat it as
permanent. The signer check compares current signers, so a rotated lineage would be rejected and
every user would have to reinstall by hand; the pinned expected certificate in CI has to move in the
same commit as any replacement keystore.

### 2.3 Verification depth is thin

This is the most under-appreciated gap, and this session is the evidence for it:

- Phase F was recorded as "merged" and looked complete. Built for the first time, it **did not
  compile**. Run for the first time, it produced **five defects**, three of them total
  showstoppers (keygen dead, no secret storable, every SSH connection failing).
- Every device result anywhere in this repo is a **single run per device** (Phase F now has a run on
  both D1 and D2). There are no repeats and no soak.
- A **minimal instrumented suite now exists** (`android/app/src/androidTest`, gate 9) and passes on
  D1: Keystore AES-GCM round-trip, `FileSecretStore` ciphertext-only, the SSH provider's SHA-256 and
  Ed25519/passphrase paths, and real `/system/bin/sh` execution, timeout and directory fsync — 9
  tests, 0 failures on 2026-12-12. It covers the two device-only surfaces the Phase F defects came
  from (Keystore, MINA/providers) plus the process and disk paths; it does **not** cover UI, SAF
  providers, root mode or thread-affinity end to end, and it only ran on D1 (the oldest device). CI
  now compiles the source set, but there is **no device job**, because running it needs a real
  device on `adb`, so it stays a manual gate that someone has to remember to run.
- CI is green **three times** (runs 44884113986 and 44888183932, plus 48976052319 — a manual
  `workflow_dispatch` on `feat/dec-12` at `d60e85f`). The workflow does not trigger on branch
  pushes, so coverage depends on opening a PR or dispatching it manually. Three runs are still a
  smoke test, not a regression net, and none of them is on the merged release commit.

## 3. Ordering that actually reduces risk

The instinct is to finish features. The evidence from this session says the higher-value move is to
increase the chance of *finding* problems before they ship.

1. **Keep CI running on every change** (gate 8). Three green runs are done (the newest by manual
   dispatch, because no PR exists for `feat/dec-12`); either add the working branch to the `push`
   branches or keep every change flowing through a PR so the `pull_request` trigger covers it.
2. **Run the existing suite on D1** (gate 11). **Done for Phases B–F on 2026-11-21** — T10–T14 plus
   the extra Git/SSH rows pass, so D-016 is settled. The remaining D1 work is the Phase G runtime
   suite, which has not been built yet.
3. **Run the D2 suite twice consecutively** (gate 20, minimum). Establishes whether results are
   reproducible or the suite is flaky. This is the cheapest possible soak.
4. **Add instrumented tests for the device-only surfaces** (gate 9). **Done for the minimal set on
   2026-12-12** — Keystore/`FileSecretStore`, MINA/provider SHA-256 and Ed25519, real shell execution,
   timeout and directory fsync, 9 tests green on D1 (evidence
   `docs/device-reports/20261212-gate9-instrumented-D1-11f98015.txt`). The five Phase F defects showed
   exactly where the blind spot is: Keystore, MINA/providers, and thread-affinity. Thread-affinity and
   the UI/SAF surfaces are still uncovered, and CI compiles the source set, but there is no device job (it
   needs hardware), so it must be run by hand before a release.
5. **Then build the runtime layer** (gate 13) — installer first (Task 25), because nothing else in
   Phase G can be tested until a runtime can be installed and launched on a device.
6. **Release engineering last** (gates 14–17, 21), since it depends on the final dependency set.

## 4. Things that cannot be fixed by more work

- **Android 10–14 have no hardware** (D-014). Those API levels ship unverified. Whether that is
  acceptable is a product decision, not an engineering one.
- **Root mode is verified on hardware.** D2 was rooted with Magisk 31.1 on 2026-11-23; Phase E (Tasks 17–18) closed with full device evidence on 2026-11-24 (rc10/rc11).
- **TLS for token auth is unproven on a device.** The token row was closed as a unit test; live
  HTTPS with a real token was never exercised.
- **`targetSdk` stays at 28** deliberately (D-002) to keep `execve()` working for downloaded
  binaries. That choice will conflict with Play Store requirements and future Android releases;
  it is a standing product risk, not a bug to fix.

## 5. How to re-check this document

```bash
# gates 2-7
cd android && ./gradlew testDebugUnitTest lintDebug assembleDebug
cd ../web && npm run typecheck && npm run lint && npm test && npm run build
cd .. && bash scripts/check-elf-alignment.sh

# gate 14-16 (release signing, R8, SBOM)
grep -nE "signingConfig|isMinifyEnabled|shrinkResources" android/app/build.gradle.kts
grep -n "keep" android/app/proguard-rules.pro
scripts/tests/run-release-script-tests.sh        # tag math, manifest, signing, SBOM

# gate 21 (signed self-update)
grep -n "UPDATE_MANIFEST_URL\|updateUrl" android/app/build.gradle.kts

# gate 9 (CI compiles it; running it is manual: needs a device on adb)
test -d android/app/src/androidTest && echo present || echo ABSENT
ANDROID_SERIAL=11f98015 ./gradlew :app:connectedDebugAndroidTest

# gate 8
gh run list --branch v9-impl        # or the Actions tab on GitHub
```

Where a gate flips, update section 1 and note the commit that changed it.
