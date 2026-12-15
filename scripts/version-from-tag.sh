#!/usr/bin/env bash
# Map a release tag to Android versionName/versionCode (Task 28).
#
#   scripts/version-from-tag.sh v0.1.0-rc2
#   VERSION_NAME=0.1.0-rc2
#   VERSION_CODE=1002
#
# Scheme: major*1_000_000 + minor*1_000 + patch*10 + prerelease.
# `-rcN` uses N (0-8); a final release uses 9, so `v0.1.0-rc2` (1002) sorts
# before `v0.1.0` (1009). Components are canonical decimal (no leading zeros):
# major 0-2099, minor 0-99, patch 0-99, which keeps every tag code at most
# 2_099_099_999 (2099*10^6 + 99*10^3 + 99*10 + 9).
#
# Single versionCode cap (M-16): VERSION_CODE_CAP = 2_100_000_000 everywhere.
# No build may mint a code >= CAP. Tag codes stay strictly below the cap and
# below the nightly band. The nightly band is
# [2_099_100_000, 2_100_000_000): 2_099_100_000 + GITHUB_RUN_NUMBER, which must
# stay below CAP (see ci.yml). That keeps nightly > every tag code and every
# nightly code < CAP, so the rc->rc and nightly update channels still move
# monotonically forward without exceeding the cap.
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: $0 vX.Y.Z[-rcN]" >&2
  exit 2
fi

tag="${1#v}"
if [[ ! "$tag" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-rc(0|[1-8]))?$ ]]; then
  echo "error: '$1' is not a canonical release tag (expected vX.Y.Z or vX.Y.Z-rc0..8)" >&2
  exit 2
fi

major="${BASH_REMATCH[1]}"
minor="${BASH_REMATCH[2]}"
patch="${BASH_REMATCH[3]}"
pre="9"
if [[ -n "${BASH_REMATCH[5]:-}" ]]; then
  pre="${BASH_REMATCH[5]}"
fi

if (( ${#major} > 4 || ${#minor} > 2 || ${#patch} > 2 )); then
  # Reject before bash arithmetic: a 20-digit component would wrap and could
  # otherwise pass the range check below.
  echo "error: $tag is outside the supported version range" >&2
  exit 2
fi
if (( major > 2099 || minor > 99 || patch > 99 )); then
  echo "error: $tag is outside the supported version range" >&2
  exit 2
fi

code=$(( major * 1000000 + minor * 1000 + patch * 10 + pre ))
# VERSION_CODE_CAP (M-16): the single cap shared with scripts/build-release.sh,
# android/app/build.gradle.kts and the nightly band in ci.yml. A tag code at or
# above the cap is rejected; the component ranges above already keep real tag
# codes at most 2_099_099_999.
VERSION_CODE_CAP=2100000000
if (( code <= 0 || code >= VERSION_CODE_CAP )); then
  echo "error: $tag maps to an invalid versionCode ($code)" >&2
  exit 2
fi
echo "VERSION_NAME=$tag"
echo "VERSION_CODE=$code"
