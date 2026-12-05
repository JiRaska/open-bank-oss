// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Passport-grant propose/revoke contract (product-catalog PassportGrantResource, /api/v2/passport-grants).
// These checks MIRROR PassportGrantProposal.validate() / PassportGrantDecision.checkedReason() so an
// operator sees a field hint instead of a 400. The backend stays authoritative: it re-validates,
// keeps the home country out of the host list, and enforces maker != checker at approval.

export const EU_HOSTS = [
  'AT', 'BE', 'BG', 'CY', 'DE', 'DK', 'EE', 'ES', 'FI', 'FR', 'GR', 'HR', 'HU',
  'IE', 'IT', 'LT', 'LU', 'LV', 'MT', 'NL', 'PL', 'PT', 'RO', 'SE', 'SI', 'SK',
] as const
export const MODES = ['FOS', 'BRANCH'] as const
export const MAX_FIELD = 240
export const MAX_REASON = 240
const DIGEST = /^[a-f0-9]{64}$/
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

export type GrantProposalInput = {
  bankId: string; establishmentId: string; hostCountry: string; mode: string; offeringId: string
  channel: string; customerSegment: string; packSetDigest: string; evidenceRef: string
  effectiveFrom: string; effectiveUntil: string
}
export type ProposalField = keyof GrantProposalInput
export type ProposalErrorCode =
  | 'required' | 'uuid' | 'host' | 'mode' | 'too_long' | 'digest' | 'datetime' | 'interval'
export type ProposalErrors = Partial<Record<ProposalField, ProposalErrorCode>>

export function isUuid(value: string): boolean { return UUID.test(value.trim()) }

function instant(value: string): number | null {
  // An ISO date-time (form datetime-local, or with an explicit offset from an API caller).
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(value)) return null
  const ms = Date.parse(value)
  return Number.isFinite(ms) ? ms : null
}

export function validateProposal(input: Partial<Record<ProposalField, unknown>>): ProposalErrors {
  const errors: ProposalErrors = {}
  const s = (k: ProposalField) => (typeof input[k] === 'string' ? (input[k] as string) : '')
  for (const k of ['bankId', 'establishmentId', 'offeringId'] as const) {
    if (!s(k).trim()) errors[k] = 'required'
    else if (!isUuid(s(k))) errors[k] = 'uuid'
  }
  if (!(EU_HOSTS as readonly string[]).includes(s('hostCountry'))) errors.hostCountry = s('hostCountry') ? 'host' : 'required'
  if (!(MODES as readonly string[]).includes(s('mode'))) errors.mode = s('mode') ? 'mode' : 'required'
  for (const k of ['channel', 'customerSegment', 'evidenceRef'] as const) {
    if (!s(k).trim()) errors[k] = 'required'
    else if (s(k).length > MAX_FIELD) errors[k] = 'too_long'
  }
  if (!s('packSetDigest')) errors.packSetDigest = 'required'
  else if (!DIGEST.test(s('packSetDigest'))) errors.packSetDigest = 'digest'
  const from = instant(s('effectiveFrom'))
  const until = instant(s('effectiveUntil'))
  if (!s('effectiveFrom')) errors.effectiveFrom = 'required'
  else if (from === null) errors.effectiveFrom = 'datetime'
  if (!s('effectiveUntil')) errors.effectiveUntil = 'required'
  else if (until === null) errors.effectiveUntil = 'datetime'
  else if (from !== null && until <= from) errors.effectiveUntil = 'interval'
  return errors
}

export type RevokeErrorCode = 'required' | 'too_long' | 'confirm' | 'uuid'
export type RevokeErrors = { grantId?: RevokeErrorCode; reason?: RevokeErrorCode; confirmation?: RevokeErrorCode }

export function validateRevoke(grantId: string, reason: string, confirmation: string): RevokeErrors {
  const errors: RevokeErrors = {}
  if (!isUuid(grantId)) errors.grantId = 'uuid'
  const r = reason.trim()
  if (!r) errors.reason = 'required'
  else if (r.length > MAX_REASON) errors.reason = 'too_long'
  if (!confirmation.trim() || confirmation.trim().toLowerCase() !== grantId.trim().toLowerCase()) errors.confirmation = 'confirm'
  return errors
}

/** Turn a validated form into the exact backend body (ISO instants with offset, trimmed text). */
export function toProposalBody(input: GrantProposalInput): GrantProposalInput {
  const iso = (v: string) => new Date(v).toISOString()
  return {
    bankId: input.bankId.trim(), establishmentId: input.establishmentId.trim(),
    hostCountry: input.hostCountry, mode: input.mode, offeringId: input.offeringId.trim(),
    channel: input.channel.trim(), customerSegment: input.customerSegment.trim(),
    packSetDigest: input.packSetDigest, evidenceRef: input.evidenceRef.trim(),
    effectiveFrom: iso(input.effectiveFrom), effectiveUntil: iso(input.effectiveUntil),
  }
}

export type GrantFailure = 'unauthorized' | 'forbidden' | 'invalid' | 'conflict' | 'not_found' | 'unreachable' | 'upstream_error'

const FAILURES: readonly GrantFailure[] = ['unauthorized', 'forbidden', 'invalid', 'conflict', 'not_found', 'unreachable', 'upstream_error']
export function asGrantFailure(value: unknown): GrantFailure {
  return (FAILURES as readonly unknown[]).includes(value) ? value as GrantFailure : 'upstream_error'
}

/** Bilingual operator copy for a BFF failure envelope — never a raw HTTP status. */
export function grantFailureText(kind: GrantFailure, t: (cs: string, en: string) => string): string {
  switch (kind) {
    case 'unauthorized': return t('Relace vypršela, přihlaste se znovu.', 'Your session has expired; sign in again.')
    case 'forbidden': return t('Katalog akci odmítl: vyžaduje oprávnění katalogu, osobní účet pracovníka a ověření MFA.', 'The catalogue refused: it requires catalogue authority, a personal staff account and MFA.')
    case 'invalid': return t('Katalog vstup odmítl jako neplatný. Zkontrolujte hodnoty (hostitelská země nesmí být domovská).', 'The catalogue rejected the input as invalid. Check the values (the host country may not be the home country).')
    case 'conflict': return t('Grant v tomto stavu akci nepřipouští (např. je již odvolaný nebo neexistuje).', 'The grant cannot accept this action in its current state (e.g. already revoked or unknown).')
    case 'not_found': return t('Grant nebyl nalezen.', 'Grant not found.')
    case 'unreachable': return t('Katalog produktů není dosažitelný. Zkuste to později.', 'The product catalogue is unreachable. Try again later.')
    default: return t('Katalog produktů akci nedokončil. Zkuste to později.', 'The product catalogue did not complete the action. Try again later.')
  }
}
