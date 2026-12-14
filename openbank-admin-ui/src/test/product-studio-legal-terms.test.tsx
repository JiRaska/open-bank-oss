// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { afterEach, describe, expect, it, vi } from 'vitest'
import { cleanup, render, screen } from '@testing-library/react'
import { LegalTermsPanel } from '@/components/product-studio/LegalTermsPanel'

const t = (_cs: string, en: string) => en
const OFFERING = '20000000-0000-0000-0000-0000000000aa'

afterEach(() => { cleanup(); vi.unstubAllGlobals() })

function stub(status: number, payload: unknown, urls: string[] = []) {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    urls.push(url)
    return new Response(JSON.stringify(payload), { status, headers: { 'Content-Type': 'application/json' } })
  }))
  return urls
}

const bound = {
  offeringId: OFFERING,
  bound: true,
  requiredRequirement: 'protected-account-link',
  priceRules: [{ requirement: 'protected-account-fees', forbidNonZeroRoles: ['FEE'], exemptCadences: ['USAGE'] }],
  jurisdictions: [{
    country: 'CZ', packPresent: true, packRevision: 2, packState: 'design', packSha256: 'abcdef0123456789', currency: 'CZK',
    requirements: [
      { id: 'protected-account-establishment', provision: 'o.s.r. s.304c(1)', expected: 'within 5 working days',
        deadline: { rule: 'working-days-after', amount: 5 } },
      { id: 'protected-account-fees', provision: 'o.s.r. s.304c(1)', expected: 'no fee', deadline: null },
    ],
    parameters: [{ id: 'subsistence-minimum-individual', unit: 'CZK/month' }],
  }],
}

describe('product studio statutory terms (ADR-0405)', () => {
  it('reads the offering legal terms and shows them read-only with the pack revision', async () => {
    const urls = stub(200, bound)
    render(<LegalTermsPanel offeringId={OFFERING} t={t} />)
    const panel = await screen.findByTestId('legal-terms-CZ')
    expect(urls[0]).toContain(`/api/v2/offerings/${OFFERING}/legal-terms`)
    expect(panel.textContent).toContain('pack revision 2')
    expect(panel.textContent).toContain('within 5 working days')
    expect(panel.querySelector('[data-requirement="protected-account-establishment"]')).not.toBeNull()
    expect(panel.textContent).toContain('working-days-after 5')
    expect(panel.textContent).toContain('subsistence-minimum-individual')
    expect(screen.getByText(/forbidden non-zero roles/).textContent).toContain('FEE')
    // Read-only: no editable control is rendered for pack-owned terms.
    expect(screen.getByTestId('legal-terms').querySelectorAll('input, select, textarea, button')).toHaveLength(0)
  })

  it('renders nothing for an offering whose schema is not legally bound', async () => {
    const urls = stub(200, { offeringId: OFFERING, bound: false, requiredRequirement: null, priceRules: [], jurisdictions: [] })
    render(<LegalTermsPanel offeringId={OFFERING} t={t} />)
    await vi.waitFor(() => expect(urls).toHaveLength(1))
    expect(screen.queryByTestId('legal-terms')).toBeNull()
  })

  it('surfaces a load failure instead of hiding the terms', async () => {
    stub(500, { message: 'boom' })
    render(<LegalTermsPanel offeringId={OFFERING} t={t} />)
    expect(await screen.findByTestId('legal-terms-error')).toBeTruthy()
  })
})
