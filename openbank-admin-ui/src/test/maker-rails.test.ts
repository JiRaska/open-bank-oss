// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it, vi } from 'vitest'
import { ROLES } from '@/lib/auth/roles'
import { railCommands } from '@/lib/agent/actions/makerRails'
import { checkedArguments } from '@/lib/agent/actions/schema'
import type { MakerArgs, MakerCommand } from '@/lib/agent/actions/makerContract'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))

const paymentId = 'c0d3a812-ffcc-4efa-b2cc-ff2aa4cc3384'
const subject = 'user-42'
const requestId = '79dca137-fab1-408b-8cd2-90250203ab28'
const binding = { subject, requestId }

function command(action: string) {
  return railCommands.find(tool => tool.action === action)!
}

function accepts(tool: MakerCommand, args: MakerArgs) {
  return checkedArguments({ fields: tool.fields } as Parameters<typeof checkedArguments>[0], args)
    && (!tool.validate || tool.validate(args))
}

const order = {
  idempotencyKey: 'pay-2024-001', messageType: 'MT103', senderBic: 'KOMBCZPP', receiverBic: 'DEUTDEDBXXX', transactionReference: 'ORDER-1',
  valueDate: '2028-02-29', currency: 'CZK', amountMinorUnits: '9007199254740993',
  orderingCustomerAccountId: paymentId, beneficiaryAccount: 'ABCD123456', beneficiaryName: 'Sample company',
}
const grant = {
  partyId: paymentId, granteeId: 'approved-tpp', granteeName: 'Sample grantee', granteeType: 'TPP',
  scopes: ['ACCOUNTS_READ'], validTo: '2098-01-01T10:00:00Z', accountIbans: ['DE89370400440532013000'],
}

describe('native maker rail commands', () => {
  it.each([
    ['domestic-payment.transitionStatus', 'PATCH', '/api/v1/domestic-payments/' + paymentId + '/status',
      { paymentId, targetStatus: 'VALIDATED' }, { targetStatus: 'VALIDATED' }],
    ['sepaPayment.transitionStatus', 'PATCH', '/api/v1/sepa-payments/' + paymentId + '/status',
      { paymentId, targetStatus: 'REJECTED', rejectReason: 'INVALID_IBAN', rejectDetail: 'Review complete' },
      { targetStatus: 'REJECTED', rejectReason: 'INVALID_IBAN', rejectDetail: 'Review complete' }],
    ['sctInstPayment.recall', 'POST', '/api/v1/sepa-instant/' + paymentId + '/recall',
      { paymentId, reason: 'DUPLICATE' }, { reason: 'DUPLICATE' }],
    ['swift.send', 'POST', '/api/v1/swift', order, { ...order, valueDate: '20280229' }],
    ['consent.grant', 'POST', '/api/v1/consents', grant, grant],
    ['consent.revoke', 'DELETE', '/api/v1/consents/' + requestId + '?partyId=' + paymentId,
      { consentId: requestId, partyId: paymentId, reason: 'Withdrawal' }, { reason: 'Withdrawal' }],
  ] as const)('binds %s to the original typed command and service contract', (action, method, url, fields, body) => {
    const tool = command(action)
    expect(accepts(tool, fields)).toBe(true)
    expect(tool.method).toBe(method)
    expect(tool.endpoint(fields)).toBe(url)
    expect(tool.body(fields, binding)).toEqual(body)
    expect(tool.body(fields, { ...binding })).toEqual(body)
    expect(tool.roles).not.toContain(ROLES.DEMO)
    for (const key of ['actor', 'operatorId', 'subject', 'headers', 'url', 'approvalId', 'X-Request-ID', 'X-Customer-Party-Id', 'redirectUri']) {
      expect(accepts(tool, { ...fields, [key]: 'not-a-domain-argument' })).toBe(false)
    }
  })

  it('only admits rail-specific status combinations and resource-scoped recalls', () => {
    const domestic = command('domestic-payment.transitionStatus')
    const sepa = command('sepaPayment.transitionStatus')
    const reject = { paymentId, targetStatus: 'REJECTED', rejectReason: 'INVALID_BANK_CODE' }
    expect(accepts(domestic, reject)).toBe(true)
    // The wire DTO also carries the neutral customer projection. It is not a maker input.
    expect(accepts(domestic, { ...reject, rejectReason: 'DECLINED' })).toBe(false)
    expect(accepts(sepa, reject)).toBe(false)
    expect(accepts(domestic, { paymentId, targetStatus: 'HELD' })).toBe(false)
    expect(accepts(domestic, { paymentId, targetStatus: 'REJECTED' })).toBe(false)
    expect(accepts(sepa, { paymentId, targetStatus: 'VALIDATED', rejectDetail: 'invalid' })).toBe(false)
    expect(accepts(command('sctInstPayment.recall'), { paymentId, reason: 'OTHER' })).toBe(false)
    expect(command('sctInstPayment.recall').roles).toEqual([ROLES.OPERATOR])
    expect(() => domestic.endpoint({ paymentId: '../../accounts' })).toThrow()
  })

  it('uses the exact service-issued SWIFT key and keeps the optional customer reference outside the command', () => {
    const send = command('swift.send')
    const native = { ...order, orderingPartyId: paymentId }
    expect(accepts(send, native)).toBe(true)
    const body = send.body(native, { ...binding, requestId: paymentId })
    expect(body?.idempotencyKey).toBe('pay-2024-001')
    expect(body).not.toHaveProperty('orderingPartyId')
    expect(accepts(send, { ...order, orderingPartyId: '../other' })).toBe(false)
    for (const idempotencyKey of [undefined, '', 'not\r\nallowed', ' padded ', '1'.repeat(256)]) {
      expect(accepts(send, { ...order, idempotencyKey })).toBe(false)
    }
  })

  it.each([{}, { originalRequestId: 'ref-1' }, { tppTransactionId: 'tpp-2' },
    { originalRequestId: 'ref-1', tppTransactionId: 'tpp-2' }])(
    'preserves absent and independent native consent references %j', refs => {
      const propose = command('consent.grant')
      const args = { ...grant, ...refs }
      expect(accepts(propose, args)).toBe(true)
      const body = propose.body(args, binding)
      if ('tppTransactionId' in refs) expect(body?.tppTransactionId).toBe('tpp-2')
      else expect(body).not.toHaveProperty('tppTransactionId')
      expect(body).not.toHaveProperty('originalRequestId')
      expect(JSON.stringify(body)).not.toContain(requestId)
      expect(accepts(propose, { ...args, originalRequestId: 'ref\nheader' })).toBe(false)
      expect(accepts(propose, { ...args, tppTransactionId: '   ' })).toBe(false)
    },
  )

  it('rejects fractional, lossy or over-range money, false dates and incomplete debit references', () => {
    const send = command('swift.send')
    expect(send.roles).toEqual([ROLES.ADMIN, ROLES.OPERATOR])
    for (const patch of [
      { amountMinorUnits: '0' }, { amountMinorUnits: '1.1' }, { amountMinorUnits: '1e2' },
      { amountMinorUnits: 1 }, { amountMinorUnits: '9223372036854775808' }, { orderingCustomerAccountId: undefined },
      { currency: 'ZZZ' }, { valueDate: '2027-02-29' }, { senderBic: '00000000' }, { beneficiaryName: 'bad\nname' },
    ]) expect(accepts(send, { ...order, ...patch })).toBe(false)
  })

  it('keeps SCA and data-processing grants separate and binds revocation to the owning party', () => {
    const tool = command('consent.grant')
    for (const patch of [
      { scopes: [] }, { scopes: ['ACCOUNTS_READ', 'ACCOUNTS_READ'] },
      { scopes: ['MARKETING_COMMS_PUSH', 'PAYMENTS_INITIATE'] }, { scopes: ['ALL'] },
      { accountIbans: ['DE89370400440532013001'] }, { validTo: '2020-01-01T00:00:00Z' },
      { validTo: '2099-12-01T10:01:00' }, { granteeName: '   ' },
    ]) expect(accepts(tool, { ...grant, ...patch })).toBe(false)
    const revoke = command('consent.revoke')
    expect(() => revoke.endpoint({ consentId: paymentId, partyId: '?other' })).toThrow()
    expect(accepts(revoke, { consentId: requestId, reason: 'Missing owner' })).toBe(false)
  })

  it('keeps the approved callback in the body and the grantee in the withdrawal query', () => {
    const create = command('consent.grant')
    const originalRedirectUri = 'https://example.test/consent?state=original'
    const fields = { ...grant, originalRedirectUri }
    expect(accepts(create, fields)).toBe(true)
    expect(create.endpoint(fields)).toBe('/api/v1/consents')
    expect(create.body(fields, binding)?.redirectUri).toBe(originalRedirectUri)
    for (const bad of ['ftp://example.test', 'https://user@example.test', 'https://example.test/#other']) {
      expect(accepts(create, { ...grant, originalRedirectUri: bad })).toBe(false)
    }
    const revoke = command('consent.revoke')
    const withdrawal = { partyId: paymentId, consentId: requestId, reason: 'Expired', granteeId: 'ref:4' }
    expect(accepts(revoke, withdrawal)).toBe(true)
    expect(revoke.endpoint(withdrawal)).toContain('&granteeId=ref%3A4')
    expect(accepts(revoke, { ...withdrawal, granteeId: 'bad&partyId=foo' })).toBe(false)
  })
})
