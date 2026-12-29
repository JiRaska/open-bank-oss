// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// A route that falls back to localhost when its `*_URL` variable is unset works on a laptop and
// calls its own pod in the cluster. Nothing errors: the page just says "unavailable". So every such
// variable must be declared in the admin-ui Deployment, or be listed here with a reason.

import { readdirSync, readFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const SRC = resolve(__dirname, '..')
const MANIFEST = resolve(__dirname, '../../../openbank-infra/gitops/components/admin-ui/admin-ui.yaml')
const LOCALHOST_FALLBACK = /process\.env\.([A-Z0-9_]+_URL)\s*(?:\?\?|\|\|)\s*['"`]https?:\/\/localhost/g

const NOT_DECLARED: Record<string, string> = {
  FX_SERVICE_URL: 'local development only: in the cluster the route resolves fx-service through discovery',
  DEVOPS_AGENT_URL: 'known gap, tracked in #20487',
  HOLMES_URL: 'known gap, tracked in #20487',
}

const fallbacksIn = (source: string): string[] => [...source.matchAll(LOCALHOST_FALLBACK)].map(m => m[1])
const isDeclared = (manifest: string, name: string): boolean => new RegExp(`^\\s*- name: ${name}\\s*$`, 'm').test(manifest)

function sources(): string[] {
  return readdirSync(SRC, { recursive: true, encoding: 'utf8' })
    .filter(f => /\.tsx?$/.test(f) && !/(^|\/)test\//.test(f))
    .map(f => readFileSync(join(SRC, f), 'utf8'))
}

describe('upstream addresses with a localhost fallback', () => {
  const manifest = readFileSync(MANIFEST, 'utf8')
  const used = [...new Set(sources().flatMap(fallbacksIn))].sort()

  it('recognises the shape it guards', () => {
    expect(fallbacksIn("return process.env.A_URL ?? 'http://localhost:1'")).toEqual(['A_URL'])
    expect(fallbacksIn("process.env.B_URL\n  || 'http://localhost:2/mcp'")).toEqual(['B_URL'])
    expect(fallbacksIn("process.env.C_URL ?? 'http://c.c.svc:3'")).toEqual([])
    expect(isDeclared('  - name: AA_URL\n', 'A_URL')).toBe(false)
    expect(used).toContain('VULN_INTEL_WATCHER_URL')
  })

  it('declares each one in the admin-ui Deployment', () => {
    expect(used.filter(name => !isDeclared(manifest, name) && !(name in NOT_DECLARED))).toEqual([])
  })

  it('keeps no exception that is no longer needed', () => {
    expect(Object.keys(NOT_DECLARED).filter(name => !used.includes(name) || isDeclared(manifest, name))).toEqual([])
  })
})
