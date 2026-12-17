// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3. The first describe block is the `vuln-posture-no-silent-zero` falsifier: every
// way the scan inventory can be missing or old must yield NO counts, and only a fresh,
// non-empty inventory may yield a zero.

import { describe, it, expect } from 'vitest'
import { summarisePosture, foldFindings, vexComponentsFor, type PostureInputs, type PromSample, type VexIndex } from '@/lib/security/vulnPosture'
import { badgeView } from '@/components/layout/VulnPostureBadge'

const NOW = Date.parse('2026-12-17T12:00:00Z')
const nowSec = NOW / 1000
const NO_VEX: VexIndex = { fleet: {}, components: {} }

function row(vuln: string, severity: string, repo = 'openbank-account-service', extra: Record<string, string> = {}): PromSample {
  return {
    metric: {
      vuln_id: vuln, severity, image_repository: repo, image_registry: 'reg', image_tag: '1',
      namespace: 'accounts', resource_kind: 'ReplicaSet', resource_name: `${repo}-abc`, ...extra,
    },
    value: 1,
  }
}

function inputs(over: Partial<PostureInputs> = {}): PostureInputs {
  return {
    operatorUp: [{ metric: {}, value: 1 }],
    operatorScrapedAt: [{ metric: {}, value: nowSec - 30 }],
    inventorySize: [{ metric: {}, value: 120 }],
    vulnerabilityRows: [],
    vex: NO_VEX,
    kev: new Set<string>(),
    now: NOW,
    ...over,
  }
}

describe('no silent zero (vuln-posture-no-silent-zero)', () => {
  const cases: [string, Partial<PostureInputs>, 'stale' | 'unknown'][] = [
    ['prometheus unreachable', { operatorUp: null, operatorScrapedAt: null, inventorySize: null, vulnerabilityRows: null }, 'unknown'],
    ['one query failed', { vulnerabilityRows: null }, 'unknown'],
    ['operator never scraped', { operatorUp: [], operatorScrapedAt: [] }, 'unknown'],
    ['no image scanned yet', { inventorySize: [] }, 'unknown'],
    ['inventory counted as zero', { inventorySize: [{ metric: {}, value: 0 }] }, 'unknown'],
    ['operator down', { operatorUp: [{ metric: {}, value: 0 }] }, 'stale'],
    ['scrape older than 2h', { operatorScrapedAt: [{ metric: {}, value: nowSec - 3 * 3600 }] }, 'stale'],
  ]
  for (const [name, over, expected] of cases) {
    it(`${name} -> ${expected}, with no counts`, () => {
      const s = summarisePosture(inputs(over))
      expect(s.state).toBe(expected)
      expect(s.counts).toBeNull()
      expect(s.kev.count).toBeNull()
      expect(badgeView(s).kind).toBe(expected)
    })
  }

  it('a fresh, non-empty inventory with no findings is a real zero', () => {
    const s = summarisePosture(inputs())
    expect(s.state).toBe('ok')
    expect(s.counts).toEqual({ critical: 0, high: 0, medium: 0 })
    expect(badgeView(s)).toMatchObject({ kind: 'ok', critical: 0, high: 0, medium: 0 })
  })

  it('the badge refuses anything that is not a well-formed ok payload', () => {
    expect(badgeView(null).kind).toBe('unknown')
    expect(badgeView({ state: 'ok', counts: null }).kind).toBe('unknown')
    expect(badgeView({ state: 'ok', counts: { critical: -1, high: 0, medium: 0 } }).kind).toBe('unknown')
    expect(badgeView({ state: 'ok', counts: { critical: '3', high: 0, medium: 0 } }).kind).toBe('unknown')
    expect(badgeView({ state: 'mystery' }).kind).toBe('unknown')
  })
})

describe('counting', () => {
  it('counts a CVE once, at its highest severity, across images and workloads', () => {
    const s = summarisePosture(inputs({ vulnerabilityRows: [
      row('CVE-1', 'Medium', 'openbank-a'), row('CVE-1', 'High', 'openbank-b'),
      row('CVE-1', 'High', 'openbank-b', { resource_name: 'other' }),
      row('CVE-2', 'Critical'), row('CVE-3', 'Low'), row('CVE-4', 'Unknown'),
    ] }))
    expect(s.counts).toEqual({ critical: 1, high: 1, medium: 0 })
  })

  it('marks and counts KEV entries; an unreadable catalogue is unknown, not zero', () => {
    const rows = [row('CVE-1', 'High'), row('CVE-2', 'Medium')]
    const known = summarisePosture(inputs({ vulnerabilityRows: rows, kev: new Set(['CVE-2']) }))
    expect(known.kev).toEqual({ state: 'ok', count: 1 })
    const missing = summarisePosture(inputs({ vulnerabilityRows: rows, kev: null }))
    expect(missing.state).toBe('ok')
    expect(missing.kev).toEqual({ state: 'unknown', count: null })
    expect(badgeView(missing)).toMatchObject({ kind: 'ok', kev: null })
  })
})

describe('VEX suppression', () => {
  it('suppresses a CVE only when every image carrying it has a not_affected/fixed verdict', () => {
    const vex: VexIndex = { fleet: {}, components: { 'account-service': { 'CVE-1': 'not_affected' } } }
    const onlyCovered = foldFindings([row('CVE-1', 'High', 'openbank-account-service')], vex, null)
    expect(onlyCovered.findings).toHaveLength(0)
    expect(onlyCovered.suppressed).toBe(1)
    const oneUncovered = foldFindings([
      row('CVE-1', 'High', 'openbank-account-service'), row('CVE-1', 'High', 'openbank-ledger-service'),
    ], vex, null)
    expect(oneUncovered.findings.map(f => f.vulnId)).toEqual(['CVE-1'])
    expect(oneUncovered.findings[0].vex).toBeNull()
  })

  it('applies fleet verdicts to every image and ignores under_investigation', () => {
    const vex: VexIndex = { fleet: { 'CVE-1': 'fixed', 'CVE-2': 'under_investigation' }, components: {} }
    const r = foldFindings([row('CVE-1', 'Critical', 'postgres'), row('CVE-2', 'Critical', 'postgres')], vex, null)
    expect(r.findings.map(f => f.vulnId)).toEqual(['CVE-2'])
  })

  it('maps image repositories to VEX component names with and without -service', () => {
    expect(vexComponentsFor('openbank-account-service')).toEqual(['account-service', 'account'])
    expect(vexComponentsFor('ecr/openbank-domestic-payment')).toEqual(['domestic-payment', 'domestic-payment-service'])
  })
})
