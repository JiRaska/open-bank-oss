// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  assembleTimingEnabled, createAssembleTiming, noopAssembleTiming,
} from '@/lib/evidence/assembleTiming'

describe('test-intelligence cold-assemble timing (#15004)', () => {
  afterEach(() => {
    delete process.env.OPENBANK_TEST_INTELLIGENCE_TIMING
    vi.restoreAllMocks()
  })

  it('is a no-op unless OPENBANK_TEST_INTELLIGENCE_TIMING is 1 or true', () => {
    expect(assembleTimingEnabled()).toBe(false)
    process.env.OPENBANK_TEST_INTELLIGENCE_TIMING = '1'
    expect(assembleTimingEnabled()).toBe(true)
    process.env.OPENBANK_TEST_INTELLIGENCE_TIMING = 'true'
    expect(assembleTimingEnabled()).toBe(true)
    process.env.OPENBANK_TEST_INTELLIGENCE_TIMING = 'yes'
    expect(assembleTimingEnabled()).toBe(false)
  })

  it('noop timing preserves return values and emits no log line', async () => {
    const log = vi.spyOn(console, 'info').mockImplementation(() => {})
    await expect(noopAssembleTiming.span('read', async () => 'value')).resolves.toBe('value')
    expect(noopAssembleTiming.measure('parse', () => 42)).toBe(42)
    noopAssembleTiming.record('caller-measured', 5)
    noopAssembleTiming.finish({ extra: 'ignored' })
    expect(log).not.toHaveBeenCalled()
  })

  it('records every span, sorts slowest first, and reports totalMs with extras', async () => {
    const lines: string[] = []
    let clock = 1_000
    const timing = createAssembleTiming({ now: () => clock, log: line => lines.push(line) })
    await timing.span('fast', async () => { clock += 5 })
    await timing.span('slow', async () => { clock += 50 })
    timing.record('caller-measured', 30)
    timing.measure('sync-step', () => { clock += 10 })
    timing.finish({ datasetStatus: 'ready' })
    expect(lines).toHaveLength(1)
    const line = JSON.parse(lines[0])
    expect(line.event).toBe('test-intelligence.cold-assemble')
    expect(line.totalMs).toBe(65)
    expect(line.datasetStatus).toBe('ready')
    expect(line.spans.map((span: { name: string }) => span.name)).toEqual(['slow', 'caller-measured', 'sync-step', 'fast'])
  })

  it('records the span even when the read throws, and still logs on finish', async () => {
    const lines: string[] = []
    const timing = createAssembleTiming({ log: line => lines.push(line) })
    await expect(timing.span('failing-read', async () => { throw new Error('boom') })).rejects.toThrow('boom')
    timing.finish()
    const line = JSON.parse(lines[0])
    expect(line.spans.map((span: { name: string }) => span.name)).toEqual(['failing-read'])
  })
})