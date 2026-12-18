// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest'
import { RECEIVABLE_STATUSES, type Accounting, type Receivable } from '@/components/factoring/contracts'
import { blockingAccounting, daysOverdue, eventFacts, eventLabel, nextStep, parseAmount, refusalText, steps } from '@/components/factoring/model'
import { hasPermission, pathAllowedByRoles } from '@/lib/auth/roles'

const en = (_cs: string, text: string) => text
const invoice = (over: Partial<Receivable> = {}): Receivable => ({
  id: 'i', facilityId: 'f', sellerId: 'Bakery', debtorIco: '12345678', invoiceNumber: 'A-1', originalValue: '100.00', outstandingValue: '100.00',
  fundedAmount: '0.00', collectedAmount: '0.00', creditedAmount: '0.00', recourseAmount: '0.00', dueDate: '2026-12-01', status: 'SUBMITTED', ...over,
})
const booking = (status: Accounting['status'], id = status): Accounting => ({ id, kind: 'FUNDING', receivableId: 'i', amount: '80.00', entryDate: '2026-12-18', status })
const eva = { actor: 'eva', roles: ['ROLE_OPERATOR'] }
const petr = { actor: 'petr', roles: ['ROLE_CREDIT_RISK'] }
const admin = { actor: 'root', roles: ['ROLE_ADMIN'] }
const viewer = { actor: 'vera', roles: ['ROLE_VIEWER'] }

describe('next step of an invoice', () => {
  it('offers each step only to the role that OPA lets do it', () => {
    const action = (status: Receivable['status'], person: typeof eva) => nextStep(invoice({ status, verifiedBy: 'eva' }), null, person, en).action
    expect(['SUBMITTED', 'VERIFIED', 'APPROVED', 'FUNDED'].map(status => action(status as Receivable['status'], eva))).toEqual(['verify', undefined, 'fund', 'allocate'])
    expect(['SUBMITTED', 'VERIFIED', 'APPROVED', 'FUNDED'].map(status => action(status as Receivable['status'], petr))).toEqual([undefined, 'approve', undefined, undefined])
    for (const status of RECEIVABLE_STATUSES) expect(action(status, viewer)).toBeUndefined()
  })

  it('does not let the verifier approve, and says why', () => {
    const own = nextStep(invoice({ status: 'VERIFIED', verifiedBy: 'root' }), null, admin, en)
    expect(own.action).toBeUndefined()
    expect(own.blocked).toMatch(/somebody else/)
    expect(nextStep(invoice({ status: 'VERIFIED', verifiedBy: 'eva' }), null, admin, en)).toMatchObject({ action: 'approve', blocked: undefined })
  })

  it('blocks the advance when the free limit does not cover it', () => {
    const limits = { facilityHeadroom: '50.00', debtorHeadroom: '500.00', eligibleAdvance: '80.00', availableAdvance: '50.00' }
    expect(nextStep(invoice({ status: 'APPROVED' }), null, eva, en, limits)).toMatchObject({ action: undefined })
    expect(nextStep(invoice({ status: 'APPROVED' }), null, eva, en, { ...limits, availableAdvance: '80.00' }).action).toBe('fund')
  })

  it('puts a booking before everything else: a failed one is retried, a running one is left alone', () => {
    expect(nextStep(invoice({ status: 'FUNDED' }), booking('FAILED'), eva, en).action).toBe('retry')
    expect(nextStep(invoice({ status: 'FUNDED' }), booking('PENDING'), eva, en).action).toBeUndefined()
    expect(blockingAccounting([booking('RECORDED'), booking('PENDING'), booking('FAILED')])?.status).toBe('FAILED')
    expect(blockingAccounting([booking('RECORDED')])).toBeNull()
  })

  it('marks exactly one current step until the invoice is closed', () => {
    for (const status of RECEIVABLE_STATUSES) {
      const closed = status === 'SETTLED' || status === 'RECOURSED'
      expect(steps(invoice({ status }), null, en).filter(step => step.state === 'current'), status).toHaveLength(closed ? 0 : 1)
    }
    expect(steps(invoice({ status: 'FUNDING_PENDING' }), booking('FAILED'), en)[3].state).toBe('failed')
  })
})

describe('what the officer types and reads', () => {
  it('reads amounts the Czech and the English way without rounding', () => {
    expect(['1 234,5', '1234.50', '999999999999999,99', '007'].map(parseAmount)).toEqual(['1234.50', '1234.50', '999999999999999.99', '7.00'])
    for (const bad of ['', '0', '0,00', '-5', '1,234', '1.234,50', 'abc', '1e5']) expect(parseAmount(bad), bad).toBeNull()
  })

  it('counts days overdue only while the buyer still owes', () => {
    expect(daysOverdue({ status: 'FUNDED', dueDate: '2026-12-01' }, '2026-12-18')).toBe(17)
    expect(daysOverdue({ status: 'FUNDED', dueDate: '2026-12-18' }, '2026-12-18')).toBe(0)
    expect(daysOverdue({ status: 'SETTLED', dueDate: '2026-12-01' }, '2026-12-18')).toBe(0)
  })

  it('never calls an unknown outcome a failure', () => {
    expect(refusalText({ ok: false, kind: 'unknown', message: null }, en)).toMatch(/will not run twice/)
    expect(refusalText({ ok: false, kind: 'refused', message: 'Approver must differ from verifier' }, en)).toMatch(/cannot approve/)
  })

  it('reads the amount and the failure reason out of an event', () => {
    const event = (type: string, details: string) => ({ id: 'e', type, actor: 'a', details, occurredAt: '' })
    expect(eventFacts(event('RECEIVABLE_SUBMITTED', 'seller=X,value=100.00 CZK')).amount).toBe('100.00')
    expect(eventFacts(event('ACCOUNTING_FAILED', 'operation=1,reason=day closed, try later')).reason).toBe('day closed, try later')
    expect(eventLabel('SOMETHING_NEW', en)).toBe('Other event')
  })
})

describe('factoring access', () => {
  it('matches the service: credit risk approves, operators work, viewers read', () => {
    const matrix = ['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_CREDIT_RISK', 'ROLE_VIEWER', 'ROLE_AUDITOR'].map(role =>
      (['factoring:view', 'factoring:operate', 'factoring:approve'] as const).map(permission => hasPermission([role], permission)))
    expect(matrix).toEqual([[true, true, true], [true, true, false], [true, false, true], [true, false, false], [false, false, false]])
    expect(pathAllowedByRoles('/factoring/invoices/1', ['ROLE_AUDITOR'])).toBe(false)
    expect(pathAllowedByRoles('/factoring/invoices/1', ['ROLE_CREDIT_RISK'])).toBe(true)
  })
})
