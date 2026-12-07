// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest'
import { createRunProjection } from '@/lib/test-intelligence-run-projection.mjs'

// #16617 layer 8: the nightly MCP journeys lane stamps its synthetic evidence `channel: 'mcp'`.
// The projection keeps that dimension, drops any other value, and still refuses to let a
// "passed" lane with no evaluated checks read as a pass.
const envelope = (item: Record<string, unknown>) => ({
  schemaVersion: 1,
  run: { id: '7', attempt: 1, commit: 'a'.repeat(40), branch: 'main', workflow: 'MCP journeys nightly',
    url: 'https://github.com/JiRaska/open-bank-oss/actions/runs/7', observedAt: '2026-12-02T03:00:00Z' },
  component: 'openbank-platform', suites: [], coverage: null, testInfrastructure: { declared: [], observed: [] },
  specializedEvidence: [{ kind: 'synthetic', source: 'journey:mcp-customer-read', detail: 'd', ...item }],
})

const project = (item: Record<string, unknown>) =>
  createRunProjection({ collectedAt: new Date('2026-12-02T04:00:00Z'), staleAfterMs: 86_400_000 })
    .projectRunEnvelope(envelope(item), 'openbank-platform')?.evidence[0]

describe('MCP channel synthetic evidence', () => {
  it('keeps the mcp channel and a threshold-backed pass', () => {
    expect(project({ state: 'passed', channel: 'mcp', thresholdResults: { evaluated: 5, breached: 0 } }))
      .toMatchObject({ kind: 'synthetic', state: 'passed', channel: 'mcp' })
  })

  it('drops an unknown channel value', () => {
    expect(project({ state: 'passed', channel: 'web', thresholdResults: { evaluated: 1, breached: 0 } })).not.toHaveProperty('channel')
  })

  it('never shows a not-configured or blocked MCP lane as passed', () => {
    expect(project({ state: 'not-run', channel: 'mcp' })?.state).toBe('not-run')
    expect(project({ state: 'blocked', channel: 'mcp', thresholdResults: { evaluated: 3, breached: 0 } })?.state).toBe('blocked')
    expect(project({ state: 'passed', channel: 'mcp' })?.state).toBe('unknown')
  })
})
