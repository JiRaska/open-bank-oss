// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { describe, expect, it } from 'vitest'
import { postgresEol, postgresPins } from '@/lib/postgres-platform-lifecycle'
import { POSTGRES_IMAGE, SOURCES, collectImagePins, derivePlatformVersions } from '../../scripts/lib/platform-versions.mjs'

const repo = path.resolve(__dirname, '..', '..', '..')

describe('PostgreSQL platform lifecycle', () => {
  it('shows every distinct pin, including the minority versions, most used first', () => {
    // Fixed input: which versions GitOps pins today changes with every image rollout, so asserting
    // them here would fail on an unrelated infrastructure PR.
    expect(postgresPins({
      version: '18.7',
      source: 'a.yaml',
      pinnedIn: 5,
      otherPins: { '18.1': ['b.yaml'], '18.6': ['c.yaml', 'd.yaml'] },
    })).toEqual([
      { version: '18.7', manifests: 5 },
      { version: '18.6', manifests: 2 },
      { version: '18.1', manifests: 1 },
    ])
  })

  it('collects upstream and mirrored pins and ignores comments', () => {
    const root = mkdtempSync(path.join(tmpdir(), 'postgres-pins-'))
    try {
      const dir = path.join(root, SOURCES.gitops)
      mkdirSync(dir, { recursive: true })
      const digest = `sha256:${'a'.repeat(64)}`
      const mirrored = `registry.example/ghcr/cloudnative-pg/postgresql:18.7-dpkg-20261223@${digest}`
      writeFileSync(path.join(dir, 'a.yaml'), `spec:\n  imageName: ${mirrored}\n`)
      writeFileSync(path.join(dir, 'b.yaml'), `spec:\n  imageName: ${mirrored}\n`)
      writeFileSync(path.join(dir, 'c.yaml'), 'spec:\n  imageName: ghcr.io/cloudnative-pg/postgresql:18.6\n')
      writeFileSync(path.join(dir, 'd.yaml'), '# ran ghcr.io/cloudnative-pg/postgresql:18.1 before\nspec: {}\n')
      expect(postgresPins(collectImagePins(root, POSTGRES_IMAGE))).toEqual([
        { version: '18.7', manifests: 2 },
        { version: '18.6', manifests: 1 },
      ])
    } finally {
      rmSync(root, { recursive: true, force: true })
    }
  })

  it('counts every live GitOps manifest that sets a PostgreSQL imageName', () => {
    const files = readdirSync(path.join(repo, SOURCES.gitops), { recursive: true, encoding: 'utf8' })
      .filter(file => /\.ya?ml$/.test(file))
    const clusters = new Map<string, number>()
    for (const file of files) {
      const text = readFileSync(path.join(repo, SOURCES.gitops, file), 'utf8')
      const versions = new Set([...text.matchAll(/^\s*imageName:\s*\S*cloudnative-pg\/postgresql:(\d+\.\d+)/gm)].map(m => m[1]))
      for (const version of versions) clusters.set(version, (clusters.get(version) ?? 0) + 1)
    }
    expect(clusters.size).toBeGreaterThan(0)
    const pins = new Map(postgresPins(derivePlatformVersions(repo).components.postgres).map(pin => [pin.version, pin.manifests]))
    for (const [version, manifests] of clusters) {
      expect(pins.get(version) ?? 0, `PostgreSQL ${version}`).toBeGreaterThanOrEqual(manifests)
    }
  })

  it('uses the checked-in generated lifecycle source for the pinned major', () => {
    const snapshot = JSON.parse(readFileSync(path.join(repo, 'openbank-admin-ui/infra-lifecycle.json'), 'utf8'))
    const cycle = snapshot.components.find((c: { id: string }) => c.id === 'postgres')
      .lifecycle.cycles.find((c: { cycle: string }) => c.cycle === '18')
    expect(postgresEol('18.6', snapshot)).toBe(cycle.eol)
    expect(postgresEol('18.1', snapshot)).toBe(cycle.eol)
  })

  it('fails closed when a lifecycle row is missing or malformed', () => {
    const base = { schema: 'openbank.infra-lifecycle/v1', components: [{ id: 'postgres', lifecycle: { cycles: [] } }] }
    expect(postgresEol('18.6', base)).toBeNull()
    expect(postgresEol('18.6', { ...base, components: [{ id: 'postgres', lifecycle: { cycles: [{ cycle: '18', eol: '2030-02-30' }] } }] })).toBeNull()
    expect(postgresEol('18.6', null)).toBeNull()
    expect(postgresPins(null)).toEqual([])
  })
})
