// SPDX-License-Identifier: Apache-2.0
import { webcrypto } from 'node:crypto'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import Page from '@/app/communication/edit/[personaKey]/page'

const operator = vi.hoisted(() => ({ token: '', error: '', role: 'ROLE_COMMS_EDITOR', persona: 'customer-copilot' }))
const savedId = '00000000-0000-7000-8000-000000000001'
function signIn(sub: string, iss = 'https://issuer.example/realms/one') {
  operator.token = 'header.' + btoa(JSON.stringify({ iss, sub })) + '.test'
}

beforeEach(() => {
  sessionStorage.clear()
  operator.role = 'ROLE_COMMS_EDITOR'
  operator.error = ''
  operator.persona = 'customer-copilot'
  signIn('maker-a')
  vi.stubGlobal('crypto', webcrypto)
})

vi.mock('next-auth/react', () => ({
  useSession: () => ({ status: 'authenticated', data: { user: { accessToken: operator.token, error: operator.error, roles: [operator.role] } } }),
}))

vi.mock('next/navigation', () => ({ useParams: () => ({ personaKey: operator.persona }) }))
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
  fireEvent.change(await screen.findByLabelText('Tón'), { target: { value: 'warm' } })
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
  fireEvent.change(await screen.findByLabelText('Tón'), { target: { value: 'warm' } })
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



function mockStyleSave(save: () => Promise<Response> = async () => Response.json({ id: savedId, version: 1, status: 'DRAFT' })) {
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (url.endsWith('/style-versions') && init?.method === 'POST') return save()
    return Response.json([])
  }))
}

async function startSaving() {
  await waitFor(() => expect(screen.getByLabelText('Tón')).toBeEnabled())
  for (const label of ['Tón', 'Formálnost', 'Oslovení']) fireEvent.change(screen.getByLabelText(label), { target: { value: 'formal' } })
  fireEvent.click(screen.getByRole('button', { name: 'Uložit koncept' }))
}

it('never adopts a legacy persona-only reference', async () => {
  sessionStorage.setItem('communication-draft:customer-copilot', savedId)
  mockStyleSave()
  render(<Page />)
  await waitFor(() => expect(screen.getByLabelText('Tón')).toBeEnabled())
  expect(screen.queryByDisplayValue(savedId)).not.toBeInTheDocument()
  expect(sessionStorage.getItem('communication-draft:customer-copilot')).toBeNull()
})

it('recovers only the saved draft reference after a reload', async () => {
  mockStyleSave()
  const first = render(<Page />)
  await startSaving()
  await screen.findByRole('button', { name: 'Odeslat ke schválení' })
  first.unmount()
  render(<Page />)
  expect(await screen.findByDisplayValue(savedId)).toBeInTheDocument()
  expect(screen.queryByText('IN_REVIEW')).not.toBeInTheDocument()
  expect(screen.queryByLabelText('Tón')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Odeslat ke schválení' })).toBeEnabled()
})

it.each([
  ['another operator', 'maker-b', 'https://issuer.example/realms/one'],
  ['the same subject in another realm', 'maker-a', 'https://issuer.example/realms/two'],
  ['a missing issuer', 'maker-a', ''],
  ['a missing subject', '', 'https://issuer.example/realms/one'],
])('does not offer the previous maker’s draft to %s', async (_case, subject, issuer) => {
  mockStyleSave()
  const first = render(<Page />)
  await startSaving()
  await screen.findByRole('button', { name: 'Odeslat ke schválení' })
  first.unmount()
  signIn(subject, issuer)
  render(<Page />)
  await waitFor(() => expect(screen.getByLabelText('Tón')).toBeEnabled())
  expect(screen.queryByDisplayValue(savedId)).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Odeslat ke schválení' })).not.toBeInTheDocument()
})

it.each(['an expired session', 'a checker'])('withholds the saved ID for %s even with the same account', async reason => {
  mockStyleSave()
  const tab = render(<Page />)
  await startSaving()
  await screen.findByRole('button', { name: 'Odeslat ke schválení' })
  if (reason === 'an expired session') operator.error = 'RefreshAccessTokenError'
  else operator.role = 'ROLE_COMMS_APPROVER'
  tab.rerender(<Page />)
  expect(screen.queryByText(savedId)).not.toBeInTheDocument()
  expect(screen.queryByDisplayValue(savedId)).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Odeslat ke schválení' })).not.toBeInTheDocument()
})

it('isolates the same operator across personas and never stores typed references or token claims', async () => {
  mockStyleSave()
  const tab = render(<Page />)
  await startSaving()
  await screen.findByRole('button', { name: 'Odeslat ke schválení' })
  expect(sessionStorage.length).toBe(1)
  const key = sessionStorage.key(0)!
  expect(key).not.toContain('maker-a')
  expect(key).not.toContain('issuer.example')
  expect(key).not.toContain(operator.token)
  expect(sessionStorage.getItem(key)).toBe(savedId)
  operator.persona = 'other-persona'
  tab.rerender(<Page />)
  await waitFor(() => expect(screen.getByLabelText('Tón')).toBeEnabled())
  expect(screen.queryByText(savedId)).not.toBeInTheDocument()
  expect(screen.queryByDisplayValue(savedId)).not.toBeInTheDocument()
  fireEvent.change(screen.getByLabelText('ID již uloženého konceptu', { exact: false }), { target: { value: 'manual-only' } })
  expect(sessionStorage.length).toBe(1)
  expect(sessionStorage.getItem(key)).toBe(savedId)
})

it('does not save or submit without a reliable operator identity', async () => {
  operator.token = 'opaque'
  mockStyleSave()
  render(<Page />)
  await waitFor(() => expect(screen.getByLabelText('Tón')).toBeEnabled())
  expect(screen.getByRole('button', { name: 'Uložit koncept' })).toBeDisabled()
  expect(screen.queryByRole('button', { name: 'Odeslat ke schválení' })).not.toBeInTheDocument()
  expect(sessionStorage.length).toBe(0)
})

it('drops in-memory references immediately on a principal switch, without a remount by the caller', async () => {
  mockStyleSave()
  const tab = render(<Page />)
  await startSaving()
  await screen.findByRole('button', { name: 'Odeslat ke schválení' })
  signIn('maker-b')
  tab.rerender(<Page />)
  expect(screen.queryByText(savedId)).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Odeslat ke schválení' })).not.toBeInTheDocument()
  await waitFor(() => expect(screen.getByLabelText('Tón')).toBeEnabled())
})

it('ignores a late response from a previous operator during a save', async () => {
  let complete!: (response: Response) => void
  const saving = new Promise<Response>(resolve => { complete = resolve })
  mockStyleSave(() => saving)
  const tab = render(<Page />)
  await startSaving()
  signIn('maker-b')
  tab.rerender(<Page />)
  await act(async () => { complete(Response.json({ id: savedId, version: 1, status: 'DRAFT' })) })
  expect(screen.queryByText(savedId)).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Odeslat ke schválení' })).not.toBeInTheDocument()
  expect(sessionStorage.length).toBe(0)
})

it('never gives the next operator a late submit result or removes their draft', async () => {
  let complete!: (response: Response) => void
  const ack = new Promise<Response>(resolve => { complete = resolve })
  const otherId = '00000000-0000-7000-8000-000000000002'
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (url.endsWith('/submit')) return ack
    if (url.endsWith('/style-versions') && init?.method === 'POST') {
      return Response.json({ id: operator.token === firstToken ? savedId : otherId, version: 1, status: 'DRAFT' })
    }
    return Response.json([])
  }))
  const firstToken = operator.token
  const tab = render(<Page />)
  await startSaving()
  fireEvent.click(await screen.findByRole('button', { name: 'Odeslat ke schválení' }))
  signIn('maker-b')
  tab.rerender(<Page />)
  await startSaving()
  await screen.findByRole('button', { name: 'Odeslat ke schválení' })
  await act(async () => { complete(Response.json({ id: savedId, version: 1, status: 'IN_REVIEW' })) })
  expect(screen.queryByText('IN_REVIEW')).not.toBeInTheDocument()
  expect(screen.getByText(otherId)).toBeInTheDocument()
  tab.unmount()
  render(<Page />)
  expect(await screen.findByDisplayValue(otherId)).toBeInTheDocument()
})

it('retains the same saved ID across expiry and reauthentication', async () => {
  const id = '00000000-0000-7000-8000-000000000001'
  let expired = true
  const submitted: string[] = []
  const hints: (string | null)[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (init?.method === 'POST') hints.push(new Headers(init.headers).get('x-communication-operator'))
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
  // A reissued token for the same subject and issuer may be different.
  operator.token += '-new-session'
  render(<Page />)
  await screen.findByDisplayValue(id)
  fireEvent.click(screen.getByRole('button', { name: 'Odeslat ke schválení' }))
  expect(await screen.findByText('IN_REVIEW')).toBeInTheDocument()
  expect(hints).toHaveLength(3)
  expect(hints[0]).toMatch(/^[a-f0-9]{64}$/)
  expect(new Set(hints).size).toBe(1)
  expect(submitted).toHaveLength(2)
  expect(submitted[0]).toBe(submitted[1])
  expect(sessionStorage.length).toBe(0)
})

it.each([500, 502, 503])('keeps recovery and draft edits locked until the save result is known (%i)', async status => {
  let complete!: (response: Response) => void
  const saving = new Promise<Response>(resolve => { complete = resolve })
  mockStyleSave(() => saving)
  render(<Page />)
  await startSaving()
  expect(screen.getByLabelText('ID již uloženého konceptu', { exact: false })).toBeDisabled()
  expect(screen.getByLabelText('Tón')).toBeDisabled()
  await act(async () => { complete(Response.json({ error: 'upstream_unreachable' }, { status })) })
  await screen.findByText(/Uložení nebylo potvrzeno/)
  fireEvent.click(screen.getByRole('button', { name: 'Zpět do editoru' }))
  expect(screen.getByLabelText('Tón')).toHaveValue('formal')
  expect(screen.getByLabelText('ID již uloženého konceptu', { exact: false })).toBeEnabled()
  expect(sessionStorage.length).toBe(0)
})

it('removes only the acknowledged UUID regardless of letter case after reload', async () => {
  const id = 'aabbccdd-0000-7000-8000-000000000001'
  mockStyleSave(async () => Response.json({ id, version: 1, status: 'DRAFT' }))
  const first = render(<Page />)
  await startSaving()
  await screen.findByRole('button', { name: 'Odeslat ke schválení' })
  first.unmount()
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (url.endsWith('/submit')) return Response.json({ id, version: 1, status: 'IN_REVIEW' })
    return Response.json([])
  }))
  const second = render(<Page />)
  fireEvent.change(await screen.findByDisplayValue(id), { target: { value: id.toUpperCase() } })
  fireEvent.click(screen.getByRole('button', { name: 'Odeslat ke schválení' }))
  await screen.findByText('IN_REVIEW')
  expect(sessionStorage.length).toBe(0)
  second.unmount()
  render(<Page />)
  await waitFor(() => expect(screen.getByLabelText('Tón')).toBeEnabled())
  expect(screen.queryByRole('button', { name: 'Odeslat ke schválení' })).not.toBeInTheDocument()
})

it.each([500, 502, 503])('keeps the ID without claiming success after an uncertain response (%i) and a conflict on replay', async status => {
  const writes: string[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (init?.method === 'POST') writes.push(url)
    if (url.endsWith('/style-versions')) return Response.json({ id: savedId, version: 1, status: 'DRAFT' })
    if (url.endsWith('/submit')) {
      if (writes.length === 2) return Response.json({ error: 'upstream_unreachable' }, { status })
      return Response.json({
        error: 'style version is not a draft',
        detail: 'style version is not a draft',
        message: 'style version is not a draft',
        instance: url,
        retryable: false,
        traceId: '0123456789abcdef0123456789abcdef',
        correlationId: '00000000-0000-7000-8000-000000000003',
        timestamp: '2026-12-29T10:00:00Z',
        code: 'COMMUNICATION_STYLE_VERSION_CONFLICT',
        status: 409,
        type: 'urn:openbank:error:communication-style-version-conflict',
        title: 'The style version conflicts with its current state',
      }, { status: 409 })
    }
    return Response.json([])
  }))
  const first = render(<Page />)
  await startSaving()
  fireEvent.click(await screen.findByRole('button', { name: 'Odeslat ke schválení' }))
  await screen.findByRole('button', { name: 'Zpět do editoru' })
  expect(screen.getByText(/Odeslání nebylo potvrzeno/)).toBeInTheDocument()
  expect(screen.getByText(savedId)).toBeInTheDocument()
  expect(writes).toHaveLength(2)
  first.unmount()
  render(<Page />)
  await screen.findByDisplayValue(savedId)
  fireEvent.click(screen.getByRole('button', { name: 'Odeslat ke schválení' }))
  await screen.findByText(/Ověřte stav konceptu u podpory/)
  expect(screen.queryByText('IN_REVIEW')).not.toBeInTheDocument()
  expect(sessionStorage.getItem(sessionStorage.key(0)!)).toBe(savedId)
  expect(writes).toHaveLength(3)
  expect(writes[1]).toBe(writes[2])
  expect(writes[2]).toMatch(/\/submit$/)
})

it.each([
  { id: '00000000-0000-7000-8000-000000000002', status: 'IN_REVIEW' },
  { id: savedId, status: 'DRAFT' },
])('retains the saved reference when submit returns a mismatched $id or $status', async response => {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.endsWith('/editor-state')) return Response.json({ basePublishedVersion: 0, published: null })
    if (url.endsWith('/style-versions')) return Response.json({ id: savedId, version: 1, status: 'DRAFT' })
    if (url.endsWith('/submit')) return Response.json({ ...response, version: 1 })
    return Response.json([])
  }))
  render(<Page />)
  await startSaving()
  fireEvent.click(await screen.findByRole('button', { name: 'Odeslat ke schválení' }))
  await screen.findByText(/Odeslání nebylo potvrzeno/)
  expect(screen.queryByText('IN_REVIEW')).not.toBeInTheDocument()
  expect(sessionStorage.getItem(sessionStorage.key(0)!)).toBe(savedId)
})

it('offers sign-in on an expired editor-state read without exposing or deleting a recovered draft', async () => {
  mockStyleSave()
  const original = render(<Page />)
  await startSaving()
  await screen.findByText(savedId)
  original.unmount()
  const retry = vi.fn(async (url: string) => {
    if (url.endsWith('/editor-state')) return Response.json({ error: 'unauthorized' }, { status: 401 })
    return Response.json([])
  })
  vi.stubGlobal('fetch', retry)
  render(<Page />)
  expect(await screen.findByRole('link', { name: 'Znovu se přihlásit' })).toHaveAttribute('href', '/auth/login?callbackUrl=%2Fcommunication%2Fedit%2Fcustomer-copilot')
  expect(screen.queryByText(savedId)).not.toBeInTheDocument()
  expect(screen.queryByDisplayValue(savedId)).not.toBeInTheDocument()
  expect(sessionStorage.getItem(sessionStorage.key(0)!)).toBe(savedId)
  expect(retry.mock.calls.map(([url]) => url).filter(url => url.endsWith('/editor-state'))).toHaveLength(1)
})
