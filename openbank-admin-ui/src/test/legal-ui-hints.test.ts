// SPDX-License-Identifier: Apache-2.0
// Maker ≠ checker and restricted-clearance display rules for the legal screens (ADR-0397 D5).
import { describe, expect, it } from 'vitest'
import { replySchema } from '@/lib/legal/types'
import { canApproveReply, canWithdrawReply, protectedActions, visibleToClearance } from '@/lib/legal/ui'

const maker = { id: 'u-1', name: 'maker.one', email: 'maker@example.test' }
const other = { id: 'u-2', name: 'checker.two', email: 'checker@example.test' }
const all = () => true

describe('restricted items', () => {
  const items = [{ id: 1, restricted: false }, { id: 2, restricted: true }]
  it('are dropped without legal:restricted and kept with it', () => {
    expect(visibleToClearance(items, false).map(i => i.id)).toEqual([1])
    expect(visibleToClearance(items, true).map(i => i.id)).toEqual([1, 2])
  })
})

describe('reply list payload', () => {
  it('accepts a failed delivery alongside other replies', () => {
    const reply = {
      replyId: '3f6f8d9a-2b7c-4e1a-9c5d-8a1f2b3c4d5e',
      receiptId: '9a1f2b3c-4d5e-4e1a-9c5d-3f6f8d9a2b7c',
      version: 2,
      legalBasis: 'COURT_EXECUTOR',
      disclosedFields: ['NO_RECORDS'],
      restricted: false,
      recipientBox: 'example',
      annotation: 'Response',
      contentSha256: 'a'.repeat(64),
      dueDate: '2026-12-15',
      makerSubject: 'maker.one',
      approverSubject: 'checker.two',
      createdAt: '2026-12-14T10:00:00Z',
      sentAt: null,
      attachments: [],
    }
    const result = replySchema.array().parse([
      { ...reply, status: 'APPROVED' },
      { ...reply, status: 'SEND_FAILED' },
    ])
    expect(result.map(item => item.status)).toEqual(['APPROVED', 'SEND_FAILED'])
  })
})

describe('reply maker ≠ checker hint', () => {
  const draft = { status: 'DRAFT', makerSubject: 'maker.one' }
  it('hides approve from the maker, shows it to another approver', () => {
    expect(canApproveReply(draft, maker, true)).toBe(false)
    expect(canApproveReply(draft, other, true)).toBe(true)
    expect(canApproveReply(draft, other, false)).toBe(false)
    expect(canApproveReply({ ...draft, status: 'APPROVED' }, other, true)).toBe(false)
  })
  it('offers withdraw to the maker or a supervisor only', () => {
    expect(canWithdrawReply(draft, maker, true, false)).toBe(true)
    expect(canWithdrawReply(draft, other, true, false)).toBe(false)
    expect(canWithdrawReply(draft, other, false, true)).toBe(true)
  })
})

describe('protected-account actions', () => {
  it('offers opening recovery only to the original approver with approval permission', () => {
    const r = { status: 'OPENING', withdrawalPending: false, approvedBy: 'checker.two' }
    expect(protectedActions(r, other, all)).toEqual(['proposal/approve'])
    expect(protectedActions(r, maker, all)).toEqual([])
    expect(protectedActions(r, other, () => false)).toEqual([])
  })
  it('offers notice verification retry only to the original recorder of an unverified notice', () => {
    const r = {
      status: 'READY', withdrawalPending: false,
      courtNoticeRecordedBy: 'maker.one', courtNoticeVerification: 'UNVERIFIED',
    }
    const canRecord = (permission: string) => permission === 'legal:court-notice'
    expect(protectedActions(r, maker, canRecord)).toEqual(['court-notice'])
    expect(protectedActions(r, other, canRecord)).toEqual([])
    expect(protectedActions({ ...r, courtNoticeVerification: 'VERIFIED' }, maker, canRecord)).toEqual([])
  })
  it('hides approve/reject from the proposer and the court-notice recorder', () => {
    const r = { status: 'PENDING_APPROVAL', withdrawalPending: false, proposedBy: 'maker.one', courtNoticeRecordedBy: 'intake.three' }
    expect(protectedActions(r, maker, all)).not.toContain('proposal/approve')
    expect(protectedActions(r, { name: 'intake.three' }, all)).not.toContain('proposal/approve')
    expect(protectedActions(r, other, all)).toEqual(expect.arrayContaining(['proposal/approve', 'proposal/reject']))
  })
  it('hides propose from the court-notice recorder', () => {
    const r = { status: 'READY', withdrawalPending: false, courtNoticeRecordedBy: 'maker.one' }
    expect(protectedActions(r, maker, all)).not.toContain('proposal')
    expect(protectedActions(r, other, all)).toContain('proposal')
  })
  it('lets only a second identity confirm a pending withdrawal', () => {
    const r = { status: 'READY', withdrawalPending: true, withdrawalRequestedBy: 'maker.one' }
    expect(protectedActions(r, maker, all)).not.toContain('withdrawal/confirm')
    expect(protectedActions(r, other, all)).toEqual(['withdrawal/confirm', 'withdrawal/decline'])
  })
  it('offers nothing without the permission', () => {
    const r = { status: 'PENDING_APPROVAL', withdrawalPending: false }
    expect(protectedActions(r, other, () => false)).toEqual([])
  })
})
