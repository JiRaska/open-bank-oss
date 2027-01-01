// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it, vi } from 'vitest'
import { ROLES } from '@/lib/auth/roles'
import { financialCommands } from '@/lib/agent/actions/makerFinancial'
import { checkedQueue } from '@/lib/agent/actions/pendingDecisions'
import { checkedArguments } from '@/lib/agent/actions/schema'
import type { MakerArgs, MakerCommand } from '@/lib/agent/actions/makerContract'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))

const target = '2de09913-65a0-4b4d-8be8-32b2c9077639'
const binding = { subject: 'efb186de-38d9-4c45-87b0-6a4171469412', requestId: '905a4408-d008-46c5-bbe5-fc34eddae1b8' }
const reason = 'Duplicate assessment'
const movement = { accountId: target, amount: '10.05', currency: 'CZK', referenceId: binding.requestId }
const assessment = { cycleId: 'cycle-01', accountId: 'account-07', currency: 'CZK' }
const feeKey = 'fee-cycle-01-account-07-fee-03-CZK'
const originalIdempotencyKey = 'payment:batch-2027.1/02'
const fx = { originalIdempotencyKey, partyId: target, fromCurrency: 'EUR', toCurrency: 'CZK', fromAmountMinorUnits: '12345' }
const collateral = { loanId: target, type: 'CASH_DEPOSIT', marketValue: '820.75', currency: 'EUR', haircut: '0.125' }

function command(action: string) {
  const match = financialCommands.find(row => row.action === action)
  if (!match) throw new Error('Missing financial command ' + action)
  return match
}

function accepts(spec: MakerCommand, args: MakerArgs) {
  const form = {
    name: spec.action, permission: spec.permission, fields: spec.fields, effect: 'submit' as const,
    description: spec.description, path: '/system/agent', execute: async () => new Response(),
  }
  return checkedArguments(form, args) && (spec.validate?.(args) ?? true)
}

const routes: [string, MakerArgs, string][] = [
  ['transaction.reverse', { transactionId: target, originalIdempotencyKey, reason }, '/transactions/' + target + '/reverse'],
  ['ledger.reverse', { journalId: target, reason }, '/journals/' + target + '/reverse'],
  ['balance.credit', movement, '/balances/' + target + '/credit'],
  ['balance.debit', movement, '/balances/' + target + '/debit'],
  ['billing.post', assessment, '/fees/post?cycleId=cycle-01&accountId=account-07&currency=CZK'],
  ['billing.reverse', { feeKey, reason }, '/fees/reverse?idempotencyKey=' + feeKey],
  ['clearingBatch.settle', { batchId: target }, '/clearing/batches/' + target + '/settle'],
  ['fx.convert', fx, '/fx/convert'],
  ['lending.disburse', { applicationId: target }, '/lending/applications/' + target + '/disburse'],
  ['lending.collateralRegister', collateral, '/lending/loans/' + target + '/collateral'],
]

describe('native financial maker commands', () => {
  it('pins the money operations to the same service and action as their checker queue', () => {
    expect(financialCommands).toHaveLength(routes.length)
    for (const spec of financialCommands) {
      const domain = spec.key.replace(/-service$/, '')
      expect(checkedQueue(domain, spec.action)?.key).toBe(spec.key)
      expect(spec.roles).not.toContain(ROLES.API)
      expect(spec.roles).not.toContain(ROLES.VIEWER)
    }
    expect(command('ledger.reverse').roles).toEqual([ROLES.OPERATOR])
    expect(command('fx.convert').roles).toContain(ROLES.PAYMENTS)
    expect(checkedQueue('fx', 'fx.convert')?.checkers).not.toContain(ROLES.PAYMENTS)
    expect(command('clearingBatch.settle').roles).toEqual([ROLES.PAYMENTS, ROLES.ADMIN])
    expect(command('lending.disburse').roles).toEqual([ROLES.LENDING_OFFICER, ROLES.ADMIN])
    expect(command('lending.collateralRegister').roles).toContain(ROLES.CREDIT_RISK)
    expect(checkedQueue('lending', 'lending.collateralRegister')?.checkers).not.toContain(ROLES.CREDIT_RISK)
  })

  it.each(routes)('uses the exact service POST and a closed schema for %s', (action, args, suffix) => {
    const spec = command(action)
    expect(spec.method).toBe('POST')
    expect(accepts(spec, args)).toBe(true)
    expect(spec.endpoint(args)).toBe('/api/v1' + suffix)
    for (const field of ['subject', 'reversedBy', 'makerId', 'headers', 'url', 'idempotencyKey', 'approvalId', 'token']) {
      expect(accepts(spec, { ...args, [field]: target })).toBe(false)
    }
    for (const [field, schema] of Object.entries(spec.fields)) {
      if (schema.format === 'uuid') expect(accepts(spec, { ...args, [field]: '../other?target=' + target })).toBe(false)
    }
  })

  it('binds transaction retries to the request key and journal reversal to the verified subject', () => {
    const arbitrary = { reason, originalIdempotencyKey, idempotencyKey: target, reversedBy: target }
    expect(command('transaction.reverse').body(arbitrary, binding)).toEqual({ reason, idempotencyKey: originalIdempotencyKey })
    expect(command('ledger.reverse').body(arbitrary, binding)).toEqual({ reason, reversedBy: binding.subject })
    expect(command('billing.reverse').body({ feeKey, reason }, binding)).toEqual({ reason })
    expect(command('billing.post').body(assessment, binding)).toBeNull()
    expect(command('lending.disburse').body({ applicationId: target }, binding)).toBeNull()
    expect(command('clearingBatch.settle').body({ batchId: target }, binding)).toBeNull()
  })

  it('preserves non-UUID native keys and rejects missing, ambiguous or oversized values', () => {
    const reversal = command('transaction.reverse')
    const conversion = command('fx.convert')
    const transfer = { transactionId: target, reason }
    expect(accepts(reversal, transfer)).toBe(false)
    expect(accepts(reversal, { ...transfer, originalIdempotencyKey: 'q'.repeat(100) })).toBe(true)
    expect(accepts(reversal, { ...transfer, originalIdempotencyKey: 'q'.repeat(101) })).toBe(false)
    expect(accepts(conversion, { ...fx, originalIdempotencyKey: 'q'.repeat(255) })).toBe(true)
    expect(accepts(conversion, { ...fx, originalIdempotencyKey: 'q'.repeat(256) })).toBe(false)
    for (const key of [undefined, '', '   ', ' invalid', 'abc\r\nX-One: two', 'abc\tdef', 33]) {
      expect(accepts(reversal, { ...transfer, originalIdempotencyKey: key })).toBe(false)
      expect(accepts(conversion, { ...fx, originalIdempotencyKey: key })).toBe(false)
    }
    expect(accepts(conversion, { ...fx, originalIdempotencyKey: 'non-ascii-ß' })).toBe(false)
  })

  it('requires positive exact decimal text and protects minor units from JS rounding', () => {
    for (const action of ['balance.credit', 'balance.debit']) {
      const spec = command(action)
      expect(spec.body(movement, binding)).toEqual({ amount: 10.05, currency: 'CZK', referenceId: binding.requestId })
      for (const amount of ['0', '0.000', '-1', '+1', '.1', '01', '1.001', '5e2', '1 000', 'NaN', '1,09', 1.5]) {
        expect(accepts(spec, { ...movement, amount })).toBe(false)
      }
      expect(accepts(spec, { ...movement, currency: 'JPY' })).toBe(false)
      expect(accepts(spec, { ...movement, currency: 'QQQ' })).toBe(false)
      expect(accepts(spec, { ...movement, currency: 'KWD', amount: '1.125' })).toBe(true)
    }
    const conversion = command('fx.convert')
    expect(conversion.body(fx, binding)).toEqual({
      partyId: target, fromCurrency: 'EUR', toCurrency: 'CZK', fromAmountMinorUnits: 12345,
    })
    expect(accepts(conversion, { ...fx, toCurrency: fx.fromCurrency })).toBe(false)
    for (const value of ['-2', '1.3', '1e2', '9007199254740993', '0', 40]) {
      expect(accepts(conversion, { ...fx, fromAmountMinorUnits: value })).toBe(false)
    }
  })

  it('preserves deprecated FX request evidence only when the original approval included it', () => {
    const convert = command('fx.convert')
    const expected = convert.body(fx, binding)
    expect(expected).not.toHaveProperty('accountId')
    expect(expected).not.toHaveProperty('partyName')
    for (const extra of [{ accountId: binding.requestId }, { partyName: 'Original label' },
      { accountId: binding.requestId, partyName: 'Original label' }]) {
      expect(accepts(convert, { ...fx, ...extra })).toBe(true)
      expect(convert.body({ ...fx, ...extra }, binding)).toEqual({ ...expected, ...extra })
    }
    for (const extra of [{ accountId: 'external' }, { partyName: 'bad\nlabel' }, { partyName: ' ambiguous' }]) {
      expect(accepts(convert, { ...fx, ...extra })).toBe(false)
    }
  })

  it('constructs the only nested DTO from the closed collateral type and verified amount', () => {
    const register = command('lending.collateralRegister')
    expect(register.body(collateral, binding)).toEqual({
      type: 'CASH_DEPOSIT', marketValue: { amount: 820.75, currency: 'EUR' }, haircut: 0.125,
    })
    for (const change of [{ type: 'EQUITY' }, { marketValue: { amount: 1 } }, { description: 'bad\ntext' }, { haircut: '-0.5' }, { haircut: '1.1' }]) {
      expect(accepts(register, { ...collateral, ...change })).toBe(false)
    }
  })

  it('forbids query injection, unbound keys, blank reasons and control characters', () => {
    for (const bad of ['x&action=execute', '../other', 'https://invalid', 'cycle#id']) {
      expect(accepts(command('billing.post'), { ...assessment, cycleId: bad })).toBe(false)
      expect(accepts(command('billing.reverse'), { feeKey: bad, reason })).toBe(false)
    }
    expect(accepts(command('billing.reverse'), { feeKey: feeKey.replace('fee-', 'fee-reversal-'), reason })).toBe(false)
    expect(accepts(command('ledger.reverse'), { journalId: target, reason: 'two\nlines' })).toBe(false)
  })
})
