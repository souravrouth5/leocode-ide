# Node / PHP / Java runtime tarballs — packaging design note

Tool: `scripts/build-runtime-package.py` (stdlib Python + host
curl/dpkg-deb). Builds `node`, `php` and `java` arm64 runtime tarballs from
Termux `.deb`s for later in-app installation, complementing the official
python.org artifact (D-012) now that Python is established (D-017).

## How it works

1. **Resolve** the full transitive closure from the Termux
   `binary-aarch64/Packages.gz` index: first alternative per `Depends`
   clause (`a | b` → `a`), version parens and arch qualifiers stripped,
   `Provides` honoured, missing packages fail loudly. Index `Size`/`Filename`
   pin each deb exactly.
2. **Download** with curl (`--retry`, resume via `-C -`, plus a
   `--speed-time/--speed-limit` guard — the CDN was observed stalling
   Range resumes). Size is verified against the index.
3. **Merge**: `dpkg-deb -x` each deb (fallback `ar x` + `tar -xJf`), then
   copy `data/data/com.termux/files/usr/` into one tree, dependencies first
   so the runtime's own files win. Deb entries outside `usr/` are logged
   and dropped. `bin/`, `lib/`, `etc/` end up at the tarball root.
4. **Post-process**, then pack a deterministic GNU tar.gz (sorted entries,
   mtime/uid/gid 0, modes normalised to 755/644/777, gzip header mtime 0;
   hardlinks stored as copies). Rebuilds are byte-identical (verified).
5. **Emit** `<id>-manifest.json` in the `RuntimeManifest.kt` schema
   (schema 1, `abi: ["arm64-v8a"]`, `minAndroid: 28`, `layout: "prefix"`,
   `strip: 0`, `prefix: ""` — these tarballs are prefix-less, entries such
   as `bin/…`/`lib/…` at the tar root — `{{prefix}}`/`{{tmp}}` env
   placeholders, healthCheck timeout 30000 ms). Artifact URL points at the
   `runtimes-v1` GitHub release (published 2026-12-15; see Signed assets).
   Manifests are signed with `scripts/sign-manifest.sh`
   and copied to `assets/runtime/`; this tool itself does not sign.

`versionCode`: 3-part `M.m.p` → `M*10000+m*100+p` (node 26.15.0 → 261500,
php 8.5.13 → 80513); 4-part `M.m.p.q` → `M*100000+m*1000+p*10+q`
(java 21.0.13.1 → 2100131). Debian epochs/revisions are stripped first.

## Per-runtime fixes

- **common**: absolute symlinks under `/data/data/com.termux/files/usr`
  become relative (or are dropped+logged when dangling — e.g. the
  `share/doc/*/copyright -> ../../LICENSES/*` links whose target package
  is not in any closure, and openssl3's `etc/tls-3/certs`); escaping links
  are dropped (SafeExtractor rejects them). `#!…/usr/bin/env X` shebangs
  become `#!/system/bin/env X` — without this, `bin/npm` dies on device
  because `npm-cli.js` names the Termux prefix as its interpreter, and
  `/usr/bin/env` does not exist on Android (Poco F1 device proof: `bin/node`
  and `node …/npm-cli.js` worked, `bin/npm` failed) whereas
  `/system/bin/env` (toybox) does. Sample after rebuild:
  `lib/node_modules/npm/bin/npm-cli.js` starts `#!/system/bin/env node`.
- **node**: Termux now splits npm into its own package (the `nodejs` deb
  ships only `bin/node` + headers), so `npm` is seeded into the closure.
  Requires `bin/node`, `lib/node_modules/npm/bin/npm-cli.js`; ensures
  `bin/npm`/`bin/npx` relative links. Executables: node, npm, npx.
- **php**: writes a minimal `etc/php/php.ini` (`memory_limit=128M`,
  `date.timezone=UTC`, `openssl.cafile` left unset — the app sets
  `SSL_CERT_FILE`/`PHPRC` via the manifest env; no `{{prefix}}` tokens in
  files). Requires `bin/php`. Extensions are compiled in statically.
- **java**: full closure kept, audio stack included (pulseaudio/dbus/X11
  are only needed for `javax.sound`/AWT, but correctness first; prune
  later if size matters). The JDK actually installs at
  `lib/jvm/java-21-openjdk/` (not `openjdk-21` as first probed); it is
  normalised up one level so `lib/jvm/bin/java` exists, `demo/`+`sample/`
  are removed, `bin/{java,javac,jshell,jar}` convenience links are added,
  and the absolute `lib/security/cacerts` link becomes relative
  (`../../../../etc/tls/certs/java/cacerts`, provided by
  `ca-certificates-java`). `legal/` is kept (0.5 MB, mostly links).

## Built artifacts (2026-12-15, live index)

| id | version | versionCode | debs | tarball bytes | sha256 | installedSize |
|----|---------|-------------|------|---------------|--------|---------------|
| node | 26.15.0 | 261500 | 12 / 29,447,340 | 44,004,593 | `4e76a06f…ce80f` | 130,046,518 |
| php | 8.5.13 | 80513 | 34 / 36,945,116 | 52,870,482 | `7453708d…dcfacf` | 191,230,175 |
| java | 21.0.13.1 | 2100131 | 38 / 116,081,668 | 142,436,981 | `0f5f72a1…9102c` | 292,569,751 |

(Full sha256 values are in each `<id>-manifest.json`; truncated above.)
These are the rebuilds after the `/system/bin/env` shebang fix
(node 33, php 22, java 5 shebangs rewritten; installedSize +3 bytes per
rewritten shebang). On device
SafeExtractor also prunes `include/` and `lib/pkgconfig/`, so the actual
installed tree is smaller than `installedSize` (an upper-bound reservation).
All ELFs checked are 16 KB-aligned (`check-elf-alignment.sh`).

## Signed assets

Signed with `scripts/sign-manifest.sh` (default offline key
`~/.config/leocode/runtime-signing.pem`, never printed) and verified with
`scripts/verify-manifest.sh <manifest> docs/keys/manifest-public.pem`
(all three: `Signature Verified Successfully`). Signing public key:
`o081Jc/GA3GxcAQ5Blch3e/fCuNB4sxv1tMgBLnfw7s=` (SPKI SHA-256
`3552be7042e2dbb9a0088580db46fd2adb23139ad5b33cee11aef7209a96c95e`).

For each runtime the signed manifest+`.sig` are byte-identical at:
`runtime-packaging/out/runtimes/<id>-manifest.json[.sig]`,
`android/app/src/main/assets/runtime/<id>.json[.sig]`, and
`runtime-manifests/versions/<id>-<version>.json[.sig]`, namely
`node-26.15.0`, `php-8.5.13`, `java-21.0.13.1`.

| id | version | tarball | bytes | sha256 |
|----|---------|---------|-------|--------|
| node | 26.15.0 | `node-26.15.0-android-arm64.tar.gz` | 44,004,593 | `4e76a06f68e2ce7183d54e00a44bcee3762d77c4de097aec6b2bec63319ce80f` |
| php | 8.5.13 | `php-8.5.13-android-arm64.tar.gz` | 52,870,482 | `7453708da9f9986e7230ee7f5fbca1942d7fbea37505d8f546a3426e43dcfacf` |
| java | 21.0.13.1 | `java-21.0.13.1-android-arm64.tar.gz` | 142,436,981 | `0f5f72a1c5e991d30ce3527b9193a879b9949dda78534911e691921750b9102c` |

Release URLs in the manifests — **published 2026-12-15** to the
`runtimes-v1` prerelease via `scripts/publish-runtimes.py` and verified
anonymously (HTTP 200, content-lengths match the table above):
`https://github.com/souravrouth5/leocode-ide/releases/download/runtimes-v1/node-26.15.0-android-arm64.tar.gz`,
`…/php-8.5.13-android-arm64.tar.gz`, `…/java-21.0.13.1-android-arm64.tar.gz`
(same base). All three were then installed in-app on D2 and executed
(`docs/device-reports/20261215-runtimes-poco.txt`).

## Known issues / parent TODO

1. **Resolved — SafeExtractor prefix handling.** The extractor now
   accepts `install.prefix=""` with `strip=0` for these prefix-less
   packages (entries `bin/…`, `lib/…` at the tar root); host integration
   adds the per-runtime install prefix, so installs no longer produce an
   empty tree. Manifests therefore ship `prefix: ""`, `strip: 0`.
   Remaining tooling gap (non-blocking): `scripts/check-runtime-artifact.py`
   assumes the Python layout (and rejects `..` symlink targets such as
   `bin/npm -> ../lib/node_modules/…`, which SafeExtractor itself permits
   when the canonical target stays inside the prefix), so it needs a
   variant for these runtimes; this pass validated manually instead
   (manifest constraints, executables present, no absolute symlink
   targets via `tar -tvzf`, ELF LOAD alignment).
2. **RUNPATH.** Termux binaries carry
   `RUNPATH=/data/data/com.termux/files/usr/lib` (java adds `$ORIGIN...`).
   That path never exists on a LeoCode device; the manifest env compensates
   with `LD_LIBRARY_PATH={{prefix}}/lib` (searched before `RUNPATH`; java
   also gets `lib/jvm/lib`). Not rewritten — stdlib-only tooling.
3. **Baked-in build prefix in text files.** `phpize`/`php-config` (and
   `*.pc`, ICU `.inc` files) embed the Termux prefix; they are not usable
   on device as-is (headers are pruned at install anyway). Shebangs were
   fixed; the embedded paths were left alone.
4. **Done (2026-12-15)**: tarballs published to `runtimes-v1`
   (`scripts/publish-runtimes.py`), installed in-app on D2 through the
   signed-manifest flow, and executed as the app UID — including `bin/npm`
   through the `#!/system/bin/env node` shebang (`npm --version` → 12.2.3).
   Evidence: `docs/device-reports/20261215-runtimes-poco.txt`. D1 (API 28)
   pass done 2026-12-15 (`docs/device-reports/20261215-runtimes-d1.txt`):
   all runtimes installed in-app and executed, including via the terminal.
5. **Termux coexistence (found on D1).** Where Termux itself is installed
   (`/data/data/com.termux`, 0700, another UID), Termux-built OpenSSL dies with
   EACCES on its compiled-in config path (`node -e`/`npm` exit 13; `--version`
   still works). Node/PHP manifest envs therefore set `OPENSSL_CONF=/dev/null`
   (providers and the terminal env do the same). The terminal
   `LD_LIBRARY_PATH` also orders runtime lib dirs before Python's `usr/lib`:
   CPython's `libsqlite3.so` lacks the session symbols Node/PHP need from
   Termux SQLite 3.55 (Python itself is unaffected — renamed `*_python.so`).
