// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

const PERCENT_ENCODED = /%[0-9A-Fa-f]{2}/

/** True when a later hop could still percent-decode the value. */
export function stillPercentEncoded(value: string): boolean {
  return PERCENT_ENCODED.test(value)
}

/**
 * Node URL and fetch drop ASCII tab/LF/CR anywhere, then drop a trailing run of
 * C0 controls or spaces. A deny that compares the unsanitized path misses
 * `/q/openbank/sbom%00` while the request that leaves the process is the SBOM.
 */
export function stripUrlDroppedPathChars(value: string): string {
  return value.replace(/[\t\n\r]/g, '').replace(/[\u0000-\u0020]+$/u, '')
}

/**
 * Percent-decode until the value stops changing.
 * Each successful decode shortens a `%XX` triplet, so the loop cannot spin.
 * A fixed cap of 5 left a sixth encoding layer for the next hop to decode.
 */
export function decodeRepeated(value: string): string {
  let current = value
  for (let i = 0; i <= value.length; i++) {
    try {
      const next = decodeURIComponent(current)
      if (next === current) return current
      current = next
    } catch {
      return current
    }
  }
  return current
}

/**
 * Fetch drops `?` and `#` from the outbound path, and JAX-RS ignores `;` matrix
 * parameters. A deny that keeps those suffixes misses `/q/openbank/sbom;x=1`
 * while the backend still serves the SBOM.
 */
export function stripPathSegmentSuffixes(part: string): string {
  return part.split('#', 1)[0].split('?', 1)[0].split(';', 1)[0].replace(/ +$/g, '')
}

function canonicalizeDecodedPath(pathname: string): string {
  const out: string[] = []
  const decoded = stripUrlDroppedPathChars(pathname).replace(/[\u0000-\u001F]/g, '')
  for (const raw of decoded.replaceAll('\\', '/').split('/')) {
    const part = stripPathSegmentSuffixes(raw)
    if (part === '' || part === '.') continue
    if (part === '..') {
      out.pop()
      continue
    }
    out.push(part)
  }
  return `/${out.join('/')}`
}

/** Collapse `.` and `..` after decoding so a leftover encoded parent cannot hide a later segment. */
export function collapseDotSegments(pathname: string): string {
  return canonicalizeDecodedPath(pathname)
}

export function canonicalPathname(pathname: string): string {
  return canonicalizeDecodedPath(decodeRepeated(pathname))
}

/** Join BFF catch-all segments, decode each, then collapse traversal before any upstream fetch. */
export function canonicalUpstreamPath(pathSegments: string[]): string {
  return canonicalizeDecodedPath(`/${pathSegments.map(segment => decodeRepeated(segment)).join('/')}`)
}
