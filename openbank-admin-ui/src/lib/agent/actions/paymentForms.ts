// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { hasPermission } from '@/lib/auth/roles'
import { isValidIban, normalizeIban } from '@/lib/validation/iban'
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

const iban = z.string().max(34).refine(value => value === normalizeIban(value) && isValidIban(value))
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
    submission: 'BLOCKED', proposalOnly: true, released: false, amount: data.amount, currency: 'creditorIban' in data ? 'EUR' : 'CZK', rail: data.rail,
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
  if (verdict.status !== 'match') return decline(409)
  return Response.json({ ...evidence, verificationOfPayee: verdict.status, matchedName: verdict.matchedName })
})

type Order = z.infer<typeof order>
const receipt = z.object({
  approvalId: z.uuid(), action: z.enum(['operator.domestic-payment.create', 'operator.sepaPayment.create']),
  state: z.enum(['PENDING', 'REJECTED', 'AWAITING_SIGNATURE']), orderDigest: z.string().regex(/^[0-9a-f]{64}$/),
  released: z.literal(false),
})
const localTarget = { service: 'domestic-payment', port: 8116, action: 'operator.domestic-payment.create' }
const euroTarget = { service: 'sepa-payment', port: 8115, action: 'operator.sepaPayment.create' }

function proposalTarget(value: Order) {
  const target = 'creditorIban' in value ? euroTarget : localTarget
  const path = '/api/v1/' + target.service + 's/operator-proposals'
  return { action: target.action, url: serverSvcUrl(target.service, 'payments', target.port, path) }
}

// Reproduce the typed service DTO from the reviewed fields. This is the entire
// input to the parked-order digest, with no machine/customer origins or actor.
function instruction(data: Order) {
  if ('creditorIban' in data) {
    const { rail, ...body } = data
    return { ...body, type: rail === 'sct-inst' ? 'SCT_INST' : 'SCT', currency: 'EUR' }
  }
  const { rail, ...body } = data
  return { ...body, priority: rail === 'domestic-instant' ? 'INSTANT' : 'STANDARD', currency: 'CZK' }
}

const checker = z.object({ approvalId: z.uuid(), approve: z.boolean() })
function checkerInput(args: Record<string, unknown>) {
  const { approvalId, approve, ...fields } = args
  const decision = checker.safeParse({ approvalId, approve })
  const values = order.safeParse(fields)
  if (!decision.success || !values.success) return null
  return { ...decision.data, values: values.data }
}

const reviewDecision = withStaff('payments:approve', async (args, ctx, token) => {
  if (!hasPermission(ctx.roles, 'payments:create') || !hasPermission(ctx.roles, 'payments:view')) return decline(403)
  const decision = checkerInput(args)
  if (!decision) return decline(400)
  const { approvalId, values } = decision
  const target = proposalTarget(values)
  const response = await fetch(target.url + '/' + approvalId, {
    method: 'GET', cache: 'no-store', redirect: 'error', signal: ctx.signal,
    headers: { authorization: 'Bearer ' + token, 'X-Request-Id': ctx.requestId },
  })
  if (!response.ok) return decline(response.status)
  const row = receipt.safeParse(await response.json().catch(() => null))
  if (!row.success || row.data.approvalId !== approvalId || row.data.action !== target.action || row.data.state !== 'PENDING') return decline(409)
  const inspected = await review(values, ctx)
  if (!inspected.ok) return inspected
  return Response.json({
    ...await inspected.json(), ...row.data, approve: decision.approve,
    consequence: 'The service checks the complete order against the maker record. A separate transaction signature is still required.',
  })
})

const submit = withStaff('payments:create', async (args, ctx, token) => {
  if (ctx.request.nextUrl.pathname !== '/api/agent/operator-review' || ctx.request.method !== 'POST'
    || ctx.request.headers.get('x-openbank-review') !== 'human') return decline(403)
  const decision = 'approvalId' in args ? checkerInput(args) : null
  if ('approvalId' in args && !decision) return decline(400)
  const input = order.safeParse(decision?.values ?? args)
  const proof = ctx.reviewed
  if (!input.success || !proof || proof.rail !== input.data.rail || proof.amount !== input.data.amount
    || proof.submission !== 'BLOCKED' || proof.proposalOnly !== true || proof.released !== false) return decline(409)
  if (decision && !hasPermission(ctx.roles, 'payments:approve')) return decline(403)
  const target = proposalTarget(input.data)
  const body = instruction(input.data)
  if (decision && (proof.approvalId !== decision.approvalId || proof.approve !== decision.approve ||
    proof.action !== target.action || proof.state !== 'PENDING' || !receipt.safeParse(proof).success)) return decline(409)
  // These are the only two proposal endpoints. No execution route, approval header,
  // transaction signature or automatic replay exists on this channel.
  const path = decision ? '/' + decision.approvalId + '/decision' : ''
  const response = await fetch(target.url + path, {
    method: 'POST', cache: 'no-store', redirect: 'error', signal: ctx.signal,
    headers: {
      authorization: 'Bearer ' + token, 'Content-Type': 'application/json',
      'X-Request-Id': ctx.requestId, 'Idempotency-Key': ctx.requestId,
    },
    body: JSON.stringify(decision ? { order: body, approve: decision.approve } : body),
  })
  if (!response.ok) return decline(response.status)
  const saved = receipt.safeParse(await response.json().catch(() => null))
  if (!saved.success || saved.data.action !== target.action) return decline(502)
  if (decision) {
    if (response.status !== 200 || saved.data.approvalId !== decision.approvalId || saved.data.orderDigest !== proof.orderDigest
      || saved.data.state !== (decision.approve ? 'AWAITING_SIGNATURE' : 'REJECTED')) return decline(502)
  } else if (response.status !== 202 || saved.data.state !== 'PENDING') return decline(502)
  return Response.json(saved.data, { status: response.status })
})

const base = {
  path: '/payments', permission: 'payments:create', effect: 'propose', retype: 'amount', review,
  execute: submit,
} as const

const makerForms: OperatorAction[] = [
  quote,
  {
    ...base, name: 'admin.form.payment.domestic',
    description: 'Park a CZK instruction for a different person. This does not release a payment.',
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
    description: 'Verify the payee and park one EUR instruction. This does not release a payment.',
    fields: {
      rail: rail([...sepaRails]), ...payer,
      debtorIban: text('Debtor IBAN, uppercase without spaces', 34), creditorIban: text('Payee IBAN, uppercase without spaces', 34),
      creditorBic: text('Creditor BIC, 8 or 11 characters', 11, false), remittanceInfo: text('Remittance information', 140, false),
    },
    validate: args => sepa.safeParse(args).success,
  },
]

function independentReview(name: string, maker: OperatorAction, currency: 'CZK' | 'EUR'): OperatorAction {
  return {
    ...base, name, permission: 'payments:approve', effect: 'decide', review: reviewDecision,
    execute: withStaff('payments:approve', async (args, ctx) => {
      if (!checkerInput(args)) return decline(400)
      return submit(args, ctx)
    }),
    allowed: roles => hasPermission(roles, 'payments:create') && hasPermission(roles, 'payments:view'),
    description: 'Independently re-enter and decide one unsigned ' + currency +
      ' instruction. The service checks every field. Approval still requires a separate transaction signature for release.',
    fields: {
      ...maker.fields,
      approvalId: { type: 'string', required: true, format: 'uuid', description: 'Pending maker approval UUID' },
      approve: { type: 'boolean', required: true, description: 'Approve for subsequent signing or reject permanently' },
    },
    validate: args => {
      const parsed = checkerInput(args)
      return !!parsed && !!maker.validate?.(parsed.values)
    },
  }
}

export const paymentForms: OperatorAction[] = [
  ...makerForms,
  independentReview('admin.approvals.paymentDomesticDecision', makerForms[1], 'CZK'),
  independentReview('admin.approvals.paymentSepaDecision', makerForms[2], 'EUR'),
]
