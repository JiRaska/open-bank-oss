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

it('keeps handoffs distinct from reviewed domain writes in the delivery inventory', () => {
  const reads = operatorActions.filter(tool => tool.effect === 'read')
  const handoffs = operatorActions.filter(tool => tool.handoff)
  const writes = operatorActions.filter(tool => !tool.handoff && tool.effect !== 'read')
  expect(reads.length + handoffs.length + writes.length).toEqual(operatorActions.length)
  expect({ reads: reads.length, handoffs: handoffs.length, writes: writes.length }).toEqual({
    reads: 9, handoffs: 17, writes: 34,
  })
  for (const action of writes) {
    if (action.effect === 'bulk' || action.effect === 'decide') expect(action.review, action.name).toBeTypeOf('function')
  }
})
