// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { ROLES } from '@/lib/auth/roles'
import { approvalHosts } from '@/lib/approvals/pendingUpstream'
import { isValidIban, normalizeIban } from '@/lib/validation/iban'
import type { ActionField } from './contract'
import type { MakerArgs, MakerCommand } from './makerContract'

const staff = [ROLES.ADMIN, ROLES.OPERATOR]
const payments = [...staff, ROLES.PAYMENTS]
const uuid = (description: string): ActionField => ({ type: 'string', format: 'uuid', required: true, description })
const text = (description: string, maxLength: number, required = true): ActionField =>
  ({ type: 'string', required, minLength: 1, maxLength, description })
const option = (description: string, values: readonly string[], required = true): ActionField =>
  ({ type: 'string', required, enum: values, description })
const plain = (value: unknown) => typeof value === 'string' && value === value.trim() && !!value && !/[\p{Cc}\p{Cf}]/u.test(value)

const commonRejections = ['INSUFFICIENT_FUNDS', 'AMOUNT_LIMIT_EXCEEDED', 'AML_HOLD', 'SANCTIONS_HIT', 'TECHNICAL_ERROR']
const endpoints = {
  'domestic-payment': {
    action: 'domestic-payment.transitionStatus', path: '/api/v1/domestic-payments/',
    statuses: ['VALIDATED', 'SENT_TO_CLEARING', 'SETTLED', 'REJECTED', 'RETURNED', 'CANCELLED'],
    reasons: [...commonRejections, 'INVALID_ACCOUNT_NUMBER', 'INVALID_BANK_CODE', 'BENEFICIARY_ACCOUNT_CLOSED',
      'FRAUD_SUSPECTED', 'DEBTOR_ACCOUNT_BLOCKED'],
  },
  'sepa-payment': {
    action: 'sepaPayment.transitionStatus', path: '/api/v1/sepa-payments/',
    statuses: ['VALIDATED', 'PROCESSING', 'COMPLETED', 'REJECTED', 'RETURNED', 'CANCELLED'],
    reasons: [...commonRejections, 'INVALID_IBAN', 'ACCOUNT_CLOSED', 'ACCOUNT_FROZEN', 'INVALID_BIC'],
  },
}

function transition(source: keyof typeof endpoints): MakerCommand {
  const spec = endpoints[source]
  return {
    action: spec.action, key: approvalHosts[source], method: 'PATCH', roles: payments, permission: 'payments:create',
    description: 'Propose one native ' + source + ' status transition. Only an independent checker may vote.',
    fields: {
      paymentId: uuid('Payment UUID from the owning rail'),
      targetStatus: option('Requested next payment status', spec.statuses),
      rejectReason: option('Service rejection code, only for REJECTED', spec.reasons, false),
      rejectDetail: text('Optional rejection detail without personal data', 255, false),
    },
    endpoint: args => spec.path + z.uuid().parse(args.paymentId) + '/status',
    validate: ({ targetStatus, rejectReason, rejectDetail }) => spec.statuses.includes(String(targetStatus))
      && (targetStatus === 'REJECTED'
        ? spec.reasons.includes(String(rejectReason)) && (rejectDetail === undefined || plain(rejectDetail))
        : rejectReason === undefined && rejectDetail === undefined),
    body: ({ targetStatus, rejectReason, rejectDetail }) => ({
      targetStatus, ...(rejectReason !== undefined && { rejectReason }), ...(rejectDetail !== undefined && { rejectDetail }),
    }),
  }
}

const reference = /^[A-Z0-9][A-Z0-9/.-]{0,15}$/
const bic = /^[A-Z]{6}[A-Z0-9]{2}(?:[A-Z0-9]{3})?$/
const isoCurrencies = new Set(Intl.supportedValuesOf('currency'))
const swiftTypes = ['MT103', 'MT202', 'MT900', 'MT910', 'MT940', 'MT950', 'MT199']

// A native idempotency reference is opaque text. Preserve it exactly; an absent
// reference on a consent is different from the ID of this operator interaction.
function originalKey(value: unknown) {
  return typeof value === 'string' && /^[!-~]{1,255}$/.test(value)
}

function validSwift(args: MakerArgs) {
  const { senderBic, receiverBic, messageType, transactionReference, relatedReference, valueDate, amountMinorUnits,
    currency, orderingCustomerAccountId, orderingCustomerAccount, beneficiaryAccount } = args
  return Object.values(args).every(plain) && swiftTypes.includes(String(messageType))
    && originalKey(args.idempotencyKey)
    && (args.orderingPartyId === undefined || z.uuid().safeParse(args.orderingPartyId).success)
    && bic.test(String(senderBic)) && bic.test(String(receiverBic))
    && reference.test(String(transactionReference)) && (relatedReference === undefined || reference.test(String(relatedReference)))
    && z.iso.date().safeParse(valueDate).success && isoCurrencies.has(String(currency))
    && typeof amountMinorUnits === 'string' && /^[1-9]\d{0,18}$/.test(amountMinorUnits)
    && BigInt(amountMinorUnits) <= BigInt('9223372036854775807')
    && (messageType !== 'MT103' || z.uuid().safeParse(orderingCustomerAccountId).success)
    && (orderingCustomerAccount === undefined || /^[A-Z0-9]{1,34}$/.test(String(orderingCustomerAccount)))
    && /^[A-Z0-9]{1,34}$/.test(String(beneficiaryAccount))
}

const scopes = [
  'ACCOUNTS_READ', 'BALANCES_READ', 'TRANSACTIONS_READ', 'STATEMENTS_READ', 'PAYMENTS_INITIATE',
  'PAYMENTS_STATUS_READ', 'DOMESTIC_PAYMENT_INITIATE', 'SIPO_PAYMENT_INITIATE', 'FUNDS_CONFIRMATION',
  'AGENT_QUERY', 'AGENT_INITIATE', 'AGENT_NOTIFY', 'AGENT_ANALYZE',
]
const immediateScopes = [
  'TELEMETRY_RUM', 'MARKETING_COMMS_EMAIL', 'MARKETING_COMMS_PUSH', 'MARKETING_COMMS_INAPP',
  'CREDIT_OFFERS', 'CREDIT_PROFILE_USE', 'CREDIT_AI_AGENT',
]

// A native DTO value only. The console never navigates to it or uses it as a service endpoint.
function validReturnAddress(value: unknown) {
  if (!plain(value) || typeof value !== 'string' || !/^https:\/\//i.test(value)) return false
  try {
    const uri = new URL(value)
    return !uri.username && !uri.password && !uri.hash
  } catch {
    return false
  }
}

function validGrant(args: MakerArgs) {
  if (args.originalRedirectUri !== undefined && !validReturnAddress(args.originalRedirectUri)) return false
  const { granteeId, granteeName, scopes: selected, accountIbans, validTo } = args
  if ((args.originalRequestId !== undefined && !originalKey(args.originalRequestId))
    || (args.tppTransactionId !== undefined && !originalKey(args.tppTransactionId))) return false
  if (!plain(granteeId) || !/^[A-Za-z0-9._:-]{1,255}$/.test(String(granteeId)) || !plain(granteeName)
    || !z.iso.datetime({ offset: true }).safeParse(validTo).success || Date.parse(String(validTo)) <= Date.now()) return false
  if (!Array.isArray(selected) || !selected.length || new Set(selected).size !== selected.length
    || !(selected.every(item => scopes.includes(item)) || selected.every(item => immediateScopes.includes(item)))) return false
  return accountIbans === undefined || (Array.isArray(accountIbans) && accountIbans.length > 0
    && new Set(accountIbans).size === accountIbans.length
    && accountIbans.every(item => typeof item === 'string' && item === normalizeIban(item) && isValidIban(item)))
}

export const railCommands: MakerCommand[] = [
  transition('domestic-payment'),
  transition('sepa-payment'),
  {
    action: 'sctInstPayment.recall', key: approvalHosts['sepa-instant'], permission: 'payments:create',
    // Recall uses the existing resource-scoped operator grant in the tenant policy.
    roles: [ROLES.OPERATOR], method: 'POST',
    description: 'Request a recall of one settled SCT Inst payment for separate review.',
    fields: {
      paymentId: uuid('Settled SCT Inst payment UUID'),
      reason: option('Recall reason code', ['FRAUD', 'DUPLICATE', 'WRONG_AMOUNT', 'WRONG_BENEFICIARY']),
    },
    endpoint: args => '/api/v1/sepa-instant/' + z.uuid().parse(args.paymentId) + '/recall',
    body: ({ reason }) => ({ reason }),
  },
  {
    action: 'swift.send', key: approvalHosts.swift, permission: 'payments:create', roles: staff, method: 'POST',
    description: 'Propose one SWIFT message using positive minor units as text. Check the original order before release.',
    fields: {
      idempotencyKey: text('Exact original SWIFT idempotency key. Preserve case and punctuation.', 255),
      orderingPartyId: { ...uuid('Original customer party UUID only if present on the approved request'), required: false },
      messageType: option('SWIFT message type', swiftTypes),
      senderBic: text('Sender BIC, 8 or 11 characters', 11), receiverBic: text('Receiver BIC, 8 or 11 characters', 11),
      transactionReference: text('Transaction reference', 16), relatedReference: text('Related reference', 16, false),
      valueDate: { type: 'string', format: 'date', required: true, description: 'Value date in YYYY-MM-DD format' },
      currency: text('ISO 4217 currency code', 3), amountMinorUnits: text('Positive minor units as decimal digits', 19),
      orderingCustomerAccountId: { ...uuid('Ordering account UUID, required for MT103'), required: false },
      orderingCustomerAccount: text('Ordering account number', 34, false),
      orderingCustomerName: text('Ordering name', 140, false),
      beneficiaryAccount: text('Beneficiary account number', 34), beneficiaryName: text('Beneficiary name', 140),
      remittanceInfo: text('Remittance information', 140, false),
      chargeCode: option('Charge allocation', ['OUR', 'SHA', 'BEN'], false),
      priority: option('SWIFT priority', ['NORMAL', 'URGENT', 'SYSTEM'], false),
    },
    validate: validSwift, endpoint: () => '/api/v1/swift',
    body: args => ({
      idempotencyKey: args.idempotencyKey, messageType: args.messageType, senderBic: args.senderBic, receiverBic: args.receiverBic,
      transactionReference: args.transactionReference, relatedReference: args.relatedReference,
      valueDate: String(args.valueDate).replaceAll('-', ''), currency: args.currency, amountMinorUnits: args.amountMinorUnits,
      orderingCustomerAccountId: args.orderingCustomerAccountId, orderingCustomerAccount: args.orderingCustomerAccount,
      orderingCustomerName: args.orderingCustomerName, beneficiaryAccount: args.beneficiaryAccount,
      beneficiaryName: args.beneficiaryName, remittanceInfo: args.remittanceInfo, chargeCode: args.chargeCode, priority: args.priority,
    }),
  },
  {
    action: 'consent.grant', key: approvalHosts.consent, permission: 'agent:execute', roles: staff, method: 'POST',
    description: 'Propose one scoped grant. Verify the grantee and evidence. The consent service determines SCA.',
    fields: {
      originalRedirectUri: text('Exact approved HTTPS callback, only when present in the grant.', 2048, false),
      originalRequestId: text('Original X-Request-ID, if present. Leave empty when absent.', 255, false),
      tppTransactionId: text('Original third-party transaction ID in the body, if present. Keep separate from X-Request-ID.', 255, false),
      partyId: uuid('Party granting consent'), granteeId: text('Registered grantee identifier', 255),
      granteeType: option('Grantee kind', ['TPP', 'BANK_AGENT', 'CUSTOMER_AGENT', 'INTERNAL_SERVICE']),
      granteeName: text('Registered grantee name', 255),
      scopes: { type: 'array', required: true, items: { type: 'string', enum: [...scopes, ...immediateScopes] }, maxItems: 20,
        description: 'Exact requested scopes. Keep immediate and SCA scopes separate.' },
      accountIbans: { type: 'array', items: { type: 'string' }, maxItems: 20, description: 'Specific IBANs, uppercase without spaces' },
      validTo: text('Consent expiry as an ISO timestamp with offset', 35),
    },
    validate: validGrant, endpoint: () => '/api/v1/consents',
    body: args => ({
      partyId: args.partyId, granteeId: args.granteeId, granteeType: args.granteeType,
      granteeName: args.granteeName, scopes: args.scopes, accountIbans: args.accountIbans,
      ...(args.originalRedirectUri !== undefined && { redirectUri: args.originalRedirectUri }),
      validTo: args.validTo, ...(args.tppTransactionId !== undefined && { tppTransactionId: args.tppTransactionId }),
    }),
  },
  {
    action: 'consent.revoke', key: approvalHosts.consent, permission: 'agent:execute', roles: staff, method: 'DELETE',
    description: 'Propose revocation of one active grant for its owning party.',
    fields: { consentId: uuid('Active consent UUID'), partyId: uuid('Grant owner UUID'), reason: text('Withdrawal rationale', 100),
      granteeId: text('Original grantee identifier when provided in the withdrawal query.', 255, false) },
    endpoint: args => '/api/v1/consents/' + z.uuid().parse(args.consentId) + '?partyId=' + z.uuid().parse(args.partyId)
      + (args.granteeId ? '&granteeId=' + encodeURIComponent(String(args.granteeId)) : ''),
    body: ({ reason }) => ({ reason }), validate: args => plain(args.reason)
      && (args.granteeId === undefined || /^[A-Za-z0-9._:-]{1,255}$/.test(String(args.granteeId))),
  },
]
