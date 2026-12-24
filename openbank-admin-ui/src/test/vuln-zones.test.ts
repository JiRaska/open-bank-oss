// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { describe, expect, it } from 'vitest'
import { parseZoneIndex, summariseZones, workloadKey, zonesOfFinding, type ZoneIndex, type ZonePosture } from '@/lib/security/vulnZones'
import { zoneBarView, zoneState } from '@/components/security/VulnZones'
import { badgeView } from '@/components/layout/VulnPostureBadge'
import type { ImpactIndex } from '@/lib/security/vulnImpact'
import { foldFindings, openUnrated, type PromSample } from '@/lib/security/vulnPosture'

const ix: ZoneIndex = { generatedAt: '2026-12-18T15:00:00Z', zones: { 'a/ReplicaSet/web': 'internet', 'a/Pod/a-db': 'vault' } }
const vuln = (id: string, kind: string, name: string, severity = 'Critical'): PromSample =>
  ({ value: 1, metric: { vuln_id: id, severity, namespace: 'a', resource_kind: kind, resource_name: name, image_repository: name } })
const box = (pod: string): PromSample => ({ value: 1, metric: { namespace: 'a', pod, container: 'c' } })
const VEX = { fleet: {}, components: {} }
const inputs = {
  vulnerabilityRows: [vuln('CVE-1', 'ReplicaSet', 'web-5d9f7c8b6d'), vuln('CVE-1', 'Pod', 'a-db-1', 'High'), vuln('CVE-2', 'ReplicaSet', 'new-5d9f7c8b6d')],
  runningContainers: [box('web-5d9f7c8b6d-x'), box('a-db-1'), box('new-5d9f7c8b6d-x')],
  podOwners: [
    ...['web', 'new'].map(n => ({ value: 1, metric: { namespace: 'a', pod: `${n}-5d9f7c8b6d-x`, owner_is_controller: 'true', owner_kind: 'ReplicaSet', owner_name: `${n}-5d9f7c8b6d` } })),
    { value: 1, metric: { namespace: 'a', pod: 'a-db-1', owner_is_controller: 'true', owner_kind: 'Cluster', owner_name: 'a-db' } },
  ],
  reportKeys: [{ value: 1, metric: { namespace: 'a', resource_kind: 'ReplicaSet', resource_name: 'web-5d9f7c8b6d', container_name: 'c' } }],
  cronJobJobs: [],
}

describe('vulnerability zones', () => {
  it('keeps a workload in its zone across rollouts and replicas', () => {
    expect(workloadKey('a', 'ReplicaSet', 'web-5d9f7c8b6d')).toBe(workloadKey('a', 'ReplicaSet', 'web-7c9d8f5b4x'))
    expect(workloadKey('a', 'Pod', 'a-db-1')).toBe('a/Pod/a-db')
    expect(workloadKey('a', 'StatefulSet', 'web-5d9f7c8b6d')).toBe('a/StatefulSet/web-5d9f7c8b6d')
  })
  it('counts a CVE in every zone it runs in, at that zone’s severity, and reports unplaced workloads', () => {
    const s = summariseZones(inputs, VEX, new Set(['CVE-1']), ix)!
    const z = Object.fromEntries(s.zones.map(x => [x.id, x]))
    expect(z.internet).toMatchObject({ counts: { critical: 1, high: 0 }, kev: 1, running: 1, scanned: 1 })
    expect(z.vault).toMatchObject({ counts: { critical: 0, high: 1 }, kev: 1, running: 1, scanned: 0 })
    expect(s.unplaced).toMatchObject({ id: 'unplaced', counts: { critical: 1 }, running: 1, scanned: 0 })
    const stale = summariseZones({ ...inputs, retiredReplicaSets: [{ metric: { namespace: 'a', replicaset: 'gone-5d9f7c8b6d' }, value: 0 }], vulnerabilityRows: [...inputs.vulnerabilityRows, vuln('CVE-OLD', 'ReplicaSet', 'gone-5d9f7c8b6d')] }, VEX, new Set(['CVE-1']), ix)!
    expect(stale.unplaced).toMatchObject({ counts: { critical: 1 } })
    expect(stale.zones.find(z => z.id === 'internet')!.counts.critical).toBe(1)
  })
  it('an unreadable KEV catalogue is null, not zero; no index is no zones', () => {
    expect(summariseZones(inputs, VEX, null, ix)!.zones.every(z => z.kev === null)).toBe(true)
    expect(summariseZones(inputs, VEX, null, null)).toBeNull()
    const at = (generatedAt: string, zone = 'vault') => JSON.stringify({ generatedAt, zones: { a: zone } })
    const now = Date.parse('2026-12-20T00:00:00Z')
    expect(parseZoneIndex(at('2026-12-18T00:00:00Z'), now)).not.toBeNull()
    for (const raw of ['', '{}', at('2026-12-18T00:00:00Z', 'moon'), at('x'), at('2026-12-01T00:00:00Z'), at('2099-01-01T00:00:00Z')]) expect(parseZoneIndex(raw, now)).toBeNull()
  })
  it('lists the zones of a finding for the page filter', () => {
    const f = foldFindings(inputs.vulnerabilityRows, VEX, null).findings
    expect(zonesOfFinding(f.find(x => x.vulnId === 'CVE-1')!, ix)).toEqual(['internet', 'vault'])
    expect(zonesOfFinding(f.find(x => x.vulnId === 'CVE-2')!, ix)).toEqual(['unplaced'])
  })
  it('zero findings is clean only after a complete scan', () => {
    const z = (running: number, scanned: number): ZonePosture => ({ id: 'staff', counts: { critical: 0, high: 0, medium: 0 }, kev: 0, bundled: 0, unrated: 0, running, scanned, fullScanComplete: true })
    expect(zoneState({ ...z(3, 3), unrated: 4 })).toBe('unrated')
    expect(zoneState({ ...z(3, 3), fullScanComplete: false })).toBe('unchecked')
    expect(zoneState({ ...z(3, 3), fullScanComplete: undefined })).toBe('unchecked')
    expect([zoneState(z(3, 3)), zoneState(z(3, 2)), zoneState(z(0, 0))]).toEqual(['clean', 'unchecked', 'unchecked'])
  })
  it('counts as bundled only what every copy was measured as not loaded, and never KEV', () => {
    const row = { ...vuln('CVE-1', 'ReplicaSet', 'web-5d9f7c8b6d'), metric: { ...vuln('CVE-1', 'ReplicaSet', 'web-5d9f7c8b6d').metric, image_digest: 'sha256:a', resource: 'lib' } }
    const second = { ...row, metric: { ...row.metric, image_digest: 'sha256:b' } }
    const bundled = (rows: PromSample[], ev: ImpactIndex['evidence'], kev = new Set<string>()) =>
      summariseZones({ ...inputs, vulnerabilityRows: rows }, VEX, kev, ix, ev)!.zones[0].bundled
    const key = (d: string) => `${row.metric.image_repository}@sha256:${d}`
    expect(bundled([row], { [key('a')]: { lib: 'not-loaded' } })).toBe(1)
    expect(bundled([row], { [key('a')]: { lib: 'in-use' } })).toBe(0)
    expect(bundled([row], {})).toBe(0)
    expect(bundled([row, second], { [key('a')]: { lib: 'not-loaded' } })).toBe(0)
    expect(bundled([row], { [key('a')]: { lib: 'not-loaded' } }, new Set(['CVE-1']))).toBe(0)
  })
  it('reports unrated findings apart from the counts, never one CVE in both, and honours VEX', () => {
    const unrated = ['CVE-9', 'CVE-1'].map(id => vuln(id, 'ReplicaSet', 'web-5d9f7c8b6d', 'Unknown'))
    expect(summariseZones(inputs, VEX, null, ix, {}, unrated)!.zones[0]).toMatchObject({ unrated: 1, counts: { critical: 1 } })
    const cleared = { fleet: { 'CVE-9': 'not_affected' as const }, components: {} }
    const ours = unrated.map(r => ({ ...r, metric: { ...r.metric, image_repository: 'openbank-web' } }))
    expect(summariseZones(inputs, cleared, null, ix, {}, ours)!.zones[0].unrated).toBe(0)
  })
  it('a verdict for one image never hides the same CVE, unrated, in another', () => {
    const at = (name: string, severity: string) => ({ ...vuln('CVE-5', 'ReplicaSet', 'web-5d9f7c8b6d', severity), metric: { ...vuln('CVE-5', 'ReplicaSet', 'web-5d9f7c8b6d', severity).metric, image_repository: name } })
    const vex = { fleet: {}, components: { 'x-service': { 'CVE-5': 'not_affected' as const } } }
    const rated = [at('openbank-x-service', 'High')], unrated = [at('openbank-y-service', 'Unknown')]
    const zone = summariseZones({ ...inputs, vulnerabilityRows: rated }, vex, new Set(['CVE-5']), ix, {}, unrated)!.zones[0]
    expect(zone).toMatchObject({ counts: { high: 0 }, unrated: 1, kev: 1 })
    expect(openUnrated(unrated, foldFindings(rated, vex, null).findings, vex, null)).toEqual([
      expect.objectContaining({ vulnId: 'CVE-5', unrated: true }),
    ])
  })
  it('splits the public zone by whom it serves', () => {
    const s = summariseZones(inputs, VEX, new Set(), { ...ix, audience: { 'a/ReplicaSet/web': 'customer' } })!
    expect(s.audiences.map(a => [a.id, a.counts.critical, a.running])).toEqual([['customer', 1, 1], ['tool', 0, 0], ['edge', 0, 0]])
    // An empty group ran nothing, so it must not read as clean.
    expect(s.audiences.map(zoneState)).toEqual(['findings', 'unchecked', 'unchecked'])
  })
  it('never hides public workloads whose audience is unknown', () => {
    expect(summariseZones(inputs, VEX, new Set(), ix)!.audiences).toEqual([])
    const s = summariseZones(inputs, VEX, new Set(), { ...ix, audience: { 'a/ReplicaSet/other': 'tool' } })!
    expect(s.audiences.at(-1)).toMatchObject({ id: 'unassigned', counts: { critical: 1 }, running: 1 })
  })
  it('the badge shows zones only when well-formed, and never for a stale posture', () => {
    const zones = summariseZones(inputs, VEX, null, ix)!
    const ok = { state: 'ok', unrated: 0, counts: { critical: 1, high: 0, medium: 0 }, kev: { state: 'ok', count: 0 } }
    expect(badgeView({ ...ok, zones })).toMatchObject({ kind: 'ok', zones })
    expect(badgeView(ok)).not.toHaveProperty('zones')
    expect(zoneBarView({ ...zones, zones: zones.zones.slice(1) })).toBeNull()
    expect(badgeView({ state: 'stale', zones })).not.toHaveProperty('zones')
  })
})
