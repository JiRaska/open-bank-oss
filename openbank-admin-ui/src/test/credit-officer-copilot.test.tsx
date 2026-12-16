// SPDX-License-Identifier: Apache-2.0
import React from 'react'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { CreditOfficerCopilot } from '@/components/lending/CreditOfficerCopilot'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

const renderCopilot = () => render(
  <LanguageProvider initialLanguage="en"><CreditOfficerCopilot applicationId="app-1" /></LanguageProvider>,
)

const brief = {
  id: 'brief-1', modelId: 'gpt', brief: {
    summary: 'Human review is required.', memo: 'Verify the income.',
    facts: [{ text: 'Application is in assessment.', pointer: '/application/status', value: 'ASSESSMENT' }],
    openItems: [], sources: [{ pointer: '/application/status', label: 'Lifecycle state', value: 'ASSESSMENT' }],
    policy: { outcome: 'REFER', reasons: ['INCOME_UNVERIFIED'] },
  },
}

describe('CreditOfficerCopilot', () => {
  afterEach(() => vi.restoreAllMocks())
  it('generates a brief and exposes exact source values without decision controls', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ available: true, mode: 'sandbox-hosted', defaultModel: 'gpt', models: [] })))
      .mockResolvedValueOnce(new Response(null, { status: 404 }))
      .mockResolvedValueOnce(new Response(JSON.stringify(brief), { status: 201 })))
    renderCopilot()
    fireEvent.click(await screen.findByRole('button', { name: /generate brief/i }))
    expect(await screen.findByText('Human review is required.')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /approve|decline/i })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: /application is in assessment/i }))
    expect(screen.getByText('/application/status')).toBeInTheDocument()
    expect(screen.getByText('ASSESSMENT')).toBeInTheDocument()
    expect(screen.getByTestId('engine-policy')).toHaveTextContent('REFER')
  })

  it('persists edited memo as officer feedback about the brief', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ available: true, models: [] })))
      .mockResolvedValueOnce(new Response(null, { status: 404 }))
      .mockResolvedValueOnce(new Response(JSON.stringify(brief), { status: 201 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ ...brief, feedback: 'EDIT' }))))
    renderCopilot()
    fireEvent.click(await screen.findByRole('button', { name: /generate brief/i }))
    const memo = await screen.findByLabelText(/officer memo/i)
    fireEvent.change(memo, { target: { value: 'Officer verified the evidence.' } })
    fireEvent.click(screen.getByRole('button', { name: /save edit/i }))
    await waitFor(() => expect(vi.mocked(fetch).mock.calls[3][1]?.body).toBe(JSON.stringify({ action: 'feedback', briefId: 'brief-1', feedback: 'EDIT', editedMemo: 'Officer verified the evidence.' })))
  })

  it('restores the latest brief and its append-only feedback after reload', async () => {
    const restored = { ...brief, feedback: 'EDIT', feedbackHistory: [{ id: 'feedback-1', action: 'ACCEPT' }, { id: 'feedback-2', action: 'EDIT' }] }
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ available: true, models: [] })))
      .mockResolvedValueOnce(new Response(JSON.stringify(restored))))
    renderCopilot()
    expect(await screen.findByText('Human review is required.')).toBeInTheDocument()
    expect(screen.getByLabelText(/officer memo/i)).toHaveValue('Verify the income.')
    expect(screen.getByTestId('feedback-history')).toHaveTextContent('ACCEPT')
    expect(screen.getByTestId('feedback-history')).toHaveTextContent('EDIT')
  })

  it('rejects a malformed restored payload without an unhandled failure', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ available: true, models: [] })))
      .mockResolvedValueOnce(new Response(JSON.stringify({}))))
    renderCopilot()
    expect(await screen.findByRole('alert')).toHaveTextContent(/could not be restored/i)
    expect(screen.getByRole('button', { name: /generate brief/i })).toBeEnabled()
  })

  it('shows an unavailable model rather than inventing a brief', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ available: false, mode: null, models: [] })))
      .mockResolvedValueOnce(new Response(null, { status: 404 })))
    renderCopilot()
    expect(await screen.findByTestId('copilot-unavailable')).toHaveTextContent(/no eligible model/i)
    expect(screen.queryByRole('button', { name: /generate brief/i })).not.toBeInTheDocument()
  })
})
