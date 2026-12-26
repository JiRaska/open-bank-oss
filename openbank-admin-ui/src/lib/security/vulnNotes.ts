// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D4: what the vuln-intel-watcher recorded, as the reviewer sees it. The parser is strict:
// an answer it does not recognise is `unavailable`, never an empty list of notes.

export type VulnNote = {
  vulnId: string
  recordUrl: string | null
  affectedImages: string[]
  summary: string | null
  mitigation: string | null
  modelId: string | null
  recordedAt: string
}
/** Only `ok` looked up every candidate: in no other state does an empty list mean "nothing found". */
export type NotesState = 'ok' | 'disabled' | 'never-ran' | 'partial' | 'degraded' | 'stale' | 'unavailable'
export type VulnNotes = { state: NotesState; lastRunAt: string | null; reason: string | null; notes: VulnNote[] }

/** The agent runs once a day; one missed run plus slack is stale. */
const STALE_MS = 26 * 3_600_000
const CLOCK_SKEW_MS = 300_000
export const NOTES_UNAVAILABLE: VulnNotes = { state: 'unavailable', lastRunAt: null, reason: null, notes: [] }

/** The public page of the record the agent read. An address from any other source gives no link. */
const RECORD_PAGES = [
  { api: 'https://api.osv.dev/v1/vulns/', page: 'https://osv.dev/vulnerability/' },
  { api: 'https://cveawg.mitre.org/api/cve/', page: 'https://www.cve.org/CVERecord?id=' },
]
function recordPage(url: string | null, vulnId: string): string | null {
  const source = RECORD_PAGES.find(s => url === s.api + vulnId)
  return source ? source.page + encodeURIComponent(vulnId) : null
}

const isObject = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const text = (v: unknown): string | null => (typeof v === 'string' && v.trim() ? v : null)
const isTime = (v: unknown): v is string => typeof v === 'string' && Number.isFinite(Date.parse(v))

function parseNote(v: unknown): VulnNote | null {
  if (!isObject(v) || !text(v.vulnId) || !isTime(v.recordedAt)) return null
  return {
    vulnId: v.vulnId as string,
    recordUrl: recordPage(text(v.advisoryUrl), v.vulnId as string),
    affectedImages: Array.isArray(v.affectedImages) ? v.affectedImages.filter((i): i is string => typeof i === 'string') : [],
    summary: text(v.summary), mitigation: text(v.mitigation), modelId: text(v.modelId), recordedAt: v.recordedAt,
  }
}

export function parseVulnNotes(body: unknown, now = Date.now()): VulnNotes {
  if (!isObject(body) || typeof body.enabled !== 'boolean' || !Array.isArray(body.findings)) return NOTES_UNAVAILABLE
  const notes = body.findings.map(parseNote)
  if (notes.some(n => n === null)) return NOTES_UNAVAILABLE
  const run = isObject(body.lastRun) && isTime(body.lastRun.startedAt) ? body.lastRun : null
  const lastRunAt = run ? run.startedAt as string : null
  const age = lastRunAt ? now - Date.parse(lastRunAt) : 0
  const state: NotesState = !body.enabled ? 'disabled'
    : !run ? 'never-ran'
    : age > STALE_MS || age < -CLOCK_SKEW_MS ? 'stale'
    : run.outcome === 'SUCCEEDED' ? 'ok' : run.outcome === 'PARTIAL' ? 'partial' : 'degraded'
  return { state, lastRunAt, reason: run ? text(run.reason) : null, notes: notes as VulnNote[] }
}
