// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs'
import { expect, it } from 'vitest'
import { ROLES, hasPermission } from '@/lib/auth/roles'
import { callNavigationTool } from '@/lib/navigation/operatorMcp'

// Every console landing page needs a discoverable typed destination for an
// eligible persona. These fixtures exercise combinations, they grant no roles.
it('resolves every authenticated static workflow in the reviewed inventory', () => {
  const specialPages = new Set([
    '/auth/error', '/auth/forbidden', '/auth/login', '/privacy',
    '/', '/balance-sheet', '/legal-process', '/sepa-instant', '/treasury',
  ])
  const required = new Set(readFileSync('scripts/admin-mcp-surface.txt', 'utf8').split('\n')
    .filter(row => row.startsWith('src/app/') && row.includes('/page.tsx\t') && !row.includes('['))
    .map(row => row.split('\t')[1].split(' ')[0]).filter(path => !specialPages.has(path)))
  const single = Object.values(ROLES).filter(role => hasPermission([role], 'agent:execute'))
  const extra = Object.values(ROLES).filter(role => !single.includes(role) && role !== ROLES.DEMO)
  const personas = [...single.map(role => [role]), ...extra.map(role => [ROLES.ADMIN, role])]
  expect(required.size).toBeGreaterThan(150)
  for (const roles of personas) {
    let offset: number | null = 0
    while (offset !== null) {
      const result: ReturnType<typeof callNavigationTool> = callNavigationTool('admin.ui.pages', { offset }, roles)
      if (!result || !('destinations' in result) || !('nextOffset' in result)) throw new Error('Missing catalog page')
      for (const { destination } of result.destinations) {
        if (!required.has(destination)) continue
        const link = callNavigationTool('admin.ui.navigate', { destination }, roles)
        expect(link).toMatchObject({ href: destination })
        required.delete(destination)
      }
      if (!required.size) break
      if (result.nextOffset !== null && result.nextOffset <= offset) throw new Error('Repeated catalog page')
      offset = result.nextOffset
    }
    if (!required.size) break
  }
  expect([...required]).toEqual([])
}, 30000)
