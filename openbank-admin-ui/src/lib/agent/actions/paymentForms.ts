// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { isValidIban } from '@/lib/validation/iban'
import { parseVopEvidence } from '@/lib/payments/vopEvidence'
import { serverSvcUrl } from '@/lib/services/bff'
import { withStaff } from './staff'
import type { ActionField, OperatorAction } from './contract'

// Staff origination only. No delegation, customer-edge origin, signature, exemption,
// approval reference or idempotency key is accepted from a tool caller.
const domesticRails = ['domestic-standard', 'domestic-instant'] as const
const sepaRails = ['sepa', 'sct-inst'] as const
const amount = z.string().regex(/^(?:0|[1-9]\d{0,11})(?:\.\d{1,2})?$/).refine(raw => Number(raw) > 0)
const railQuote = z.strictObject({ rail: z.enum([...domesticRails, ...sepaRails]), amount })
const printable = (size: number) => z.string().min(1).max(size).refine(value =>
  value === value.trim() && !/[\p{Cc}\p{Cf}]/u.test(value))
const names = { debtorAccountId: z.uuid(), debtorName: printable(70), creditorName: printable(70), amount }
const bankCode = z.string().regex(/^[0-9]{4}$/)

// CzechAccountNumber in libs-domain checks the prefix and base separately.
// The payment service also validates the issuing bank and routing decision.
const accountNumber = z.string().regex(/^(?:\d{1,6}-)?\d{2,10}$/).refine(raw => {
  const [base, prefix = ''] = raw.split('-').reverse()
  const valid = (part: string) => [...part].reverse().reduce((sum, digit, position) =>
    sum + Number(digit) * [1, 2, 4, 8, 5, 10, 9, 7, 3, 6][position], 0) % 11 === 0
  return valid(prefix) && valid(base) && base.replace(/0/g, '').length >= 2
})
const domestic = z.strictObject({
  ...names, rail: z.enum(domesticRails),
  debtorAccountNumber: accountNumber, debtorBankCode: bankCode,
  creditorAccountNumber: accountNumber, creditorBankCode: bankCode,
  transferScope: z.enum(['OWN_ACCOUNTS', 'INTERNAL_CLIENT']),
  variableSymbol: z.string().regex(/^\d{1,10}$/).optional(),
  specificSymbol: z.string().regex(/^\d{1,10}$/).optional(),
  constantSymbol: z.string().regex(/^\d{1,4}$/).optional(),
  messageForPayee: printable(140).optional(),
}).refine(value => Number(value.amount) <= 2_500_000 &&
  (value.debtorAccountNumber !== value.creditorAccountNumber || value.debtorBankCode !== value.creditorBankCode))

const iban = z.string().regex(/^[A-Z]{2}\d{2}[A-Z0-9]{10,30}$/).refine(isValidIban)
const sepa = z.strictObject({
  ...names, rail: z.enum(sepaRails), debtorIban: iban, creditorIban: iban,
  creditorBic: z.string().regex(/^[A-Z]{6}[A-Z0-9]{2}(?:[A-Z0-9]{3})?$/).optional(),
  remittanceInfo: printable(140).optional(),
}).refine(value => value.debtorIban !== value.creditorIban && Number(value.amount) <= 999_999_999.99)

const order = z.union([domestic, sepa])
const text = (description: string, maxLength: number, required = true): ActionField =>
  ({ type: 'string', required, description, maxLength })
const rail = (values: string[]): ActionField => ({ type: 'string', required: true, description: 'Payment rail', enum: values })
const amountField = text('Positive decimal amount in major units, at most two fractional digits', 15)
const payer = {
  debtorAccountId: { ...text('Debtor account UUID', 36), format: 'uuid' as const },
  debtorName: text('Debtor legal name', 70), creditorName: text('Payee legal name', 70), amount: amountField,
}

function decline(status: number) {
  return Response.json({ error: 'payment_unavailable' }, { status })
}

const quote: OperatorAction = {
  name: 'admin.form.payment.review', description: 'Check rail, decimal amount, currency, speed and payee verification requirements.',
  path: '/payments', permission: 'payments:create', effect: 'read',
  fields: { rail: rail([...domesticRails, ...sepaRails]), amount: amountField },
  validate: args => railQuote.safeParse(args).success,
  async execute(args) {
    const input = railQuote.safeParse(args)
    if (!input.success) return decline(400)
    const { rail, amount } = input.data
    const local = rail.startsWith('domestic')
    return Response.json({
      rail, amount, currency: local ? 'CZK' : 'EUR', instant: rail === 'domestic-instant' || rail === 'sct-inst',
      requiresVerificationOfPayee: !local, withinConsoleLimit: Number(amount) <= (local ? 2_500_000 : 999_999_999.99),
      status: 'AMOUNT_CHECKED',
    })
  },
}

// Review fields are bound by the dispatcher. A payee lookup supplies only
// evidence for the operator. Neither this verdict nor amount re-entry signs a
// transaction or proves independent approval.
const review = withStaff('payments:create', async (args, ctx, token) => {
  const validated = order.safeParse(args)
  if (!validated.success) return decline(400)
  const data = validated.data
  const evidence = {
    submission: 'BLOCKED', amount: data.amount, currency: 'creditorIban' in data ? 'EUR' : 'CZK', rail: data.rail,
    reason: 'Payment release requires independent approval and transaction signing. This review cannot send funds.',
  }
  if (!('creditorIban' in data)) return Response.json({ ...evidence, verificationOfPayee: 'DOMESTIC' })

  const response = await fetch(serverSvcUrl('vop-service', 'payments', 8149, '/api/v1/vop/verify'), {
    method: 'POST', cache: 'no-store', redirect: 'error', signal: ctx.signal,
    headers: { authorization: 'Bearer ' + token, 'Content-Type': 'application/json', 'X-Request-Id': ctx.requestId },
    body: JSON.stringify({ creditorIban: data.creditorIban, creditorName: data.creditorName }),
  })
  if (!response.ok) return decline(response.status)
  const verdict = parseVopEvidence(await response.json().catch(() => null))
  if (!verdict) return decline(502)
  if (verdict.status === 'no_match') return decline(409)
  return Response.json({ ...evidence, verificationOfPayee: verdict.status, matchedName: verdict.matchedName })
})

// Both create endpoints can immediately originate a payment. Even a 202
// would only be known after dispatch. Only a service-owned, proposal-only
// endpoint with independent replay of the immutable order could replace this.
const base = {
  path: '/payments', permission: 'payments:create', effect: 'submit', previewOnly: true, retype: 'amount', review,
  execute: async () => decline(403),
} as const

export const paymentForms: OperatorAction[] = [
  quote,
  {
    ...base, name: 'admin.form.payment.domestic',
    description: 'Inspect one CZK draft. Payment submission is blocked pending independent approval and transaction signing.',
    fields: {
      rail: rail([...domesticRails]), ...payer,
      debtorAccountNumber: text('Czech debtor number [prefix-]base', 17), debtorBankCode: text('Four-digit debtor bank code', 4),
      creditorAccountNumber: text('Czech payee number [prefix-]base', 17), creditorBankCode: text('Four-digit payee bank code', 4),
      transferScope: { type: 'string', required: true, enum: ['OWN_ACCOUNTS', 'INTERNAL_CLIENT'], description: 'Payment scope' },
      variableSymbol: text('Variable symbol, digits only', 10, false), specificSymbol: text('Specific symbol, digits only', 10, false),
      constantSymbol: text('Constant symbol, up to four digits', 4, false), messageForPayee: text('Payee message', 140, false),
    },
    validate: args => domestic.safeParse(args).success,
  },
  {
    ...base, name: 'admin.form.payment.sepa',
    description: 'Inspect one EUR draft and verify the payee live. Submission is blocked pending independent approval and transaction signing.',
    fields: {
      rail: rail([...sepaRails]), ...payer,
      debtorIban: text('Debtor IBAN, uppercase without spaces', 34), creditorIban: text('Payee IBAN, uppercase without spaces', 34),
      creditorBic: text('Creditor BIC, 8 or 11 characters', 11, false), remittanceInfo: text('Remittance information', 140, false),
    },
    validate: args => sepa.safeParse(args).success,
  },
]
