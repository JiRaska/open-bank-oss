// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3. The first describe block is the `vuln-posture-no-silent-zero` falsifier: every
// way the scan inventory can be missing or old must yield NO counts, and only a fresh,
// non-empty inventory may yield a zero.

import { describe, it, expect } from 'vitest'
import { summarisePosture, foldFindings, vexComponentsFor, coverageOf, findingsExcludingRetiredReplicaSets, findingsOnLiveWorkloads, type PostureInputs, type PromSample, type VexIndex } from '@/lib/security/vulnPosture'
import { badgeView } from '@/components/layout/VulnPostureBadge'

const NOW = Date.parse('2026-12-17T12:00:00Z')
const nowSec = NOW / 1000
const NO_VEX: VexIndex = { fleet: {}, components: {} }

function row(vuln: string, severity: string, repo = 'openbank-account-service', extra: Record<string, string> = {}): PromSample {
  return {
    metric: {
      vuln_id: vuln, severity, image_repository: repo, image_registry: 'reg', image_tag: '1',
      namespace: 'accounts', resource_kind: 'ReplicaSet', resource_name: 'acc-abc', ...extra,
    },
    value: 1,
  }
}

// One running container (accounts/account-service, owned by a ReplicaSet) with its report.
const RUNNING: PromSample[] = [{ metric: { namespace: 'accounts', pod: 'acc-abc-1', container: 'app' }, value: 1 }]
const OWNERS: PromSample[] = [{ metric: { namespace: 'accounts', pod: 'acc-abc-1', owner_kind: 'ReplicaSet', owner_name: 'acc-abc', owner_is_controller: 'true' }, value: 1 }]
const REPORTS: PromSample[] = [{ metric: { namespace: 'accounts', resource_kind: 'ReplicaSet', resource_name: 'acc-abc', container_name: 'app' }, value: 5 }]

function inputs(over: Partial<PostureInputs> = {}): PostureInputs {
  return {
    operatorUp: [{ metric: {}, value: 1 }],
    operatorScrapedAt: [{ metric: {}, value: nowSec - 30 }],
    inventorySize: [{ metric: {}, value: 120 }],
    severityTotal: [{ metric: {}, value: 0 }],
    vulnerabilityRows: [],
    reportKeys: REPORTS,
    runningContainers: RUNNING,
    podOwners: OWNERS,
    cronJobJobs: [], unratedRows: [],
    vex: NO_VEX,
    kev: new Set<string>(),
    findingsAt: new Date(NOW - 60_000).toISOString(),
    now: NOW,
    ...over,
  }
}

describe('no silent zero (vuln-posture-no-silent-zero)', () => {
  const cases: [string, Partial<PostureInputs>, 'stale' | 'unknown'][] = [
    ['prometheus unreachable', { operatorUp: null, operatorScrapedAt: null, inventorySize: null, vulnerabilityRows: null }, 'unknown'],
    ['one query failed', { vulnerabilityRows: null }, 'unknown'],
    ['coverage query failed', { runningContainers: null }, 'unknown'],
    ['unrated findings query failed', { unratedRows: null }, 'unknown'],
    ['findings file older than three hours', { findingsAt: new Date(NOW - 3.1 * 3600_000).toISOString() }, 'stale'],
    ['findings file without a time', { findingsAt: null }, 'unknown'],
    ['cronjob ownership query failed', { cronJobJobs: null }, 'unknown'],
    ['per-CVE metric missing while images report findings', { severityTotal: [{ metric: {}, value: 42 }], vulnerabilityRows: [] }, 'unknown'],
    ['no running inventory to compare against', { runningContainers: [] }, 'unknown'],
    ['operator never scraped', { operatorUp: [], operatorScrapedAt: [] }, 'unknown'],
    ['target present, failing for longer than the 3h window', { operatorUp: [{ metric: {}, value: 0 }], operatorScrapedAt: [] }, 'stale'],
    ['target absent despite a recent success (scaled to 0)', { operatorUp: [], operatorScrapedAt: [{ metric: {}, value: nowSec - 600 }] }, 'unknown'],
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

  it('a running container without a report makes counts a labelled lower bound, never ok', () => {
    const extra: PromSample = { metric: { namespace: 'party', pod: 'clamav-db-0', container: 'clamd' }, value: 1 }
    const s = summarisePosture(inputs({ runningContainers: [...RUNNING, extra], vulnerabilityRows: [row('CVE-9', 'High')] }))
    expect(s.state).toBe('partial')
    expect(s.coverage).toEqual({ running: 2, scanned: 1 })
    expect(badgeView(s)).toMatchObject({ kind: 'partial', high: 1 })
    expect(badgeView({ ...s, coverage: { running: 2, scanned: 2 } }).kind).toBe('unknown')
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
    const s = summarisePosture(inputs({
      podOwners: [...OWNERS, { metric: { namespace: 'accounts', pod: 'other-1', owner_kind: 'ReplicaSet', owner_name: 'other', owner_is_controller: 'true' }, value: 1 }],
      vulnerabilityRows: [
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

  it('suppresses only not_affected: fixed is release-scoped and an older running build stays vulnerable', () => {
    const vex: VexIndex = { fleet: {}, components: { 'account-service': { 'CVE-1': 'fixed', 'CVE-2': 'under_investigation' } } }
    const r = foldFindings([row('CVE-1', 'Critical'), row('CVE-2', 'Critical')], vex, null)
    expect(r.findings.map(f => f.vulnId).sort()).toEqual(['CVE-1', 'CVE-2'])
  })

  it('applies fleet verdicts only to openbank images, never to third-party ones', () => {
    const vex: VexIndex = { fleet: { 'CVE-1': 'not_affected' }, components: {} }
    const r = foldFindings([row('CVE-1', 'Critical', 'openbank-ledger-service'), row('CVE-1', 'Critical', 'postgres')], vex, null)
    expect(r.findings.map(f => f.vulnId)).toEqual(['CVE-1'])
    expect(foldFindings([row('CVE-1', 'High', 'openbank-ledger-service')], vex, null).findings).toHaveLength(0)
  })

  it('maps image repositories to VEX component names with and without -service', () => {
    expect(vexComponentsFor('openbank-account-service')).toEqual(['account-service', 'account'])
    expect(vexComponentsFor('ecr/openbank-domestic-payment')).toEqual(['domestic-payment', 'domestic-payment-service'])
  })
})

describe('coverage', () => {
  it('keys a controller-owned pod by its owner and a CNPG pod by itself', () => {
    const running: PromSample[] = [
      { metric: { namespace: 'ledger', pod: 'ledger-abc-1', container: 'app' }, value: 1 },
      { metric: { namespace: 'ledger', pod: 'ledger-db-1', container: 'postgres' }, value: 1 },
      { metric: { namespace: 'arc-runners', pod: 'runner-1', container: 'runner' }, value: 1 },
    ]
    const owners: PromSample[] = [
      { metric: { namespace: 'ledger', pod: 'ledger-abc-1', owner_kind: 'ReplicaSet', owner_name: 'ledger-abc', owner_is_controller: 'true' }, value: 1 },
      { metric: { namespace: 'ledger', pod: 'ledger-db-1', owner_kind: 'Cluster', owner_name: 'ledger-db', owner_is_controller: 'true' }, value: 1 },
    ]
    const reports: PromSample[] = [
      { metric: { namespace: 'ledger', resource_kind: 'ReplicaSet', resource_name: 'ledger-abc', container_name: 'app' }, value: 1 },
      { metric: { namespace: 'ledger', resource_kind: 'Pod', resource_name: 'ledger-db-1', container_name: 'postgres' }, value: 1 },
    ]
    expect(coverageOf(running, owners, reports)).toEqual({ running: 2, scanned: 2, missing: [] })
    expect(coverageOf(running, owners, reports.slice(0, 1)).missing).toEqual(['ledger/Pod/ledger-db-1/postgres'])
  })

  it('exempts only CronJob-owned Jobs; a standalone Job stays required; RC pods key by controller', () => {
    const running: PromSample[] = [
      { metric: { namespace: 'ops', pod: 'cron-123-x', container: 'job' }, value: 1 },
      { metric: { namespace: 'ops', pod: 'batch-1-y', container: 'job' }, value: 1 },
      { metric: { namespace: 'ops', pod: 'rc-a-1', container: 'app' }, value: 1 },
    ]
    const owners: PromSample[] = [
      { metric: { namespace: 'ops', pod: 'cron-123-x', owner_kind: 'Job', owner_name: 'cron-123', owner_is_controller: 'true' }, value: 1 },
      { metric: { namespace: 'ops', pod: 'batch-1-y', owner_kind: 'Job', owner_name: 'batch-1', owner_is_controller: 'true' }, value: 1 },
      { metric: { namespace: 'ops', pod: 'rc-a-1', owner_kind: 'ReplicationController', owner_name: 'rc-a', owner_is_controller: 'true' }, value: 1 },
    ]
    const cron: PromSample[] = [{ metric: { namespace: 'ops', job_name: 'cron-123', owner_kind: 'CronJob', owner_name: 'cron' }, value: 1 }]
    const reports: PromSample[] = [{ metric: { namespace: 'ops', resource_kind: 'ReplicationController', resource_name: 'rc-a', container_name: 'app' }, value: 1 }]
    expect(coverageOf(running, owners, reports, cron)).toEqual({ running: 2, scanned: 1, missing: ['ops/Job/batch-1/job'] })
  })
})

describe('lower-bound marker', () => {
  // A partial posture's numbers are all lower bounds. Source-level guard: every count the badge
  // and the page render must carry the `ge` (≥) prefix, so a new bare number fails here.
  it('prefixes every rendered count with ge', async () => {
    const { readFileSync } = await import('node:fs')
    const badge = readFileSync('src/components/layout/VulnPostureBadge.tsx', 'utf8')
    const page = readFileSync('src/app/security/vulnerabilities/page.tsx', 'utf8')
    const bareBadge = [...badge.matchAll(/(.{0,6})\{?view\.(critical|high|medium|kev)\}/g)].filter(m => !m[1].endsWith('ge}') && !m[1].endsWith('${ge}$') && !m[1].includes('ge}'))
    const barePage = [...page.matchAll(/(.{0,6})\{?s(?:\.counts!)?\.(critical|high|medium|suppressedByVex|kev\.count)\}/g)].filter(m => !m[1].includes('ge}'))
    expect(bareBadge.map(m => m[0])).toEqual([])
    expect(barePage.map(m => m[0])).toEqual([])
  })
})

it('an unrated CVE stays open when VEX cleared it in another image, and counts as exploited', () => {
  const s = summarisePosture(inputs({
    vulnerabilityRows: [row('CVE-5', 'High', 'openbank-x-service')], unratedRows: [row('CVE-5', 'Unknown', 'openbank-y-service')],
    vex: { fleet: {}, components: { 'x-service': { 'CVE-5': 'not_affected' } } }, kev: new Set(['CVE-5']),
  }))
  expect(s).toMatchObject({ counts: { high: 0 }, unrated: 1, kev: { count: 1 }, suppressedByVex: 1 })
})

it('drops a report whose ReplicaSet no longer has a pod, and keeps a live Critical', () => {
  const stale = row('CVE-OLD', 'Critical', 'nginx', { resource_name: 'gradle-build-cache-57d69867dd' })
  const live = row('CVE-LIVE', 'Critical', 'pyrra')
  const retired = [{ metric: { namespace: 'accounts', replicaset: 'gradle-build-cache-57d69867dd' }, value: 0 }]
  const s = summarisePosture(inputs({ vulnerabilityRows: [stale, live], retiredReplicaSets: retired, severityTotal: [{ metric: {}, value: 2 }] }))
  expect(s.counts).toEqual({ critical: 1, high: 0, medium: 0 })
  expect(findingsExcludingRetiredReplicaSets([stale, live], OWNERS, retired).map(r => r.metric.vuln_id)).toEqual(['CVE-LIVE'])
  expect(findingsExcludingRetiredReplicaSets([stale, live], [], retired).map(r => r.metric.vuln_id)).toEqual(['CVE-OLD', 'CVE-LIVE'])
  expect(summarisePosture(inputs({ vulnerabilityRows: [stale, live], severityTotal: [{ metric: {}, value: 2 }] })).counts)
    .toEqual({ critical: 2, high: 0, medium: 0 })
})

it('vetoes zero-replica retirement when the same ReplicaSet still owns a pod', () => {
  const contradictory = row('CVE-RETIREMENT-RACE', 'Critical', 'pyrra', { resource_name: 'pyrra-abc' })
  const observedRetired = [{ metric: { namespace: 'accounts', replicaset: 'pyrra-abc' }, value: 0 }]
  const matchingPod: PromSample = {
    metric: { namespace: 'accounts', pod: 'pyrra-abc-new', owner_kind: 'ReplicaSet',
      owner_name: 'pyrra-abc', owner_is_controller: 'true' }, value: 1,
  }
  expect(findingsExcludingRetiredReplicaSets([contradictory], OWNERS, observedRetired)).toEqual([])
  expect(findingsExcludingRetiredReplicaSets([contradictory], [...OWNERS, matchingPod], observedRetired))
    .toEqual([contradictory])
})

it('retains a standalone Pod and a ReplicaSet with incomplete owner attribution', () => {
  const bare = row('CVE-BARE', 'Critical', 'bare', { resource_kind: 'Pod', resource_name: 'bare-pod' })
  const unknownOwner = row('CVE-UNKNOWN-OWNER', 'Critical', 'other', { resource_name: 'other-rs' })
  const current = row('CVE-CURRENT', 'Critical')
  const rows = [bare, unknownOwner, current]
  const retired = [{ metric: { namespace: 'accounts', replicaset: 'acc-abc' }, value: 0 }]
  expect(findingsExcludingRetiredReplicaSets(rows, OWNERS, retired)).toEqual(rows)
  expect(findingsExcludingRetiredReplicaSets(rows, OWNERS, null)).toEqual(rows)
  const s = summarisePosture(inputs({
    vulnerabilityRows: rows, retiredReplicaSets: retired,
    runningContainers: [...RUNNING, { metric: { namespace: 'accounts', pod: 'bare-pod', container: 'app' }, value: 1 }],
    reportKeys: [...REPORTS, { metric: { namespace: 'accounts', resource_kind: 'Pod', resource_name: 'bare-pod', container_name: 'app' }, value: 1 }],
  }))
  expect(s).toMatchObject({ state: 'ok', counts: { critical: 3 } })
})

it('keeps a Critical on a running Pod that has no controller owner series', () => {
  const podFinding = row('CVE-POD', 'Critical', 'ledger-db', {
    namespace: 'ledger', resource_kind: 'Pod', resource_name: 'ledger-db-1',
  })
  const running: PromSample[] = [
    ...RUNNING,
    { metric: { namespace: 'ledger', pod: 'ledger-db-1', container: 'postgres' }, value: 1 },
  ]
  const reports: PromSample[] = [
    ...REPORTS,
    { metric: { namespace: 'ledger', resource_kind: 'Pod', resource_name: 'ledger-db-1', container_name: 'postgres' }, value: 1 },
  ]
  const s = summarisePosture(inputs({
    vulnerabilityRows: [podFinding],
    severityTotal: [{ metric: {}, value: 1 }],
    runningContainers: running,
    reportKeys: reports,
  }))
  expect(s.counts).toEqual({ critical: 1, high: 0, medium: 0 })
  expect(findingsOnLiveWorkloads([podFinding], OWNERS, running).map(r => r.metric.vuln_id)).toEqual(['CVE-POD'])
})

it('keeps a Critical on a young ownerless Pod that coverage still ignores', () => {
  const young: PromSample = { metric: { namespace: 'ledger', pod: 'ledger-db-1', container: 'postgres' }, value: 1 }
  const podFinding = row('CVE-YOUNG', 'Critical', 'ledger-db', {
    namespace: 'ledger', resource_kind: 'Pod', resource_name: 'ledger-db-1',
  })
  const s = summarisePosture(inputs({
    vulnerabilityRows: [podFinding],
    severityTotal: [{ metric: {}, value: 1 }],
    runningContainers: RUNNING,
    liveContainers: [...RUNNING, young],
    reportKeys: REPORTS,
  }))
  expect(s.counts).toEqual({ critical: 1, high: 0, medium: 0 })
  expect(s.coverage).toEqual({ running: 1, scanned: 1 })
  expect(findingsOnLiveWorkloads([podFinding], OWNERS, RUNNING).map(r => r.metric.vuln_id)).toEqual([])
  expect(findingsOnLiveWorkloads([podFinding], OWNERS, [...RUNNING, young]).map(r => r.metric.vuln_id)).toEqual(['CVE-YOUNG'])
})

it('says the age of the older of scan health and findings', () => {
  const findingsAt = new Date(NOW - 90 * 60_000).toISOString()
  expect(summarisePosture(inputs({ findingsAt }))).toMatchObject({ state: 'ok', observedAt: findingsAt })
})
