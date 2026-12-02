// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest'
import { hasPermission, pathAllowedByRoles, ROLES } from '@/lib/auth/roles'
import { navigationAreas, visibleNavigation } from '@/lib/navigation/catalog'

const LEGAL = [ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR]
const PATHS = ['/legal-process', '/legal-process/inbox', '/legal-process/connectors', '/api/legal-inbox', '/api/legal-inbox/isds-runs']

describe('legal cases access (#16324)', () => {
  it('admits every legal role and ADMIN to the legal area', () => {
    for (const role of [...LEGAL, ROLES.ADMIN]) for (const path of PATHS) expect(pathAllowedByRoles(path, [role]), `${role} ${path}`).toBe(true)
  })
  it('fails closed for every non-legal role, including compliance and operators', () => {
    for (const role of Object.values(ROLES).filter(r => !LEGAL.includes(r as never) && r !== ROLES.ADMIN)) {
      for (const path of PATHS) expect(pathAllowedByRoles(path, [role]), `${role} ${path}`).toBe(false)
    }
    expect(pathAllowedByRoles('/legal-process/inbox', [])).toBe(false)
    // The retired single role from the first draft must not open anything.
    expect(pathAllowedByRoles('/legal-process/inbox', ['ROLE_LEGAL_INBOX_VIEW'])).toBe(false)
  })
  it('keeps ADMIN a viewer: no intake, action, approval or restricted access', () => {
    for (const p of ['legal:intake', 'legal:act', 'legal:approve', 'legal:restricted'] as const) expect(hasPermission([ROLES.ADMIN], p)).toBe(false)
  })
  it('splits maker and checker roles: no single legal role holds both act and approve', () => {
    for (const role of LEGAL) expect(hasPermission([role], 'legal:act') && hasPermission([role], 'legal:approve'), role).toBe(false)
  })
  it('reserves restricted cases to counsel and supervisor', () => {
    expect(LEGAL.filter(r => hasPermission([r], 'legal:restricted'))).toEqual([ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR])
  })
  it('renders a dedicated legal area, not a cross-domain view', () => {
    const areas = navigationAreas([ROLES.LEGAL_OFFICER], {})
    // 'system' carries only the always-present, permission-locked Settings entry.
    expect(areas.map(a => a.id)).toEqual(['legal', 'system'])
    expect(areas[0].items.map(i => i.href)).toEqual(['/legal-process/inbox', '/legal-process/connectors'])
    expect(visibleNavigation([ROLES.VIEWER]).some(i => i.href.startsWith('/legal-process'))).toBe(false)
  })
})
