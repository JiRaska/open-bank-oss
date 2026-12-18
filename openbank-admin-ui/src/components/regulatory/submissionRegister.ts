// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { z } from 'zod'
import { svcUrl } from '@/lib/services/bff'

/*
 * The regulatory-reporting officer's register: every filing the bank made or is preparing, across
 * the services that own them, as one history the officer can filter, page, open, audit and
 * download. Nothing here derives a regulatory figure or a lifecycle state — every value is the
 * owning service's, shown verbatim (ADR-0367 D2). Where a source cannot answer (403, 503, down),
 * the register says so for that source instead of showing an empty, reassuring list.
 */

export type RegisterSource = 'statutory' | 'finrep' | 'aml' | 'withholding'

export const REGISTER_SOURCES: { id: RegisterSource; label: { cs: string; en: string }; service: string; regulator: { cs: string; en: string } }[] = [
  { id: 'statutory', label: { cs: 'Statutární výkazy (ČNB, CEÚ, GSFT, CRS/FATCA)', en: 'Statutory returns (CNB, CEU, GSFT, CRS/FATCA)' }, service: 'tax-reporting-service', regulator: { cs: 'ČNB · GSFT · FS', en: 'Czech National Bank · GSFT · Financial Administration' } },
  { id: 'finrep', label: { cs: 'FINREP / COREP', en: 'FINREP / COREP' }, service: 'finrep-service', regulator: { cs: 'ČNB (EBA)', en: 'Czech National Bank (EBA)' } },
  { id: 'aml', label: { cs: 'Oznámení podezřelých obchodů (FAÚ)', en: 'Suspicious transaction reports (FAU)' }, service: 'aml-service', regulator: { cs: 'FAÚ', en: 'Financial Analytical Office' } },
  { id: 'withholding', label: { cs: 'Vyúčtování srážkové daně §38d', en: 'Withholding tax return §38d' }, service: 'tax-reporting-service', regulator: { cs: 'FS', en: 'Financial Administration' } },
]

/** Lifecycle stages common to every source, so one filter means the same thing everywhere. */
export type Stage = 'PREPARING' | 'AWAITING_APPROVAL' | 'APPROVED' | 'FILED' | 'ACCEPTED' | 'REJECTED' | 'UNCERTAIN' | 'WITHDRAWN'

const STAGE_BY_STATUS: Record<RegisterSource, Record<string, Stage>> = {
  statutory: { ASSEMBLED: 'AWAITING_APPROVAL', APPROVED: 'APPROVED', SUBMITTED: 'FILED', ACKNOWLEDGED: 'ACCEPTED', REJECTED: 'REJECTED' },
  finrep: {
    DRAFT: 'PREPARING', VALIDATION_FAILED: 'PREPARING', PACKAGED: 'AWAITING_APPROVAL', APPROVED: 'APPROVED', SUBMITTING: 'UNCERTAIN',
    OUTCOME_UNKNOWN: 'UNCERTAIN', SUBMITTED: 'FILED', ACKNOWLEDGED: 'ACCEPTED', REJECTED: 'REJECTED',
  },
  aml: { DRAFT: 'AWAITING_APPROVAL', APPROVED: 'APPROVED', FILED: 'FILED', WITHDRAWN: 'WITHDRAWN' },
  withholding: { OPEN: 'PREPARING', ASSEMBLED: 'AWAITING_APPROVAL', APPROVED: 'APPROVED', FILED: 'FILED' },
}

/** Which native statuses a stage selects in a source; a stage a source does not have selects nothing. */
export function statusesFor(source: RegisterSource, stages: Stage[]): string[] {
  const map = STAGE_BY_STATUS[source]
  return Object.keys(map).filter(status => stages.includes(map[status]))
}

export function stageOf(source: RegisterSource, status: string): Stage | null {
  return STAGE_BY_STATUS[source][status] ?? null
}

export type RegisterEntry = {
  source: RegisterSource
  id: string
  /** Return code / template id / report kind. */
  code: string
  /** Statutory returns only: the two halves of `code`, for display. */
  catalogue?: { id: string; returnCode: string }
  subject: string
  period: string
  revision: number | null
  status: string
  stage: Stage | null
  dueDate: string | null
  preparedBy: string | null
  preparedAt: string | null
  approvedBy: string | null
  reference: string | null
  answer: string | null
  hash: string | null
  /** For sources whose actor columns ARE the audit trail (AML, §38d): read off the row, never inferred. */
  rowEvents?: TimelineEvent[]
}

export type RegisterFilter = { stages: Stage[]; periodFrom: string; periodTo: string; code: string }

export const EMPTY_FILTER: RegisterFilter = { stages: [], periodFrom: '', periodTo: '', code: '' }

export type Failure = { ok: false; status: number; message: string | null }
export type RegisterPage = { ok: true; entries: RegisterEntry[]; nextCursor: string | null; complete: boolean } | Failure

const statutorySchema = z.object({
  id: z.string(),
  catalogueId: z.string(),
  returnCode: z.string(),
  entityId: z.string(),
  period: z.string(),
  revision: z.number().int(),
  status: z.string(),
  dueDate: z.string(),
  contentHash: z.string().optional(),
  assembledBy: z.string().optional(),
  assembledAt: z.string().optional(),
  approvedBy: z.string().nullable().optional(),
  submissionReference: z.string().nullable().optional(),
  acknowledgement: z.string().nullable().optional(),
})

const finrepSchema = z.object({
  id: z.string(),
  templateId: z.string(),
  referencePeriod: z.string(),
  revision: z.number().int(),
  state: z.string(),
  createdBy: z.string(),
  createdAt: z.string(),
  packageHash: z.string().nullable().optional(),
  packagedBy: z.string().nullable().optional(),
  approvedBy: z.string().nullable().optional(),
  transportReference: z.string().nullable().optional(),
  acknowledgementReference: z.string().nullable().optional(),
  acknowledgementMessage: z.string().nullable().optional(),
})

const amlSchema = z.object({
  reportId: z.string(),
  partyId: z.string(),
  state: z.string(),
  draftedBy: z.string().nullable().optional(),
  draftedAt: z.string().nullable().optional(),
  approvedBy: z.string().nullable().optional(),
  approvedAt: z.string().nullable().optional(),
  filingReference: z.string().nullable().optional(),
  filedAt: z.string().nullable().optional(),
  filingRecordedBy: z.string().nullable().optional(),
  filingRecordedAt: z.string().nullable().optional(),
  filingReceiptSha256: z.string().nullable().optional(),
  withdrawnBy: z.string().nullable().optional(),
  withdrawnAt: z.string().nullable().optional(),
  outcome: z.string().nullable().optional(),
})

const withholdingSchema = z.object({
  id: z.string(),
  period: z.string(),
  status: z.string(),
  dueDate: z.string(),
  // The service writes a BigDecimal as a JSON number; its openapi.yaml says string. Accept both.
  totalTaxAmount: z.union([z.number(), z.string()]).transform(String),
  currency: z.string(),
  assembledAt: z.string().nullable().optional(),
  assembledBy: z.string().nullable().optional(),
  approvedAt: z.string().nullable().optional(),
  approvedBy: z.string().nullable().optional(),
  approvedHash: z.string().nullable().optional(),
  filedAt: z.string().nullable().optional(),
  filedBy: z.string().nullable().optional(),
  filingReference: z.string().nullable().optional(),
})

const pageOf = <T extends z.ZodTypeAny>(item: T) => z.object({
  data: z.array(item),
  pagination: z.object({ hasNextPage: z.boolean(), nextCursor: z.string().nullish() }),
})

const PAGE = 50
/** Sources with no server-side paging are read whole, capped; the cap is shown, never hidden. */
const UNPAGED_CAP = 500

const url = (source: RegisterSource, path: string, query?: Record<string, string>) =>
  svcUrl(REGISTER_SOURCES.find(s => s.id === source)!.service, path, query)

async function failure(res: Response): Promise<Failure> {
  const body = await res.json().catch(() => null) as { error?: unknown; message?: unknown } | null
  const message = typeof body?.message === 'string' ? body.message : typeof body?.error === 'string' ? body.error : null
  return { ok: false, status: res.status, message }
}

async function getParsed<T>(href: string, schema: z.ZodType<T, unknown>): Promise<{ ok: true; data: T } | Failure> {
  try {
    const res = await fetch(href, { cache: 'no-store' })
    if (!res.ok) return failure(res)
    const parsed = schema.safeParse(await res.json())
    return parsed.success ? { ok: true, data: parsed.data } : { ok: false, status: 502, message: 'unexpected response shape' }
  } catch {
    return { ok: false, status: 0, message: null }
  }
}

/** Builds a query, dropping empty values, with repeated status keys collapsed to one comma list. */
function query(entries: Record<string, string | string[] | null | undefined>): Record<string, string> {
  const out: Record<string, string> = {}
  for (const [k, v] of Object.entries(entries)) {
    const value = Array.isArray(v) ? v.join(',') : v
    if (value) out[k] = value
  }
  return out
}

/** A stage filter that selects no native status in this source matches nothing — never "everything". */
function impossible(source: RegisterSource, filter: RegisterFilter): boolean {
  return filter.stages.length > 0 && statusesFor(source, filter.stages).length === 0
}

const inPeriod = (period: string, filter: RegisterFilter) =>
  (!filter.periodFrom || period >= filter.periodFrom) && (!filter.periodTo || period <= filter.periodTo)

export async function loadRegisterPage(source: RegisterSource, filter: RegisterFilter, cursor: string | null, pageSize = PAGE): Promise<RegisterPage> {
  if (impossible(source, filter)) return { ok: true, entries: [], nextCursor: null, complete: true }
  const statuses = statusesFor(source, filter.stages)
  switch (source) {
    case 'statutory': {
      const res = await getParsed(url(source, '/api/v1/statutory-returns/history', query({
        returnCode: filter.code, status: statuses, periodFrom: filter.periodFrom, periodTo: filter.periodTo,
        limit: String(pageSize), cursor,
      })), pageOf(statutorySchema))
      if (!res.ok) return res
      return { ok: true, entries: res.data.data.map(fromStatutory), nextCursor: res.data.pagination.nextCursor ?? null, complete: true }
    }
    case 'finrep': {
      const res = await getParsed(url(source, '/api/v1/finrep/submissions/history', query({
        templateId: filter.code, state: statuses, periodFrom: filter.periodFrom, periodTo: filter.periodTo,
        limit: String(pageSize), cursor,
      })), pageOf(finrepSchema))
      if (!res.ok) return res
      return { ok: true, entries: res.data.data.map(fromFinrep), nextCursor: res.data.pagination.nextCursor ?? null, complete: true }
    }
    case 'aml': {
      // The AML API filters by ONE state; several stages are fetched per state and merged.
      const states = statuses.length ? statuses : [null]
      const pages = await Promise.all(states.map(state =>
        getParsed(url(source, '/api/v1/aml/reports', query({ state, limit: String(UNPAGED_CAP) })), z.array(amlSchema))))
      const failed = pages.find(p => !p.ok)
      if (failed && !failed.ok) return failed
      const rows = pages.flatMap(p => (p.ok ? p.data : []))
      const entries = rows.map(fromAml).filter(e => inPeriod(e.period, filter))
        .sort((a, b) => (b.preparedAt ?? '').localeCompare(a.preparedAt ?? ''))
      return { ok: true, entries, nextCursor: null, complete: pages.every(p => p.ok && p.data.length < UNPAGED_CAP) }
    }
    case 'withholding': {
      const res = await getParsed(url(source, '/api/v1/tax/filings'), z.array(withholdingSchema))
      if (!res.ok) return res
      const entries = res.data.map(fromWithholding)
        .filter(e => !statuses.length || statuses.includes(e.status))
        .filter(e => inPeriod(e.period, filter))
      return { ok: true, entries, nextCursor: null, complete: true }
    }
  }
}

function fromStatutory(r: z.infer<typeof statutorySchema>): RegisterEntry {
  return {
    source: 'statutory', id: r.id, code: `${r.catalogueId} · ${r.returnCode}`,
    catalogue: { id: r.catalogueId, returnCode: r.returnCode }, subject: r.entityId, period: r.period,
    revision: r.revision, status: r.status, stage: stageOf('statutory', r.status), dueDate: r.dueDate,
    preparedBy: r.assembledBy ?? null, preparedAt: r.assembledAt ?? null, approvedBy: r.approvedBy ?? null,
    reference: r.submissionReference ?? null, answer: r.acknowledgement ?? null, hash: r.contentHash ?? null,
  }
}

function fromFinrep(r: z.infer<typeof finrepSchema>): RegisterEntry {
  return {
    source: 'finrep', id: r.id, code: r.templateId, subject: 'bank', period: r.referencePeriod, revision: r.revision,
    status: r.state, stage: stageOf('finrep', r.state), dueDate: null, preparedBy: r.packagedBy ?? r.createdBy,
    preparedAt: r.createdAt, approvedBy: r.approvedBy ?? null, reference: r.transportReference ?? null,
    answer: [r.acknowledgementReference, r.acknowledgementMessage].filter(Boolean).join(' · ') || null, hash: r.packageHash ?? null,
  }
}

function fromAml(r: z.infer<typeof amlSchema>): RegisterEntry {
  return {
    source: 'aml', id: r.reportId, code: 'STR', subject: r.partyId, period: (r.draftedAt ?? '').slice(0, 10),
    revision: null, status: r.state, stage: stageOf('aml', r.state), dueDate: null, preparedBy: r.draftedBy ?? null,
    preparedAt: r.draftedAt ?? null, approvedBy: r.approvedBy ?? null, reference: r.filingReference ?? null,
    // The FAU receipt hash is the evidence behind FILED; there is no artefact to download here.
    answer: r.outcome ?? null, hash: r.filingReceiptSha256 ?? null,
    rowEvents: events([
      ['DRAFTED', r.draftedBy, r.draftedAt, null],
      ['APPROVED', r.approvedBy, r.approvedAt, null],
      ['FILED', r.filingRecordedBy, r.filedAt ?? r.filingRecordedAt, r.filingReference ?? null],
      ['WITHDRAWN', r.withdrawnBy, r.withdrawnAt, r.outcome ?? null],
    ]),
  }
}

function fromWithholding(r: z.infer<typeof withholdingSchema>): RegisterEntry {
  return {
    source: 'withholding', id: r.id, code: '§38d', subject: `${r.totalTaxAmount} ${r.currency}`, period: r.period,
    revision: null, status: r.status, stage: stageOf('withholding', r.status), dueDate: r.dueDate,
    preparedBy: r.assembledBy ?? null, preparedAt: r.assembledAt ?? null, approvedBy: r.approvedBy ?? null,
    reference: r.filingReference ?? null, answer: null, hash: r.approvedHash ?? null,
    rowEvents: events([
      ['ASSEMBLED', r.assembledBy, r.assembledAt, `${r.totalTaxAmount} ${r.currency}`],
      ['APPROVED', r.approvedBy, r.approvedAt, r.approvedHash ?? null],
      ['FILED', r.filedBy, r.filedAt, r.filingReference ?? null],
    ]),
  }
}

/** A step exists only when the row records when it happened. */
function events(steps: [string, string | null | undefined, string | null | undefined, string | null][]): TimelineEvent[] {
  return steps
    .filter(([, , at]) => Boolean(at))
    .map(([kind, actor, at, detail]) => ({ kind, actor: actor ?? null, at: at as string, detail }))
    .sort((a, b) => a.at.localeCompare(b.at))
}

export type TimelineEvent = { kind: string; actor: string | null; at: string; detail: string | null }

const eventSchema = z.object({ kind: z.string(), actor: z.string().nullable().optional(), at: z.string(), detail: z.string().nullable().optional() })

/** The audit trail: statutory returns and FINREP serve their own; AML and §38d carry it on the row. */
export async function loadTimeline(entry: RegisterEntry): Promise<{ ok: true; events: TimelineEvent[] } | Failure> {
  if (entry.source === 'aml' || entry.source === 'withholding') return { ok: true, events: entry.rowEvents ?? [] }
  const path = entry.source === 'statutory'
    ? `/api/v1/statutory-returns/${entry.id}/timeline`
    : `/api/v1/finrep/submissions/${entry.id}/timeline`
  const res = await getParsed(url(entry.source, path), z.array(eventSchema))
  if (!res.ok) return res
  return { ok: true, events: res.data.map(e => ({ kind: e.kind, actor: e.actor ?? null, at: e.at, detail: e.detail ?? null })) }
}

/** Every revision of the same statutory return and period — the correction chain. */
export async function loadRevisions(entry: RegisterEntry): Promise<{ ok: true; revisions: RegisterEntry[] } | Failure> {
  if (entry.source !== 'statutory') return { ok: true, revisions: [entry] }
  const res = await getParsed(url('statutory', `/api/v1/statutory-returns/${entry.id}/revisions`), z.array(statutorySchema))
  return res.ok ? { ok: true, revisions: res.data.map(fromStatutory) } : res
}

/** Approved content, as opposed to content still waiting for the second person. */
export const isApproved = (entry: RegisterEntry) =>
  entry.approvedBy !== null || ['APPROVED', 'FILED', 'ACCEPTED'].includes(entry.stage ?? '')

export const hasArtefact = (entry: RegisterEntry) =>
  entry.source === 'statutory' || (entry.source === 'finrep' && entry.hash !== null)

/** `sha256` is null where the browser offers no Web Crypto (an insecure origin): unverifiable, never "verified". */
export type Artefact = { fileName: string; text: string; sha256: string | null; expected: string | null; verified: boolean }

export async function sha256Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text))
  return [...new Uint8Array(digest)].map(b => b.toString(16).padStart(2, '0')).join('')
}

/**
 * Downloads the exact attested content and re-hashes it in the browser: `verified` is true only
 * when the bytes received hash to the hash the service recorded (the one an approver attests), so the officer is never handed
 * a file that merely claims to be the filed one.
 */
export async function downloadArtefact(entry: RegisterEntry): Promise<{ ok: true; artefact: Artefact } | Failure> {
  const path = entry.source === 'statutory'
    ? `/api/v1/statutory-returns/${entry.id}/artefact`
    : `/api/v1/finrep/submissions/${entry.id}/package`
  try {
    const res = await fetch(url(entry.source, path), { cache: 'no-store' })
    if (!res.ok) return failure(res)
    const text = await res.text()
    const sha256 = globalThis.crypto?.subtle ? await sha256Hex(text) : null
    const expected = entry.hash ?? res.headers.get('X-Content-SHA256')
    const disposition = res.headers.get('Content-Disposition') ?? ''
    const fileName = /filename="([^"]+)"/.exec(disposition)?.[1] ?? `${entry.code}_${entry.period}.txt`
    return { ok: true, artefact: { fileName, text, sha256, expected, verified: sha256 !== null && expected === sha256 } }
  } catch {
    return { ok: false, status: 0, message: null }
  }
}

const CSV_COLUMNS: (keyof RegisterEntry)[] = [
  'source', 'code', 'subject', 'period', 'revision', 'status', 'stage', 'dueDate',
  'preparedBy', 'preparedAt', 'approvedBy', 'reference', 'answer', 'hash', 'id',
]

/** RFC 4180 CSV of the rows on screen; a leading = + - @ is quoted with a ' so a spreadsheet never evaluates it. */
export function toCsv(entries: RegisterEntry[]): string {
  const cell = (value: unknown) => {
    let s = value === null || value === undefined ? '' : String(value)
    if (/^[=+\-@\t\r]/.test(s)) s = `'${s}`
    return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
  }
  return [CSV_COLUMNS.join(','), ...entries.map(e => CSV_COLUMNS.map(c => cell(e[c])).join(','))].join('\r\n') + '\r\n'
}

/** FINREP/COREP lifecycle writes; the backend's refusal is returned verbatim (403 four-eyes, 409 state). */
export type FinrepAction =
  | { kind: 'package'; id: string }
  | { kind: 'approve'; id: string }
  | { kind: 'submit'; id: string }
  | { kind: 'acknowledgement'; id: string; accepted: boolean; reference: string; message: string }

export async function runFinrepAction(action: FinrepAction): Promise<{ ok: true } | Failure> {
  const body = action.kind === 'acknowledgement'
    ? JSON.stringify({ accepted: action.accepted, reference: action.reference, message: action.message || null })
    : undefined
  try {
    const res = await fetch(url('finrep', `/api/v1/finrep/submissions/${action.id}/${action.kind}`), {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body,
    })
    return res.ok ? { ok: true } : failure(res)
  } catch {
    return { ok: false, status: 0, message: null }
  }
}

/** The submission as it is now; null when it cannot be read. */
export async function loadFinrepEntry(id: string): Promise<RegisterEntry | null> {
  const res = await getParsed(url('finrep', `/api/v1/finrep/submissions/${id}`), finrepSchema)
  return res.ok ? fromFinrep(res.data) : null
}

export async function openFinrepSubmission(templateId: string, referencePeriod: string, revision: number): Promise<{ ok: true; id: string } | Failure> {
  try {
    const res = await fetch(url('finrep', '/api/v1/finrep/submissions'), {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ templateId, referencePeriod, revision }),
    })
    if (!res.ok) return failure(res)
    const parsed = finrepSchema.safeParse(await res.json())
    return parsed.success ? { ok: true, id: parsed.data.id } : { ok: false, status: 502, message: 'unexpected response shape' }
  } catch {
    return { ok: false, status: 0, message: null }
  }
}
