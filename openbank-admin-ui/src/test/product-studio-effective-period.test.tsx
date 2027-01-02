// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { EffectivePeriodFields } from '@/components/product-studio/EffectivePeriodFields'
import { catalogErrorMessage } from '@/lib/product-catalog-v2'

const show = (draft: Record<string, unknown>, disabled = false) => {
  const onChange = vi.fn()
  render(<EffectivePeriodFields draft={draft} disabled={disabled} onChange={onChange} t={(_cs, en) => en} />)
  return onChange
}
const from = () => screen.getByLabelText<HTMLInputElement>('Effective from (00:00 UTC)')
const to = () => screen.getByLabelText<HTMLInputElement>('Effective to (00:00 UTC)')

afterEach(cleanup)

describe('effective period of a Product Studio draft', () => {
  it('writes a chosen day as midnight UTC and a cleared one as null', () => {
    const onChange = show({ effectiveFrom: '2027-02-01T00:00:00Z', effectiveTo: null })

    expect(from()).toHaveValue('2027-02-01')
    expect(to()).toHaveValue('')
    fireEvent.change(to(), { target: { value: '2027-03-01' } })
    fireEvent.change(from(), { target: { value: '' } })
    expect(onChange.mock.calls).toEqual([['effectiveTo', '2027-03-01T00:00:00Z'], ['effectiveFrom', null]])
  })

  it('shows a saved time within a day instead of hiding it behind the date', () => {
    show({ effectiveFrom: '2027-02-01T14:07:00Z' })
    expect(screen.getByText(/The document says: 2027-02-01T14:07:00Z/)).toBeInTheDocument()
  })

  it('reads an offset as its UTC day and survives an unreadable value', () => {
    show({ effectiveFrom: '2027-02-01T01:00:00+01:00', effectiveTo: 'soon' }, true)
    expect(from()).toHaveValue('2027-02-01')
    expect(from()).toBeDisabled()
    expect(to()).toHaveValue('')
    expect(screen.getAllByText(/The document says/)).toHaveLength(1)
    expect(screen.getByText(/The document says: soon/)).toBeInTheDocument()
  })
})

describe('the reason a catalog request was refused', () => {
  const refused = new Response(null, { status: 422, statusText: 'Unprocessable Entity' })

  it('names every violation', () => {
    const violations = [{ instancePath: '/interest', message: 'is required' }, { instancePath: '', message: 'wrong code' }, null, {}]
    expect(catalogErrorMessage({ title: 'Invalid', violations }, refused)).toBe('/interest: is required\nwrong code')
  })

  it('prefers a message and falls back to the status', () => {
    expect(catalogErrorMessage({ message: 'stale', violations: [{ message: 'x' }] }, refused)).toBe('stale')
    expect(catalogErrorMessage(null, refused)).toBe('Unprocessable Entity')
    expect(catalogErrorMessage({ violations: [] }, new Response(null, { status: 422 }))).toBe('422')
  })
})
