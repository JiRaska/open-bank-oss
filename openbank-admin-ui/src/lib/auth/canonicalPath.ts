// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

const DECODE_CAP = 5

/** Percent-decode until the value stops changing, capped so hostile input cannot spin. */
export function decodeRepeated(value: string): string {
  let current = value
  for (let i = 0; i < DECODE_CAP; i++) {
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

/** Collapse `.` and `..` after decoding so a leftover encoded parent cannot hide a later segment. */
export function collapseDotSegments(pathname: string): string {
  const out: string[] = []
  for (const part of pathname.split('/')) {
    if (part === '' || part === '.') continue
    if (part === '..') {
      out.pop()
      continue
    }
    out.push(part)
  }
  return `/${out.join('/')}`
}

export function canonicalPathname(pathname: string): string {
  return collapseDotSegments(decodeRepeated(pathname))
}

/** Join BFF catch-all segments, decode each, then collapse traversal before any upstream fetch. */
export function canonicalUpstreamPath(pathSegments: string[]): string {
  return collapseDotSegments(`/${pathSegments.map(segment => decodeRepeated(segment)).join('/')}`)
}
