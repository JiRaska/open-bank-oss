// SPDX-License-Identifier: Apache-2.0
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import Page from '@/app/communication/edit/[personaKey]/page'

beforeEach(() => sessionStorage.clear())

vi.mock('next/navigation', () => ({ useParams: () => ({ personaKey: 'customer-copilot' }) }))
vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ t: (cs: string) => cs }) }))
vi.mock('@/components/auth/AuthGuard', () => ({
  AuthGuard: ({ children }: { children: React.ReactNode }) => children,
  Can: ({ children }: { children: React.ReactNode }) => children,
}))

afterEach(() => vi.unstubAllGlobals())

it('loads approved copy and saves edited copy with existing vocabulary in the reviewable draft', async () => {
  let saved: Record<string, unknown> | undefined
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 7, published: {
      tone: 'warm', formality: 'informal', formOfAddress: 'tykání', styleVersion: 7,
      preferredTerms: { account: 'účet' }, forbiddenTerms: ['password'],
      uiMessages: { 'cs.status.loading': 'Původní text.', 'en.status.loading': 'Original text.' },
    } })
    if (url.endsWith('/style-versions') && init?.method === 'POST') {
      saved = JSON.parse(String(init.body))
      return Response.json({ id: 'draft-1', version: 2, status: 'DRAFT' }, { status: 201 })
    }
    return Response.json([])
  }))
  render(<Page />)
  const input = await screen.findByDisplayValue('Původní text.')
  fireEvent.change(input, { target: { value: 'Už hledám.' } })
  fireEvent.click(screen.getByRole('button', { name: 'Uložit koncept' }))
  await waitFor(() => expect(saved).toBeDefined())
  expect(saved?.basePublishedVersion).toBe(7)
  expect(saved?.uiMessages).toEqual({ 'cs.status.loading': 'Už hledám.', 'en.status.loading': 'Original text.' })
  expect(saved?.preferredTerms).toEqual({ account: 'účet' })
  expect(saved?.forbiddenTerms).toEqual(['password'])
  expect(await screen.findByRole('button', { name: 'Odeslat ke schválení' })).toBeEnabled()
  expect(input).toBeDisabled()
})

it.each([
  ['published style changed since this draft was created', 'Koncept vychází ze starší verze.'],
  ['maker cannot publish their own style version', 'Publikace byla odmítnuta.'],
])('shows the right publish conflict for %s', async (reason, expected) => {
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (url.endsWith('/style-versions') && init?.method === 'POST') {
      return Response.json({ id: 'draft-1', version: 1, status: 'IN_REVIEW' }, { status: 201 })
    }
    if (url.endsWith('/publish')) return Response.json({ error: reason }, { status: 409 })
    return Response.json([])
  }))
  render(<Page />)
  fireEvent.change(screen.getByLabelText('Tón'), { target: { value: 'warm' } })
  fireEvent.change(screen.getByLabelText('Formálnost'), { target: { value: 'formal' } })
  fireEvent.change(screen.getByLabelText('Oslovení'), { target: { value: 'vykání' } })
  const save = await screen.findByRole('button', { name: 'Uložit koncept' })
  await waitFor(() => expect(save).toBeEnabled())
  fireEvent.click(save)
  const publish = await screen.findByRole('button', { name: 'Publikovat' })
  await waitFor(() => expect(publish).toBeEnabled())
  fireEvent.click(publish)
  expect(await screen.findByText(new RegExp(expected))).toBeInTheDocument()
})

it('keeps the last publication generation after explicit retirement', async () => {
  let saved: Record<string, unknown> | undefined
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 7, published: null })
    if (url.endsWith('/style-versions') && init?.method === 'POST') {
      saved = JSON.parse(String(init.body))
      return Response.json({ id: 'draft-2', version: 8, status: 'DRAFT' }, { status: 201 })
    }
    return Response.json([])
  }))
  render(<Page />)
  fireEvent.change(screen.getByLabelText('Tón'), { target: { value: 'warm' } })
  fireEvent.change(screen.getByLabelText('Formálnost'), { target: { value: 'formal' } })
  fireEvent.change(screen.getByLabelText('Oslovení'), { target: { value: 'vykání' } })
  const save = await screen.findByRole('button', { name: 'Uložit koncept' })
  await waitFor(() => expect(save).toBeEnabled())
  fireEvent.click(save)
  await waitFor(() => expect(saved?.basePublishedVersion).toBe(7))
})

it('submits an existing saved draft after sign-in without saving or publishing', async () => {
  const id = '00000000-0000-7000-8000-000000000001'
  const mutations: string[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (init?.method === 'POST') {
      mutations.push(url)
      return Response.json({ id, version: 1, status: 'IN_REVIEW' })
    }
    return Response.json([])
  }))
  render(<Page />)
  fireEvent.change(await screen.findByLabelText('ID již uloženého konceptu', { exact: false }), { target: { value: id } })
  fireEvent.click(screen.getByRole('button', { name: 'Odeslat ke schválení' }))
  expect(await screen.findByText('IN_REVIEW')).toBeInTheDocument()
  expect(mutations).toEqual([`/api/svc/communication-service/api/v2/personas/style-versions/${id}/submit`])
})

it('does not claim IN_REVIEW after session expiry and offers sign-in', async () => {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (url.endsWith('/submit')) return Response.json({ error: 'unauthorized' }, { status: 401 })
    return Response.json([])
  }))
  render(<Page />)
  fireEvent.change(await screen.findByLabelText('ID již uloženého konceptu', { exact: false }), { target: { value: '00000000-0000-7000-8000-000000000001' } })
  fireEvent.click(screen.getByRole('button', { name: 'Odeslat ke schválení' }))
  expect(await screen.findByRole('link', { name: 'Znovu se přihlásit' })).toHaveAttribute('href', '/auth/login?callbackUrl=%2Fcommunication%2Fedit%2Fcustomer-copilot')
  expect(screen.queryByText('IN_REVIEW')).not.toBeInTheDocument()
})


it('recovers only the saved draft reference after a reload', async () => {
  const id = '00000000-0000-7000-8000-000000000001'
  sessionStorage.setItem('communication-draft:customer-copilot', id)
  vi.stubGlobal('fetch', vi.fn(async (url: string) => url.endsWith('/editor-state')
    ? Response.json({ basePublishedVersion: 0, published: null }) : Response.json([])))
  render(<Page />)
  expect(await screen.findByDisplayValue(id)).toBeInTheDocument()
  expect(screen.queryByText('IN_REVIEW')).not.toBeInTheDocument()
  expect(screen.queryByLabelText('Tón')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Odeslat ke schválení' })).toBeEnabled()
})


it('retains the same saved ID across expiry and reauthentication', async () => {
  const id = '00000000-0000-7000-8000-000000000001'
  let expired = true
  const submitted: string[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (url.endsWith('/style-versions') && init?.method === 'POST') return Response.json({ id, version: 1, status: 'DRAFT' }, { status: 201 })
    if (url.endsWith('/submit')) {
      submitted.push(url)
      return expired ? Response.json({ error: 'unauthorized' }, { status: 401 }) : Response.json({ id, version: 1, status: 'IN_REVIEW' })
    }
    return Response.json([])
  }))
  const first = render(<Page />)
  await waitFor(() => expect(screen.getByLabelText('Tón')).toBeEnabled())
  for (const label of ['Tón', 'Formálnost', 'Oslovení']) fireEvent.change(screen.getByLabelText(label), { target: { value: 'formal' } })
  fireEvent.click(screen.getByRole('button', { name: 'Uložit koncept' }))
  fireEvent.click(await screen.findByRole('button', { name: 'Odeslat ke schválení' }))
  await screen.findByRole('link', { name: 'Znovu se přihlásit' })
  first.unmount()
  expired = false
  render(<Page />)
  await screen.findByDisplayValue(id)
  fireEvent.click(screen.getByRole('button', { name: 'Odeslat ke schválení' }))
  expect(await screen.findByText('IN_REVIEW')).toBeInTheDocument()
  expect(submitted).toHaveLength(2)
  expect(submitted[0]).toBe(submitted[1])
})
