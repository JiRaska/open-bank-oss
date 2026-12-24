// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { describe, expect, it } from 'vitest'
import { assessImpact, parseImpactIndex, placementsOf, type ImpactIndex, type Usage } from '@/lib/security/vulnImpact'

const ix = (o: Partial<ImpactIndex> = {}): ImpactIndex => ({
  generatedAt: '2026-12-18T15:00:00Z', architectures: ['arm64'], facts: {}, evidence: {}, epss: {}, exposed: [], ...o,
})
const ev = (u: Usage) => ({ 'app@sha256:a': { lib: u } })
const at = [{ image: 'app@sha256:a', pkg: 'lib', workload: 'accounts/account-service-5d9f7c8b6d' }]
const f = (severity: 'critical' | 'high' | 'medium' = 'critical', kev = false) => ({ vulnId: 'CVE-1', severity, kev })

describe('assessImpact', () => {
  it('clears a platform-bound CVE only when the quote was verified', () => {
    const facts = (platformVerified: boolean) => ix({ evidence: ev('in-use'), facts: { 'CVE-1': { platform: 'windows-only', platformVerified } } })
    expect(assessImpact(f(), at, facts(true))).toMatchObject({ verdict: 'not_applicable', priority: null })
    expect(assessImpact(f(), at, facts(false)).verdict).toBe('affects')
  })
  it('keeps an x86-only CVE when any node is amd64, and 32-bit-only is excluded on both', () => {
    const facts = (platform: 'x86-only' | '32bit-only') => ({ 'CVE-1': { platform, platformVerified: true } })
    expect(assessImpact(f(), at, ix({ facts: facts('x86-only') })).verdict).toBe('not_applicable')
    expect(assessImpact(f(), at, ix({ facts: facts('x86-only'), architectures: ['arm64', 'amd64'] })).verdict).not.toBe('not_applicable')
    expect(assessImpact(f(), at, ix({ facts: facts('32bit-only'), architectures: [] })).verdict).not.toBe('not_applicable')
  })
  it('missing evidence is unverified, never dormant', () => {
    expect(assessImpact(f(), at, ix()).verdict).toBe('unverified')
    expect(assessImpact(f(), [], ix()).verdict).toBe('unverified')
    const mixed = [...at, { image: 'other@sha256:b', pkg: 'lib', workload: 'x/y' }]
    expect(assessImpact(f(), mixed, ix({ evidence: ev('not-loaded') })).verdict).toBe('unverified')
  })
  it('one loaded package makes the image in use', () => {
    const places = [...at, { ...at[0], pkg: 'lib2' }]
    for (const e of [{ lib: 'in-use', lib2: 'not-loaded' }, { lib: 'not-loaded', lib2: 'in-use' }] as Record<string, Usage>[]) {
      expect(assessImpact(f(), places, ix({ evidence: { 'app@sha256:a': e } })).verdict).toBe('affects')
    }
  })
  it('raises an actively exploited medium, even when it is not loaded now', () => {
    expect(assessImpact(f('medium', true), at, ix({ evidence: ev('not-loaded') }))).toMatchObject({ priority: 1, raised: true })
  })
  it('lowers a critical that is installed but not loaded', () => {
    expect(assessImpact(f(), at, ix({ evidence: ev('not-loaded') }))).toMatchObject({ verdict: 'dormant', priority: 4 })
  })
  it('a database next to a public service is not exposed', () => {
    const base = ix({ evidence: ev('in-use'), exposed: ['iam/keycloak'] })
    expect(assessImpact(f(), [{ ...at[0], workload: 'iam/keycloak-db-1' }], base)).toMatchObject({ exposed: false, priority: 2 })
    expect(assessImpact(f(), [{ ...at[0], workload: 'iam/keycloak-5d9f7c8b6d' }], base)).toMatchObject({ exposed: true, priority: 1 })
    expect(assessImpact(f(), [{ ...at[0], workload: 'iam/keycloak-1' }], base)).toMatchObject({ exposed: true })
  })
  it('does not treat an unrated finding as a medium one', () => {
    const base = { evidence: ev('in-use'), exposed: ['accounts/account-service'] }
    expect(assessImpact({ ...f('medium'), unrated: true }, at, ix(base))).toMatchObject({ priority: 3, raised: false })
    expect(assessImpact({ ...f('medium', true), unrated: true }, at, ix(base))).toMatchObject({ priority: 1, raised: true })
  })
  it('an exposed critical in use is act-now; a feature condition needs a verified quote', () => {
    const base = { evidence: ev('in-use'), exposed: ['accounts/account-service'] }
    expect(assessImpact(f(), at, ix(base)).priority).toBe(1)
    expect(assessImpact(f(), at, ix({ ...base, facts: { 'CVE-1': { feature: 'DTLS', featureVerified: true } } })).verdict).toBe('conditional')
    expect(assessImpact(f(), at, ix({ ...base, facts: { 'CVE-1': { feature: 'DTLS', featureVerified: false } } })).verdict).toBe('affects')
  })
})

it('a rebuilt image loses its evidence', () => {
  const places = placementsOf([{ value: 1, metric: { vuln_id: 'CVE-1', image_repository: 'app', image_digest: 'sha256:new', resource: 'lib', namespace: 'a', resource_name: 'b' } }])
  expect(assessImpact(f(), places.get('CVE-1')!, ix({ evidence: ev('not-loaded') })).verdict).toBe('unverified')
})
it('a malformed index is no assessment', () => {
  for (const raw of ['', '{}', '{"generatedAt":"x","facts":{}}', 'nope']) expect(parseImpactIndex(raw)).toBeNull()
})

it('a malformed optional index is no assessment, never an exception', () => {
  const base = { generatedAt: 'x', facts: {}, evidence: {}, architectures: ['arm64'] }
  expect(parseImpactIndex(JSON.stringify(base))).not.toBeNull()
  for (const bad of [{ exposed: {} }, { exposed: 'a' }, { epss: 'a' }]) expect(parseImpactIndex(JSON.stringify({ ...base, ...bad }))).toBeNull()
})
