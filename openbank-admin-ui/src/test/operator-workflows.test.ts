// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest'
import { callWorkflowTool, workflowTools } from '@/lib/agent/operatorWorkflows'
import { clearQueueView, parseQueueView } from '@/lib/agent/useQueueView'

const roles = ['ROLE_COMPLIANCE']
const id = '00000000-0000-4000-8000-000000000001'

describe('operator workflow handoff', () => {
  it('binds exact queue filters and ordering to a review link', async () => {
    const filters = { status: 'OPEN', riskLevel: 'HIGH', unassigned: true, oldestFirst: true }
    const result = await callWorkflowTool('admin.aml.queue', filters, roles)
    const href = String(result?.structuredContent.href)
    expect(href).toMatch(/^\/aml\?/)
    expect(parseQueueView('aml', href.split('?')[1])).toMatchObject(filters)
  })

  it('only accepts a case UUID and rechecks the current permission', async () => {
    expect((await callWorkflowTool('admin.aml.case', { id }, roles))?.structuredContent.href).toBe('/aml/' + id)
    expect(workflowTools(['ROLE_OPERATOR']).map(tool => tool.name)).not.toContain('admin.aml.case')
    expect(await callWorkflowTool('admin.aml.case', { id }, ['ROLE_OPERATOR'])).toBeNull()
    for (const args of [{}, { id: '../' }, { id, approve: true }, { id: [id] }]) {
      expect(await callWorkflowTool('admin.aml.case', args, roles)).toBeNull()
    }
  })

  it('isolates dispute filters and validates input against the domain enums', async () => {
    const tool = 'admin.disputes.queue'
    expect(await callWorkflowTool(tool, { breached: 'true' }, roles)).toBeNull()
    expect(await callWorkflowTool(tool, { status: 'CLEARED' }, roles)).toBeNull()
    expect(await callWorkflowTool(tool, { riskLevel: 'HIGH' }, roles)).toBeNull()
    const result = await callWorkflowTool(tool, { breached: true }, roles)
    expect(result?.structuredContent.href).toBe('/disputes?breached=true')
    expect(parseQueueView('disputes', '?breached=true&unassigned=true')).toMatchObject({ breached: true, unassigned: false })
  })
})

it('restores typed account and transaction filters through the existing saved view contract', async () => {
  const admin = ['ROLE_ADMIN']
  const result = await callWorkflowTool('admin.transactions.queue', { type: 'CREDIT', status: 'PENDING' }, admin)
  expect(result?.structuredContent.href).toBe('/transactions?type=CREDIT&status=PENDING&view=saved')
  expect((await callWorkflowTool('admin.accounts.queue', { type: 'SAVINGS' }, admin))?.structuredContent.href)
    .toBe('/accounts?type=SAVINGS&view=saved')
  expect(await callWorkflowTool('admin.accounts.queue', { type: 'CREDIT' }, admin)).toBeNull()
  expect(await callWorkflowTool('admin.transactions.queue', { iban: 'invalid' }, admin)).toBeNull()
  expect(workflowTools(['ROLE_ADMIN', 'ROLE_DEMO'])).toHaveLength(0)
})

it('opens a review without accepting a disposition or forwarding a decision', async () => {
  const name = 'admin.review.open'
  const admin = ['ROLE_ADMIN']
  const result = await callWorkflowTool(name, { area: 'settlement', id }, admin)
  expect(result?.structuredContent.href).toBe('/approvals/settlement/' + id)
  expect((await callWorkflowTool(name, { area: 'capital', id }, admin))?.structuredContent.href)
    .toBe('/balance-sheet/snapshots/' + id + '/capital')
  expect(await callWorkflowTool(name, { area: 'sca', id }, ['ROLE_COMPLIANCE'])).toBeNull()
  expect(await callWorkflowTool(name, { area: 'settlement', id, approve: true }, admin)).toBeNull()
  expect(await callWorkflowTool(name, { area: '/accounts', id }, admin)).toBeNull()
})

it('resolves a bounded reference with no path or action suffix', async () => {
  const name = 'admin.reference.open'
  const admin = ['ROLE_ADMIN']
  const result = await callWorkflowTool(name, { area: 'adr', id: '0224-mcp' }, admin)
  expect(result?.structuredContent.href).toBe('/docs/adr/0224-mcp')
  for (const bad of ['..', '../aml', '%2f', 'foo?save=true', 'a#b', '', 'x'.repeat(201)]) {
    expect(await callWorkflowTool(name, { area: 'adr', id: bad }, admin)).toBeNull()
  }
  expect(await callWorkflowTool(name, { area: 'settlement', id }, admin)).toBeNull()
  expect(await callWorkflowTool(name, { area: 'agent', id }, ['ROLE_COMPLIANCE'])).toBeNull()
})

it('clears queue state locally and preserves an unrelated tab without an upstream reload', () => {
  const prior = window.location.href
  try {
    window.history.replaceState(null, '', '/aml?status=OPEN&unassigned=true&tab=work#list')
    let handled = false
    clearQueueView({ preventDefault: () => { handled = true } })
    expect(handled).toBe(true)
    expect(window.location.search + window.location.hash).toBe('?tab=work#list')
  } finally {
    window.history.replaceState(null, '', prior)
  }
})
