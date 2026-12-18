// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { beforeEach, expect, it, vi } from 'vitest'

const promQuery = vi.hoisted(() => vi.fn())
vi.mock('@/lib/live-platform-versions', () => ({ promQuery }))

const NOW = Date.parse('2026-12-18T16:00:00Z')
const sample = (metric: Record<string, string>, value = 1) => ({ metric, value })
const w = { namespace: 'a', resource_kind: 'Pod', resource_name: 'p' }
const answer = async (q: string) =>
  q.startsWith('up') ? [sample({})]
    : q.includes('timestamp(up') ? [sample({}, NOW / 1000)]
      : q.startsWith('max by (vuln_id, vuln_title)') ? [sample({ vuln_id: 'CVE-1', vuln_title: 'A title' })]
        : q.startsWith('max by (vuln_id, vuln_score') ? [sample({ ...w, vuln_id: 'CVE-2', severity: 'Unknown', vuln_score: '9.8', image_repository: 'i' }), sample({ ...w, vuln_id: 'CVE-3', severity: 'Unknown', image_repository: 'i' })]
        : q.startsWith('max by') ? [sample({ ...w, vuln_id: 'CVE-1', severity: 'High', image_repository: 'i' })]
          : q.startsWith('count by (namespace') ? [sample({ ...w, container_name: 'c' })]
            : q.startsWith('kube_pod_container_info') ? [sample({ namespace: 'a', pod: 'p', container: 'c' })]
              : q.startsWith('kube_') ? [] : [sample({}, 1)]

beforeEach(() => { vi.resetModules(); promQuery.mockReset(); vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline'))) })

it('shares one read for five minutes and carries the title', async () => {
  promQuery.mockImplementation(answer)
  const { readPosture } = await import('@/lib/security/vulnPostureSource')
  const [a, b] = await Promise.all([readPosture(NOW), readPosture(NOW + 1000)])
  const calls = promQuery.mock.calls.length
  expect(a).toBe(b)
  expect(a.summary).toMatchObject({ state: 'ok', counts: { critical: 1, high: 1 }, unrated: 1 })
  expect(a.findings.map(f => [f.vulnId, f.title])).toEqual([['CVE-2', null], ['CVE-1', 'A title']])
  expect(await readPosture(NOW + 299_000)).toBe(a)
  expect(promQuery.mock.calls.length).toBe(calls)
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
