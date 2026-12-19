// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { hasPermission, pathAllowedByRoles, PERMISSIONS, ROLES } from '@/lib/auth/roles'
import { navigationAreas, visibleNavigation } from '@/lib/navigation/catalog'

const LEGAL = [ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR]
const PATHS = ['/legal-process', '/legal-process/inbox', '/legal-process/connectors', '/api/legal-inbox', '/api/legal-inbox/isds-runs',
  '/api/legal-process/cases', '/api/legal-protected-accounts', '/api/legal-funds/disbursements']
const FRONTLINE = [ROLES.OPERATOR, ROLES.SUPERVISOR]
const SCREENS = ['/legal-process/cases', '/legal-process/replies', '/legal-process/protected-accounts', '/legal-process/funds-release']

describe('legal cases access (#16324)', () => {
  it('admits every legal role to the legal area', () => {
    for (const role of LEGAL) for (const path of PATHS) expect(pathAllowedByRoles(path, [role]), `${role} ${path}`).toBe(true)
  })
  it('fails closed for every non-legal role, including compliance and operators', () => {
    for (const role of Object.values(ROLES).filter(r => !LEGAL.includes(r as never))) {
      for (const path of PATHS) {
        // Front-line staff and compliance (GDPR erasure) reach the protected-account BFF only (covered below), nothing else.
        if ([...FRONTLINE, ROLES.COMPLIANCE].includes(role as never) && path === '/api/legal-protected-accounts') continue
        expect(pathAllowedByRoles(path, [role]), `${role} ${path}`).toBe(false)
      }
    }
    expect(pathAllowedByRoles('/legal-process/inbox', [])).toBe(false)
    // The retired single role from the first draft must not open anything.
    expect(pathAllowedByRoles('/legal-process/inbox', ['ROLE_LEGAL_INBOX_VIEW'])).toBe(false)
  })
  it('gives ADMIN nothing in the legal area (ADR-0397 D5) except the right to request an elevation', () => {
    expect(hasPermission([ROLES.ADMIN], 'legal:elevate')).toBe(true)
    const legal = Object.keys(PERMISSIONS).filter(p => p.startsWith('legal:') && p !== 'legal:elevate') as (keyof typeof PERMISSIONS)[]
    for (const p of legal) expect(hasPermission([ROLES.ADMIN], p), p).toBe(false)
  })
  it('mirrors the service: evidence for intake/officer/counsel/supervisor, assignment for intake/supervisor', () => {
    expect(LEGAL.filter(r => hasPermission([r], 'legal:evidence'))).toEqual([ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR])
    expect(LEGAL.filter(r => hasPermission([r], 'legal:intake'))).toEqual([ROLES.LEGAL_INTAKE, ROLES.LEGAL_SUPERVISOR])
  })
  // Declared for the ADR-0397 operating model, gating no screen yet. A permission leaves this set
  // in the PR that first uses it; one that is neither used nor listed fails below.
  const PENDING_LEGAL_PERMISSIONS = new Set(['legal:act', 'legal:admin-packs-view'])
  // legal:elevate gates the admin elevation BFF and page, not a legal screen; checked in admin-legal-elevation.test.tsx.
  it('uses every declared legal permission in a gate, or lists it as pending', () => {
    const sources = ['src/lib/auth/roles.ts', 'src/app/api/legal-inbox/[[...segments]]/route.ts', 'src/app/legal-process/inbox/page.tsx',
      'src/app/api/legal-process/[[...segments]]/route.ts', 'src/app/api/legal-protected-accounts/[[...segments]]/route.ts',
      'src/app/api/legal-funds/[[...segments]]/route.ts', 'src/components/legal/ReceiptTriage.tsx', 'src/lib/legal/ui.ts',
      'src/app/legal-process/cases/page.tsx', 'src/app/legal-process/replies/page.tsx',
      'src/app/legal-process/protected-accounts/page.tsx', 'src/app/legal-process/funds-release/page.tsx']
      .map(f => readFileSync(resolve(process.cwd(), f), 'utf8').replace(/^\s*"legal:[^"]+":.*$/gm, '')).join('\n')
    for (const p of Object.keys(PERMISSIONS).filter(k => k.startsWith('legal:') && k !== 'legal:elevate')) {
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
    expect(areas[0].items.map(i => i.href)).toEqual(['/legal-process/inbox', '/legal-process/connectors', '/legal-process/cases', '/legal-process/replies', '/legal-process/protected-accounts'])
    expect(visibleNavigation([ROLES.VIEWER]).some(i => i.href.startsWith('/legal-process'))).toBe(false)
  })
  it('gates each new legal screen to exactly the roles its API admits, never non-legal roles', () => {
    const expected: Record<string, string[]> = {
      '/legal-process/cases': [ROLES.LEGAL_OFFICER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR],
      '/legal-process/replies': [ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR],
      '/legal-process/protected-accounts': [ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.COMPLIANCE, ROLES.OPERATOR, ROLES.SUPERVISOR],
      '/legal-process/funds-release': [ROLES.LEGAL_APPROVER, ROLES.LEGAL_SUPERVISOR],
    }
    for (const path of SCREENS) {
      expect(Object.values(ROLES).filter(r => pathAllowedByRoles(path, [r])).sort(), path).toEqual([...expected[path]].sort())
    }
  })
  it('mirrors the service role sets for every legal action', () => {
    const holders = (p: keyof typeof PERMISSIONS) => LEGAL.filter(r => hasPermission([r], p))
    expect(holders('legal:case-write')).toEqual([ROLES.LEGAL_OFFICER, ROLES.LEGAL_SUPERVISOR])
    expect(holders('legal:reply-draft')).toEqual([ROLES.LEGAL_OFFICER, ROLES.LEGAL_SUPERVISOR])
    expect(holders('legal:reply-requeue')).toEqual([ROLES.LEGAL_SUPERVISOR])
    expect(holders('legal:classify')).toEqual([ROLES.LEGAL_INTAKE, ROLES.LEGAL_COUNSEL])
    expect(holders('legal:protected-record')).toEqual([ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER])
    expect(holders('legal:court-notice')).toEqual([ROLES.LEGAL_INTAKE, ROLES.LEGAL_COUNSEL])
    expect(holders('legal:propose')).toEqual([ROLES.LEGAL_OFFICER])
    expect(holders('legal:funds-request')).toEqual([ROLES.LEGAL_SUPERVISOR])
    expect(holders('legal:approve')).toEqual([ROLES.LEGAL_APPROVER])
  })
  it('no maker permission shares a role with legal:approve', () => {
    for (const maker of ['legal:propose', 'legal:funds-request', 'legal:reply-draft', 'legal:protected-record'] as const) {
      for (const role of LEGAL) expect(hasPermission([role], maker) && hasPermission([role], 'legal:approve'), `${maker} ${role}`).toBe(false)
    }
  })
})

describe('protected accounts for front-line staff', () => {
  it('lets operator and supervisor read, file and withdraw, but never record the notice or decide', () => {
    for (const role of FRONTLINE) {
      for (const p of ['legal:protected-read', 'legal:protected-record'] as const) {
        expect(hasPermission([role], p), `${role} ${p}`).toBe(true)
      }
      for (const p of ['legal:court-notice', 'legal:propose', 'legal:approve', 'legal:view', 'legal:cases', 'legal:restricted'] as const) {
        expect(hasPermission([role], p), `${role} ${p}`).toBe(false)
      }
      expect(pathAllowedByRoles('/legal-process/protected-accounts', [role]), role).toBe(true)
      expect(pathAllowedByRoles('/api/legal-protected-accounts', [role]), role).toBe(true)
      expect(pathAllowedByRoles('/legal-process/cases', [role]), role).toBe(false)
      expect(pathAllowedByRoles('/api/legal-process/cases', [role]), role).toBe(false)
    }
  })
  it('keeps admin and viewer out', () => {
    for (const role of [ROLES.ADMIN, ROLES.VIEWER]) {
      expect(hasPermission([role], 'legal:protected-read'), role).toBe(false)
      expect(pathAllowedByRoles('/api/legal-protected-accounts', [role]), role).toBe(false)
    }
  })
})
