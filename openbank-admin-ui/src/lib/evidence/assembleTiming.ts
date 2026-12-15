// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

/**
 * Cold-assemble timing for `GET /api/test-intelligence` (#15004).
 *
 * The 9–16 s cold load must be ATTRIBUTED before it is optimized: which upstream read
 * dominates — the published-snapshot fetch, the bundled-report file read / JSON parse,
 * the Kubernetes discovery, the per-component commit-evidence store fan-out, the
 * Prometheus/Tempo live queries, or the AI-governance snapshot. This module collects
 * per-read durations for one assemble and logs them as a single JSON line, slowest span
 * first, so a cold pod log answers "where did the 15 s go" in one grep.
 *
 * Gated by `OPENBANK_TEST_INTELLIGENCE_TIMING=1` (or `true`). OFF by default: when the
 * flag is unset every call site runs through `noopAssembleTiming`, which skips the clock
 * reads and the log line entirely, so production without the flag pays one boolean check
 * per assemble and nothing more. Set the flag on a cold pod (or in a sandbox deploy),
 * hit `/api/test-intelligence` once, and read the emitted line.
 *
 * The emitted line is diagnostics, never response data: no component content, no query
 * parameters, no tokens — span names identify the READ, not the data.
 */
export interface AssembleTimingSpan {
  name: string
  /** Wall-clock ms of this read. */
  ms: number
  /** Optional classifier, e.g. a store-read result status. */
  detail?: string
}

export interface AssembleTiming {
  /** Time an async read; the span records even when `run` throws. */
  span<T>(name: string, run: () => Promise<T>, detail?: string): Promise<T>
  /** Time a synchronous read; the span records even when `run` throws. */
  measure<T>(name: string, run: () => T, detail?: string): T
  /** Attach a duration measured by the caller (e.g. aggregated per-item reads). */
  record(name: string, ms: number, detail?: string): void
  /** Log the collected spans, slowest first, with `totalMs` for the whole assemble. */
  finish(extra?: Record<string, unknown>): void
}

const nowMs = () => Date.now()

/** True when per-read timing is enabled (`OPENBANK_TEST_INTELLIGENCE_TIMING=1|true`). */
export function assembleTimingEnabled(): boolean {
  const flag = process.env.OPENBANK_TEST_INTELLIGENCE_TIMING
  return flag === '1' || flag === 'true'
}

export function createAssembleTiming(opts: { now?: () => number; log?: (line: string) => void } = {}): AssembleTiming {
  const now = opts.now ?? nowMs
  const log = opts.log ?? ((line: string) => console.info(line))
  const startedAt = now()
  const spans: AssembleTimingSpan[] = []
  const finish = (extra: Record<string, unknown> = {}) => {
    const totalMs = now() - startedAt
    const bySlowest = [...spans].sort((a, b) => b.ms - a.ms)
    log(JSON.stringify({ event: 'test-intelligence.cold-assemble', totalMs, spans: bySlowest, ...extra }))
  }
  return {
    async span(name, run, detail) {
      const start = now()
      try {
        return await run()
      } finally {
        spans.push({ name, ms: now() - start, detail })
      }
    },
    measure(name, run, detail) {
      const start = now()
      try {
        return run()
      } finally {
        spans.push({ name, ms: now() - start, detail })
      }
    },
    record(name, ms, detail) {
      spans.push({ name, ms, detail })
    },
    finish,
  }
}

/**
 * Default when the flag is unset: identical call shape, zero overhead — no clock reads,
 * no retained spans, no log line.
 */
export const noopAssembleTiming: AssembleTiming = {
  async span(_name, run) { return run() },
  measure(_name, run) { return run() },
  record() { /* intentionally empty */ },
  finish() { /* intentionally empty */ },
}