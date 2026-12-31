// SPDX-License-Identifier: Apache-2.0
// Admin just-in-time legal elevation (ADR-0397 D5 exception): permission matrix, role widening only
// for a live ACTIVE elevation of an ADMIN, form validation, banner countdown and expiry, BFF allow-list.

import { describe, it, expect, vi, afterEach } from 'vitest'
import React from 'react'
import { render, screen, cleanup, fireEvent, act } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { hasPermission, pathAllowedByRoles, PERMISSIONS, ROLES } from '@/lib/auth/roles'
import {
  canDecideElevation, effectiveRoles, elevationSchema, pendingElevationSchema, resolveElevationPath, validateElevationRequest,
  type Elevation, type PendingElevation,
} from '@/lib/legal/elevation'
import { AdminElevationApprovals, AdminElevationApprovalsView } from '@/components/legal/AdminElevationApprovals'
import { AdminElevationBannerView } from '@/components/legal/AdminElevationBanner'
import { AdminElevationRequest } from '@/components/legal/AdminElevationRequest'

const CASE_ID = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const OTHER_CASE = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const NOW = Date.parse('2026-12-13T10:00:00Z')
const elevation = (over: Partial<Elevation> = {}): Elevation => ({
  id: '11111111-1111-4111-8111-111111111111', subject: 'admin', roles: [ROLES.LEGAL_OFFICER], access: 'READ',
  reason: 'repair stuck reply outbox row', ticketRef: '#1234', status: 'ACTIVE',
  grantedAt: '2026-12-13T09:30:00Z', expiresAt: '2026-12-13T10:01:05Z', restricted: false, ...over,
})
const wrap = (node: React.ReactNode) => render(<LanguageProvider>{node}</LanguageProvider>)

afterEach(() => { cleanup(); vi.useRealTimers() })

describe('permission matrix', () => {
  it('gives legal:elevate to ADMIN only', () => {
    const holders = Object.values(ROLES).filter(r => hasPermission([r], 'legal:elevate'))
    expect(holders).toEqual([ROLES.ADMIN])
  })
  it('gives ADMIN no legal data permission without an elevation', () => {
    const data = Object.keys(PERMISSIONS).filter(p => p.startsWith('legal:') && p !== 'legal:elevate') as (keyof typeof PERMISSIONS)[]
    expect(data.length).toBeGreaterThan(5)
    for (const p of data) expect(hasPermission(effectiveRoles([ROLES.ADMIN], null, NOW), p), p).toBe(false)
    expect(pathAllowedByRoles('/legal-process/cases', [ROLES.ADMIN])).toBe(false)
  })
})

describe('effectiveRoles', () => {
  it('widens a live ACTIVE admin elevation', () => {
    const roles = effectiveRoles([ROLES.ADMIN], elevation(), NOW)
    expect(roles).toContain(ROLES.LEGAL_OFFICER)
    expect(pathAllowedByRoles('/legal-process/cases', roles)).toBe(true)
  })
  it('adds nothing when expired, pending, for a non-admin, or for a non-elevatable role', () => {
    expect(effectiveRoles([ROLES.ADMIN], elevation({ expiresAt: '2026-12-13T09:59:59Z' }), NOW)).toEqual([ROLES.ADMIN])
    expect(effectiveRoles([ROLES.ADMIN], elevation({ status: 'PENDING_APPROVAL' }), NOW)).toEqual([ROLES.ADMIN])
    expect(effectiveRoles([ROLES.OPERATOR], elevation(), NOW)).toEqual([ROLES.OPERATOR])
    expect(effectiveRoles([ROLES.ADMIN], elevation({ roles: [ROLES.COMPLIANCE] }), NOW)).toEqual([ROLES.ADMIN])
  })
})

describe('request validation', () => {
  const ok = { reason: 'repair stuck reply outbox row #1234', ticketRef: '#1234', roles: [ROLES.LEGAL_OFFICER], access: 'READ' as const }
  it('accepts a complete request', () => { expect(validateElevationRequest(ok)).toEqual([]) })
  it('requires exactly one case UUID for restricted access only', () => {
    expect(validateElevationRequest({ ...ok, access: 'WRITE', restricted: false })).toEqual([])
    expect(validateElevationRequest({ ...ok, access: 'WRITE', restricted: true, caseId: CASE_ID })).toEqual(['access'])
    expect(validateElevationRequest({ ...ok, restricted: true })).toEqual(['caseId'])
    expect(validateElevationRequest({ ...ok, restricted: true, caseId: CASE_ID })).toEqual([])
    expect(validateElevationRequest({ ...ok, restricted: false, caseId: CASE_ID })).toEqual(['caseId'])
    expect(validateElevationRequest({ ...ok, caseId: CASE_ID })).toEqual(['caseId'])
    expect(validateElevationRequest({ ...ok, restricted: true, caseId: `${CASE_ID},${OTHER_CASE}` })).toEqual(['caseId'])
  })
  it('rejects a missing reason, a bad ticket and no roles', () => {
    expect(validateElevationRequest({ ...ok, reason: '' })).toEqual(['reason'])
    expect(validateElevationRequest({ ...ok, ticketRef: 'see slack' })).toEqual(['ticket'])
    expect(validateElevationRequest({ ...ok, roles: [] })).toEqual(['roles'])
  })
  it('never submits from the form without a reason or with a bad ticket', () => {
    const onSubmit = vi.fn(async () => null)
    wrap(<AdminElevationRequest config={{ enabled: true, requireApproval: false, ttlMinutes: 60, elevatableRoles: [ROLES.LEGAL_OFFICER] }} onSubmit={onSubmit} />)
    fireEvent.click(screen.getByRole('checkbox', { name: /Officer|Referent/ }))
    fireEvent.change(screen.getByLabelText(/Ticket|Tiket/), { target: { value: 'nope' } })
    fireEvent.click(screen.getByRole('button', { name: /Take over|Převzít/ }))
    expect(screen.getAllByRole('alert')).toHaveLength(2)
    expect(onSubmit).not.toHaveBeenCalled()
  })
})

describe('banner', () => {
  it('counts down and disappears at expiry', () => {
    const { rerender } = wrap(<AdminElevationBannerView elevation={elevation()} now={NOW} onEnd={() => {}} />)
    expect(screen.getByTestId('admin-elevation-countdown').textContent).toContain('1:05')
    rerender(<LanguageProvider><AdminElevationBannerView elevation={elevation()} now={NOW + 60_000} onEnd={() => {}} /></LanguageProvider>)
    expect(screen.getByTestId('admin-elevation-countdown').textContent).toContain('0:05')
    rerender(<LanguageProvider><AdminElevationBannerView elevation={elevation()} now={NOW + 65_000} onEnd={() => {}} /></LanguageProvider>)
    expect(screen.queryByTestId('admin-elevation-banner')).toBeNull()
  })
  it('shows pending approval without a countdown, and ends on click', async () => {
    const onEnd = vi.fn()
    wrap(<AdminElevationBannerView elevation={elevation({ status: 'PENDING_APPROVAL' })} now={NOW} onEnd={onEnd} />)
    expect(screen.queryByTestId('admin-elevation-countdown')).toBeNull()
    await act(async () => { fireEvent.click(screen.getByRole('button')) })
    expect(onEnd).toHaveBeenCalledOnce()
  })
  it('parses the service\'s pending record (expiresAt null) and renders the pending banner', () => {
    const parsed = elevationSchema.parse({
      id: '22222222-2222-4222-8222-222222222222', subject: 'admin-sub', roles: [ROLES.LEGAL_OFFICER], access: 'WRITE',
      reason: 'repair stuck reply outbox row', ticketRef: '#1234', status: 'PENDING_APPROVAL',
      requestedAt: '2026-12-13T09:59:00Z', approvedBy: null, grantedAt: null, expiresAt: null,
    })
    expect(effectiveRoles([ROLES.ADMIN], parsed, NOW)).toEqual([ROLES.ADMIN])
    wrap(<AdminElevationBannerView elevation={parsed} now={NOW} onEnd={() => {}} />)
    expect(screen.getByTestId('admin-elevation-banner')).toBeTruthy()
    expect(screen.queryByTestId('admin-elevation-countdown')).toBeNull()
  })
  it('uses design-system tokens, never raw colour literals', () => {
    wrap(<AdminElevationBannerView elevation={elevation()} now={NOW} onEnd={() => {}} />)
    const style = screen.getByTestId('admin-elevation-banner').getAttribute('style') ?? ''
    expect(style).toContain('var(--warning-bg)')
    expect(style).not.toMatch(/#[0-9a-f]{3,6}/i)
  })
  it('renders nothing without an elevation', () => {
    wrap(<AdminElevationBannerView elevation={null} now={NOW} onEnd={() => {}} />)
    expect(screen.queryByTestId('admin-elevation-banner')).toBeNull()
  })
})

describe('restricted scope (ADR-0406 D7)', () => {
  it('is off by default and only sent when explicitly ticked', async () => {
    const onSubmit = vi.fn(async (_r: unknown) => null)
    const config = { enabled: true, requireApproval: false, ttlMinutes: 60, elevatableRoles: [ROLES.LEGAL_SUPERVISOR], restrictedTtlMinutes: 30 }
    wrap(<AdminElevationRequest config={config} onSubmit={onSubmit} />)
    const restricted = screen.getByTestId('elev-restricted') as HTMLInputElement
    expect(restricted.checked).toBe(false)
    expect(screen.queryByTestId('elev-restricted-note')).toBeNull()
    fireEvent.click(screen.getByRole('checkbox', { name: /Supervisor|Supervizor/ }))
    fireEvent.click(screen.getByRole('radio', { name: /Read and write|zápis/ }))
    fireEvent.change(screen.getByLabelText(/Reason|Důvod/), { target: { value: 'repair stuck reply outbox row #1234' } })
    fireEvent.change(screen.getByLabelText(/Ticket|Tiket/), { target: { value: '#1234' } })
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: /Take over|Převzít/ })) })
    expect(onSubmit).toHaveBeenLastCalledWith(expect.objectContaining({ access: 'WRITE', restricted: false }))
    expect(onSubmit.mock.calls[0][0]).not.toHaveProperty('caseId')
    fireEvent.click(restricted)
    const write = screen.getByRole('radio', { name: /Read and write|zápis/ }) as HTMLInputElement
    const read = screen.getByRole('radio', { name: /Read only|Jen čtení/ }) as HTMLInputElement
    expect(read.checked).toBe(true)
    expect(write.checked).toBe(false)
    expect(write.disabled).toBe(true)
    const note = screen.getByTestId('elev-restricted-note')
    expect(note.textContent).toMatch(/read only|pouze čtení/)
    expect(note.textContent).toMatch(/30/)
    expect(note.textContent).toMatch(/do not name a case|neuvádějte případ/)
    const submit = screen.getByRole('button', { name: /Take over|Převzít/ })
    const caseField = screen.getByLabelText(/Case ID|ID spisu/)
    for (const invalid of ['', 'not-a-uuid']) {
      fireEvent.change(caseField, { target: { value: invalid } })
      await act(async () => { fireEvent.click(submit) })
      expect(onSubmit).toHaveBeenCalledTimes(1)
      expect(screen.getByRole('alert').textContent).toMatch(/UUID/)
    }
    fireEvent.change(caseField, { target: { value: ` ${CASE_ID} ` } })
    await act(async () => { fireEvent.click(submit) })
    expect(onSubmit).toHaveBeenLastCalledWith(expect.objectContaining({ access: 'READ', restricted: true, caseId: CASE_ID }))
    fireEvent.click(restricted)
    expect(screen.queryByLabelText(/Case ID|ID spisu/)).toBeNull()
    expect(read.checked).toBe(true)
    expect(write.checked).toBe(false)
    expect(write.disabled).toBe(false)
    await act(async () => { fireEvent.click(submit) })
    expect(onSubmit).toHaveBeenLastCalledWith(expect.objectContaining({ access: 'READ', restricted: false }))
    expect(onSubmit.mock.calls.at(-1)?.[0]).not.toHaveProperty('caseId')
    fireEvent.click(write)
    await act(async () => { fireEvent.click(submit) })
    expect(onSubmit).toHaveBeenLastCalledWith(expect.objectContaining({ access: 'WRITE', restricted: false }))
    fireEvent.click(restricted)
    expect((screen.getByLabelText(/Case ID|ID spisu/) as HTMLInputElement).value).toBe('')
  })
  it.each(['ACTIVE', 'PENDING_APPROVAL'] as const)('shows the specific case in the %s banner', status => {
    const parsed = elevationSchema.parse(elevation({ restricted: true, caseId: CASE_ID, access: 'WRITE', status }))
    const { rerender } = wrap(<AdminElevationBannerView elevation={parsed} now={NOW} onEnd={() => {}} />)
    const note = screen.getByTestId('admin-elevation-restricted')
    expect(note.textContent).toMatch(/Restricted|Omezený/)
    expect(note.textContent).toContain(CASE_ID)
    const banner = screen.getByTestId('admin-elevation-banner')
    expect(banner.textContent).toMatch(/Read only|Jen čtení/)
    expect(banner.textContent).not.toContain('WRITE')
    rerender(<LanguageProvider><AdminElevationBannerView elevation={elevation()} now={NOW} onEnd={() => {}} /></LanguageProvider>)
    expect(screen.queryByTestId('admin-elevation-restricted')).toBeNull()
  })
  it('never widens a session from an inconsistent or unbound active elevation', () => {
    for (const row of [elevation({ restricted: true }), elevation({ restricted: true, caseId: null }), elevation({ caseId: CASE_ID })]) {
      expect(effectiveRoles([ROLES.ADMIN], row, NOW)).toEqual([ROLES.ADMIN])
    }
  })
  it('parses an older record without the flag as not restricted', () => {
    const { restricted: _r, ...legacy } = elevation()
    expect(elevationSchema.parse(legacy).restricted).toBe(false)
  })
})

describe('BFF allow-list', () => {
  it('maps the approver inbox and the reject decision (slice 2)', () => {
    expect(resolveElevationPath('GET', ['pending'])).toEqual({ path: '/api/v1/admin-elevations/pending', body: false })
    expect(resolveElevationPath('POST', ['11111111-1111-4111-8111-111111111111', 'reject'])?.path)
      .toBe('/api/v1/admin-elevations/11111111-1111-4111-8111-111111111111/reject')
    expect(resolveElevationPath('POST', ['pending'])).toBeNull()
    expect(resolveElevationPath('GET', ['11111111-1111-4111-8111-111111111111', 'reject'])).toBeNull()
    expect(resolveElevationPath('POST', ['../x', 'reject'])).toBeNull()
  })
  it('maps only the five endpoints', () => {
    expect(resolveElevationPath('GET', ['config'])?.path).toBe('/api/v1/admin-elevations/config')
    expect(resolveElevationPath('GET', ['current'])?.path).toBe('/api/v1/admin-elevations/current')
    expect(resolveElevationPath('POST', [])).toEqual({ path: '/api/v1/admin-elevations', body: true })
    expect(resolveElevationPath('POST', ['current', 'end'])?.path).toBe('/api/v1/admin-elevations/current/end')
    expect(resolveElevationPath('POST', ['11111111-1111-4111-8111-111111111111', 'approve'])).toEqual({
      path: '/api/v1/admin-elevations/11111111-1111-4111-8111-111111111111/approve', body: true,
    })
    expect(resolveElevationPath('POST', ['../x', 'approve'])).toBeNull()
    expect(resolveElevationPath('DELETE', ['current'])).toBeNull()
    expect(resolveElevationPath('GET', ['other'])).toBeNull()
  })
})

describe('approver inbox (slice 2)', () => {
  const pending = (over: Partial<PendingElevation> = {}): PendingElevation => ({
    id: '33333333-3333-4333-8333-333333333333', subject: 'other-admin-sub', username: 'other-admin', roles: [ROLES.LEGAL_APPROVER], access: 'WRITE',
    reason: 'repair a stuck protected-account request', ticketRef: '#18908', requestedAt: '2026-12-13T09:59:00Z',
    requestedByCaller: false, restricted: false, ...over,
  })
  it('parses the service row and never lets the requester decide their own', () => {
    expect(pendingElevationSchema.parse(pending())).toEqual(pending())
    expect(canDecideElevation(pending())).toBe(true)
    expect(canDecideElevation(pending({ requestedByCaller: true }))).toBe(false)
  })
  it('shows who asked (username and sub), when, and how long ago', () => {
    wrap(<AdminElevationApprovalsView now={NOW} pending={[pending({ requestedAt: '2026-12-13T09:25:00Z' })]} busy={null} message="" onDecide={() => {}} />)
    const row = screen.getByTestId('pending-elevation-33333333-3333-4333-8333-333333333333')
    expect(row.textContent).toContain('other-admin')
    expect(row.querySelector('code')?.textContent).toBe('other-admin-sub')
    expect(row.querySelector('time')?.getAttribute('datetime')).toBe('2026-12-13T09:25:00Z')
    expect(row.textContent).toContain('35 min')
  })
  it('keeps the sub visible when the username was never recorded', () => {
    wrap(<AdminElevationApprovalsView now={NOW} pending={[pending({ username: null })]} busy={null} message="" onDecide={() => {}} />)
    expect(screen.getByText(/Name unknown|Jméno neznámé/)).toBeTruthy()
    expect(screen.getByText('other-admin-sub')).toBeTruthy()
  })
  it('renders approve / reject for another admin\'s request and calls back with the decision', () => {
    const onDecide = vi.fn()
    wrap(<AdminElevationApprovalsView now={NOW} pending={[pending()]} busy={null} message="" onDecide={onDecide} />)
    fireEvent.click(screen.getByRole('button', { name: /Approve|Schválit/ }))
    fireEvent.click(screen.getByRole('button', { name: /Reject|Zamítnout/ }))
    expect(onDecide.mock.calls).toEqual([
      ['33333333-3333-4333-8333-333333333333', 'approve'],
      ['33333333-3333-4333-8333-333333333333', 'reject'],
    ])
  })
  it('shows that a legacy restricted WRITE request can grant only a read of the named case', () => {
    const row = pending({ restricted: true, caseId: CASE_ID, access: 'WRITE' })
    wrap(<AdminElevationApprovalsView now={NOW} pending={[row]} busy={null} message="" onDecide={() => {}} />)
    const note = screen.getByTestId(`pending-restricted-${row.id}`)
    expect(note.textContent).toContain(CASE_ID)
    expect(note.textContent).toMatch(/reading only|pouze čtení/)
    expect(screen.getByText(/Read only|Jen čtení/)).toBeTruthy()
  })
  it('binds the acknowledgement to the displayed case, even if the request ID stays the same', () => {
    const onDecide = vi.fn()
    const row = pending({ restricted: true, caseId: CASE_ID })
    const inbox = (caseId: string) => (
      <AdminElevationApprovalsView now={NOW} pending={[{ ...row, caseId }]} busy={null} message="" onDecide={onDecide} />
    )
    const { rerender } = wrap(inbox(CASE_ID))
    const note = screen.getByTestId(`pending-restricted-${row.id}`)
    expect(note.textContent).toMatch(/RESTRICTED|OMEZENÝ/)
    expect(note.textContent).toContain(CASE_ID)
    const approve = screen.getByRole('button', { name: /Approve|Schválit/ }) as HTMLButtonElement
    expect(approve.disabled).toBe(true)
    fireEvent.click(screen.getByRole('checkbox', { name: new RegExp(CASE_ID) }))
    expect(approve.disabled).toBe(false)
    rerender(<LanguageProvider>{inbox(OTHER_CASE)}</LanguageProvider>)
    expect(approve.disabled).toBe(true)
    fireEvent.click(approve)
    expect(onDecide).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('checkbox', { name: new RegExp(OTHER_CASE) }))
    fireEvent.click(approve)
    expect(onDecide).toHaveBeenCalledWith(row.id, 'approve', OTHER_CASE)
  })
  it.each([undefined, null])('keeps an unbound restricted request rejectable only (caseId=%s)', caseId => {
    const onDecide = vi.fn()
    const row = pendingElevationSchema.parse(pending({ restricted: true, caseId }))
    wrap(<AdminElevationApprovalsView now={NOW} pending={[row]} busy={null} message="" onDecide={onDecide} />)
    expect(screen.queryByRole('checkbox')).toBeNull()
    const approve = screen.getByRole('button', { name: /Approve|Schválit/ }) as HTMLButtonElement
    expect(approve.disabled).toBe(true)
    fireEvent.click(approve)
    expect(onDecide).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: /Reject|Zamítnout/ }))
    expect(onDecide).toHaveBeenCalledWith(row.id, 'reject')
  })
  it('does not mark an ordinary request, and refuses a row that does not say', () => {
    wrap(<AdminElevationApprovalsView now={NOW} pending={[pending()]} busy={null} message="" onDecide={() => {}} />)
    expect(screen.queryByTestId(/pending-restricted/)).toBeNull()
    const { restricted: _r, ...unknown } = pending()
    expect(pendingElevationSchema.safeParse(unknown).success).toBe(false)
  })
  it.each([true, false])('sends the displayed restricted flag (%s) with the approval', async restricted => {
    const row = pending({ restricted, ...(restricted ? { caseId: CASE_ID } : {}) })
    const fetchMock = vi.fn(async (_url: string, _init?: RequestInit) => new Response(JSON.stringify([row]), { status: 200 }))
    vi.stubGlobal('fetch', fetchMock)
    try {
      wrap(<AdminElevationApprovals />)
      const approve = await screen.findByRole('button', { name: /Approve|Schválit/ })
      if (restricted) fireEvent.click(screen.getByRole('checkbox'))
      await act(async () => { fireEvent.click(approve) })
      const call = fetchMock.mock.calls.find(([url]) => url.endsWith('/approve'))
      expect(JSON.parse(String(call?.[1]?.body))).toEqual(restricted ? { restricted: true, caseId: CASE_ID } : { restricted: false })
    } finally {
      vi.unstubAllGlobals()
    }
  })
  it('renders no decision control on the caller\'s own request (self-approval rejected)', () => {
    const onDecide = vi.fn()
    wrap(<AdminElevationApprovalsView now={NOW} pending={[pending({ requestedByCaller: true })]} busy={null} message="" onDecide={onDecide} />)
    expect(screen.queryByRole('button')).toBeNull()
    expect(screen.getByText(/cannot decide your own|nemůžete rozhodnout/)).toBeTruthy()
  })
  it('disables every control while a decision is in flight', () => {
    wrap(<AdminElevationApprovalsView now={NOW} pending={[pending()]} busy="33333333-3333-4333-8333-333333333333" message="" onDecide={() => {}} />)
    for (const b of screen.getAllByRole('button')) expect((b as HTMLButtonElement).disabled).toBe(true)
  })
  it('uses design-system classes and no colour literals', () => {
    const { container } = wrap(<AdminElevationApprovalsView now={NOW} pending={[pending()]} busy={null} message="" onDecide={() => {}} />)
    expect(container.querySelector('table.table')).toBeTruthy()
    expect(container.innerHTML).not.toMatch(/#[0-9a-f]{6}\b|rgb\(/i)
    expect(container.querySelector('[style]')).toBeNull()
  })
  it('shows an empty state when nothing is pending', () => {
    wrap(<AdminElevationApprovalsView now={NOW} pending={[]} busy={null} message="" onDecide={() => {}} />)
    expect(screen.queryByTestId('admin-elevation-approvals')).toBeNull()
  })
})
