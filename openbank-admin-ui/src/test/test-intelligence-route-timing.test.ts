// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { mkdtempSync, rmSync, writeFileSync } from 'fs'
import { tmpdir } from 'os'
import path from 'path'

const { commitRead, commitReadState } = vi.hoisted(() => ({
  commitRead: vi.fn(),
  commitReadState: { active: false },
}))

vi.mock('server-only', () => ({}))
vi.mock('@/lib/evidence/commitEvidence', () => ({
  createCommitEvidenceReader: () => ({ read: commitRead }),
}))
vi.mock('@/lib/evidence/overlay', async importOriginal => {
  const actual = await importOriginal<typeof import('@/lib/evidence/overlay')>()
  return {
    ...actual,
    overlayRunningEvidence: async (
      report: Parameters<typeof actual.overlayRunningEvidence>[0],
      _running: Parameters<typeof actual.overlayRunningEvidence>[1],
      read: Parameters<typeof actual.overlayRunningEvidence>[2],
    ) => {
      commitReadState.active = true
      try {
        await read('openbank-ledger-service', 'abcdef1')
      } finally {
        commitReadState.active = false
      }
      return report
    },
  }
})

const dirs: string[] = []
afterEach(() => {
  delete process.env.OPENBANK_TEST_INTELLIGENCE
  delete process.env.OPENBANK_TEST_INTELLIGENCE_TIMING
  commitRead.mockReset()
  commitReadState.active = false
  vi.restoreAllMocks()
  dirs.splice(0).forEach(dir => rmSync(dir, { recursive: true, force: true }))
})

describe('GET /api/test-intelligence commit-read timing', () => {
  it('does not read the clock in the commit-read wrapper when timing is disabled', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-disabled-timing-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1,
      collectedAt: '2026-08-22T00:00:00.000Z',
      components: [{
        component: 'openbank-ledger-service', released: true, moneyPath: true,
        evidence: [], coverage: { state: 'not-run' },
      }],
      contracts: [], mutations: [], performance: [], syntheticJourneys: [],
      clientExperiences: [], history: [], runHistory: [], testCases: [],
      totals: {
        components: 1, componentsWithExecutionEvidence: 0, moneyPathComponents: 1,
        failingEvidence: 0, missingEvidence: 1, staleEvidence: 0,
      },
      warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    delete process.env.OPENBANK_TEST_INTELLIGENCE_TIMING
    commitRead.mockResolvedValue({ status: 'disabled' })
    vi.spyOn(Date, 'now').mockImplementation(() => {
      if (commitReadState.active) throw new Error('disabled commit read consulted the clock')
      return 1_000
    })

    const { GET } = await import('@/app/api/test-intelligence/route')
    const response = await GET(new Request('http://admin.test/api/test-intelligence'))

    expect(response.status).toBe(200)
    expect(commitRead).toHaveBeenCalledWith('openbank-ledger-service', 'abcdef1')
  })
})
