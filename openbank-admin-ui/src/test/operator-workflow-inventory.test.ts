// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs'
import { expect, it, vi } from 'vitest'
import { ROLES, hasPermission, pathAllowedByRoles } from '@/lib/auth/roles'
import { operatorActions, visibleActions, actionTools } from '@/lib/agent/actions/dispatcher'
import { checkedArguments } from '@/lib/agent/actions/schema'

vi.mock('@/auth', () => ({ auth: vi.fn() }))

it('binds each reviewed tool name to exactly one registered adapter', () => {
  const inventory = readFileSync('scripts/admin-mcp-surface.txt', 'utf8').trim().split('\n')
    .filter(row => row.startsWith('src/lib/agent/actions/')).flatMap(row => row.split('\t')[1].split(' '))
  const names = operatorActions.map(action => action.name)
  expect(new Set(names).size).toEqual(names.length)
  expect(names.sort()).toEqual(inventory.sort())
  expect(names.length).toBeGreaterThan(30)
})

it('requires the channel, native page and exact domain permission for every visible operation', () => {
  const roles = Object.values(ROLES).filter(role => role !== ROLES.DEMO)
  const staff = roles.filter(role => hasPermission([role], 'agent:execute'))
  const reachable = new Set<string>()
  for (const role of roles) {
    for (const persona of [[role], ...staff.map(base => [base, role])]) {
      const actual = visibleActions(persona)
      for (const tool of actual) {
        expect(hasPermission(persona, 'agent:view')).toBe(true)
        expect(hasPermission(persona, 'agent:execute')).toBe(true)
        expect(hasPermission(persona, tool.permission)).toBe(true)
        expect(pathAllowedByRoles(tool.path, persona)).toBe(true)
        expect(tool.allowed?.(persona) ?? true).toBe(true)
        reachable.add(tool.name)
      }
    }
  }
  expect(visibleActions([])).toEqual([])
  expect(visibleActions([...roles, ROLES.DEMO])).toEqual([])
  expect(operatorActions.map(tool => tool.name).filter(name => !reachable.has(name))).toEqual([])
})

it('closes every schema to identity overrides and keeps decide operations independently reviewable', () => {
  for (const tool of operatorActions) {
    expect(checkedArguments(tool, { actorId: 'external' })).toBe(false)
    if (tool.effect === 'decide') expect(tool.review, tool.name).toBeTypeOf('function')
    expect(tool.path).toMatch(/^\/[a-z0-9/-]+$/)
  }
  for (const descriptor of actionTools([ROLES.ADMIN])) {
    expect(descriptor.inputSchema.additionalProperties).toBe(false)
    expect(descriptor.name).toMatch(/^admin\.(form|approvals|bulk)\./)
    expect(descriptor.name.length).toBeLessThanOrEqual(128)
  }
})

it('records the outcome of every original UI handoff, including partial reviews', () => {
  const prior = {
    read: ['approvals.nativeReview', 'form.payment.review'],
    reviewed: ['form.account.close', 'form.account.freeze',
      'form.account.unfreeze', 'form.card.block', 'form.card.cancel',
      'approvals.sanctionsReview', 'form.assignment.propose', 'form.grant.propose',
      'form.campaign.close', 'form.campaign.enrol', 'form.campaign.pause', 'form.campaign.resume',
      'form.card.activate', 'form.card.resume', 'form.card.suspend'],
  }
  expect(new Set([...prior.read, ...prior.reviewed]).size).toBe(17)
  for (const [mode, names] of Object.entries(prior)) {
    for (const key of names) {
      const tool = operatorActions.find(action => action.name === 'admin.' + key)
      expect(tool, key).toBeDefined()
      expect(tool!.effect === 'read', key).toBe(mode === 'read')
      expect(tool!.execute, key).toBeTypeOf('function')
    }
  }
})

it('limits payment origination to two proposal rails and their independent, unsigned dispositions', () => {
  const transfers = operatorActions.filter(tool => tool.name.startsWith('admin.form.payment.') && tool.effect !== 'read')
  const decisions = operatorActions.filter(tool => /^admin\.approvals\.payment(Domestic|Sepa)Decision$/.test(tool.name))
  expect(transfers).toHaveLength(2)
  expect(decisions).toHaveLength(2)
  for (const tool of [...transfers, ...decisions]) {
    expect(tool.previewOnly).not.toBe(true)
    expect(tool.effect).toBe(transfers.includes(tool) ? 'propose' : 'decide')
    expect(tool.retype).toBe('amount')
    expect(tool.review).toBeTypeOf('function')
    expect(tool.fields).not.toHaveProperty('signature')
    expect(tool.fields).not.toHaveProperty('release')
  }
})

it('counts preview-only operations separately from available service writes', () => {
  const modes = { read: 0, preview: 0, reviewed: 0 }
  for (const action of operatorActions) {
    if (action.effect === 'read') modes.read++
    else if (action.previewOnly) modes.preview++
    else modes.reviewed++
  }
  expect(modes).toEqual({ read: 24, preview: 0, reviewed: 109 })
})

it('requires a single unambiguous human confirmation source and live decision evidence', () => {
  for (const tool of operatorActions) {
    expect(tool, tool.name).not.toHaveProperty('handoff')
    if (tool.retype) expect(tool.fields[tool.retype], tool.name).toMatchObject({ type: 'string', required: true })
    if (tool.retypeEvidence) {
      expect(tool.retype).toBeUndefined()
      expect(tool.fields).not.toHaveProperty(tool.retypeEvidence)
      expect(tool.review).toBeTypeOf('function')
    }
    if (tool.effect === 'bulk' || tool.effect === 'decide') expect(tool.review, tool.name).toBeTypeOf('function')
  }
})
