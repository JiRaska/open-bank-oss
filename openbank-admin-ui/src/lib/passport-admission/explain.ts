// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

/**
 * Plain-language explanation of a passport-admission dry run
 * (`POST /api/v2/passport-grants/simulate`, product-catalog openapi `PassportAdmissionSimulation`).
 *
 * Grounding contract:
 *  - The explanation is built DETERMINISTICALLY from the response fields only — one template per
 *    `PassportAdmissionRefusalReason`, plus the per-grant check outcomes. No regulation is cited.
 *  - The ui-assistant may only REPHRASE that text. Its reply is accepted only when it cites the
 *    reason code and every non-passing check name verbatim; otherwise the template stands.
 *  - The payload sent to the assistant is an allow-listed projection: decision, reason code, check
 *    names/outcomes and the template text. No ids, no free text from the server, and nothing about
 *    a party or customer (the simulation takes no party and returns none).
 */

export type Lang = 'cs' | 'en'

export const REFUSAL_REASONS = [
  'REVISION_NOT_FOUND',
  'REVISION_NOT_IN_OFFERING',
  'NO_MATCHING_GRANT',
  'GRANT_NOT_APPROVED',
  'COUNTRY_PACK_NOT_APPROVED',
  'GRANT_REVOKED',
  'GRANT_NOT_YET_EFFECTIVE',
  'GRANT_EXPIRED',
  'HOST_COUNTRY_NOT_IN_OFFERING_MARKET',
  'REVISION_NOT_PUBLISHED',
  'REVISION_NOT_EFFECTIVE',
  'BRANCH_ACCOUNT_NOT_LAUNCHED',
] as const
export type PassportAdmissionRefusalReason = (typeof REFUSAL_REASONS)[number]

export const ADMISSION_CHECKS = [
  'GRANT_APPROVED',
  'COUNTRY_PACK_APPROVED',
  'GRANT_NOT_REVOKED',
  'GRANT_EFFECTIVE_FROM',
  'GRANT_NOT_EXPIRED',
  'HOST_COUNTRY_IN_OFFERING_MARKET',
  'REVISION_PUBLISHED',
  'REVISION_EFFECTIVE',
  'SUBJECT_EVIDENCE_VALID',
  'BRANCH_ACCOUNT_ROUTE_ENABLED',
] as const
export type AdmissionCheck = (typeof ADMISSION_CHECKS)[number]
export type CheckOutcome = 'PASSED' | 'FAILED' | 'NOT_EVALUATED'
export type PassportMode = 'FOS' | 'BRANCH'

export interface PassportAdmissionSimulation {
  wouldAdmit: boolean
  decision: 'ADMIT_IF_SUBJECT_EVIDENCE' | 'REFUSE'
  matchingGrantIds: string[]
  reasonCode?: string | null
  reasonMessage?: string | null
  evaluationTime: string
  candidates: { grantId: string; checks: { check: string; outcome: string }[] }[]
}

type Bi = { cs: string; en: string }

/** One template per refusal code. Exhaustive by type: adding an enum value fails compilation. */
export const REASON_TEMPLATES: Record<PassportAdmissionRefusalReason, Bi> = {
  REVISION_NOT_FOUND: {
    cs: 'Zadaná revize produktu neexistuje, proto nelze posoudit žádné povolení.',
    en: 'The product revision given does not exist, so no grant could be evaluated.',
  },
  REVISION_NOT_IN_OFFERING: {
    cs: 'Zadaná revize nepatří k uvedené nabídce.',
    en: 'The product revision given does not belong to the offering given.',
  },
  NO_MATCHING_GRANT: {
    cs: 'Žádné povolení neodpovídá zadané bance, provozovně, hostitelské zemi, režimu, kanálu a segmentu.',
    en: 'No grant matches the given bank, establishment, host country, mode, channel and segment.',
  },
  GRANT_NOT_APPROVED: {
    cs: 'Odpovídající povolení existuje, ale dosud nebylo schváleno.',
    en: 'A matching grant exists but has not been approved.',
  },
  COUNTRY_PACK_NOT_APPROVED: {
    cs: 'Pro rozsah odpovídajícího povolení není schválen platný country pack.',
    en: 'The matching grant scope has no approved country pack effective at the evaluation time.',
  },
  GRANT_REVOKED: {
    cs: 'Odpovídající povolení bylo odvoláno.',
    en: 'The matching grant has been revoked.',
  },
  GRANT_NOT_YET_EFFECTIVE: {
    cs: 'Odpovídající povolení ještě nenabylo účinnosti k času vyhodnocení.',
    en: 'The matching grant is not yet effective at the evaluation time.',
  },
  GRANT_EXPIRED: {
    cs: 'Odpovídající povolení k času vyhodnocení již skončilo.',
    en: 'The matching grant has expired at the evaluation time.',
  },
  HOST_COUNTRY_NOT_IN_OFFERING_MARKET: {
    cs: 'Hostitelská země není mezi trhy, na kterých je nabídka nabízena.',
    en: 'The host country is not one of the markets the offering is offered in.',
  },
  REVISION_NOT_PUBLISHED: {
    cs: 'Revize produktu není publikovaná.',
    en: 'The product revision is not published.',
  },
  REVISION_NOT_EFFECTIVE: {
    cs: 'Revize produktu není k času vyhodnocení účinná.',
    en: 'The product revision is not effective at the evaluation time.',
  },
  BRANCH_ACCOUNT_NOT_LAUNCHED: {
    cs: 'Cesta pro otevírání účtů přes pobočku (BRANCH) není spuštěna.',
    en: 'The account route through a branch (BRANCH) has not been launched.',
  },
}

const UNKNOWN_REASON: Bi = {
  cs: 'Simulace odmítla přijetí s kódem, který tato verze konzole nezná. Vycházejte z kontrol níže.',
  en: 'The simulation refused admission with a code this console version does not know. Rely on the checks below.',
}

const ADMIT_TEMPLATE: Bi = {
  cs: 'Všechna vyhodnocená povolení a revize projdou. Skutečné přijetí navíc vyžaduje platné ověření subjektu (SUBJECT_EVIDENCE_VALID), které simulace nikdy nevyhodnocuje.',
  en: 'Every evaluated grant and revision check passes. Real admission additionally requires valid subject evidence (SUBJECT_EVIDENCE_VALID), which the simulation never evaluates.',
}

export const CHECK_LABELS: Record<AdmissionCheck, Bi> = {
  GRANT_APPROVED: { cs: 'Povolení schváleno', en: 'Grant approved' },
  COUNTRY_PACK_APPROVED: { cs: 'Country pack schválen a platný', en: 'Country pack approved and effective' },
  GRANT_NOT_REVOKED: { cs: 'Povolení neodvoláno', en: 'Grant not revoked' },
  GRANT_EFFECTIVE_FROM: { cs: 'Povolení již účinné', en: 'Grant already effective' },
  GRANT_NOT_EXPIRED: { cs: 'Povolení neskončilo', en: 'Grant not expired' },
  HOST_COUNTRY_IN_OFFERING_MARKET: { cs: 'Hostitelská země v trzích nabídky', en: 'Host country in offering markets' },
  REVISION_PUBLISHED: { cs: 'Revize publikována', en: 'Revision published' },
  REVISION_EFFECTIVE: { cs: 'Revize účinná', en: 'Revision effective' },
  SUBJECT_EVIDENCE_VALID: { cs: 'Platné ověření subjektu', en: 'Valid subject evidence' },
  BRANCH_ACCOUNT_ROUTE_ENABLED: { cs: 'Cesta účtu přes pobočku zapnuta', en: 'Branch account route enabled' },
}

export function isKnownReason(code: unknown): code is PassportAdmissionRefusalReason {
  return typeof code === 'string' && (REFUSAL_REASONS as readonly string[]).includes(code)
}

function checkLabel(check: string, lang: Lang): string {
  const known = (CHECK_LABELS as Record<string, Bi>)[check]
  return known ? known[lang] : check
}

export interface ExplainedCheck { candidate: number; check: string; outcome: string; label: string }

export interface SimulationExplanation {
  decision: 'ADMIT_IF_SUBJECT_EVIDENCE' | 'REFUSE'
  /** The refusal code exactly as received, or null for an admit. */
  reasonCode: string | null
  reasonKnown: boolean
  summary: string
  checks: ExplainedCheck[]
  /** Distinct check names with a FAILED outcome. */
  failedChecks: string[]
  /** Distinct check names with a NOT_EVALUATED outcome. */
  notEvaluatedChecks: string[]
  /** Passport mode the help link points to, when the caller or the response determines one. */
  helpMode: PassportMode | null
  /** Tokens any rephrasing must contain verbatim. */
  citations: string[]
}

export function explainSimulation(
  sim: PassportAdmissionSimulation,
  lang: Lang,
  mode?: PassportMode | null,
): SimulationExplanation {
  const refuse = sim.decision !== 'ADMIT_IF_SUBJECT_EVIDENCE'
  const reasonCode = refuse ? (typeof sim.reasonCode === 'string' && sim.reasonCode ? sim.reasonCode : null) : null
  const reasonKnown = isKnownReason(reasonCode)
  const template = !refuse ? ADMIT_TEMPLATE : reasonKnown ? REASON_TEMPLATES[reasonCode] : UNKNOWN_REASON
  const checks: ExplainedCheck[] = (sim.candidates ?? []).flatMap((c, i) =>
    (c.checks ?? []).map(ch => ({ candidate: i + 1, check: String(ch.check), outcome: String(ch.outcome), label: checkLabel(String(ch.check), lang) })),
  )
  const distinct = (o: string) => [...new Set(checks.filter(c => c.outcome === o).map(c => c.check))]
  const failedChecks = distinct('FAILED')
  const notEvaluatedChecks = distinct('NOT_EVALUATED')
  const branchImplied = reasonCode === 'BRANCH_ACCOUNT_NOT_LAUNCHED' || checks.some(c => c.check === 'BRANCH_ACCOUNT_ROUTE_ENABLED')
  const helpMode: PassportMode | null = mode ?? (branchImplied ? 'BRANCH' : null)
  const citations = [refuse ? (reasonCode ?? 'REFUSE') : 'ADMIT_IF_SUBJECT_EVIDENCE', ...failedChecks]
  return {
    decision: refuse ? 'REFUSE' : 'ADMIT_IF_SUBJECT_EVIDENCE',
    reasonCode,
    reasonKnown,
    summary: template[lang],
    checks,
    failedChecks,
    notEvaluatedChecks,
    helpMode,
    citations,
  }
}

/** A code that may enter the prompt: upper-case letters and underscores only. */
export const PROMPT_TOKEN = /^[A-Z_]{1,64}$/
export const PROMPT_TOKEN_PLACEHOLDER = 'UNKNOWN'

/** Any server-supplied code that is not a plain token is replaced before it reaches the assistant. */
export function promptToken(value: unknown): string {
  return typeof value === 'string' && PROMPT_TOKEN.test(value) ? value : PROMPT_TOKEN_PLACEHOLDER
}

/** Citations as they are demanded in the prompt and checked in the reply. */
function promptCitations(e: SimulationExplanation): string[] {
  return [...new Set(e.citations.map(promptToken))]
}

/** The ONLY shape that leaves the browser towards the assistant. Allow-listed, field by field. */
export interface RephrasePayload {
  decision: string
  reasonCode: string | null
  summary: string
  checks: { check: string; outcome: string }[]
}

export function toRephrasePayload(e: SimulationExplanation): RephrasePayload {
  return {
    decision: e.decision,
    reasonCode: e.reasonCode === null ? null : promptToken(e.reasonCode),
    summary: e.summary,
    checks: e.checks.map(c => ({ check: promptToken(c.check), outcome: promptToken(c.outcome) })),
  }
}

export function buildRephrasePrompt(e: SimulationExplanation, lang: Lang): string {
  const language = lang === 'cs' ? 'Czech' : 'English'
  return [
    `Rephrase the following passport-admission simulation result for a bank operator in plain ${language}.`,
    'Use ONLY the facts in the JSON. Do not add regulation, legal references, causes or advice that are not in it.',
    `You MUST quote these tokens verbatim: ${promptCitations(e).join(', ')}.`,
    'Reply with at most four sentences.',
    JSON.stringify(toRephrasePayload(e)),
  ].join('\n')
}

/** Accept the assistant's rephrasing only if it is non-empty and cites every required token. */
export function acceptRephrase(reply: unknown, e: SimulationExplanation): string | null {
  if (typeof reply !== 'string') return null
  const text = reply.trim()
  if (!text || text.length > 2000) return null
  return promptCitations(e).every(token => text.includes(token)) ? text : null
}
