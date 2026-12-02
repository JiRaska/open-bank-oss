// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { hasPermission, pathAllowedByRoles, PERMISSIONS, ROLES } from '@/lib/auth/roles'
import { navigationAreas, visibleNavigation } from '@/lib/navigation/catalog'

const LEGAL = [ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR]
const PATHS = ['/legal-process', '/legal-process/inbox', '/legal-process/connectors', '/api/legal-inbox', '/api/legal-inbox/isds-runs']

describe('legal cases access (#16324)', () => {
  it('admits every legal role to the legal area', () => {
    for (const role of LEGAL) for (const path of PATHS) expect(pathAllowedByRoles(path, [role]), `${role} ${path}`).toBe(true)
  })
  it('fails closed for every non-legal role, including compliance and operators', () => {
    for (const role of Object.values(ROLES).filter(r => !LEGAL.includes(r as never))) {
      for (const path of PATHS) expect(pathAllowedByRoles(path, [role]), `${role} ${path}`).toBe(false)
    }
    expect(pathAllowedByRoles('/legal-process/inbox', [])).toBe(false)
    // The retired single role from the first draft must not open anything.
    expect(pathAllowedByRoles('/legal-process/inbox', ['ROLE_LEGAL_INBOX_VIEW'])).toBe(false)
  })
  it('gives ADMIN nothing in the legal area (legal operating model D5, #17943)', () => {
    const legal = Object.keys(PERMISSIONS).filter(p => p.startsWith('legal:')) as (keyof typeof PERMISSIONS)[]
    for (const p of legal) expect(hasPermission([ROLES.ADMIN], p), p).toBe(false)
  })
  it('mirrors the service: evidence for intake/officer/counsel/supervisor, assignment for intake/supervisor', () => {
    expect(LEGAL.filter(r => hasPermission([r], 'legal:evidence'))).toEqual([ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR])
    expect(LEGAL.filter(r => hasPermission([r], 'legal:intake'))).toEqual([ROLES.LEGAL_INTAKE, ROLES.LEGAL_SUPERVISOR])
  })
  // Declared for the legal operating model ADR (#17943) operating model, gating no screen yet. A permission leaves this set
  // in the PR that first uses it; one that is neither used nor listed fails below.
  const PENDING_LEGAL_PERMISSIONS = new Set(['legal:act', 'legal:approve', 'legal:restricted', 'legal:admin-packs-view'])
  it('uses every declared legal permission in a gate, or lists it as pending', () => {
    const sources = ['src/lib/auth/roles.ts', 'src/app/api/legal-inbox/[[...segments]]/route.ts', 'src/app/legal-process/inbox/page.tsx']
      .map(f => readFileSync(resolve(process.cwd(), f), 'utf8').replace(/^\s*"legal:[^"]+":.*$/gm, '')).join('\n')
    for (const p of Object.keys(PERMISSIONS).filter(k => k.startsWith('legal:'))) {
      const used = sources.includes(`'${p}'`)
      expect(used !== PENDING_LEGAL_PERMISSIONS.has(p), `${p} used=${used}`).toBe(true)
    }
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
