// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync, promises as fs } from 'node:fs'
import { PERMISSIONS, ROLES, hasPermission, pathAllowedByRoles } from '@/lib/auth/roles'

const auth = vi.hoisted(() => vi.fn())
vi.mock('@/auth', () => ({ auth }))
vi.mock('@/lib/security/vulnPostureSource', () => ({
  readPosture: async () => ({ summary: { state: 'ok', counts: { critical: 3, high: 0, medium: 0 } }, findings: [], impactAt: null, zones: { internet: { critical: 2 } } }),
}))

const as = (...roles: string[]) => auth.mockResolvedValue({ user: { roles } })
beforeEach(() => auth.mockReset())

describe('vulns:detail', () => {
  it('belongs to the roles that operate the estate, never to demo', () => {
    expect([...PERMISSIONS['vulns:detail']].sort()).toEqual([ROLES.ADMIN, ROLES.OPERATOR].sort())
  })

  it.each([[ROLES.DEMO], [ROLES.VIEWER], [ROLES.COMPLIANCE]])('%s gets totals only', async role => {
    as(role)
    const summary = await (await (await import('@/app/api/security/vulns/summary/route')).GET()).json()
    expect(summary.counts.critical).toBe(3)
    expect(summary).not.toHaveProperty('zones')
    expect((await (await import('@/app/api/security/vulns/findings/route')).GET()).status).toBe(403)
    for (const path of ['/security/vulnerabilities', '/api/security/vulns/findings', '/api/security/vulns/notes']) expect(pathAllowedByRoles(path, [role])).toBe(false)
  })

  it('the badge links to the detail only for a role that may open it', () => {
    expect(readFileSync('src/components/layout/Header.tsx', 'utf8')).toContain("canOpenDetail={hasPermission(roles, 'vulns:detail')}")
  })

  it('an operator gets zones and findings', async () => {
    as(ROLES.OPERATOR)
    expect(await (await (await import('@/app/api/security/vulns/summary/route')).GET()).json()).toHaveProperty('zones')
    expect((await (await import('@/app/api/security/vulns/findings/route')).GET()).status).toBe(200)
    expect(hasPermission([ROLES.OPERATOR], 'vulns:detail') && pathAllowedByRoles('/security/vulnerabilities', [ROLES.OPERATOR])).toBe(true)
  })
})

it('reads sanitized remediation aggregates only after detail authorization', async () => {
  const { CLOCKS } = await import('@/lib/security/remediationMetrics')
  const empty = { sampleCount: 0, missingCount: 1, medianSeconds: null, p95Seconds: null, maxSeconds: null }
  const clockWindow = Object.fromEntries(CLOCKS.map(clock => [clock, empty]))
  const readFile = vi.spyOn(fs, 'readFile').mockResolvedValue(JSON.stringify({ observedAt: new Date().toISOString(),
    '30d': clockWindow, '90d': clockWindow, scope: ['private'] }))
  try {
    const { GET } = await import('@/app/api/security/vulns/findings/route')
    as(ROLES.DEMO)
    expect((await GET()).status).toBe(403)
    expect(readFile).not.toHaveBeenCalled()
    as(ROLES.OPERATOR)
    const result = await (await GET()).json()
    expect(result.remediation['30d'].mitigate).toEqual(empty)
    expect(result.remediation.scope).toBeUndefined()
    expect(readFile).toHaveBeenCalledWith('/config/infra-vulns/remediation-metrics.json', 'utf8')
  } finally { readFile.mockRestore() }
})
