// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { describe, expect, it } from 'vitest'
import { execFileSync } from 'child_process'
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'fs'
import { tmpdir } from 'os'
import path from 'path'
import { fileURLToPath } from 'url'

// @ts-expect-error - plain .mjs build script, no type declarations by design
import { sourceDate, preserveDerivedTimestamp } from '../../scripts/lib/source-date.mjs'

// Regression guard for issue #2621.
//
// Three artifacts are GENERATED and COMMITTED (cluster-topology.json, infra-lifecycle.json,
// infra-vulns.json). Each stamped `new Date().toISOString()`, so regeneration rewrote that
// line every time — which makes any two concurrent PRs conflict BY CONSTRUCTION, with no
// content disagreement whatsoever. #2247 was rebased three times over it and #2618 went
// DIRTY on the timestamp hunk, not on the image tag everyone assumed.
//
// The invariant these tests lock in: a committed derived artifact is a pure function of its
// inputs. Note the shape of the first test — it regenerates twice with REAL time passing in
// between. Two runs inside the same millisecond agree even under the old code, so an
// idempotency check without a measurable gap proves nothing; the sleep IS the test.

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ADMIN_UI = path.resolve(HERE, '..', '..')
const REPO = path.resolve(ADMIN_UI, '..')

// Generators that write a COMMITTED artifact. `generate-security-graph.mjs` also stamps a
// clock time but its output is not in git, so it cannot conflict anything.
const COMMITTED_GENERATORS = [
  'generate-cluster-topology.mjs',
  'generate-infra-lifecycle.mjs',
  'scan-infra-vulns.mjs',
]

describe('committed derived artifacts are a pure function of their inputs (#2621)', () => {
  it('rejects a missing or stale topology snapshot without rewriting it (#10154)', () => {
    const generator = path.join(ADMIN_UI, 'scripts', 'generate-cluster-topology.mjs')
    const dir = mkdtempSync(path.join(tmpdir(), 'topology-freshness-'))
    const output = path.join(dir, 'cluster-topology.json')
    const run = (args: string[]) => execFileSync('node', [generator, '--repo', REPO, '--out', output, ...args], {
      encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'],
    })
    try {
      expect(() => run(['--check'])).toThrow()
      run([])
      const current = readFileSync(output, 'utf8')
      expect(() => run(['--check'])).not.toThrow()
      const stale = current.replace('openbank.cluster-topology/v1', 'openbank.cluster-topology/stale')
      writeFileSync(output, stale)
      expect(() => run(['--check'])).toThrow()
      expect(readFileSync(output, 'utf8')).toBe(stale)
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  })

  it('ignores image-pin churn but detects changed declared topology facts (#10154)', () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'topology-input-fingerprint-'))
    const apps = path.join(dir, 'openbank-infra', 'gitops', 'apps')
    const manifest = path.join(apps, 'example.yaml')
    const components = path.join(dir, 'openbank-infra', 'gitops', 'components')
    const deployment = path.join(components, 'example.yaml')
    const output = path.join(dir, 'cluster-topology.json')
    const generator = path.join(ADMIN_UI, 'scripts', 'generate-cluster-topology.mjs')
    const run = (args: string[]) => execFileSync('node', [generator, '--repo', dir, '--out', output, ...args], {
      encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'],
    })
    const git = (args: string[], date: string) => execFileSync('git', ['-C', dir, ...args], {
      encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'],
      env: { ...process.env, GIT_AUTHOR_DATE: date, GIT_COMMITTER_DATE: date },
    })
    try {
      mkdirSync(apps, { recursive: true })
      mkdirSync(components, { recursive: true })
      writeFileSync(manifest, 'namespace: example\n')
      writeFileSync(deployment, 'kind: Deployment\nimage: example:first\n')
      git(['init', '-q'], '2024-01-01T00:00:00Z')
      git(['add', manifest, deployment], '2024-01-01T00:00:00Z')
      git(['-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', '-c', 'commit.gpgsign=false',
        'commit', '-qm', 'initial topology'], '2024-01-01T00:00:00Z')
      run([])
      const original = readFileSync(output, 'utf8')
      expect(() => run(['--check'])).not.toThrow()

      writeFileSync(deployment, 'kind: Deployment\nimage: example:second\n')
      git(['add', deployment], '2025-01-01T00:00:00Z')
      git(['-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', '-c', 'commit.gpgsign=false',
        'commit', '-qm', 'rotate image pin'], '2025-01-01T00:00:00Z')
      expect(JSON.parse(original).generatedAt).toBe('2024-01-01T00:00:00.000Z')
      expect(sourceDate(dir, ['openbank-infra/gitops'])).toBe('2025-01-01T00:00:00.000Z')
      expect(() => run(['--check'])).not.toThrow()
      expect(readFileSync(output, 'utf8')).toBe(original)
      // The deploy build invokes the normal generator, not --check. A pin-only
      // commit must therefore leave the bytes baked into the image unchanged.
      run([])
      expect(readFileSync(output, 'utf8')).toBe(original)

      writeFileSync(deployment, 'kind: NetworkPolicy\nimage: example:second\n')
      git(['add', deployment], '2026-01-01T00:00:00Z')
      git(['-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', '-c', 'commit.gpgsign=false',
        'commit', '-qm', 'declare network policy'], '2026-01-01T00:00:00Z')
      expect(() => run(['--check'])).toThrow()
      expect(readFileSync(output, 'utf8')).toBe(original)
      run([])
      const refreshed = JSON.parse(readFileSync(output, 'utf8'))
      expect(refreshed.generatedAt).toBe('2026-01-01T00:00:00.000Z')
      expect(refreshed.counts.networkPolicies).toBe(1)
      expect(refreshed.inputFingerprint).not.toBe(JSON.parse(original).inputFingerprint)
      expect(() => run(['--check'])).not.toThrow()
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  })

  it('keeps the committed topology snapshot aligned with GitOps and Dockerfile inputs (#10154)', () => {
    expect(() => execFileSync('node', [
      path.join(ADMIN_UI, 'scripts', 'generate-cluster-topology.mjs'), '--repo', REPO, '--check',
    ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] })).not.toThrow()
  })

  it('retains source-date provenance only while the baked facts remain identical', () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'derived-provenance-'))
    try {
      for (const field of ['generatedAt']) {
        const output = path.join(dir, `${field}.json`)
        const old = { schema: 'example/v1', [field]: '2024-01-01T00:00:00.000Z', facts: [{ id: 'a', value: 1 }] }
        writeFileSync(output, JSON.stringify(old))
        const sameFacts = { ...old, [field]: '2025-01-01T00:00:00.000Z' }
        expect(preserveDerivedTimestamp(output, sameFacts, field)).toEqual(old)
        const changedFacts = { ...sameFacts, facts: [{ id: 'a', value: 2 }] }
        expect(preserveDerivedTimestamp(output, changedFacts, field)).toEqual(changedFacts)
        // monotonic: changed facts with an OLDER source date never move the stamp backwards
        const olderChanged = { ...changedFacts, [field]: '2023-01-01T00:00:00.000Z' }
        expect(preserveDerivedTimestamp(output, olderChanged, field)[field]).toBe(old[field])
      }
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  })

  it('scan-infra-vulns does not reuse a previous scannedAt (scan time, not source date)', () => {
    const src = readFileSync(path.join(ADMIN_UI, 'scripts', 'scan-infra-vulns.mjs'), 'utf8')
    expect(src).not.toContain('preserveDerivedTimestamp')
  })

  it(
    'regenerating cluster-topology.json after real time passes yields byte-identical output',
    () => {
      const dir = mkdtempSync(path.join(tmpdir(), 'derived-determinism-'))
      try {
        const gen = (out: string) =>
          execFileSync('node', [
            path.join(ADMIN_UI, 'scripts', 'generate-cluster-topology.mjs'),
            '--repo', REPO,
            '--out', out,
          ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] })

        const a = path.join(dir, 'a.json')
        const b = path.join(dir, 'b.json')
        gen(a)
        // Block for longer than the ISO-8601 millisecond resolution the old code stamped.
        // Sleeping synchronously keeps this honest: the second run genuinely observes a
        // different wall clock, which is the only condition under which the bug is visible.
        const until = Date.now() + 1_200
        while (Date.now() < until) { /* busy-wait: no async escape hatch to mis-order the runs */ }

        gen(b)
        const first = readFileSync(a, 'utf8')
        const second = readFileSync(b, 'utf8')
        expect(second).toBe(first)

        // ...and the stamp is present, not silently dropped to dodge the diff. `generatedAt`
        // is part of the served contract (the topology route's unavailable-fallback carries
        // it) and the staleness of a derived view is an operator signal, so the fix had to
        // keep the field and change where it comes from.
        const parsed = JSON.parse(first) as { generatedAt: string | null }
        expect(parsed).toHaveProperty('generatedAt')
        expect(parsed.generatedAt).not.toBeNull()
      } finally {
        rmSync(dir, { recursive: true, force: true })
      }
    },
    60_000,
  )

  it('stamps the newest input commit, not the moment the generator ran', () => {
    const expected = execFileSync(
      'git',
      ['-C', REPO, 'log', '-1', '--format=%cI', '--', 'openbank-infra/gitops'],
      { encoding: 'utf8' },
    ).trim()
    expect(expected).not.toBe('')
    expect(sourceDate(REPO, ['openbank-infra/gitops'])).toBe(new Date(expected).toISOString())
  })

  it('honours SOURCE_DATE_EPOCH and reports an unknowable date as null, never as "now"', () => {
    const prev = process.env.SOURCE_DATE_EPOCH
    try {
      process.env.SOURCE_DATE_EPOCH = '1700000000'
      expect(sourceDate(REPO, ['openbank-infra/gitops'])).toBe('2023-11-14T22:13:20.000Z')
    } finally {
      if (prev === undefined) delete process.env.SOURCE_DATE_EPOCH
      else process.env.SOURCE_DATE_EPOCH = prev
    }
    // A pathspec that matches nothing tracked must yield null — the value every consumer
    // already renders as "unknown". Falling back to the clock here would quietly restore
    // the non-determinism for exactly the builds that have no git context.
    expect(sourceDate(REPO, ['no/such/path/ever'])).toBeNull()
  })

  it('no generator of a committed artifact reads the wall clock', () => {
    for (const g of COMMITTED_GENERATORS) {
      const src = readFileSync(path.join(ADMIN_UI, 'scripts', g), 'utf8')
      // Strip line comments so the prose above each call site (which necessarily names the
      // banned construct) cannot flag itself — the code-about-code precedence, decided here
      // rather than discovered on the first red run.
      const code = src.replace(/^\s*\/\/.*$/gm, '')
      expect(code, `${g} must derive its timestamp from its inputs, not from new Date()`)
        .not.toMatch(/new Date\(\)/)
      expect(code, `${g} must not call Date.now()`).not.toMatch(/Date\.now\(\)/)
    }
  })

  it('the generator list above still matches the committed artifacts on disk', () => {
    // Guards the blind spot in the check itself: a fourth committed artifact added later
    // would be unchecked, and a hand-kept scope reads as passing when it is short.
    const committed = execFileSync(
      'git',
      // `:(glob)` keeps `*` from crossing a directory separator — a plain `*.json`
      // pathspec is recursive in git and would sweep in every src/ data file.
      ['-C', REPO, 'ls-files', '--', ':(glob)openbank-admin-ui/*.json'],
      { encoding: 'utf8' },
    )
      .split('\n')
      .filter(Boolean)
      .map((p) => path.basename(p))
      .sort()
    expect(committed).toEqual([
      // Generated by .github/scripts/gen-ai-governance-snapshot.py, not an admin-ui scripts/*.mjs,
      // so it is deliberately absent from COMMITTED_GENERATORS above — its determinism is enforced
      // by the `ai-governance-snapshot-drift` gate (`--check`), not by re-running it here.
      'ai-governance-snapshot.json',
      'app-status.json', // generator deliberately omits any timestamp
      'cluster-topology.json',
      // Generated by .github/scripts/gen-crypto-inventory.py (#18710); determinism is enforced by
      // the `crypto-inventory-drift` gate (`--check`), not re-run here.
      'crypto-inventory.json',
      'infra-lifecycle.json',
      'infra-vulns.json',
      'package-lock.json',
      'package.json',
      // Weekly CI snapshot from .github/scripts/security-kpis.py (ADR-0279 #15/#17/#18):
      // deliberately absent from COMMITTED_GENERATORS — its content carries a timestamp by
      // design (it IS a snapshot), and its provenance is the publisher workflow + refresh PR,
      // not re-run determinism here.
      'security-kpis.json',
      // Generated by .github/scripts/gen-signing-algorithm-inventory.py (ADR-0391); determinism
      // is enforced by the `signing-algorithm-inventory-drift` gate (`--check`), not re-run here.
      'signing-algorithm-inventory.json',
      'tsconfig.json',
      'tsconfig.test.json',
    ])
    // and every script referenced above actually exists
    const present = readdirSync(path.join(ADMIN_UI, 'scripts'))
    for (const g of COMMITTED_GENERATORS) expect(present).toContain(g)
  })
})
