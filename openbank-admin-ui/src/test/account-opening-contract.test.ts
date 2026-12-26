// SPDX-License-Identifier: Apache-2.0

import { describe, expect, it } from 'vitest'
import { parseAccountOpeningProducts, parseOpenedAccount } from '@/lib/accounts/openingContract'

const expected = {
  partyId: '00000000-1111-0000-0000-000000000001',
  productId: '00000000-2222-0000-0000-000000000002',
  accountType: 'TERM_DEPOSIT',
  currencyCode: 'CZK',
}

const response = {
  id: '00000000-3333-0000-0000-000000000003',
  accountNumber: 'TEST-ACCOUNT-0003',
  ...expected,
  status: 'ACTIVE',
  openedAt: '2026-09-10T08:00:00Z',
}

describe('account opening response contracts', () => {
  it('retains only valid active customer-account products', () => {
    const product = { id: expected.productId, code: 'TERM_DEPOSIT_6M_CZK', name: 'Term deposit', type: 'TERM_DEPOSIT', currency: 'CZK', status: 'ACTIVE', internal: true,
      termsAndConditions: [{ version: '2.1', url: 'https://example.test/terms/2.1', effectiveFrom: '2026-01-01', effectiveTo: null }],
    }
    expect(parseAccountOpeningProducts([product], new Date('2026-09-10T00:00:00Z'))).toEqual({
      products: [{
        id: expected.productId, code: 'TERM_DEPOSIT_6M_CZK', name: 'Term deposit',
        type: 'TERM_DEPOSIT', currency: 'CZK', status: 'ACTIVE',
        terms: { version: '2.1', url: 'https://example.test/terms/2.1', effectiveFrom: '2026-01-01' },
      }],
      withoutCurrentTerms: [],
    })
  })

  it.each([
    ['wrapper instead of the service array', { products: [] }],
    ['inactive item', [{ id: expected.productId, code: 'X', name: 'X', type: 'CURRENT', currency: 'CZK', status: 'DRAFT', termsAndConditions: [] }]],
    ['invalid currency', [{ id: expected.productId, code: 'X', name: 'X', type: 'CURRENT', currency: 'czk', status: 'ACTIVE', termsAndConditions: [] }]],
    ['row without a type', [{ id: expected.productId, code: 'X', name: 'X', currency: 'CZK', status: 'ACTIVE', termsAndConditions: [] }]],
    ['invalid id', [{ id: 'not-a-uuid', code: 'X', name: 'X', type: 'CURRENT', currency: 'CZK', status: 'ACTIVE', termsAndConditions: [] }]],
    ['malformed term deposit without terms', [{ id: 'not-a-uuid', code: 'TD', name: 'Deposit', type: 'TERM_DEPOSIT', currency: 'CZK', status: 'ACTIVE', termsAndConditions: [] }]],
    ['malformed account product next to a loan', [
      { id: '00000000-2222-0000-0000-000000000009', code: 'LOAN', name: 'Loan', type: 'LOAN', currency: 'CZK', status: 'ACTIVE' },
      { id: expected.productId, code: 'X', name: 'X', type: 'CURRENT', currency: 'czk', status: 'ACTIVE', termsAndConditions: [] },
    ]],
    ['insecure terms URL', [{ id: expected.productId, code: 'TD', name: 'Deposit', type: 'TERM_DEPOSIT', currency: 'CZK', status: 'ACTIVE', termsAndConditions: [{ version: '1', url: 'data:text/html,<script>alert(1)</script>', effectiveFrom: '2026-01-01' }] }]],
    ['credential-bearing terms URL', [{ id: expected.productId, code: 'TD', name: 'Deposit', type: 'TERM_DEPOSIT', currency: 'CZK', status: 'ACTIVE', termsAndConditions: [{ version: '1', url: 'https://bank.example@attacker.example/terms', effectiveFrom: '2026-01-01' }] }]],
  ])('rejects %s', (_label, raw) => {
    expect(() => parseAccountOpeningProducts(raw)).toThrow()
  })

  it('keeps the account products of a mixed catalogue and reports deposits without terms in force', () => {
    const row = (n: number, type: string, terms: unknown[] = []) => ({
      id: `00000000-2222-0000-0000-00000000000${n}`, code: `P${n}`, name: `Product ${n}`, type,
      currency: 'CZK', status: 'ACTIVE', termsAndConditions: terms,
    })
    const term = (effectiveFrom: string, effectiveTo: string | null) => ({ version: '1', url: 'https://example.test/terms/1', effectiveFrom, effectiveTo })
    const parsed = parseAccountOpeningProducts([
      row(1, 'LOAN'), row(2, 'CURRENT'), row(3, 'MORTGAGE'), row(4, 'CREDIT_CARD'), row(5, 'SAVINGS'),
      row(6, 'TERM_DEPOSIT', [term('2026-01-01', null)]),
      row(7, 'TERM_DEPOSIT', [term('2025-01-01', '2025-12-31')]),
      row(8, 'TERM_DEPOSIT'), row(9, 'OVERDRAFT'),
    ], new Date('2026-09-10T00:00:00Z'))
    expect(parsed.products.map(product => product.code)).toEqual(['P2', 'P5', 'P6'])
    expect(parsed.withoutCurrentTerms.map(product => product.code)).toEqual(['P7', 'P8'])
  })

  it('accepts a complete matching AccountResponse and allow-lists it', () => {
    expect(parseOpenedAccount({ ...response, balance: 1_000_000 }, expected)).toEqual(response)
  })

  it.each([
    ['partial success', { id: response.id }],
    ['different party', { ...response, partyId: '00000000-9999-0000-0000-000000000009' }],
    ['different product', { ...response, productId: '00000000-9999-0000-0000-000000000009' }],
    ['different type', { ...response, accountType: 'CURRENT' }],
    ['different currency', { ...response, currencyCode: 'EUR' }],
    ['invalid status', { ...response, status: 'CREATED' }],
  ])('rejects %s instead of redirecting to an unproven account', (_label, raw) => {
    expect(() => parseOpenedAccount(raw, expected)).toThrow()
  })
})
