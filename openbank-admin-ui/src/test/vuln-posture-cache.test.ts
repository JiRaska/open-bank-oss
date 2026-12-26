// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { execFileSync } from 'child_process'
import { gzipSync } from 'zlib'
import { parseAllDocuments } from 'yaml'
import { beforeEach, expect, it, vi } from 'vitest'

const promQuery = vi.hoisted(() => vi.fn())
const readFile = vi.hoisted(() => vi.fn())
vi.mock('fs', () => ({ promises: { readFile }, default: { promises: { readFile } } }))
vi.mock('@/lib/live-platform-versions', () => ({ promQuery }))

const NOW = Date.parse('2026-12-18T16:00:00Z')
const sample = (metric: Record<string, string>, value = 1) => ({ metric, value })
const w = { namespace: 'a', resource_kind: 'Pod', resource_name: 'p' }
const answer = async (q: string) =>
  q.startsWith('up') ? [sample({})]
    : q.includes('timestamp(up') ? [sample({}, NOW / 1000)]
            : q.startsWith('kube_pod_container_info') ? [sample({ namespace: 'a', pod: 'p', container: 'c' })]
              : q.startsWith('kube_') ? [] : [sample({}, 1)]

const cve = (vulnerabilityID: string, severity: string, rest = {}) => ({ vulnerabilityID, severity, resource: 'lib', fixedVersion: '1', ...rest })
const report = { metadata: { namespace: 'a', labels: { 'trivy-operator.resource.kind': 'Pod', 'trivy-operator.resource.name': 'p', 'trivy-operator.container.name': 'c' } },
  report: { registry: { server: 'r' }, artifact: { repository: 'i' }, vulnerabilities: [cve('CVE-1', 'HIGH', { title: 'A title' }), cve('CVE-2', 'UNKNOWN', { score: 9.8 }), cve('CVE-3', 'UNKNOWN'), cve('CVE-4', 'LOW')] } }
// The script the CronJob runs, so that writer and reader are tested against each other.
const { readFileSync } = await vi.importActual<typeof import('fs')>('fs')
const script = parseAllDocuments(readFileSync('../openbank-infra/gitops/components/infra-vuln-scanner/vuln-findings.yaml', 'utf8'))
  .map(d => d.toJS()).find(d => d.metadata.name === 'vuln-findings-script').data['build.py'] as string
const build = (items: unknown[]) => execFileSync('python3', ['-c', `${script.split('if __name__')[0]}\nprint(json.dumps(build(json.load(sys.stdin), "")))`], { input: JSON.stringify(items), stdio: ['pipe', 'pipe', 'ignore'] }).toString()
it('requires exact running image digests for complete closure evidence', () => {
  const sha = `sha256:${'1'.repeat(64)}`
  const differentSha = `sha256:${'2'.repeat(64)}`
  const pod = (imageID: string) => ({ metadata: { namespace: 'a' }, status: {
    containerStatuses: [{ state: { running: {} }, imageID }],
  } })
  const coverage = (pods: unknown[]) => JSON.parse(execFileSync('python3', ['-c',
    `${script.split('if __name__')[0]}\npods, images = json.load(sys.stdin)\nprint(json.dumps(digest_coverage(pods, images)))`],
  { input: JSON.stringify([pods, [{ image: ['r', 'i', 'same-tag', sha], reportUpdatedAt: '2026-12-18T15:00:00Z' }]]) }).toString())
  expect(coverage([pod(`r/i@${sha}`)])).toEqual({ running: 1, scanned: 1, unknownDigest: 0, complete: true, oldestReportAt: '2026-12-18T15:00:00Z' })
  expect(coverage([pod(`r/i@${differentSha}`), pod('r/i:same-tag')])).toEqual({ running: 2, scanned: 0, unknownDigest: 1, complete: false, oldestReportAt: null })
  expect(coverage([]).complete).toBe(false)
})
const built = JSON.parse(build([report]))
const file = (at = NOW) => gzipSync(JSON.stringify({ ...built, generatedAt: new Date(at).toISOString() }))

beforeEach(() => { readFile.mockReset(); readFile.mockImplementation(async (p: string) => { if (p.endsWith('vuln-findings.json.gz')) return file(); throw new Error('ENOENT') }); vi.resetModules(); promQuery.mockReset(); vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline'))) })

it('shares one read for five minutes and carries the title', async () => {
  promQuery.mockImplementation(answer)
  const { readPosture } = await import('@/lib/security/vulnPostureSource')
  const [a, b] = await Promise.all([readPosture(NOW), readPosture(NOW + 1000)])
  const calls = promQuery.mock.calls.length
  expect(a).toBe(b)
  expect(a.summary).toMatchObject({ state: 'ok', counts: { critical: 1, high: 1 }, unrated: 1 })
  expect(a.findings.map(f => [f.vulnId, f.title, f.unrated ?? false, f.kev])).toEqual([['CVE-2', null, false, false], ['CVE-1', 'A title', false, false], ['CVE-3', null, true, false]])
  expect(await readPosture(NOW + 299_000)).toBe(a)
  expect(promQuery.mock.calls.length).toBe(calls)
})

it('shares positive retirement evidence across counts and detailed findings while retaining a standalone pod', async () => {
  const retiredReport = {
    metadata: { namespace: 'a', labels: { ...report.metadata.labels,
      'trivy-operator.resource.kind': 'ReplicaSet', 'trivy-operator.resource.name': 'retired' } },
    report: { ...report.report, vulnerabilities: [cve('CVE-RETIRED', 'CRITICAL')] },
  }
  const combined = JSON.parse(build([report, retiredReport]))
  readFile.mockImplementation(async (path: string) => {
    if (path.endsWith('vuln-findings.json.gz')) return gzipSync(JSON.stringify({ ...combined, generatedAt: new Date(NOW).toISOString() }))
    throw new Error('ENOENT')
  })
  promQuery.mockImplementation(async (query: string) => {
    if (query.startsWith('kube_pod_owner')) return [sample({ namespace: 'a', pod: 'other-pod',
      owner_kind: 'ReplicaSet', owner_name: 'other', owner_is_controller: 'true' })]
    if (query.includes('kube_replicaset_status_replicas')) return [sample({ namespace: 'a', replicaset: 'retired' }, 0)]
    return answer(query)
  })
  const { readPosture } = await import('@/lib/security/vulnPostureSource')
  const observed = await readPosture(NOW)
  expect(observed.summary).toMatchObject({ state: 'ok', counts: { critical: 1, high: 1 } })
  expect(observed.findings.map(f => f.vulnId)).toEqual(['CVE-2', 'CVE-1', 'CVE-3'])
})

it('serves the earlier read while a new one runs, and only for a while', async () => {
  promQuery.mockImplementation(answer)
  const { readPosture } = await import('@/lib/security/vulnPostureSource')
  const first = await readPosture(NOW)
  const calls = promQuery.mock.calls.length
  expect(await readPosture(NOW + 301_000)).toBe(first)
  await vi.waitFor(() => expect(promQuery.mock.calls.length).toBe(calls * 2))
  await vi.waitFor(async () => expect(await readPosture(NOW + 302_000)).not.toBe(first))
  // Prometheus gone for good: after 15 minutes the old answer is not repeated as current.
  promQuery.mockRejectedValue(new Error('timeout'))
  expect((await readPosture(NOW + 301_000 + 16 * 60_000)).summary.state).toBe('unknown')
})

it('does not keep an unknown posture', async () => {
  promQuery.mockRejectedValue(new Error('timeout'))
  const { readPosture } = await import('@/lib/security/vulnPostureSource')
  expect((await readPosture(NOW)).summary.state).toBe('unknown')
  promQuery.mockImplementation(answer)
  expect((await readPosture(NOW + 1000)).summary.state).toBe('ok')
})

it('keeps apart images with different findings and refuses an empty or nameless inventory', async () => {
  const { parseFindingsFile } = await import('@/lib/security/vulnFindingsFile')
  const other = { metadata: { namespace: 'b', labels: { 'trivy-operator.resource.kind': 'Pod', 'trivy-operator.resource.name': 'q', 'trivy-operator.container.name': 'c' } },
    report: { artifact: { repository: 'other' }, vulnerabilities: [cve('CVE-9', 'CRITICAL'), cve('CVE-1', 'HIGH', { title: 'A title' })] } }
  const json = { ...JSON.parse(build([report, report, other])), generatedAt: new Date(NOW).toISOString() }
  expect(json.images).toHaveLength(2)
  const read = parseFindingsFile(gzipSync(JSON.stringify(json)), NOW)!
  expect(read.digestCoverage).toBeNull()
  expect(read.exactScanCoverage).toBeNull()
  const exactScanCoverage = { running: 2, scanned: 2, unknownIdentity: 0, complete: true, cacheAvailable: true,
    oldestReportAt: new Date(NOW - 1000).toISOString(), oldestDatabaseUpdatedAt: new Date(NOW - 2000).toISOString() }
  expect(parseFindingsFile(gzipSync(JSON.stringify({ ...json, exactScanCoverage })), NOW)?.exactScanCoverage).toEqual(exactScanCoverage)
  expect(parseFindingsFile(gzipSync(JSON.stringify({ ...json, exactScanCoverage: { ...exactScanCoverage, scanned: 1 } })), NOW)?.exactScanCoverage).toBeNull()
  expect(parseFindingsFile(gzipSync(JSON.stringify({ ...json, exactScanCoverage: { ...exactScanCoverage, cacheAvailable: false } })), NOW)?.exactScanCoverage).toBeNull()
  expect(parseFindingsFile(gzipSync(JSON.stringify({ ...json, digestCoverage: { running: 3, scanned: 1, unknownDigest: 1, complete: false } })), NOW)?.digestCoverage).toEqual({ running: 3, scanned: 1, unknownDigest: 1, complete: false })
  expect(parseFindingsFile(gzipSync(JSON.stringify({ ...json, digestCoverage: { running: 3, scanned: 1, unknownDigest: 1, complete: true } })), NOW)?.digestCoverage).toBeNull()
  expect(read.rated.map(r => `${r.metric.namespace} ${r.metric.image_repository} ${r.metric.vuln_id} ${r.metric.severity}`))
    .toEqual(['a i CVE-1 High', 'a i CVE-1 High', 'b other CVE-1 High', 'b other CVE-9 Critical'])
  expect(() => build([])).toThrow()
  // Without its container a report cannot be counted as coverage, so one nameless report stops the file.
  for (const missing of Object.keys(report.metadata.labels)) {
    const labels = Object.fromEntries(Object.entries(report.metadata.labels).filter(([k]) => k !== missing))
    expect(() => build([report, { ...report, metadata: { ...report.metadata, name: 'x', labels } }]), missing).toThrow()
  }
})

it('a workload scanned after the file was written is not covered yet, never clean', async () => {
  promQuery.mockImplementation(async (q: string) => q.startsWith('kube_pod_container_info')
    ? [sample({ namespace: 'a', pod: 'p', container: 'c' }), sample({ namespace: 'a', pod: 'later', container: 'c' })] : answer(q))
  const { readPosture } = await import('@/lib/security/vulnPostureSource')
  expect((await readPosture(NOW)).summary).toMatchObject({ state: 'partial', coverage: { running: 2, scanned: 1 } })
})

it.each([
  ['missing', async () => { throw new Error('ENOENT') }],
  ['damaged', async () => Buffer.from('not gzip')],
  ['dated in the future', async () => file(NOW + 3600_000)],
])('a findings file that is %s reads as unknown, never as clean', async (_, read) => {
  promQuery.mockImplementation(answer)
  readFile.mockImplementation(read)
  const { readPosture } = await import('@/lib/security/vulnPostureSource')
  expect((await readPosture(NOW)).summary).toMatchObject({ state: 'unknown', counts: null, reason: 'findings-unavailable' })
})

it('takes what is public from the zone map, not from the older impact index', async () => {
  promQuery.mockImplementation(answer)
  const generatedAt = new Date(NOW).toISOString()
  const impact = JSON.stringify({ generatedAt, architectures: ['arm64'], facts: {}, evidence: {}, epss: {}, exposed: ['old/public'] })
  const readWith = async (zone: string | null, zonesAt = generatedAt) => {
    vi.resetModules()
    readFile.mockImplementation(async (p: string) => {
      if (p.endsWith('vuln-findings.json.gz')) return file()
      if (p.endsWith('vuln-impact.json')) return zone === null ? impact.replace('old/public', 'a/p') : impact
      if (p.endsWith('vuln-zones.json') && zone) return JSON.stringify({ generatedAt: zonesAt, zones: { 'a/Pod/p': zone } })
      throw new Error('ENOENT')
    })
    const { readPosture } = await import('@/lib/security/vulnPostureSource')
    return (await readPosture(NOW)).findings.map(f => f.impact?.exposed)
  }
  expect(await readWith('internet')).toEqual([true, true, true])
  expect(await readWith('vault')).toEqual([false, false, false])
  expect(await readWith(null)).toEqual([true, true, true])
  // The map's age counts from the caller's `now`, not from the wall clock.
  const day = 24 * 3600_000
  expect(await readWith('internet', new Date(NOW - 6 * day).toISOString())).toEqual([true, true, true])
  expect(await readWith('internet', new Date(NOW - 8 * day).toISOString())).toEqual([false, false, false])
})
