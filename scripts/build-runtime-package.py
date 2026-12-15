#!/usr/bin/env python3
"""Build an installable LeoCode runtime tarball from Termux .deb packages.

    python3 scripts/build-runtime-package.py <node|php|java> [--out DIR] [--keep]

Resolves the dependency closure from the Termux `binary-aarch64` Packages
index, downloads the debs with curl (retry + resume), extracts them with
`dpkg-deb -x` (falling back to `ar x` + `tar -xJf data.tar.xz`), merges the
trees by stripping the `data/data/com.termux/files/usr/` root so `bin/`,
`lib/`, `etc/` sit at the tar root, rewrites absolute Termux symlinks to
relative ones, applies the per-runtime fixes, and writes a deterministic
`<out>/<id>-<version>-android-arm64.tar.gz` (mtime/uid/gid 0, sorted entries,
GNU tar) plus `<out>/<id>-manifest.json` in the `RuntimeManifest.kt` schema
(layout "prefix", install.prefix "", strip 0 — these tarballs are
prefix-less: entries such as `bin/…`/`lib/…` sit at the tar root, and the
host adds the per-runtime install prefix at install time). The final
manifest JSON is printed to stdout;
progress goes to stderr. Nothing is signed here: the parent signs with
`scripts/sign-manifest.sh` using the offline key.

Termux quirks handled (verified against the live index, 2026-12):
  * `npm` is a separate package now; the `nodejs` deb ships only `bin/node`
    and headers. The node build therefore seeds `npm` when the index has it.
  * Binaries carry `RUNPATH=/data/data/com.termux/files/usr/lib` (java also
    has `$ORIGIN`). That path does not exist on a LeoCode device; the
    manifest env sets `LD_LIBRARY_PATH={{prefix}}/lib` (searched before
    `RUNPATH`) to compensate. RUNPATH is not rewritten.
  * openjdk-21 installs the JDK at `lib/jvm/java-21-openjdk/` (not
    `openjdk-21`); it is normalised so `<prefix>/lib/jvm/bin/java` exists.
  * `lib/jvm/.../lib/security/cacerts` is an absolute symlink into the
    Termux prefix; the common symlink rewrite makes it relative.
  * Text launchers (`bin/npm`'s target `npm-cli.js`, `php-config`, ...)
    start with `#!/data/data/com.termux/files/usr/bin/env ...`; those
    shebangs are rewritten to `#!/system/bin/env ...` (first line only;
    `/usr/bin/env` does not exist on Android, `/system/bin/env` does), and
    dangling symlinks (e.g. `share/doc/*/copyright` -> `../../LICENSES/*`
    with no `termux-licenses` package in the closure) are dropped+logged.

versionCode scheme (per runtime id, monotonic within that id):
  * 3 numeric components `M.m.p`   -> M*10000 + m*100 + p
    (node 26.15.0 -> 261500, php 8.5.13 -> 80513)
  * 4 numeric components `M.m.p.q` -> M*100000 + m*1000 + p*10 + q
    (java 21.0.13.1 -> 2100131)
Debian epochs (`1:...`) and revisions (`-1`) are stripped before parsing.
Stdlib only, plus host tools curl + dpkg-deb/ar/xz.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path

INDEX_URL = (
    "https://packages-cf.termux.dev/apt/termux-main/"
    "dists/stable/main/binary-aarch64/Packages.gz"
)
DEB_BASE = "https://packages-cf.termux.dev/apt/termux-main/"
RELEASE_BASE = (
    "https://github.com/souravrouth5/leocode-ide/releases/download/runtimes-v1/"
)
TERMUX_PREFIX = "/data/data/com.termux/files/usr"
CHUNK = 1024 * 1024

RUNTIMES = {
    # cli name -> (manifest id, seed packages)
    "node": ("node", ["nodejs", "npm"]),
    "php": ("php", ["php"]),
    "java": ("java", ["openjdk-21"]),
}

ENV_COMMON = {
    "PATH": "{{prefix}}/bin:/system/bin:/system/xbin",
    "TMPDIR": "{{tmp}}",
}


def log(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def fail(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    raise SystemExit(1)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(CHUNK), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run(cmd: list[str], **kwargs) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, check=True, **kwargs)


def curl_download(url: str, dest: Path, expected_size: int) -> None:
    """curl with retry + resume; verify the index Size afterwards.

    `--speed-time/--speed-limit` abort a stalled transfer (seen against the
    Termux CDN/Cloudflare with Range resumes) so the resume retry can proceed
    instead of hanging forever.
    """
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and dest.stat().st_size == expected_size:
        log(f"cached  {dest.name} ({expected_size} bytes)")
        return
    partial = dest.with_suffix(dest.suffix + ".part")
    last_error: Exception | None = None
    for attempt in range(1, 5):
        try:
            run(
                [
                    "curl", "-fL", "-sS",
                    "--retry", "5", "--retry-all-errors", "--retry-delay", "2",
                    "--speed-time", "90", "--speed-limit", "1024",
                    "-C", "-", "-o", str(partial), url,
                ]
            )
        except subprocess.CalledProcessError as error:
            last_error = error
            size = partial.stat().st_size if partial.is_file() else 0
            log(f"curl attempt {attempt} failed for {url} ({size} bytes so far)")
            continue
        size = partial.stat().st_size if partial.is_file() else 0
        if size == expected_size:
            partial.replace(dest)
            log(f"downloaded {dest.name} ({size} bytes)")
            return
        if size > expected_size:
            partial.unlink(missing_ok=True)
        log(f"curl attempt {attempt} incomplete for {dest.name}: {size} != {expected_size}")
    fail(f"download failed for {url}: {last_error}")


# --------------------------------------------------------------------------
# Termux Packages index + dependency closure
# --------------------------------------------------------------------------

def parse_index(path: Path) -> dict[str, dict[str, str]]:
    packages: dict[str, dict[str, str]] = {}
    current: dict[str, str] = {}
    last_key = ""
    with gzip.open(path, "rt", encoding="utf-8", errors="replace") as handle:
        for line in handle.read().splitlines():
            if not line.strip():
                if current.get("Package"):
                    packages[current["Package"]] = current
                current, last_key = {}, ""
                continue
            if line.startswith(" ") and last_key:  # continuation line
                current[last_key] += " " + line.strip()
                continue
            if ": " in line:
                last_key, value = line.split(": ", 1)
            elif ":" in line:
                last_key, value = line.split(":", 1)
                value = value.strip()
            else:
                continue
            current[last_key] = value
    if current.get("Package"):
        packages[current["Package"]] = current
    return packages


def parse_depends(raw: str) -> list[str]:
    """First alternative of each clause, version parens/arch stripped."""
    clauses, depth, buf = [], 0, ""
    for ch in raw:
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        if ch == "," and depth == 0:
            clauses.append(buf)
            buf = ""
        else:
            buf += ch
    if buf.strip():
        clauses.append(buf)
    names = []
    for clause in clauses:
        first = clause.split("|")[0]
        first = re.sub(r"\(.*?\)", " ", first).strip()
        first = first.split(":")[0].strip()  # drop :any / :arch qualifier
        tokens = first.split()
        if tokens:
            names.append(tokens[0])
    return names


def resolve_closure(
    packages: dict[str, dict[str, str]], seeds: list[str]
) -> list[dict[str, str]]:
    provides: dict[str, str] = {}
    for name, stanza in packages.items():
        for provided in stanza.get("Provides", "").split(","):
            provided = provided.strip()
            if provided:
                virtual = re.sub(r"\(.*?\)", " ", provided).split(":")[0].split()
                if virtual:
                    provides.setdefault(virtual[0], name)

    def lookup(name: str) -> dict[str, str] | None:
        if name in packages:
            return packages[name]
        target = provides.get(name)
        return packages.get(target) if target else None

    missing: set[str] = set()
    order: list[dict[str, str]] = []
    seen: set[str] = set()
    queue = list(seeds)
    while queue:
        name = queue.pop(0)
        stanza = lookup(name)
        if stanza is None:
            missing.add(name)
            continue
        canonical = stanza["Package"]
        if canonical in seen:
            continue
        seen.add(canonical)
        order.append(stanza)
        queue.extend(parse_depends(stanza.get("Depends", "")))
    if missing:
        fail(f"packages missing from Termux index: {', '.join(sorted(missing))}")
    return order


def upstream_version(debian_version: str) -> tuple[str, int]:
    """Strip epoch/revision; return (version, versionCode). See module doc."""
    text = debian_version.split(":", 1)[-1]
    match = re.match(r"(\d+(?:\.\d+)*)", text)
    if not match:
        fail(f"cannot parse version: {debian_version!r}")
    version = match.group(1)
    nums = [int(part) for part in version.split(".")]
    if len(nums) >= 4:
        code = nums[0] * 100000 + nums[1] * 1000 + nums[2] * 10 + nums[3]
    else:
        nums += [0] * (3 - len(nums))
        code = nums[0] * 10000 + nums[1] * 100 + nums[2]
    return version, code


# --------------------------------------------------------------------------
# Deb extraction / merge
# --------------------------------------------------------------------------

def extract_deb(deb: Path, scratch: Path) -> Path:
    """Extract one deb; return its Termux usr/ root."""
    scratch.mkdir(parents=True, exist_ok=True)
    if shutil.which("dpkg-deb"):
        run(["dpkg-deb", "-x", str(deb), str(scratch)])
    elif shutil.which("ar"):
        run(["ar", "x", str(deb)], cwd=scratch)
        data = next(scratch.glob("data.tar.*"), None)
        if data is None:
            fail(f"no data.tar.* in {deb.name}")
        run(["tar", "-xJf", str(data), "-C", str(scratch)])
    else:
        fail("neither dpkg-deb nor ar found on PATH")
    usr = scratch / "data" / "data" / "com.termux" / "files" / "usr"
    if not usr.is_dir():
        fail(f"{deb.name}: no {TERMUX_PREFIX} tree inside deb")
    return usr


def merge_tree(src: Path, dst: Path) -> int:
    """Merge src/usr tree into dst, preserving symlinks; later wins."""
    overwritten = 0
    for root, dirs, files in os.walk(src):
        dirs.sort()
        rel_root = Path(root).relative_to(src)
        for name in dirs + files:
            source = Path(root) / name
            target = dst / rel_root / name
            if source.is_symlink():
                target.parent.mkdir(parents=True, exist_ok=True)
                if target.is_symlink() or target.is_file():
                    target.unlink()
                elif target.is_dir():
                    shutil.rmtree(target)
                os.symlink(os.readlink(source), target)
            elif source.is_dir():
                target.mkdir(parents=True, exist_ok=True)
            elif source.is_file():
                target.parent.mkdir(parents=True, exist_ok=True)
                if target.exists() and not target.is_dir():
                    overwritten += 1
                shutil.copy2(source, target)
            else:
                log(f"  note: skipping special file {source}")
    return overwritten


# --------------------------------------------------------------------------
# Post-processing
# --------------------------------------------------------------------------

def rewrite_symlinks(prefix: Path) -> None:
    """Absolute Termux links -> relative; dangling absolute -> dropped+logged.

    Relative links that would resolve outside the prefix root are dropped
    too: SafeExtractor rejects the whole package for those.
    """
    rewritten = dropped = 0
    for root, dirs, files in os.walk(prefix):
        dirs.sort()
        for name in sorted(dirs + files):
            link = Path(root) / name
            if not link.is_symlink():
                continue
            rel = link.relative_to(prefix)
            target = os.readlink(link)
            if target.startswith("/"):
                if target == TERMUX_PREFIX or target.startswith(TERMUX_PREFIX + "/"):
                    mapped = prefix / target[len(TERMUX_PREFIX) + 1:] \
                        if target != TERMUX_PREFIX else prefix
                    if os.path.lexists(mapped):
                        relative = os.path.relpath(mapped, link.parent)
                        link.unlink()
                        os.symlink(relative, link)
                        rewritten += 1
                        continue
                # Absolute and not mappable to a file in the tree (e.g. an
                # /etc/ssl link): dangling on device, and SafeExtractor
                # rejects absolute links outright. Drop and log it.
                log(f"  drop absolute symlink {rel} -> {target}")
                link.unlink()
                dropped += 1
                continue
            resolved = Path(os.path.normpath(link.parent / target))
            rel_resolved = os.path.relpath(resolved, prefix)
            if rel_resolved.startswith(".." + os.sep) or rel_resolved == "..":
                log(f"  drop escaping symlink {rel} -> {target}")
                link.unlink()
                dropped += 1
            elif not os.path.lexists(resolved):
                log(f"  drop dangling symlink {rel} -> {target}")
                link.unlink()
                dropped += 1
    log(f"symlinks: {rewritten} rewritten relative, {dropped} dropped")


def rewrite_shebangs(prefix: Path) -> None:
    """`#!TERMUX/bin/env X` / `#!TERMUX/bin/X` -> `#!/system/bin/env X`.

    First line only, small files only; ELF binaries never start with `#!`.
    Without this `bin/npm` dies on device: its interpreter path names the
    Termux prefix, which does not exist under LeoCode. `/usr/bin/env` also
    does not exist on Android (device proof, Poco F1); `/system/bin/env`
    (toybox) does, so the rewritten shebang must use that path.
    """
    fixed = 0
    marker = ("#!" + TERMUX_PREFIX + "/").encode()
    for root, dirs, files in os.walk(prefix):
        dirs.sort()
        for name in files:
            path = Path(root) / name
            if path.is_symlink() or path.stat().st_size > 1_000_000:
                continue
            with path.open("rb") as handle:
                first = handle.readline()
            if not first.startswith(marker):
                continue
            tokens = first[2:].decode("utf-8", "replace").strip().split()
            rest = tokens[1:] if tokens and tokens[0].endswith("/env") else tokens
            if not rest:
                continue
            head = rest[0].rsplit("/", 1)[-1]
            new_first = ("#!/system/bin/env " + " ".join([head] + rest[1:]) + "\n").encode()
            data = path.read_bytes()
            path.write_bytes(new_first + data[len(first):])
            fixed += 1
            log(f"  shebang {path.relative_to(prefix)}: {first.strip().decode()}")
    log(f"shebangs: {fixed} rewritten to /system/bin/env")


def ensure_executable(path: Path, what: str) -> None:
    if not (path.is_file() and not path.is_symlink()) and not path.exists():
        fail(f"{what} missing: {path}")
    if not os.access(path, os.X_OK):
        path.chmod(path.stat().st_mode | 0o755)


def postprocess_node(prefix: Path) -> list[str]:
    ensure_executable(prefix / "bin/node", "bin/node")
    npm_cli = prefix / "lib/node_modules/npm/bin/npm-cli.js"
    if not (prefix / "lib/node_modules").is_dir():
        fail("lib/node_modules missing (npm package not in closure?)")
    if not npm_cli.is_file():
        fail(f"npm-cli.js missing: {npm_cli} (is the Termux npm package in the index?)")
    for tool, cli in (("npm", npm_cli),
                      ("npx", prefix / "lib/node_modules/npm/bin/npx-cli.js")):
        link = prefix / "bin" / tool
        wanted = f"../lib/node_modules/npm/bin/{cli.name}"
        if link.is_symlink() and os.readlink(link) == wanted:
            continue
        if os.path.lexists(link):
            log(f"  node: replacing bin/{tool}")
            link.unlink()
        link.parent.mkdir(parents=True, exist_ok=True)
        os.symlink(wanted, link)
        log(f"  node: bin/{tool} -> {wanted}")
    return ["bin/node", "bin/npm"] + (
        ["bin/npx"] if (prefix / "bin/npx").is_symlink() else []
    )


def postprocess_php(prefix: Path) -> list[str]:
    ensure_executable(prefix / "bin/php", "bin/php")
    ini = prefix / "etc/php/php.ini"
    if ini.is_file():
        log("  php: keeping shipped etc/php/php.ini")
    else:
        ini.parent.mkdir(parents=True, exist_ok=True)
        ini.write_text(
            "; LeoCode runtime php.ini (the app points PHPRC here)\n"
            "[PHP]\n"
            "memory_limit = 128M\n"
            "date.timezone = UTC\n"
            "; openssl.cafile is intentionally left unset: the CA bundle is\n"
            "; etc/tls/cert.pem inside this prefix (ca-certificates package)\n"
            "; and the app points SSL_CERT_FILE at it via the manifest env.\n",
            encoding="utf-8",
        )
        log("  php: wrote etc/php/php.ini")
    return ["bin/php"]


def postprocess_java(prefix: Path) -> list[str]:
    jvm = prefix / "lib/jvm"
    if not (jvm / "bin/java").is_file():
        candidates = sorted(p for p in jvm.glob("*/bin/java") if p.is_file())
        if not candidates:
            fail(f"java: no JDK found under {jvm}")
        home = candidates[0].parent.parent
        log(f"  java: normalising {home.relative_to(prefix)} -> lib/jvm")
        for entry in sorted(home.iterdir(), key=lambda p: p.name):
            dest = jvm / entry.name
            if dest.is_symlink() or dest.is_file():
                dest.unlink()
            elif dest.is_dir() and entry.is_dir() and not entry.is_symlink():
                shutil.rmtree(dest)
            shutil.move(str(entry), str(dest))
        home.rmdir()
    ensure_executable(jvm / "bin/java", "lib/jvm/bin/java")
    if not (jvm / "bin/jshell").exists():
        fail("lib/jvm/bin/jshell missing after normalisation")
    for junk in ("demo", "sample"):
        victim = jvm / junk
        if victim.is_dir():
            shutil.rmtree(victim)
            log(f"  java: removed lib/jvm/{junk}")
    executables = ["lib/jvm/bin/java", "lib/jvm/bin/javac", "lib/jvm/bin/jshell"]
    for tool in ("java", "javac", "jshell", "jar"):
        link = prefix / "bin" / tool
        if not (jvm / "bin" / tool).exists() or os.path.lexists(link):
            continue
        link.parent.mkdir(parents=True, exist_ok=True)
        os.symlink(f"../lib/jvm/bin/{tool}", link)
        log(f"  java: bin/{tool} -> ../lib/jvm/bin/{tool}")
    executables += [f"bin/{tool}" for tool in ("java", "javac", "jshell")
                    if os.path.lexists(prefix / "bin" / tool)]
    return executables


POSTPROCESS = {"node": postprocess_node, "php": postprocess_php, "java": postprocess_java}

ENV_EXTRA = {
    "node": {
        "LD_LIBRARY_PATH": "{{prefix}}/lib",
        "SSL_CERT_FILE": "{{prefix}}/etc/tls/cert.pem",
        "OPENSSL_CONF": "/dev/null",
        "NODE_PATH": "{{prefix}}/lib/node_modules",
    },
    "php": {
        "LD_LIBRARY_PATH": "{{prefix}}/lib",
        "SSL_CERT_FILE": "{{prefix}}/etc/tls/cert.pem",
        "OPENSSL_CONF": "/dev/null",
        "PHPRC": "{{prefix}}/etc/php",
    },
    "java": {
        "PATH": "{{prefix}}/bin:{{prefix}}/lib/jvm/bin:/system/bin:/system/xbin",
        "LD_LIBRARY_PATH": "{{prefix}}/lib:{{prefix}}/lib/jvm/lib",
        "SSL_CERT_FILE": "{{prefix}}/etc/tls/cert.pem",
        "JAVA_HOME": "{{prefix}}/lib/jvm",
    },
}

HEALTH = {
    "node": ["bin/node", "--version"],
    "php": ["bin/php", "--version"],
    "java": ["lib/jvm/bin/java", "--version"],
}

LIMITATIONS = {
    "node": [
        "Termux binaries carry RUNPATH=/data/data/com.termux/files/usr/lib; "
        "libraries resolve via LD_LIBRARY_PATH from the manifest env",
        "Termux split npm into its own package; the npm deb is seeded into "
        "the closure so bin/npm works",
        "native Node addons need Android arm64 (Bionic) builds; glibc/musl "
        "binaries do not run",
        "include/ headers are pruned at install time by SafeExtractor",
    ],
    "php": [
        "Termux binaries carry RUNPATH=/data/data/com.termux/files/usr/lib; "
        "libraries resolve via LD_LIBRARY_PATH from the manifest env",
        "phpize/php-config embed the Termux build prefix and are not usable "
        "on device as-is; PHP extensions are compiled in statically",
        "openssl.cafile left unset in php.ini; SSL_CERT_FILE from the "
        "manifest env points at etc/tls/cert.pem",
        "include/ headers are pruned at install time by SafeExtractor",
    ],
    "java": [
        "full Termux dependency closure kept (incl. pulseaudio/dbus/X11 for "
        "javax.sound/AWT); headless use does not need the audio stack",
        "Termux binaries carry RUNPATH with the Termux prefix plus $ORIGIN; "
        "libraries resolve via LD_LIBRARY_PATH and $ORIGIN",
        "JDK normalised to lib/jvm (java home); demo/ and sample/ removed",
        "include/ headers are pruned at install time by SafeExtractor",
    ],
}


# --------------------------------------------------------------------------
# Deterministic tarball
# --------------------------------------------------------------------------

def build_tarball(prefix: Path, dest: Path) -> int:
    """Sorted entries, mtime/uid/gid 0, GNU format, zero-time gzip header."""
    dest.parent.mkdir(parents=True, exist_ok=True)
    entries: list[Path] = []
    for root, dirs, files in os.walk(prefix):
        dirs.sort()
        entries += [Path(root) / name for name in dirs + files]
    entries.sort(key=lambda p: p.relative_to(prefix).as_posix())
    installed = 0
    with dest.open("wb") as raw:
        with gzip.GzipFile(filename="", mode="wb", compresslevel=9, mtime=0,
                           fileobj=raw) as gz:
            with tarfile.open(fileobj=gz, mode="w",
                              format=tarfile.GNU_FORMAT) as tar:
                info = tarfile.TarInfo("")
                info.type = tarfile.DIRTYPE
                info.mode, info.mtime, info.uid, info.gid = 0o755, 0, 0, 0
                info.uname = info.gname = ""
                for path in entries:
                    rel = path.relative_to(prefix).as_posix()
                    entry = tar.gettarinfo(str(path), arcname=rel)
                    entry.mtime, entry.uid, entry.gid = 0, 0, 0
                    entry.uname = entry.gname = ""
                    if entry.islnk():
                        # Store hardlinked inodes as plain copies: the app
                        # extractor insists hardlink targets were extracted
                        # as regular files first.
                        entry.type, entry.linkname = tarfile.REGTYPE, ""
                    if entry.isdir():
                        entry.mode = 0o755
                    elif entry.issym():
                        entry.mode = 0o777
                    elif entry.isreg():
                        entry.mode = 0o755 if entry.mode & 0o111 else 0o644
                        installed += entry.size
                    else:
                        fail(f"refusing special file in tarball: {rel}")
                    if entry.isreg():
                        with path.open("rb") as handle:
                            tar.addfile(entry, handle)
                    else:
                        tar.addfile(entry)
    return installed


# --------------------------------------------------------------------------

def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("runtime", choices=sorted(RUNTIMES))
    parser.add_argument("--out", type=Path,
                        default=Path("runtime-packaging/out/runtimes"))
    parser.add_argument("--keep", action="store_true",
                        help="keep the temporary download/extract tree")
    parser.add_argument("--dry-run", action="store_true",
                        help="resolve the closure and print it, download nothing")
    args = parser.parse_args()

    runtime_id, seeds = RUNTIMES[args.runtime]
    work = Path(tempfile.mkdtemp(prefix=f"leocode-{runtime_id}-"))
    try:
        index_gz = work / "Packages.gz"
        # Index size is not known up front; download without a size gate.
        if not index_gz.is_file():
            run(["curl", "-fL", "-sS", "--retry", "5", "--retry-all-errors",
                 "--retry-delay", "2", "--speed-time", "90",
                 "--speed-limit", "1024", "-o", str(index_gz), INDEX_URL])
        packages = parse_index(index_gz)
        if args.runtime == "node" and "npm" not in packages:
            log("  node: no separate npm package in index; relying on nodejs deb")
            seeds = ["nodejs"]
        closure = resolve_closure(packages, seeds)
        total = sum(int(s["Size"]) for s in closure)
        log(f"closure {len(closure)} packages, {total} bytes of debs:")
        for stanza in closure:
            log(f"  {stanza['Package']} {stanza['Version']} ({stanza['Size']} bytes)")
        if args.dry_run:
            print(json.dumps({
                "id": runtime_id,
                "packages": [s["Package"] for s in closure],
                "debBytes": total,
            }, indent=2))
            return 0

        root_stanza = next(s for s in closure if s["Package"] == seeds[0])
        version, version_code = upstream_version(root_stanza["Version"])

        prefix = work / "prefix"
        prefix.mkdir(parents=True)
        deb_dir = work / "debs"
        # Dependencies first, seeds last so the runtime's own files win ties.
        for stanza in reversed(closure):
            filename = stanza["Filename"]
            dest = deb_dir / Path(filename).name
            curl_download(DEB_BASE + filename, dest, int(stanza["Size"]))
            scratch = work / "extract" / stanza["Package"]
            usr = extract_deb(dest, scratch)
            stray = [p.name for p in scratch.iterdir()
                     if p.name != "data"]
            if stray:
                log(f"  note: {stanza['Package']} ships entries outside usr/: {stray}")
            overwritten = merge_tree(usr, prefix)
            log(f"extracted {stanza['Package']} ({overwritten} overwritten files)")

        executables = POSTPROCESS[args.runtime](prefix)
        rewrite_shebangs(prefix)
        rewrite_symlinks(prefix)

        tarball_name = f"{runtime_id}-{version}-android-arm64.tar.gz"
        tarball = args.out / tarball_name
        installed_size = build_tarball(prefix, tarball)
        size = tarball.stat().st_size
        sha256 = sha256_file(tarball)
        log(f"tarball {tarball} ({size} bytes, sha256 {sha256})")

        env = dict(ENV_COMMON)
        env.update(ENV_EXTRA[args.runtime])
        manifest = {
            "schema": 1,
            "id": runtime_id,
            "version": version,
            "versionCode": version_code,
            "abi": ["arm64-v8a"],
            "minAndroid": 28,
            "artifact": {
                "url": RELEASE_BASE + tarball_name,
                "sha256": sha256,
                "size": size,
            },
            "install": {
                "layout": "prefix",
                "prefix": "",
                "strip": 0,
                "installedSize": installed_size,
                "executables": executables,
            },
            "env": env,
            "healthCheck": {"argv": HEALTH[args.runtime], "timeoutMs": 30000},
            "limitations": LIMITATIONS[args.runtime],
        }
        manifest_path = args.out / f"{runtime_id}-manifest.json"
        manifest_path.parent.mkdir(parents=True, exist_ok=True)
        text = json.dumps(manifest, indent=2) + "\n"
        manifest_path.write_text(text, encoding="utf-8")
        log(f"manifest {manifest_path} (unsigned; sign with scripts/sign-manifest.sh)")
        print(text, end="")
        return 0
    finally:
        if args.keep:
            log(f"kept work tree {work}")
        else:
            shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
