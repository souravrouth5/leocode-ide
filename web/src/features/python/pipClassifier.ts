/**
 * Pip failure log classification (Task 32).
 *
 * Classifies pip failure logs into root causes suitable for mobile/unrooted Android
 * environments where compilers and certain wheels are not available.
 */

export type PipFailureKind =
  | "NO_MATCHING_WHEEL"
  | "NEEDS_COMPILER"
  | "OFFLINE"
  | "DISK_FULL"
  | "UNKNOWN"

export interface PipClassification {
  kind: PipFailureKind
  explanation: string
  package?: string
  suggestedAction?: string
}

export const PIP_ERROR_EXPLANATIONS: Record<PipFailureKind, string> = {
  NO_MATCHING_WHEEL:
    "No matching wheel found for Android arm64. PyPI may not have pre-built Android wheels for this package.",
  NEEDS_COMPILER:
    "Building this package requires a C/C++ compiler which is not available on this unrooted Android environment.",
  OFFLINE:
    "Network connection failed. Verify internet connectivity or proxy settings.",
  DISK_FULL:
    "Device storage is full. Free up disk space and try again.",
  UNKNOWN:
    "Installation failed for an unknown reason. Inspect the installation log for details."
}

export const KNOWN_PACKAGE_ALTERNATIVES: Record<string, string> = {
  numpy:
    "NumPy requires native C/Fortran compilation. Pre-built wheels for Android arm64 are not available on standard PyPI. Look for pure-Python math/numeric libraries.",
  scipy:
    "SciPy requires C/C++/Fortran compilers and BLAS/LAPACK libraries. Consider pure-Python alternatives.",
  pandas:
    "Pandas relies on compiled C extensions. Consider using standard library modules like 'csv' or 'sqlite3' for data manipulation.",
  cryptography:
    "Cryptography requires Rust and OpenSSL C headers. Consider 'pycryptodome' or pure-Python cryptographic libraries.",
  pillow:
    "Pillow requires native C imaging libraries. Consider pure-Python image parsers.",
  lxml:
    "lxml requires native libxml2/libxslt C libraries. Consider 'beautifulsoup4' with the built-in 'html.parser' or 'defusedxml'.",
  psycopg2:
    "psycopg2 requires native PostgreSQL libpq headers. Consider pure-Python alternatives like 'pg8000' or 'psycopg' v3.",
  cffi:
    "cffi requires a C compiler for building native bindings.",
  uvloop:
    "uvloop requires native C libuv. Use Python's built-in 'asyncio' event loop instead."
}

const DEFAULT_SUGGESTIONS: Record<PipFailureKind, string> = {
  NO_MATCHING_WHEEL:
    "PyPI may not have pre-built Android wheels for this package. Check if a pure-Python alternative exists or verify the package name in requirements.txt.",
  NEEDS_COMPILER:
    "Look for pure-Python alternatives or packages with pre-built wheels that do not require a native C/C++ compiler.",
  OFFLINE:
    "Verify your internet connection or proxy settings, and retry.",
  DISK_FULL:
    "Free up storage space on your device and try again.",
  UNKNOWN:
    "Inspect the installation log for details."
}

/** All matches (in log order) of a package-name pattern; the last one wins. */
function lastPackageMatch(log: string, pattern: RegExp): string | undefined {
  const matches = [...log.matchAll(new RegExp(pattern.source, pattern.flags.includes("g") ? pattern.flags : `${pattern.flags}g`))]
  const last = matches[matches.length - 1]
  return last?.[1] ? cleanPackageName(last[1]) : undefined
}

/**
 * Extracts candidate package name from pip log output.
 *
 * Patterns are tried in specificity order (requirement/distribution/wheel
 * errors first), but within each pattern the *last* match wins: a log can
 * collect several packages before failing on a later one, so the first
 * `Collecting X` in the log may name an innocent package (M-13).
 */
export function extractPackageName(rawLog: string): string | undefined {
  return (
    // "Could not find a version that satisfies the requirement foo"
    lastPackageMatch(
      rawLog,
      /Could not find a version that satisfies the requirement\s+([A-Za-z0-9_.-]+)/i
    ) ??
    // "No matching distribution found for foo"
    lastPackageMatch(rawLog, /No matching distribution found for\s+([A-Za-z0-9_.-]+)/i) ??
    // "Failed building wheel for foo"
    lastPackageMatch(rawLog, /Failed building wheel for\s+([A-Za-z0-9_.-]+)/i) ??
    // "Building wheel for foo"
    lastPackageMatch(rawLog, /Building wheel for\s+([A-Za-z0-9_.-]+)/i) ??
    // "Running setup.py ... for foo"
    lastPackageMatch(rawLog, /Running setup\.py\s+[^\n]*\s+for\s+([A-Za-z0-9_.-]+)/i) ??
    // "Collecting foo" — last one, nearest the failure.
    lastPackageMatch(rawLog, /Collecting\s+([A-Za-z0-9_.-]+)/i)
  )
}

function cleanPackageName(name: string): string {
  // Strip comparison operators and versions if present, e.g. "foo>=1.0" or "foo==2.1"
  const cleaned = name.split(/[<>=!~;]/)[0]?.trim().toLowerCase()
  return cleaned || name.trim().toLowerCase()
}

/**
 * Checks if the log contains indications of a pip failure.
 */
export function isPipFailure(log: string | string[]): boolean {
  const text = Array.isArray(log) ? log.join("\n") : log
  if (!text || text.trim().length === 0) return false

  return (
    text.includes("ERROR:") ||
    text.includes("error:") ||
    text.includes("Traceback (most recent call last):") ||
    text.includes("Failed building wheel") ||
    text.includes("No matching distribution found") ||
    text.includes("Could not find a version that satisfies") ||
    text.includes("No space left on device") ||
    text.includes("Failed to establish a new connection") ||
    text.includes("Temporary failure in name resolution") ||
    text.includes("subprocess-exited-with-error") ||
    text.includes("Exception:")
  )
}

/**
 * Classifies pip failure logs into known root causes with explanations and suggested actions.
 */
export function classifyPipError(log: string | string[]): PipClassification {
  const text = Array.isArray(log) ? log.join("\n") : log
  const pkg = extractPackageName(text)

  // 1. DISK_FULL
  if (
    text.includes("No space left on device") ||
    text.includes("[Errno 28]") ||
    /disk.*full/i.test(text)
  ) {
    return {
      kind: "DISK_FULL",
      explanation: PIP_ERROR_EXPLANATIONS.DISK_FULL,
      package: pkg,
      suggestedAction: DEFAULT_SUGGESTIONS.DISK_FULL
    }
  }

  // 2. OFFLINE / Network errors
  if (
    text.includes("Failed to establish a new connection") ||
    text.includes("Temporary failure in name resolution") ||
    text.includes("NameResolutionError") ||
    text.includes("[Errno -3]") ||
    text.includes("[Errno 110]") ||
    text.includes("[Errno 111]") ||
    text.includes("Network is unreachable") ||
    text.includes("ConnectTimeoutError") ||
    text.includes("ReadTimeoutError") ||
    text.includes("ProxyError") ||
    text.includes("CERTIFICATE_VERIFY_FAILED") ||
    text.includes("connection error") ||
    // Connection-reset retry bursts end in ProtocolError('Connection aborted.',
    // ConnectionResetError(104, ...)) / "Max retries exceeded"; none of the
    // tokens above match them, so they used to fall through to UNKNOWN (M-13).
    text.includes("ConnectionResetError") ||
    text.includes("Connection aborted") ||
    text.includes("Max retries exceeded") ||
    text.includes("Read timed out") ||
    text.includes("Connection reset by peer") ||
    (text.includes("WARNING: Retrying (Retry(") && text.includes("Could not fetch URL"))
  ) {
    return {
      kind: "OFFLINE",
      explanation: PIP_ERROR_EXPLANATIONS.OFFLINE,
      package: pkg,
      suggestedAction: DEFAULT_SUGGESTIONS.OFFLINE
    }
  }

  // 3. NEEDS_COMPILER (C/C++/Rust build failures)
  if (
    text.includes("error: command 'gcc' failed") ||
    text.includes("error: command 'clang' failed") ||
    text.includes("error: command 'cc' failed") ||
    text.includes("No such file or directory: 'gcc'") ||
    text.includes("No such file or directory: 'clang'") ||
    text.includes("No such file or directory: 'cc'") ||
    text.includes("Unable to find a working compiler") ||
    text.includes("Cargo, the Rust package manager, is not installed") ||
    text.includes("can't find Rust compiler") ||
    text.includes("Failed building wheel for") ||
    text.includes("Failed to build installable wheels for one or more PEP 517 projects") ||
    /fatal error:\s+.*\.h:\s+No such file or directory/i.test(text)
  ) {
    const alternative = pkg ? KNOWN_PACKAGE_ALTERNATIVES[pkg] : undefined
    return {
      kind: "NEEDS_COMPILER",
      explanation: PIP_ERROR_EXPLANATIONS.NEEDS_COMPILER,
      package: pkg,
      suggestedAction: alternative ?? DEFAULT_SUGGESTIONS.NEEDS_COMPILER
    }
  }

  // 4. NO_MATCHING_WHEEL
  if (
    text.includes("Could not find a version that satisfies the requirement") ||
    text.includes("No matching distribution found") ||
    text.includes("none of the wheel platforms match the current platform") ||
    text.includes("is not a supported wheel on this platform")
  ) {
    const alternative = pkg ? KNOWN_PACKAGE_ALTERNATIVES[pkg] : undefined
    return {
      kind: "NO_MATCHING_WHEEL",
      explanation: PIP_ERROR_EXPLANATIONS.NO_MATCHING_WHEEL,
      package: pkg,
      suggestedAction: alternative ?? DEFAULT_SUGGESTIONS.NO_MATCHING_WHEEL
    }
  }

  // 5. UNKNOWN
  return {
    kind: "UNKNOWN",
    explanation: PIP_ERROR_EXPLANATIONS.UNKNOWN,
    package: pkg,
    suggestedAction: DEFAULT_SUGGESTIONS.UNKNOWN
  }
}
