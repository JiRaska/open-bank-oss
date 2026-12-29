// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import type { ReactNode } from 'react'
import OperationalResiliencePage from '@/app/operational-resilience/page'

vi.mock('@/components/auth/AuthGuard', () => ({ AuthGuard: ({ children }: { children: ReactNode }) => children }))
vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ language: 'en', t: (_cs: string, en: string) => en }) }))

const scope = { entityId: 'bank', establishmentId: 'branch', arrangementId: 'contract' }
const page = {
  items: [{ id: '00000000-0000-4000-8000-000000000001', scope, snapshotId: 'snapshot', asOf: '2026-01-01T00:00:00Z',
    outcomes: [{ regimeId: 'example', snapshotId: 'snapshot', asOf: '2026-01-01T00:00:00Z', status: 'REVIEW_REQUIRED',
      reason: 'UNCERTAIN_FACTS', missingFacts: ['license'], conflictingFacts: [], sourceRevisionIds: ['source-v1'],
      applicableRequirementIds: [], requirementConflicts: [] }] }], nextCursor: null,
}

describe('operational resilience workbench', () => {
  afterEach(() => { cleanup(); vi.unstubAllGlobals() })

  it('shows missing evidence and clears results when the scope changes', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify(page))))
    render(<OperationalResiliencePage />)
    fireEvent.change(screen.getByLabelText('Legal entity'), { target: { value: 'bank' } })
    fireEvent.change(screen.getByLabelText('Establishment'), { target: { value: 'branch' } })
    fireEvent.change(screen.getByLabelText('Arrangement'), { target: { value: 'contract' } })
    fireEvent.click(screen.getByRole('button', { name: 'Show' }))
    await screen.findByText('Review required')
    expect(screen.getByText('Missing facts: license')).toBeInTheDocument()
    fireEvent.change(screen.getByLabelText('Legal entity'), { target: { value: 'other' } })
    await waitFor(() => expect(screen.queryByText('Review required')).not.toBeInTheDocument())
  })
  it('does not render a stale response whose body resolves after the scope changes', async () => {
    let resolveBody!: (value: unknown) => void
    const body = new Promise(resolve => { resolveBody = resolve })
    const readBody = vi.fn(() => body)
    vi.stubGlobal('fetch', vi.fn(async () => ({ ok: true, json: readBody })))
    render(<OperationalResiliencePage />)
    fireEvent.change(screen.getByLabelText('Legal entity'), { target: { value: 'bank' } })
    fireEvent.change(screen.getByLabelText('Establishment'), { target: { value: 'branch' } })
    fireEvent.change(screen.getByLabelText('Arrangement'), { target: { value: 'contract' } })
    fireEvent.click(screen.getByRole('button', { name: 'Show' }))
    await waitFor(() => expect(readBody).toHaveBeenCalled())
    fireEvent.change(screen.getByLabelText('Legal entity'), { target: { value: 'other' } })
    await act(async () => { resolveBody(page); await body })
    expect(screen.queryByText('Review required')).not.toBeInTheDocument()
  })

  it('evaluates a selected snapshot and refreshes the scoped list', async () => {
    const fetcher = vi.fn(async (_url: string, options?: RequestInit) =>
      new Response(JSON.stringify(options?.method === 'POST' ? page.items[0] : page)),
    )
    vi.stubGlobal('fetch', fetcher)
    render(<OperationalResiliencePage />)
    fireEvent.change(screen.getByLabelText('Legal entity'), { target: { value: 'bank' } })
    fireEvent.change(screen.getByLabelText('Establishment'), { target: { value: 'branch' } })
    fireEvent.change(screen.getByLabelText('Arrangement'), { target: { value: 'contract' } })
    fireEvent.click(screen.getByRole('button', { name: 'Show' }))
    await screen.findByText('Review required')
    fireEvent.change(screen.getByLabelText('Snapshot identifier'), { target: { value: 'snapshot' } })
    fireEvent.click(screen.getByRole('button', { name: 'Evaluate snapshot' }))
    await waitFor(() => expect(fetcher).toHaveBeenCalledTimes(3))
    expect(fetcher.mock.calls[1][1]).toMatchObject({ method: 'POST', body: JSON.stringify({ snapshotId: 'snapshot' }) })
  })

  it('explains an undeployed service instead of reporting a failure', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(
      JSON.stringify({ error: 'Unknown service: operational-resilience-service' }), { status: 404 })))
    render(<OperationalResiliencePage />)
    fireEvent.change(screen.getByLabelText('Legal entity'), { target: { value: 'bank' } })
    fireEvent.change(screen.getByLabelText('Establishment'), { target: { value: 'branch' } })
    fireEvent.change(screen.getByLabelText('Arrangement'), { target: { value: 'contract' } })
    fireEvent.click(screen.getByRole('button', { name: 'Show' }))
    await screen.findByText('Operational resilience service is not deployed in this environment')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(screen.queryByText(/Try again/)).not.toBeInTheDocument()
  })

})
