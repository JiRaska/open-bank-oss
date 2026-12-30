// SPDX-License-Identifier: Apache-2.0
import { AML_RISK_LEVELS, AML_STATUSES } from '@/lib/aml/amlCaseContract'
import { hasPermission, pathAllowedByRoles } from '@/lib/auth/roles'
import { AUTHORITY_UUID } from '@/lib/context/authorityHistory'
import { DISPUTE_STATUSES } from '@/lib/disputes/disputePortfolio'

import { TRANSACTION_STATUSES, TRANSACTION_TYPES } from '@/lib/transactions/transactionSearchContract'

type Field = { type: 'string' | 'boolean', enum?: readonly string[], format?: 'uuid', pattern?: string }
function workflow<N extends keyof typeof destinations | 'admin.review.open' | 'admin.reference.open'>(name: N, description: string, properties: Record<string, Field>, required: string[] = []) {
  return { name, description, inputSchema: { type: 'object', additionalProperties: false, properties, required } }
}

export const workflowDefinitions = [
  workflow('admin.accounts.queue', 'Prepare account filters for review on the accounts page.', {
    status: { type: 'string', enum: ['ACTIVE', 'FROZEN', 'DORMANT', 'CLOSED'] },
    type: { type: 'string', enum: ['CURRENT', 'SAVINGS', 'TERM_DEPOSIT'] },
  }),
  workflow('admin.transactions.queue', 'Prepare transaction search filters for review.', {
    status: { type: 'string', enum: TRANSACTION_STATUSES },
    type: { type: 'string', enum: TRANSACTION_TYPES },
  }),
  workflow('admin.aml.queue', 'Open a filtered AML register. Ordering applies to the loaded snapshot.', {
    status: { type: 'string', enum: AML_STATUSES },
    riskLevel: { type: 'string', enum: AML_RISK_LEVELS },
    unassigned: { type: 'boolean' },
    oldestFirst: { type: 'boolean' },
  }),
  workflow('admin.aml.case', 'Open the case for review in the authenticated console.', {
    id: { type: 'string', format: 'uuid' },
  }, ['id']),
  workflow('admin.disputes.queue', 'Open the disputes portfolio filtered by status or SLA breach.', {
    status: { type: 'string', enum: DISPUTE_STATUSES },
    breached: { type: 'boolean' },
  }),
]

const destinations = {
  'admin.accounts.queue': { href: '/accounts', nameCs: 'Otevřít účty', nameEn: 'Open accounts' },
  'admin.transactions.queue': { href: '/transactions', nameCs: 'Otevřít transakce', nameEn: 'Open transactions' },
  'admin.aml.queue': { href: '/aml', nameCs: 'Otevřít případy AML', nameEn: 'Open AML queue' },
  'admin.aml.case': { href: '/aml', nameCs: 'Otevřít případ', nameEn: 'Open case' },
  'admin.disputes.queue': { href: '/disputes', nameCs: 'Otevřít spory', nameEn: 'Open disputes' },
} as const

// Review only. The destination reloads current data and retains its own decision process.
const referenceAreas = new Set(['agent', 'case', 'flaky-test', 'finding', 'persona-style', 'adr', 'changelog', 'release-notes', 'threat-model', 'service-docs'])
const referencePattern = '^[a-zA-Z0-9][a-zA-Z0-9_-]{0,199}$'
const referenceId = new RegExp(referencePattern)
const reviewAreas = [
  { key: 'delegation-detail', pattern: '/delegations/[id]', permission: 'delegations:view' },
  { key: 'grant', pattern: '/markets/grants/[id]', permission: 'markets:grant:revoke' },
  { key: 'agent', pattern: '/iaops/agents/[id]', permission: 'system:view' },
  { key: 'case', pattern: '/iaops/cases/[id]', permission: 'system:view' },
  { key: 'flaky-test', pattern: '/iaops/flaky-test-hunter/[id]', permission: 'system:view' },
  { key: 'finding', pattern: '/tools/posture-reports/findings/[id]', permission: 'posture-reports:view' },
  { key: 'persona-style', pattern: '/communication/edit/[id]', permission: 'communication:view' },
  { key: 'adr', pattern: '/docs/adr/[id]', permission: 'docs:view' },
  { key: 'changelog', pattern: '/docs/changelog/[id]', permission: 'docs:view' },
  { key: 'release-notes', pattern: '/docs/release-notes/[id]', permission: 'docs:view' },
  { key: 'threat-model', pattern: '/docs/threat-models/[id]', permission: 'docs:view' },
  { key: 'service-docs', pattern: '/services/[id]/docs', permission: 'docs:view' },
  { key: 'sca', pattern: '/approvals/sca/[id]', permission: 'operator-approvals:decide' },
  { key: 'settlement', pattern: '/approvals/settlement/[id]', permission: 'operator-approvals:decide' },
  { key: 'delegation', pattern: '/approvals/delegation/[id]', permission: 'approvals:view' },
  { key: 'persona', pattern: '/communication/[id]', permission: 'communication:view' },
  { key: 'curve-set', pattern: '/balance-sheet/curve-sets/[id]', permission: 'balance-sheet:view' },
  ...['', '/capital', '/irrbb', '/liquidity', '/liquidity-forecast', '/min-reserves'].map(suffix => ({
    key: suffix.slice(1) || 'snapshot', pattern: '/balance-sheet/snapshots/[id]' + suffix,
    permission: 'balance-sheet:view' as const,
  })),
] as const

function permittedReviews(roles: string[]) {
  return reviewAreas.filter(area => hasPermission(roles, area.permission) && pathAllowedByRoles(area.pattern, roles))
}

export function workflowTools(roles: string[]) {
  if (!hasPermission(roles, 'agent:execute') || roles.includes('ROLE_DEMO')) return []
  const permitted = permittedReviews(roles)
  const areas = permitted.filter(item => !referenceAreas.has(item.key))
  const refs = permitted.filter(item => referenceAreas.has(item.key))
  const references = refs.length ? [workflow('admin.reference.open', 'Prepare a reviewed document or workspace by its published reference.', {
    area: { type: 'string', enum: refs.map(item => item.key) },
    id: { type: 'string', pattern: referencePattern },
  }, ['area', 'id'])] : []
  const review = areas.length ? [workflow('admin.review.open', 'Prepare a review link. The operator decides on the target page.', {
    area: { type: 'string', enum: areas.map(area => area.key) },
    id: { type: 'string', format: 'uuid' },
  }, ['area', 'id'])] : []
  const queues = workflowDefinitions.filter(tool => {
    const { href } = destinations[tool.name]
    return pathAllowedByRoles(href, roles)
  })
  return [...queues, ...review, ...references]
}

export async function callWorkflowTool(name: string, args: unknown, roles: string[]) {
  const tool = workflowTools(roles).find(entry => entry.name === name)
  if (!tool || !args || typeof args !== 'object' || Array.isArray(args)) return null
  const { properties, required } = tool.inputSchema
  if (required.some(key => !Object.hasOwn(args, key))) return null
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(args)) {
    if (!Object.hasOwn(properties, key)) return null
    const field = properties[key]
    if (typeof value !== field.type || (field.enum && !field.enum.includes(value))) return null
    if (field.pattern && !referenceId.test(value)) return null
    if (field.format === 'uuid' && !AUTHORITY_UUID.test(value)) return null
    if (value !== false) params.set(key, String(value))
  }
  if (tool.name === 'admin.review.open' || tool.name === 'admin.reference.open') {
    const area = permittedReviews(roles).find(entry => entry.key === params.get('area'))
    const id = params.get('id')
    if (!area || !id || referenceAreas.has(area.key) !== (tool.name === 'admin.reference.open')) return null
    const href = area.pattern.replace('[id]', id)
    if (!pathAllowedByRoles(href, roles)) return null
    const link = { href, nameCs: 'Otevřít ke kontrole', nameEn: 'Open for review' }
    return { content: [{ type: 'text' as const, text: link.nameEn }], structuredContent: link }
  }
  const view = destinations[tool.name]
  if (view.href === '/transactions' || view.href === '/accounts') params.set('view', 'saved')
  const suffix = params.size ? '?' + params.toString() : ''
  const link = { ...view, href: view.href + (name === 'admin.aml.case' ? '/' + params.get('id') : suffix) }
  return { content: [{ type: 'text' as const, text: link.nameEn }], structuredContent: link }
}
