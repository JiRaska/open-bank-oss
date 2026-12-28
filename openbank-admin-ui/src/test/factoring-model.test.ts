// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest'
import { RECEIVABLE_STATUSES, receivableRowSchema, type Accounting, type Receivable } from '@/components/factoring/contracts'
import { amountCents, amountRatio, formatAmountPercentage, formatFactoringMoney, usageTone, blockingAccounting, daysOverdue, daysText, eventFacts, eventLabel, failureText, lowerAmount, nextStep, parseAmount, refusalText, rowHint, steps, subtractAmount } from '@/components/factoring/model'
import { hasPermission, pathAllowedByRoles } from '@/lib/auth/roles'

const en = (_cs: string, text: string) => text
const cs = (text: string) => text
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

  it('distinguishes a one-cent shortage in large funding limits', () => {
    const limits = { facilityHeadroom: '60000000000000000.00', debtorHeadroom: '60000000000000000.00', eligibleAdvance: '60000000000000000.01', availableAdvance: '60000000000000000.00' }
    expect(nextStep(invoice({ status: 'APPROVED' }), null, eva, en, limits).action).toBeUndefined()
    expect(nextStep(invoice({ status: 'APPROVED' }), null, eva, en, { ...limits, availableAdvance: limits.eligibleAdvance }).action).toBe('fund')
  })

  it('decides nothing about money while the free limits are unknown, and says so', () => {
    for (const limits of ['loading', 'failed'] as const) {
      expect(nextStep(invoice({ status: 'APPROVED' }), null, eva, en, limits)).toMatchObject({ action: undefined, blocked: expect.stringMatching(/free limits/) })
      expect(nextStep(invoice({ status: 'VERIFIED', verifiedBy: 'eva' }), null, petr, en, limits)).toMatchObject({ action: undefined, blocked: expect.stringMatching(/free limits/) })
    }
    expect(nextStep(invoice({ status: 'APPROVED' }), null, viewer, en, 'failed').blocked).toBeUndefined()
  })

  it('puts a booking before everything else: a failed one is retried, a running one is left alone', () => {
    expect(nextStep(invoice({ status: 'FUNDED' }), booking('FAILED'), eva, en).action).toBe('retry')
    expect(nextStep(invoice({ status: 'FUNDED' }), booking('PENDING'), eva, en).action).toBeUndefined()
    expect(blockingAccounting([booking('RECORDED'), booking('PENDING'), booking('FAILED')])?.status).toBe('FAILED')
    expect(blockingAccounting([booking('RECORDED')])).toBeNull()
  })

  it('requires accounting intervention for a locked date and keeps retry for other failures', () => {
    for (const code of ['ACCOUNTING_DAY_CLOSED', 'ACCOUNTING_PERIOD_FROZEN', 'ACCOUNTING_YEAR_CLOSED']) {
      const failed = { ...booking('FAILED'), failure: `LEDGER_REFUSED:409:${code}` }
      for (const person of [eva, admin, viewer]) {
        const next = nextStep(invoice({ status: 'FUNDED' }), failed, person, en)
        expect(next.action).toBeUndefined()
        expect(next.title).toMatch(/accounting intervention/)
        expect(next.text).toMatch(/same date/)
        expect(next.text).toMatch(/check the accounting records/)
      }
    }
    for (const failure of ['TRANSACTION_REFUSED:409:ACCOUNTING_DAY_CLOSED', 'LEDGER_REFUSED:422:ACCOUNTING_DAY_CLOSED', 'LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED_OTHER']) {
      expect(nextStep(invoice(), { ...booking('FAILED'), failure }, eva, en).action).toBe('retry')
      expect(failureText(failure, en).text).not.toMatch(/accounting day .* closed/)
    }
    expect(nextStep(invoice(), { ...booking('FAILED'), failure: 'LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED', journalId: 'ledger-journal' }, eva, en).action).toBe('retry')
    const failed = { ...booking('FAILED'), failure: 'LEDGER_REFUSED:422' }
    expect(nextStep(invoice({ status: 'FUNDED' }), failed, eva, en).action).toBe('retry')
  })

  it('does not infer a missing ledger entry from a failed operation without a journal id', () => {
    const failed = { ...booking('FAILED'), journalId: null, failure: 'LEDGER_REFUSED:422' }
    const next = nextStep(invoice({ status: 'FUNDING_PENDING' }), failed, eva, en)
    expect(next.action).toBe('retry')
    expect(next.text).toMatch(/entry may already exist in the ledger/)
    expect(next.text).toMatch(/Before retrying, check the ledger and customer transaction records/)
    expect(next.text).not.toContain('was not booked')
    expect(failureText(failed.failure, en).text).toMatch(/refused a posting attempt/)
  })

  it('blocks actions on unknown accounting data and distinguishes omitted list state from explicit null', () => {
    for (const status of ['APPROVED', 'FUNDED'] as const) {
      expect(nextStep(invoice({ status }), null, eva, en, null, false).action).toBeUndefined()
      expect(nextStep(invoice({ status }), booking('FAILED'), eva, en, null, false).action).toBeUndefined()
    }
    const funded = invoice({ status: 'FUNDED' })
    expect(rowHint(receivableRowSchema.parse({ receivable: funded }), en)).toMatch(/unavailable/)
    expect(rowHint(receivableRowSchema.parse({ receivable: funded, accounting: null }), en)).toBe('Match a payment')
  })

  it('marks exactly one current step until the invoice is closed', () => {
    for (const status of RECEIVABLE_STATUSES) {
      const closed = status === 'SETTLED' || status === 'RECOURSED'
      expect(steps(invoice({ status }), null, en).filter(step => step.state === 'current'), status).toHaveLength(closed ? 0 : 1)
    }
    expect(steps(invoice({ status: 'FUNDING_PENDING' }), booking('FAILED'), en)[3].state).toBe('failed')
    expect(steps(invoice({ status: 'SETTLED' }), booking('FAILED'), en)[4].state, 'the reserve was not paid out').toBe('failed')
  })
})

describe('what the officer types and reads', () => {
  it('reads amounts the Czech and the English way without rounding', () => {
    expect(['1 234,5', '1234.50', '999999999999999,99', '007'].map(parseAmount)).toEqual(['1234.50', '1234.50', '999999999999999.99', '7.00'])
    for (const bad of ['', '0', '0,00', '-5', '1,234', '1.234,50', 'abc', '1e5']) expect(parseAmount(bad), bad).toBeNull()
  })

  it('displays large decimal amounts and accepts the full stored input range', () => {
    expect(formatFactoringMoney('60000000000000000.01', 'cs-CZ').normalize('NFKC')).toBe('60 000 000 000 000 000,01 Kč')
    expect(formatFactoringMoney('120000000000000000.09', 'en-GB').normalize('NFKC')).toBe('CZK 120,000,000,000,000,000.09')
    expect(formatFactoringMoney('0.01', 'en-GB').normalize('NFKC')).toBe('CZK 0.01')
    expect(parseAmount('99999999999999999,99')).toBe('99999999999999999.99')
    expect(parseAmount('100000000000000000.00')).toBeNull()
    expect(parseAmount('60000000000000000.01')).toBe('60000000000000000.01')
    expect(parseAmount('00060000000000000000.01')).toBe('60000000000000000.01')
  })

  it('keeps exact thresholds even when displayed percentages round to the boundary', () => {
    const limit = amountCents('60000000000000000.00')
    expect(usageTone(amountCents('47999999999999999.99'), limit)).toBeUndefined()
    expect(usageTone(amountCents('48000000000000000.00'), limit)).toBe('warning')
    expect(usageTone(amountCents('59999999999999999.99'), limit)).toBe('warning')
    expect(usageTone(limit, limit)).toBe('danger')
    expect(amountRatio(amountCents('59999999999999999.99'), limit)).toBe(1)
    expect(amountRatio(limit, BigInt(0))).toBe(0)
    const huge = amountCents('60000000000000000.01')
    const tiny = amountCents('0.01')
    expect(amountRatio(huge, tiny)).toBe(1)
    expect(formatAmountPercentage(huge, tiny, 'en-GB').normalize('NFKC')).toBe('600,000,000,000,000,000,100%')
    expect(formatAmountPercentage(amountCents('1.00'), amountCents('3.00'), 'cs-CZ').normalize('NFKC')).toBe('33,33 %')
    expect(formatAmountPercentage(limit, BigInt(0), 'en-GB')).toBe('0%')
  })

  it('counts days overdue only while the buyer still owes', () => {
    expect(daysOverdue({ status: 'FUNDED', dueDate: '2026-12-01' }, '2026-12-18')).toBe(17)
    expect(daysOverdue({ status: 'FUNDED', dueDate: '2026-12-18' }, '2026-12-18')).toBe(0)
    expect(daysOverdue({ status: 'SETTLED', dueDate: '2026-12-01' }, '2026-12-18')).toBe(0)
  })

  it('counts amounts exactly and days in Czech', () => {
    expect(subtractAmount('999999999999999.99', '0.01')).toBe('999999999999999.98')
    expect([subtractAmount('1.00', '0.95'), subtractAmount('5.00', '5.00'), lowerAmount('9.00', '10.00')]).toEqual(['0.05', '0.00', '9.00'])
    expect([1, 3, 5, 21].map(days => daysText(days, cs))).toEqual(['1 den', '3 dny', '5 dní', '21 dní'])
  })

  it('names the cause it knows and admits the one it does not', () => {
    expect(failureText('LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED', en).text).toMatch(/accounting day .* closed/)
    expect(failureText('TRANSACTION_REFUSED:422', en).text).toMatch(/refused a recording attempt.*may already exist.*support/)
    expect(failureText('LEDGER_REFUSED:403', en).text).toMatch(/not allowed/)
    for (const old of ['Remote accounting refused: ClientWebApplicationException', '']) {
      expect(failureText(old, en)).toEqual({ text: expect.stringMatching(/cause is unknown/), code: old })
    }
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
    const company = ['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_CREDIT_RISK', 'ROLE_VIEWER', 'ROLE_AUDITOR']
      .map(role => hasPermission([role], 'factoring:company'))
    expect(company).toEqual([true, true, false, true, false])
    expect(pathAllowedByRoles('/factoring/invoices/1', ['ROLE_AUDITOR'])).toBe(false)
    expect(pathAllowedByRoles('/factoring/invoices/1', ['ROLE_CREDIT_RISK'])).toBe(true)
  })
})
