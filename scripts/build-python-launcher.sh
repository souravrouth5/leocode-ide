#!/usr/bin/env bash
# Rebuild the bundled Python launcher and verify it matches the committed asset.
#
# The official python.org Android package ships libpython and the standard
# library but no executable (PEP 738). LeoCode installs a small launcher to
# <prefix>/bin/python3; it derives PYTHONHOME from /proc/self/exe and dlopen()s
# <prefix>/lib/libpython3.<minor>.so, so no Python headers are needed here.
#
# Usage:
#   scripts/build-python-launcher.sh            rebuild the committed asset
#   scripts/build-python-launcher.sh --check    fail if the asset is stale
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
src="$root/android/app/src/main/cpp/python_launcher.c"
out="$root/android/app/src/main/assets/runtime/python3-launcher"

ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$ndk" ]; then
  sdk="${ANDROID_HOME:-$HOME/Android/Sdk}"
  # CI pins the NDK via NDK_VERSION; prefer it over whatever else is installed
  # so the byte-exact --check does not depend on the runner image's extras.
  if [ -n "${NDK_VERSION:-}" ] && [ -d "$sdk/ndk/$NDK_VERSION" ]; then
    ndk="$sdk/ndk/$NDK_VERSION"
  else
    ndk="$(find "$sdk/ndk" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort -V | tail -1)"
  fi
fi
if [ -z "$ndk" ] || [ ! -d "$ndk" ]; then
  echo "error: Android NDK not found; set ANDROID_NDK_HOME" >&2
  exit 1
fi

# Host tag for the NDK prebuilt tree (L-10). Mirrors host_tag() in
# runtime-packaging/build_android_wheel.py:98-107 so macOS/Windows hosts find
# their prebuilt clang instead of the hardcoded linux-x86_64 path. Keep the
# two in sync; the shell copy exists because this script must not shell out
# to (or import) Python just to locate the compiler.
host_tag() {
  local system machine
  system="$(uname -s 2>/dev/null | tr '[:upper:]' '[:lower:]')"
  machine="$(uname -m 2>/dev/null | tr '[:upper:]' '[:lower:]')"
  case "$system" in
    linux)
      case "$machine" in
        x86_64|amd64) printf '%s' "linux-x86_64" ;;
        aarch64|arm64) printf '%s' "linux-arm64" ;;
        *) echo "error: unsupported build host: $system/$machine" >&2; return 1 ;;
      esac ;;
    darwin)
      case "$machine" in
        arm64|aarch64) printf '%s' "darwin-arm64" ;;
        *) printf '%s' "darwin-x86_64" ;;
      esac ;;
    mingw*|msys*|cygwin*|windows*)
      printf '%s' "windows-x86_64" ;;
    *)
      echo "error: unsupported build host: $system/$machine" >&2; return 1 ;;
  esac
}
host="$(host_tag)" || exit 1
prebuilt="$ndk/toolchains/llvm/prebuilt/$host"

cc="$prebuilt/bin/aarch64-linux-android28-clang"
if [ ! -x "$cc" ]; then
  echo "error: $cc not found (NDK $ndk)" >&2
  exit 1
fi
echo "launcher build: NDK=$ndk cc=$cc" >&2

check=0
if [ "${1:-}" = "--check" ]; then
  check=1
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
built="$tmp/python3-launcher"

# No libpython at build time: the symbol is resolved with dlsym at runtime.
# -ffile-prefix-map + --build-id=none keep the output byte-identical across
# checkout paths (the --check compares bytes against the committed asset).
"$cc" -O2 -fPIE -pie -Wall -Wextra \
  -ffile-prefix-map="$root=." \
  -Wl,-z,max-page-size=16384 \
  -Wl,--build-id=none \
  -Wl,--no-undefined \
  "$src" -ldl \
  -o "$built"
"$prebuilt/bin/llvm-strip" --strip-all "$built"

if [ "$check" = 1 ]; then
  if ! cmp -s "$built" "$out"; then
    echo "error: $out is stale; run scripts/build-python-launcher.sh" >&2
    exit 1
  fi
  echo "launcher asset is up to date"
  exit 0
fi

mkdir -p "$(dirname "$out")"
cp "$built" "$out"
chmod 755 "$out"
echo "wrote $out"
file "$out"
