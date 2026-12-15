// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { readFileSync, readdirSync } from 'node:fs'
import { resolve } from 'node:path'
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import YAML from 'yaml'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { PassportGrantDetail, PassportGrantList, ProposeGrantDrawer } from '@/components/passport-grants/PassportGrantList'
import { OPERATIONS, PassportSimulator } from '@/components/passport-grants/PassportSimulator'
import { PassportReadinessMatrix } from '@/components/passport-grants/PassportReadinessMatrix'
import { PassportGrantHelp, passportHelpHref } from '@/components/passport-grants/PassportGrantHelp'
import {
  PASSPORT_READINESS_MAX_GRANTS, PASSPORT_REFUSAL_REASONS, buildReadinessMatrix, passportGrantCapabilities, cellKey, filterProblems, type PassportAdmissionSimulation,
  type PassportGrant,
} from '@/lib/passport-grants'

const OFFERING = '018f4a3c-1b2d-7e00-9a11-000000000010'
const OFFERING_B = '018f4a3c-1b2d-7e00-9a11-000000000011'
const NOW = new Date('2026-12-02T10:00:00Z')

function grant(overrides: Partial<PassportGrant> = {}): PassportGrant {
  return {
    grantId: '018f4a3c-1b2d-7e00-9a11-000000000001',
    state: 'APPROVED',
    stateEvaluatedAt: '2026-12-02T10:00:00Z',
    bankId: '018f4a3c-1b2d-7e00-9a11-0000000000b1',
    establishmentId: '018f4a3c-1b2d-7e00-9a11-0000000000e1',
    hostCountry: 'SK',
    mode: 'FOS',
    offeringId: OFFERING,
    channel: 'DIGITAL',
    customerSegment: 'RETAIL',
    packSetDigest: 'a'.repeat(64),
    effectiveFrom: '2026-01-01T00:00:00Z',
    effectiveUntil: '2027-01-01T00:00:00Z',
    decisionEvidenceIncluded: true,
    evidenceRef: 'EV-1',
    proposedBy: '018f4a3c-1b2d-7e00-9a11-0000000000a1',
    approvedBy: '018f4a3c-1b2d-7e00-9a11-0000000000a2',
    approvedAt: '2026-01-01T00:00:00Z',
    approvalReason: 'Notified',
    revokedAt: null,
    revokedBy: null,
    revokeReason: null,
    ...overrides,
  }
}

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

const mount = (node: React.ReactNode) => render(<LanguageProvider initialLanguage="en">{node}</LanguageProvider>)

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

describe('passport grant vocabulary', () => {
  it('mirrors the OpenAPI PassportAdmissionRefusalReason enum exactly', () => {
    const spec = YAML.parse(readFileSync(resolve(__dirname, '../../../openbank-product-catalog/src/main/resources/openapi.yaml'), 'utf8'))
    const published = spec.components.schemas.PassportAdmissionRefusalReason.enum as string[]
    expect([...PASSPORT_REFUSAL_REASONS].sort()).toEqual([...published].sort())
    expect(published).not.toContain('ADMIT')
    expect(published).not.toContain('SUBJECT_EVIDENCE_MISSING')
  })

  it('offers no approve call: approval waits for step-up (#17931)', () => {
    const files = [
      '../lib/passport-grants.ts',
      '../app/product-studio/passport-grants/page.tsx',
      ...readdirSync(resolve(__dirname, '../components/passport-grants')).map(name => `../components/passport-grants/${name}`),
    ]
    expect(files.length).toBeGreaterThan(4)
    for (const file of files) {
      const source = readFileSync(resolve(__dirname, file), 'utf8')
      expect(source, file).not.toMatch(/approvePassportGrant/)
      expect(source, file).not.toMatch(/\/approve\b/)
    }
  })

  it('the approve-call scan detects an approve path literal (known positive)', () => {
    expect("fetch(`/api/v2/passport-grants/${id}/approve`)").toMatch(/\/approve\b/)
  })

  it('maps roles to propose and revoke capabilities', () => {
    expect(passportGrantCapabilities([])).toEqual({ canPropose: false, canRevoke: false })
    expect(passportGrantCapabilities(['CATALOG_SCOPE_READ'])).toEqual({ canPropose: false, canRevoke: false })
    expect(passportGrantCapabilities(['CATALOG_SCOPE_AUTHOR'])).toEqual({ canPropose: true, canRevoke: false })
    expect(passportGrantCapabilities(['CATALOG_SCOPE_PUBLISH'])).toEqual({ canPropose: false, canRevoke: true })
    expect(passportGrantCapabilities(['ROLE_ADMIN'])).toEqual({ canPropose: true, canRevoke: true })
  })

  it('the page derives list capabilities from the shared role mapping', () => {
    const source = readFileSync(resolve(__dirname, '../app/product-studio/passport-grants/page.tsx'), 'utf8')
    expect(source).toMatch(/<PassportGrantList \{\.\.\.passportGrantCapabilities\(roles\)\} \/>/)
  })

  it('validates filters before calling the backend', () => {
    expect(filterProblems({ hostCountry: 'sk1', offeringId: 'nope' })).toEqual(['hostCountry', 'offeringId'])
    expect(filterProblems({ hostCountry: 'SK', offeringId: OFFERING })).toEqual([])
  })
})

describe('grant list', () => {
  it('pages with the cursor and offers propose only to authors', async () => {
    const fetcher = vi.fn()
      .mockResolvedValueOnce(json({ items: [grant()], nextCursor: '018f4a3c-1b2d-7e00-9a11-000000000001' }))
      .mockResolvedValueOnce(json({ items: [grant({ grantId: '018f4a3c-1b2d-7e00-9a11-000000000002', state: 'PROPOSED' })], nextCursor: null }))
    vi.stubGlobal('fetch', fetcher)
    mount(<PassportGrantList canPropose canRevoke={false} />)
    expect(await screen.findByRole('button', { name: 'Detail' })).toBeVisible()
    expect(String(fetcher.mock.calls[0][0])).toContain('limit=25')
    expect(screen.getByRole('button', { name: 'Propose grant' })).toBeVisible()
    expect(screen.queryByRole('button', { name: /approve/i })).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Load more grants' }))
    await waitFor(() => expect(fetcher).toHaveBeenCalledTimes(2))
    expect(String(fetcher.mock.calls[1][0])).toContain('after=018f4a3c-1b2d-7e00-9a11-000000000001')
  })

  it('renders the graceful state instead of a raw status when the service is absent', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({ error: 'Unknown service' }, 404)))
    mount(<PassportGrantList canPropose={false} canRevoke={false} />)
    await waitFor(() => expect(document.body.textContent).not.toMatch(/HTTP 404/))
    expect(screen.queryByRole('button', { name: 'Propose grant' })).toBeNull()
  })

  it('ignores a stale response that lands after a filter change', async () => {
    const OLD_ID = '018f4a3c-1b2d-7e00-9a11-0000000000c1'
    const NEW_ID = '018f4a3c-1b2d-7e00-9a11-0000000000c2'
    const deferred = () => {
      let resolve!: (response: Response) => void
      const promise = new Promise<Response>(r => { resolve = r })
      return { promise, resolve }
    }
    const oldRequest = deferred()
    const newRequest = deferred()
    const fetcher = vi.fn()
      .mockReturnValueOnce(oldRequest.promise)
      .mockReturnValueOnce(newRequest.promise)
      .mockResolvedValue(json({ items: [], nextCursor: null }))
    vi.stubGlobal('fetch', fetcher)
    mount(<PassportGrantList canPropose={false} canRevoke={false} />)
    await waitFor(() => expect(fetcher).toHaveBeenCalledTimes(1))
    fireEvent.change(screen.getByLabelText('Host country'), { target: { value: 'AT' } })
    fireEvent.click(screen.getByRole('button', { name: 'Filter' }))
    await waitFor(() => expect(fetcher).toHaveBeenCalledTimes(2))
    expect(String(fetcher.mock.calls[1][0])).toContain('hostCountry=AT')

    newRequest.resolve(json({ items: [grant({ grantId: NEW_ID, hostCountry: 'AT' })], nextCursor: 'cursor-new' }))
    await screen.findByText('AT')
    oldRequest.resolve(json({ items: [grant({ grantId: OLD_ID, hostCountry: 'SK' })], nextCursor: 'cursor-old' }))
    await new Promise(r => setTimeout(r, 20))
    expect(screen.queryByText('SK')).toBeNull()
    expect(screen.getAllByRole('button', { name: 'Detail' })).toHaveLength(1)

    fireEvent.click(screen.getByRole('button', { name: 'Load more grants' }))
    await waitFor(() => expect(fetcher).toHaveBeenCalledTimes(3))
    expect(String(fetcher.mock.calls[2][0])).toContain('after=cursor-new')
    expect(String(fetcher.mock.calls[2][0])).toContain('hostCountry=AT')
  })

  it('removes the previous filter rows as soon as a new filter is applied', async () => {
    let resolveNew!: (response: Response) => void
    const fetcher = vi.fn()
      .mockResolvedValueOnce(json({ items: [grant({ hostCountry: 'SK' })], nextCursor: null }))
      .mockReturnValueOnce(new Promise<Response>(r => { resolveNew = r }))
    vi.stubGlobal('fetch', fetcher)
    mount(<PassportGrantList canPropose={false} canRevoke={false} />)
    expect(await screen.findByRole('button', { name: 'Detail' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Host country'), { target: { value: 'AT' } })
    fireEvent.click(screen.getByRole('button', { name: 'Filter' }))
    await waitFor(() => expect(fetcher).toHaveBeenCalledTimes(2))
    expect(screen.queryByRole('button', { name: 'Detail' })).toBeNull()
    expect(screen.queryByText('SK')).toBeNull()
    resolveNew(json({ items: [grant({ grantId: '018f4a3c-1b2d-7e00-9a11-0000000000c2', hostCountry: 'AT' })], nextCursor: null }))
    expect(await screen.findByText('AT')).toBeVisible()
    expect(screen.getAllByRole('button', { name: 'Detail' })).toHaveLength(1)
  })

  it('keeps loaded rows when Load more fails and retries the same cursor', async () => {
    const SECOND = '018f4a3c-1b2d-7e00-9a11-000000000002'
    const fetcher = vi.fn()
      .mockResolvedValueOnce(json({ items: [grant()], nextCursor: 'cursor-1' }))
      .mockRejectedValueOnce(new TypeError('network down'))
      .mockResolvedValueOnce(json({ items: [grant({ grantId: SECOND, hostCountry: 'AT' })], nextCursor: null }))
    vi.stubGlobal('fetch', fetcher)
    mount(<PassportGrantList canPropose={false} canRevoke={false} />)
    expect(await screen.findByRole('button', { name: 'Detail' })).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Load more grants' }))
    expect((await screen.findByRole('alert')).textContent).toMatch('Could not load more grants.')
    expect(screen.getAllByRole('button', { name: 'Detail' })).toHaveLength(1)
    expect(screen.getByText('SK')).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    await waitFor(() => expect(screen.getAllByRole('button', { name: 'Detail' })).toHaveLength(2))
    expect(String(fetcher.mock.calls[2][0])).toContain('after=cursor-1')
    expect(screen.queryByRole('alert')).toBeNull()
  })

  it('hides propose from a reader without the author permission', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({ items: [grant()], nextCursor: null })))
    mount(<PassportGrantList canPropose={false} canRevoke={false} />)
    expect(await screen.findByRole('button', { name: 'Detail' })).toBeVisible()
    expect(screen.queryByRole('button', { name: 'Propose grant' })).toBeNull()
  })

  it('passes canRevoke through to the detail drawer', async () => {
    for (const canRevoke of [true, false]) {
      vi.stubGlobal('fetch', vi.fn().mockImplementation((url: unknown) => Promise.resolve(
        String(url).includes('/api/v2/passport-grants?') ? json({ items: [grant()], nextCursor: null }) : json(grant()),
      )))
      mount(<PassportGrantList canPropose={false} canRevoke={canRevoke} />)
      fireEvent.click(await screen.findByRole('button', { name: 'Detail' }))
      await screen.findByText('EV-1')
      expect(screen.queryByRole('button', { name: 'Revoke grant' }) !== null).toBe(canRevoke)
      cleanup()
    }
  })
})

describe('grant detail', () => {
  it('shows decision evidence for an entitled reader and a revoke action, never approve', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(grant())))
    mount(<PassportGrantDetail grantId={grant().grantId} canRevoke onClose={() => {}} onChanged={() => {}} />)
    expect(await screen.findByText('EV-1')).toBeVisible()
    expect(screen.queryByTestId('evidence-redacted')).toBeNull()
    expect(screen.getByRole('button', { name: 'Revoke grant' })).toBeDisabled()
    expect(screen.queryByRole('button', { name: /^approve/i })).toBeNull()
  })

  it('labels redacted evidence explicitly instead of blanking it', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(grant({
      decisionEvidenceIncluded: false, evidenceRef: null, proposedBy: null, approvedBy: null,
      approvalReason: null, revokedBy: null, revokeReason: null,
    }))))
    mount(<PassportGrantDetail grantId={grant().grantId} canRevoke={false} onClose={() => {}} onChanged={() => {}} />)
    const note = await screen.findByTestId('evidence-redacted')
    expect(note.textContent).toMatch(/requires a staff publisher with step-up/)
    for (const field of ['evidenceRef', 'proposedBy', 'approvedBy', 'approvalReason', 'revokedBy', 'revokeReason']) {
      const cell = document.querySelector(`[data-field="${field}"]`)
      expect(cell?.textContent).toBe('redacted')
    }
    expect(screen.queryByRole('button', { name: 'Revoke grant' })).toBeNull()
  })

  it('never renders evidence values the backend marked as not included', async () => {
    const leaked = {
      evidenceRef: 'LEAK-EVIDENCE-REF', proposedBy: 'LEAK-PROPOSED-BY', approvedBy: 'LEAK-APPROVED-BY',
      approvalReason: 'LEAK-APPROVAL-REASON', revokedBy: 'LEAK-REVOKED-BY', revokeReason: 'LEAK-REVOKE-REASON',
    }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(grant({ decisionEvidenceIncluded: false, ...leaked }))))
    mount(<PassportGrantDetail grantId={grant().grantId} canRevoke onClose={() => {}} onChanged={() => {}} />)
    await screen.findByTestId('evidence-redacted')
    for (const value of Object.values(leaked)) expect(document.body.textContent).not.toContain(value)
  })

  it('hides revoke without the permission even on a revocable grant', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(grant())))
    mount(<PassportGrantDetail grantId={grant().grantId} canRevoke={false} onClose={() => {}} onChanged={() => {}} />)
    await screen.findByText('EV-1')
    expect(screen.queryByRole('button', { name: 'Revoke grant' })).toBeNull()
    expect(screen.queryByLabelText('Revocation reason')).toBeNull()
  })

  it.each([
    [403, 'Revoking needs the catalogue publisher role.'],
    [409, 'This grant can no longer be revoked.'],
  ])('explains a %i revoke refusal', async (status, message) => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(json(grant()))
      .mockResolvedValueOnce(json({ error: 'refused' }, status)))
    const changed = vi.fn()
    mount(<PassportGrantDetail grantId={grant().grantId} canRevoke onClose={() => {}} onChanged={changed} />)
    fireEvent.change(await screen.findByLabelText('Revocation reason'), { target: { value: 'Market exit' } })
    fireEvent.click(screen.getByRole('button', { name: 'Revoke grant' }))
    expect((await screen.findByRole('status')).textContent).toBe(message)
    expect(changed).not.toHaveBeenCalled()
  })

  it('shows the backend validation reason for a 400 revoke refusal', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(json(grant()))
      .mockResolvedValueOnce(json({ message: 'reason must be at least 10 characters' }, 400)))
    mount(<PassportGrantDetail grantId={grant().grantId} canRevoke onClose={() => {}} onChanged={() => {}} />)
    fireEvent.change(await screen.findByLabelText('Revocation reason'), { target: { value: 'Exit' } })
    fireEvent.click(screen.getByRole('button', { name: 'Revoke grant' }))
    expect((await screen.findByRole('status')).textContent)
      .toBe('The revocation was rejected as invalid: reason must be at least 10 characters')
  })

  it('ignores an older grant response that lands after switching grants', async () => {
    const FIRST = '018f4a3c-1b2d-7e00-9a11-0000000000d1'
    const SECOND = '018f4a3c-1b2d-7e00-9a11-0000000000d2'
    let resolveFirst!: (response: Response) => void
    const fetcher = vi.fn()
      .mockReturnValueOnce(new Promise<Response>(r => { resolveFirst = r }))
      .mockResolvedValueOnce(json(grant({ grantId: SECOND, evidenceRef: 'EV-SECOND' })))
    vi.stubGlobal('fetch', fetcher)
    const props = { canRevoke: false, onClose: () => {}, onChanged: () => {} }
    const view = mount(<PassportGrantDetail grantId={FIRST} {...props} />)
    view.rerender(<LanguageProvider initialLanguage="en"><PassportGrantDetail grantId={SECOND} {...props} /></LanguageProvider>)
    expect(await screen.findByText('EV-SECOND')).toBeVisible()
    resolveFirst(json(grant({ grantId: FIRST, evidenceRef: 'EV-FIRST' })))
    await new Promise(r => setTimeout(r, 20))
    expect(screen.queryByText('EV-FIRST')).toBeNull()
    expect(screen.getByText('EV-SECOND')).toBeVisible()
  })

  it('revokes with a reason through the existing endpoint', async () => {
    const fetcher = vi.fn()
      .mockResolvedValueOnce(json(grant()))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(json(grant({ state: 'REVOKED' })))
    vi.stubGlobal('fetch', fetcher)
    const changed = vi.fn()
    mount(<PassportGrantDetail grantId={grant().grantId} canRevoke onClose={() => {}} onChanged={changed} />)
    fireEvent.change(await screen.findByLabelText('Revocation reason'), { target: { value: 'Market exit' } })
    fireEvent.click(screen.getByRole('button', { name: 'Revoke grant' }))
    await waitFor(() => expect(changed).toHaveBeenCalled())
    const [url, init] = fetcher.mock.calls[1]
    expect(String(url)).toContain(`/api/v2/passport-grants/${grant().grantId}/revoke`)
    expect(JSON.parse(init.body)).toEqual({ reason: 'Market exit' })
  })
})

describe('propose drawer', () => {
  const fillProposal = (pad = '') => {
    const values: Record<string, string> = {
      'Bank (UUID)': grant().bankId, 'Establishment (UUID)': grant().establishmentId, 'Host country': 'SK',
      'Offering (UUID)': OFFERING, Channel: 'DIGITAL', 'Customer segment': 'RETAIL',
      'Pack-set digest (64 hex)': 'a'.repeat(64), 'Evidence reference': 'EV-9',
    }
    for (const [label, value] of Object.entries(values)) {
      fireEvent.change(screen.getByLabelText(label), { target: { value: `${pad}${value}${pad}` } })
    }
    fireEvent.change(screen.getByLabelText('Effective from'), { target: { value: '2027-01-01T00:00' } })
    fireEvent.change(screen.getByLabelText('Effective until'), { target: { value: '2028-01-01T00:00' } })
  }

  it('keeps submit disabled until every value is valid', () => {
    mount(<ProposeGrantDrawer onClose={() => {}} onProposed={() => {}} />)
    const submit = screen.getByRole('button', { name: 'Submit proposal' })
    expect(submit).toBeDisabled()
    fillProposal()
    expect(submit).toBeEnabled()
    fireEvent.change(screen.getByLabelText('Host country'), { target: { value: 'sk1' } })
    expect(submit).toBeDisabled()
    fireEvent.change(screen.getByLabelText('Host country'), { target: { value: 'SK' } })
    fireEvent.change(screen.getByLabelText('Effective until'), { target: { value: '2026-01-01T00:00' } })
    expect(submit).toBeDisabled()
  })

  it('sends trimmed values and reports the new grant id', async () => {
    const fetcher = vi.fn().mockResolvedValue(json({ grantId: grant().grantId }, 201))
    vi.stubGlobal('fetch', fetcher)
    const proposed = vi.fn()
    mount(<ProposeGrantDrawer onClose={() => {}} onProposed={proposed} />)
    fillProposal('  ')
    fireEvent.click(screen.getByRole('button', { name: 'Submit proposal' }))
    await waitFor(() => expect(proposed).toHaveBeenCalledWith(grant().grantId))
    const body = JSON.parse(fetcher.mock.calls[0][1].body)
    expect(body).toMatchObject({
      bankId: grant().bankId, establishmentId: grant().establishmentId, hostCountry: 'SK', offeringId: OFFERING,
      channel: 'DIGITAL', customerSegment: 'RETAIL', packSetDigest: 'a'.repeat(64), evidenceRef: 'EV-9', mode: 'FOS',
    })
  })

  it.each([
    [401, 'Proposing needs the catalogue author role.'],
    [403, 'Proposing needs the catalogue author role.'],
    [400, 'The proposal was rejected as invalid: effectiveUntil must be after effectiveFrom'],
  ])('explains a %i propose refusal', async (status, message) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({ message: 'effectiveUntil must be after effectiveFrom' }, status)))
    const proposed = vi.fn()
    mount(<ProposeGrantDrawer onClose={() => {}} onProposed={proposed} />)
    fillProposal()
    fireEvent.click(screen.getByRole('button', { name: 'Submit proposal' }))
    expect((await screen.findByRole('status')).textContent).toBe(message)
    expect(proposed).not.toHaveBeenCalled()
  })
})

describe('admission simulator', () => {
  it('offers exactly the spec operation enums', () => {
    const spec = YAML.parse(readFileSync(resolve(__dirname, '../../../openbank-product-catalog/src/main/resources/openapi.yaml'), 'utf8'))
    const published = [
      ...spec.components.schemas.PassportAccountAdmissionRequest.properties.operation.enum,
      ...spec.components.schemas.PassportCommitmentRequest.properties.operation.enum,
    ] as string[]
    expect([...OPERATIONS].sort()).toEqual(['ACTIVATE', 'DISBURSE', 'OPEN', 'SIGN'])
    expect([...OPERATIONS].sort()).toEqual([...published].sort())
  })

  const fill = () => {
    fireEvent.change(screen.getByLabelText('Bank (UUID)'), { target: { value: grant().bankId } })
    fireEvent.change(screen.getByLabelText('Establishment (UUID)'), { target: { value: grant().establishmentId } })
    fireEvent.change(screen.getByLabelText('Host country'), { target: { value: 'SK' } })
    fireEvent.change(screen.getByLabelText('Revision (UUID)'), { target: { value: OFFERING_B } })
    fireEvent.change(screen.getByLabelText('Channel'), { target: { value: 'DIGITAL' } })
    fireEvent.change(screen.getByLabelText('Customer segment'), { target: { value: 'RETAIL' } })
  }

  it('explains that subject evidence is never evaluated and shows checks, reason and time', async () => {
    const result: PassportAdmissionSimulation = {
      wouldAdmit: false, decision: 'REFUSE', matchingGrantIds: [], reasonCode: 'GRANT_NOT_APPROVED',
      reasonMessage: null, evaluationTime: '2026-12-02T10:00:00Z',
      candidates: [{ grantId: grant().grantId, checks: [
        { check: 'GRANT_APPROVED', outcome: 'FAILED' },
        { check: 'SUBJECT_EVIDENCE_VALID', outcome: 'NOT_EVALUATED' },
      ] }],
    }
    const fetcher = vi.fn().mockResolvedValue(json(result))
    vi.stubGlobal('fetch', fetcher)
    mount(<PassportSimulator />)
    expect(screen.getByRole('note').textContent).toMatch(/never reads subject \(KYC\) evidence/)
    expect(screen.getByRole('button', { name: 'Simulate' })).toBeDisabled()
    fill()
    fireEvent.click(screen.getByRole('button', { name: 'Simulate' }))
    const panel = await screen.findByTestId('simulation-result')
    expect(within(panel).getByTestId('reason-code').textContent).toBe('GRANT_NOT_APPROVED')
    expect(panel.textContent).toMatch('Evaluated at 2026-12-02T10:00:00Z')
    expect(panel.textContent).toMatch('SUBJECT_EVIDENCE_VALID')
    expect(panel.textContent).toMatch('NOT_EVALUATED')
    expect(JSON.parse(fetcher.mock.calls[0][1].body)).not.toHaveProperty('partyId')
  })

  it('sends trimmed values', async () => {
    const fetcher = vi.fn().mockResolvedValue(json({
      wouldAdmit: false, decision: 'REFUSE', matchingGrantIds: [], reasonCode: 'NO_MATCHING_GRANT',
      reasonMessage: null, evaluationTime: '2026-12-02T10:00:00Z', candidates: [],
    }))
    vi.stubGlobal('fetch', fetcher)
    mount(<PassportSimulator />)
    fireEvent.change(screen.getByLabelText('Bank (UUID)'), { target: { value: ` ${grant().bankId} ` } })
    fireEvent.change(screen.getByLabelText('Establishment (UUID)'), { target: { value: ` ${grant().establishmentId} ` } })
    fireEvent.change(screen.getByLabelText('Host country'), { target: { value: ' SK ' } })
    fireEvent.change(screen.getByLabelText('Revision (UUID)'), { target: { value: ` ${OFFERING_B} ` } })
    fireEvent.change(screen.getByLabelText('Channel'), { target: { value: ' DIGITAL ' } })
    fireEvent.change(screen.getByLabelText('Customer segment'), { target: { value: ' RETAIL ' } })
    fireEvent.click(screen.getByRole('button', { name: 'Simulate' }))
    await screen.findByTestId('simulation-result')
    expect(JSON.parse(fetcher.mock.calls[0][1].body)).toMatchObject({
      bankId: grant().bankId, establishmentId: grant().establishmentId, hostCountry: 'SK', revisionId: OFFERING_B,
      channel: 'DIGITAL', customerSegment: 'RETAIL',
    })
  })

  it('renders the conditional admit decision', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({
      wouldAdmit: true, decision: 'ADMIT_IF_SUBJECT_EVIDENCE', matchingGrantIds: [grant().grantId], reasonCode: null,
      reasonMessage: null, evaluationTime: '2026-12-02T10:00:00Z', candidates: [],
    })))
    mount(<PassportSimulator />)
    fill()
    fireEvent.click(screen.getByRole('button', { name: 'Simulate' }))
    const panel = await screen.findByTestId('simulation-result')
    expect(panel.textContent).toMatch('ADMIT_IF_SUBJECT_EVIDENCE')
    expect(panel.textContent).toMatch(/additionally requires live verified subject evidence/)
    expect(within(panel).queryByTestId('reason-code')).toBeNull()
  })
})

describe('readiness matrix (slice A)', () => {
  it('maps approved effective grants to ACTIVE (degraded) and keeps the highest state per cell', () => {
    const matrix = buildReadinessMatrix([
      grant(),
      grant({ grantId: '018f4a3c-1b2d-7e00-9a11-000000000002', state: 'REVOKED' }),
      grant({ grantId: '018f4a3c-1b2d-7e00-9a11-000000000003', state: 'PROPOSED', offeringId: OFFERING_B }),
      grant({ grantId: '018f4a3c-1b2d-7e00-9a11-000000000004', mode: 'BRANCH', effectiveFrom: '2027-01-01T00:00:00Z', effectiveUntil: '2028-01-01T00:00:00Z' }),
    ], NOW)
    const active = matrix.cells.get(cellKey(OFFERING, 'SK', 'FOS'))!
    expect(active).toMatchObject({ state: 'ACTIVE', degraded: true, reasonCode: 'ACTIVATION_SIGNOFF_MISSING' })
    expect(active.grantIds).toHaveLength(2)
    expect(matrix.cells.get(cellKey(OFFERING, 'SK', 'BRANCH'))).toMatchObject({ state: 'READY', reasonCode: 'GRANT_NOT_YET_EFFECTIVE' })
    expect(matrix.cells.get(cellKey(OFFERING_B, 'SK', 'FOS'))).toMatchObject({ state: 'DRAFT' })
    expect(matrix.cells.get(cellKey(OFFERING_B, 'SK', 'BRANCH'))).toMatchObject({ state: 'NOT_ENABLED', reasonCode: 'NO_MATCHING_GRANT' })
  })

  it('reads every page from the list endpoint only and renders the grid', async () => {
    const fetcher = vi.fn()
      .mockResolvedValueOnce(json({ items: [grant()], nextCursor: grant().grantId }))
      .mockResolvedValueOnce(json({ items: [grant({ grantId: '018f4a3c-1b2d-7e00-9a11-000000000005', hostCountry: 'AT', state: 'EXPIRED' })], nextCursor: null }))
    vi.stubGlobal('fetch', fetcher)
    mount(<PassportReadinessMatrix now={NOW} />)
    await screen.findByText('SK · FOS')
    expect(fetcher.mock.calls.every(([url]) => String(url).includes('/api/v2/passport-grants?'))).toBe(true)
    expect(document.querySelector(`[data-cell="${cellKey(OFFERING, 'SK', 'FOS')}"]`)?.textContent).toMatch('ACTIVE')
    expect(document.querySelector(`[data-cell="${cellKey(OFFERING, 'AT', 'FOS')}"]`)?.textContent).toMatch('RETIRED')
  })
})

describe('readiness matrix truncation', () => {
  it('names the cap and says the matrix may be incomplete', async () => {
    vi.stubGlobal('fetch', vi.fn().mockImplementation(() => Promise.resolve(json({ items: [grant()], nextCursor: 'more' }))))
    mount(<PassportReadinessMatrix now={NOW} />)
    await screen.findByText('SK · FOS')
    const status = await screen.findByRole('status')
    expect(status.textContent).toContain(`Only the first ${PASSPORT_READINESS_MAX_GRANTS} grants are shown`)
    expect(status.textContent).toContain('The matrix may be incomplete.')
  })
})

describe('explanation mount point (#18044)', () => {
  it('hands the response and the simulated mode to the mounted explanation', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({
      wouldAdmit: false, decision: 'REFUSE', matchingGrantIds: [], reasonCode: 'NO_MATCHING_GRANT',
      reasonMessage: null, evaluationTime: '2026-12-02T10:00:00Z', candidates: [],
    })))
    const explain = vi.fn(() => <p>explained</p>)
    mount(<PassportSimulator renderExplanation={explain} />)
    fireEvent.change(screen.getByLabelText('Bank (UUID)'), { target: { value: grant().bankId } })
    fireEvent.change(screen.getByLabelText('Establishment (UUID)'), { target: { value: grant().establishmentId } })
    fireEvent.change(screen.getByLabelText('Host country'), { target: { value: 'SK' } })
    fireEvent.change(screen.getByLabelText('Mode'), { target: { value: 'BRANCH' } })
    fireEvent.change(screen.getByLabelText('Revision (UUID)'), { target: { value: OFFERING_B } })
    fireEvent.change(screen.getByLabelText('Channel'), { target: { value: 'DIGITAL' } })
    fireEvent.change(screen.getByLabelText('Customer segment'), { target: { value: 'RETAIL' } })
    fireEvent.click(screen.getByRole('button', { name: 'Simulate' }))
    expect(await screen.findByText('explained')).toBeVisible()
    expect(explain).toHaveBeenLastCalledWith(expect.objectContaining({ reasonCode: 'NO_MATCHING_GRANT' }), 'BRANCH')
  })
})

describe('help panel', () => {
  it('exposes an in-app anchor per mode for the explanation helpHref', () => {
    mount(<PassportGrantHelp />)
    for (const mode of ['HOME', 'FOS', 'BRANCH'] as const) {
      const anchor = passportHelpHref(mode).split('#')[1]
      expect(document.getElementById(anchor)?.textContent).toBe(mode)
    }
  })

  it('explains FOS, BRANCH, HOME and the lifecycle', () => {
    mount(<PassportGrantHelp />)
    for (const term of ['FOS', 'BRANCH', 'HOME', 'Grant lifecycle']) expect(screen.getByText(term)).toBeVisible()
  })
})
