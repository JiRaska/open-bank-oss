// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
//
// Machine-readable run evidence for the nightly lane (ADR-0273 Test Intelligence). The JUnit report
// is what the envelope collector reads; the summary is what the job summary and the synthetic
// threshold dimension read. Only step/case names and the harness's own sanitised detail are
// written — never a token, tool payload or account identifier.
import { writeFileSync } from 'node:fs'
import type { CaseResult } from './attacks.ts'
import type { StepResult } from './journey.ts'

export type CaseState = 'passed' | 'failed' | 'skipped'
export interface ReportCase { name: string; state: CaseState; detail: string }

export interface RunSummary {
  schemaVersion: 1
  channel: 'mcp'
  lane: 'journey' | 'attacks'
  mode: string
  passed: number
  failed: number
  /** Coverage the run could not exercise (journey PENDING steps, ACTIVE SKIP, PENDING cases). Never a pass. */
  notCovered: number
  exitCode: number
  /** ACTIVE cases that were SKIPped (attacks lane). The nightly verdict matches them against its
   *  declared per-lane exclusions; any skip not declared there is NOT COVERED. */
  skippedActive?: string[]
}

const xml = (s: string): string => s.replace(/[<>&"']/g, (c) => `&#${c.charCodeAt(0)};`)
const bounded = (s: string): string => (s.length > 300 ? `${s.slice(0, 300)}…` : s)

export function junit(suite: string, cases: ReportCase[]): string {
  const n = (s: CaseState) => cases.filter((c) => c.state === s).length
  const body = cases.map((c) => {
    const open = `    <testcase classname="${xml(suite)}" name="${xml(c.name)}" time="0">`
    if (c.state === 'passed') return `${open}</testcase>`
    const tag = c.state === 'failed' ? 'failure' : 'skipped'
    return `${open}<${tag} message="${xml(bounded(c.detail))}"/></testcase>`
  })
  return [
    '<?xml version="1.0" encoding="UTF-8"?>',
    `<testsuite name="${xml(suite)}" tests="${cases.length}" failures="${n('failed')}" errors="0" skipped="${n('skipped')}" time="0">`,
    ...body,
    '</testsuite>',
    '',
  ].join('\n')
}

export function journeyCases(steps: StepResult[]): ReportCase[] {
  return steps.map((s) => ({ name: s.step, state: s.pending ? 'skipped' : s.ok ? 'passed' : 'failed', detail: s.detail }))
}

/** ACTIVE PASS → passed, ACTIVE FAIL → failed; everything else (SKIP, any PENDING outcome) → skipped. */
export const skippedActive = (results: CaseResult[]): string[] =>
  results.filter((r) => r.status === 'ACTIVE' && r.outcome === 'SKIP').map((r) => r.id)

export function attackCases(results: CaseResult[]): ReportCase[] {
  return results.map((r) => ({
    name: r.id,
    state: r.status === 'ACTIVE' && r.outcome === 'PASS' ? 'passed' : r.status === 'ACTIVE' && r.outcome === 'FAIL' ? 'failed' : 'skipped',
    detail: `${r.outcome}${r.detail ? `: ${r.detail}` : ''}`,
  }))
}

export function summarise(lane: RunSummary['lane'], mode: string, cases: ReportCase[], exitCode: number): RunSummary {
  const n = (s: CaseState) => cases.filter((c) => c.state === s).length
  return { schemaVersion: 1, channel: 'mcp', lane, mode, passed: n('passed'), failed: n('failed'), notCovered: n('skipped'), exitCode }
}

export function writeReports(o: { junitFile?: string; summaryFile?: string; suite: string; summary: RunSummary; cases: ReportCase[] }): void {
  if (o.junitFile) writeFileSync(o.junitFile, junit(o.suite, o.cases))
  if (o.summaryFile) writeFileSync(o.summaryFile, `${JSON.stringify(o.summary)}\n`)
}
