// SPDX-License-Identifier: Apache-2.0
import { approvalHosts } from '@/lib/approvals/pendingUpstream'
import { ROLES } from '@/lib/auth/roles'
import type { ActionField } from './contract'
import type { MakerCommand } from './makerContract'

const operators = [ROLES.OPERATOR, ROLES.ADMIN]
const officers = [ROLES.LENDING_OFFICER, ROLES.ADMIN]
const payments = [ROLES.PAYMENTS, ROLES.ADMIN]
const uuid = (description: string): ActionField => ({ type: 'string', required: true, format: 'uuid', description })
const text = (description: string, maxLength: number): ActionField => ({
  type: 'string', required: true, minLength: 1, maxLength, description,
})
const reason = text('Reason for the reversal. Do not include personal or account details.', 240)
const currency = text('Upper-case ISO 4217 currency code.', 3)
const amount = text('Positive major-unit decimal as text. Use a point and the currency scale.', 16)
const identifier = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}$/
const feeIdentifier = /^fee-(?!reversal-)[A-Za-z0-9_.:-]+-[A-Za-z0-9_.:-]+-[A-Za-z0-9_.:-]+-([A-Z]{3})$/
const currencies = new Set(Intl.supportedValuesOf('currency'))

function validCurrency(code: unknown): code is string {
  return typeof code === 'string' && currencies.has(code)
}

function clean(value: unknown) {
  return typeof value === 'string' && value.trim() === value && value.length > 0 && !/[\p{C}\p{Zl}\p{Zp}]/u.test(value)
}

// Money inputs remain text through confirmation. Only emit a DTO number when JSON
// serialisation retains its exact decimal value, including for three-place currencies.
function validAmount(value: unknown, code: unknown) {
  if (!validCurrency(code) || typeof value !== 'string' || !/^(?:0|[1-9]\d{0,10})(?:\.\d{1,4})?$/.test(value)) return false
  const digits = new Intl.NumberFormat('en', { style: 'currency', currency: code }).resolvedOptions().maximumFractionDigits
  const scale = value.split('.')[1]?.length ?? 0
  return digits !== undefined && scale <= digits && Number(value) > 0 && Number(value).toFixed(scale) === value
}

const balanceMovements = (['credit', 'debit'] as const).map((direction): MakerCommand => ({
  action: 'balance.' + direction, key: approvalHosts.balance, permission: 'agent:execute', roles: operators, method: 'POST',
  description: direction === 'credit' ? 'Credit one account under an independent review.' : 'Debit one account under an independent review.',
  fields: { accountId: uuid('Account to adjust.'), amount, currency, referenceId: uuid('Unique adjustment reference. Reuse on retry.') },
  validate: args => validAmount(args.amount, args.currency),
  endpoint: args => '/api/v1/balances/' + args.accountId + '/' + direction,
  body: args => ({ amount: Number(args.amount), currency: args.currency, referenceId: args.referenceId }),
}))

export const financialCommands: MakerCommand[] = [
  {
    action: 'transaction.reverse', key: approvalHosts.transaction, permission: 'transactions:reverse',
    roles: operators, method: 'POST', description: 'Reverse one completed transaction with the original request key.',
    fields: {
      transactionId: uuid('Original completed transaction.'), reason,
      originalIdempotencyKey: text('Exact idempotencyKey from the original reversal body.', 100),
    },
    validate: args => clean(args.reason) && clean(args.originalIdempotencyKey),
    endpoint: args => '/api/v1/transactions/' + args.transactionId + '/reverse',
    body: args => ({ idempotencyKey: args.originalIdempotencyKey, reason: args.reason }),
  },
  {
    action: 'ledger.reverse', key: approvalHosts.ledger, permission: 'agent:execute',
    roles: [ROLES.OPERATOR], method: 'POST', description: 'Reverse a posted journal with the authenticated staff identity.',
    fields: { journalId: uuid('Original posted journal.'), reason },
    validate: args => clean(args.reason),
    endpoint: args => '/api/v1/journals/' + args.journalId + '/reverse',
    body: (args, { subject }) => ({ reason: args.reason, reversedBy: subject }),
  },
  ...balanceMovements,
  {
    action: 'billing.post', key: approvalHosts.billing, permission: 'agent:execute', roles: operators, method: 'POST',
    description: 'Assess and post the applicable fees for one account, cycle and currency.',
    fields: { cycleId: text('Billing cycle identifier.', 64), accountId: text('Billing account identifier.', 64), currency },
    validate: args => typeof args.cycleId === 'string' && identifier.test(args.cycleId)
      && typeof args.accountId === 'string' && identifier.test(args.accountId) && validCurrency(args.currency),
    endpoint: args => '/api/v1/fees/post?' + new URLSearchParams({
      cycleId: String(args.cycleId), accountId: String(args.accountId), currency: String(args.currency),
    }),
    body: () => null,
  },
  {
    action: 'billing.reverse', key: approvalHosts.billing, permission: 'agent:execute', roles: operators, method: 'POST',
    description: 'Reverse one posted fee identified by its original assessment key.',
    fields: { feeKey: text('Original fee-cycle-account-feeId-currency key, not the reversal key.', 160), reason },
    validate: args => {
      const match = typeof args.feeKey === 'string' && feeIdentifier.exec(args.feeKey)
      return !!match && validCurrency(match[1]) && clean(args.reason)
    },
    endpoint: args => '/api/v1/fees/reverse?' + new URLSearchParams({ idempotencyKey: String(args.feeKey) }),
    body: args => ({ reason: args.reason }),
  },
  {
    action: 'clearingBatch.settle', key: approvalHosts.clearing, permission: 'payments:create', roles: payments, method: 'POST',
    description: 'Request settlement of one reconciled clearing batch.',
    fields: { batchId: uuid('Clearing batch to settle.') },
    endpoint: args => '/api/v1/clearing/batches/' + args.batchId + '/settle',
    body: () => null,
  },
  {
    action: 'fx.convert', key: approvalHosts.fx, permission: 'payments:create', roles: [...operators, ROLES.PAYMENTS], method: 'POST',
    description: 'Convert between two different currencies for the verified party.',
    fields: {
      partyId: uuid('Party whose currency pockets are used.'),
      // Ignored by the conversion use case, but included in the intercepted DTO fingerprint.
      accountId: { ...uuid('Legacy account UUID only if included in the original proposal.'), required: false },
      partyName: { ...text('Legacy party label only if included in the original proposal. Never used for screening.', 160), required: false },
      originalIdempotencyKey: text('Exact Idempotency-Key used to submit this FX conversion.', 255),
      fromCurrency: { ...currency, description: 'Source ISO 4217 currency code.' },
      toCurrency: { ...currency, description: 'Destination ISO 4217 currency code.' },
      fromAmountMinorUnits: text('Positive whole minor units as text, without a decimal point.', 16),
    },
    validate: args => typeof args.originalIdempotencyKey === 'string'
      && /^[!-~](?:[ -~]{0,253}[!-~])?$/.test(args.originalIdempotencyKey)
      && (args.partyName === undefined || clean(args.partyName))
      && validCurrency(args.fromCurrency) && validCurrency(args.toCurrency)
      && args.fromCurrency !== args.toCurrency && typeof args.fromAmountMinorUnits === 'string'
      && /^[1-9]\d{0,15}$/.test(args.fromAmountMinorUnits)
      && Number.isSafeInteger(Number(args.fromAmountMinorUnits)),
    endpoint: () => '/api/v1/fx/convert',
    body: args => ({
      partyId: args.partyId, fromCurrency: args.fromCurrency, toCurrency: args.toCurrency,
      fromAmountMinorUnits: Number(args.fromAmountMinorUnits),
      ...(args.accountId === undefined ? {} : { accountId: args.accountId }),
      ...(args.partyName === undefined ? {} : { partyName: args.partyName }),
    }),
  },
  {
    action: 'lending.disburse', key: approvalHosts.lending, permission: 'agent:execute', roles: officers, method: 'POST',
    description: 'Disburse one approved loan application under the lending service policy.',
    fields: { applicationId: uuid('Approved loan application.') },
    endpoint: args => '/api/v1/lending/applications/' + args.applicationId + '/disburse',
    body: () => null,
  },
  {
    action: 'lending.collateralRegister', key: approvalHosts.lending, permission: 'agent:execute',
    roles: [...officers, ROLES.CREDIT_RISK, ROLES.COMPLIANCE], method: 'POST',
    description: 'Register collateral for a loan. The lending collateral checker must still decide the registration.',
    fields: {
      loanId: uuid('Loan receiving the collateral.'),
      type: { ...text('Collateral type.', 16), enum: ['REAL_ESTATE', 'VEHICLE', 'SECURITIES', 'CASH_DEPOSIT', 'GUARANTEE', 'OTHER'] },
      description: { ...text('Short asset label without personal data.', 160), required: false },
      marketValue: amount, currency,
      haircut: text('Decimal fraction between 0 and 1 inclusive, up to four decimal places.', 6),
    },
    validate: args => validAmount(args.marketValue, args.currency)
      && typeof args.haircut === 'string' && /^(?:0(?:\.\d{1,4})?|1(?:\.0{1,4})?)$/.test(args.haircut)
      && (args.description === undefined || clean(args.description)),
    endpoint: args => '/api/v1/lending/loans/' + args.loanId + '/collateral',
    body: args => ({
      type: args.type, marketValue: { amount: Number(args.marketValue), currency: args.currency }, haircut: Number(args.haircut),
      ...(args.description === undefined ? {} : { description: args.description }),
    }),
  },
]
