// SPDX-License-Identifier: Apache-2.0

// Display rules for the legal screens (ADR-0397 D5/D7). These only decide what RENDERS; every
// service re-checks the role, the clearance and maker ≠ checker itself.

import { isProposer } from '@/lib/lending/fourEyes'

type SessionUser = { id?: string | null; name?: string | null; email?: string | null } | null | undefined

/** Restricted items never render without legal:restricted — not even as a count or a placeholder. */
export function visibleToClearance<T extends { restricted: boolean }>(items: T[], restrictedClearance: boolean): T[] {
  return restrictedClearance ? items : items.filter(i => !i.restricted)
}

/** Whether the signed-in user appears among the given actor subjects. */
export function isActor(user: SessionUser, ...subjects: (string | null | undefined)[]): boolean {
  return subjects.some(s => isProposer(s, user))
}

export type ReplyLike = { status: string; makerSubject: string }

/** The reply approval control: approver permission, a draft, and never its maker. */
export function canApproveReply(reply: ReplyLike, user: SessionUser, hasApprove: boolean): boolean {
  return hasApprove && reply.status === 'DRAFT' && !isActor(user, reply.makerSubject)
}

/** Withdraw: a draft, by its maker (drafting permission) or a supervisor. */
export function canWithdrawReply(reply: ReplyLike, user: SessionUser, hasDraft: boolean, supervisor: boolean): boolean {
  return reply.status === 'DRAFT' && (supervisor || (hasDraft && isActor(user, reply.makerSubject)))
}

export type ProtectedRequestLike = {
  status: string
  withdrawalPending: boolean
  proposedBy?: string | null
  approvedBy?: string | null
  courtNoticeVerification?: string | null
  courtNoticeRecordedBy?: string | null
  withdrawalRequestedBy?: string | null
}

export type ProtectedAction =
  | 'court-notice' | 'proposal' | 'proposal/approve' | 'proposal/reject'
  | 'withdrawal' | 'withdrawal/confirm' | 'withdrawal/decline'

const OPEN = ['AWAITING_COURT_NOTICE', 'READY', 'PENDING_APPROVAL']

/** Actions the screen offers for a protected-account request, given permissions and identity. */
export function protectedActions(
  r: ProtectedRequestLike,
  user: SessionUser,
  can: (p: 'legal:court-notice' | 'legal:propose' | 'legal:approve' | 'legal:protected-record') => boolean,
): ProtectedAction[] {
  const out: ProtectedAction[] = []
  const recorder = isActor(user, r.courtNoticeRecordedBy)
  const proposer = isActor(user, r.proposedBy)
  const canRetryNotice = r.status === 'READY' && r.courtNoticeVerification === 'UNVERIFIED' && recorder
  if ((r.status === 'AWAITING_COURT_NOTICE' || canRetryNotice) && can('legal:court-notice')) out.push('court-notice')
  if (r.status === 'READY' && !r.withdrawalPending && can('legal:propose') && !recorder) out.push('proposal')
  if (r.status === 'PENDING_APPROVAL' && !r.withdrawalPending && can('legal:approve') && !recorder && !proposer) {
    out.push('proposal/approve', 'proposal/reject')
  }
  if (r.status === 'OPENING' && can('legal:approve') && isActor(user, r.approvedBy)) out.push('proposal/approve')
  if (OPEN.includes(r.status) && !r.withdrawalPending && can('legal:protected-record') && !recorder && !proposer) {
    out.push('withdrawal')
  }
  if (r.withdrawalPending && can('legal:approve') && !isActor(user, r.withdrawalRequestedBy, r.proposedBy, r.courtNoticeRecordedBy)) {
    out.push('withdrawal/confirm', 'withdrawal/decline')
  }
  return out
}

export async function postJson(url: string, body?: unknown, idempotencyKey?: string): Promise<Response> {
  return fetch(url, {
    method: 'POST',
    cache: 'no-store',
    headers: {
      ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
      ...(idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
}

/** Bilingual copy for a relayed service refusal; never a raw HTTP status. */
export function refusalText(t: (cs: string, en: string) => string, refusal?: string): string {
  switch (refusal) {
    case 'MAKER_IS_CHECKER': case 'SAME_OPERATOR': case 'CLASSIFIER_IS_CHECKER': case 'CLASSIFIER_IS_MAKER':
      return t('Tento krok musí provést jiná osoba než autor.', 'A different person from the maker must take this step.')
    case 'VERSION_CONFLICT': case 'CONTENT_CHANGED':
      return t('Záznam se mezitím změnil — načtěte jej znovu.', 'The record changed meanwhile — reload it.')
    case 'NOT_ELIGIBLE':
      return t('Tento odpis nelze uvolnit.', 'This debit is not eligible for release.')
    case 'ATTACHMENT_INVALID':
      return t('Příloha neodpovídá formátu PDF/A nebo ZFO nebo má neplatný název.',
        'An attachment does not match PDF/A or ZFO format or has an invalid filename.')
    case 'ATTACHMENTS_TOO_LARGE':
      return t('Celková velikost příloh překračuje 10 MiB.', 'The combined attachment size exceeds 10 MiB.')
    default:
      return t('Akci se nepodařilo provést.', 'The action could not be completed.')
  }
}

/**
 * A failed protected-account action. Only account-service's four-eyes refusal
 * (ApiError code FOUR_EYES_SAME_IDENTITY) is a maker/checker conflict; any other 403 — missing role,
 * non-interactive identity, court-notice recorder — is a plain forbidden.
 */
export function protectedFailureText(
  t: (cs: string, en: string) => string,
  status: number,
  relay: { refusal?: string; code?: string },
): string {
  if (relay.code === 'FOUR_EYES_SAME_IDENTITY') return refusalText(t, 'MAKER_IS_CHECKER')
  if (relay.code === 'COURT_NOTICE_UNVERIFIED') {
    return t('Ověření oznámení soudu se nezdařilo. Zkontrolujte důkaz a potvrzení v doručených zprávách.',
      'Court notice verification failed. Check the evidence and attestation in the inbox.')
  }
  if (status === 403) return t('K této akci nemáte oprávnění.', 'You are not permitted to take this action.')
  return refusalText(t, relay.refusal)
}
