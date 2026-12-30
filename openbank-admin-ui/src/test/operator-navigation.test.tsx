// SPDX-License-Identifier: Apache-2.0
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { OperatorNavigation } from '@/components/agent/OperatorNavigation'

vi.mock('next-auth/react', () => ({
  useSession: () => ({ status: 'authenticated', data: { user: { id: 'operator', roles: ['ROLE_ADMIN'] } } }),
}))
vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ t: (_cs: string, en: string) => en }) }))
afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

function reply(structuredContent: unknown) {
  return Response.json({ jsonrpc: '2.0', id: 1, result: { structuredContent } })
}

it('prepares navigation for an explicit click in the same tab and clears previous results on edit', async () => {
  const request = vi.fn()
    .mockResolvedValueOnce(reply({ destinations: [{ destination: '/accounts', nameEn: 'Accounts' }] }))
    .mockResolvedValueOnce(reply({ href: '/accounts', nameEn: 'Accounts' }))
  vi.stubGlobal('fetch', request)
  render(<OperatorNavigation />)
  expect(request).not.toHaveBeenCalled()
  const input = screen.getByRole('searchbox')
  fireEvent.change(input, { target: { value: 'accounts' } })
  fireEvent.click(screen.getByText('Search'))
  fireEvent.click(await screen.findByText('Accounts'))
  const link = await screen.findByRole('link')
  expect(link.getAttribute('href')).toBe('/accounts')
  expect(request.mock.calls.map(([url, init]) => [url, JSON.parse(init.body).params])).toEqual([
    ['/api/agent/admin-mcp', { name: 'admin.ui.search', arguments: { query: 'accounts' } }],
    ['/api/agent/admin-mcp', { name: 'admin.ui.navigate', arguments: { destination: '/accounts' } }],
  ])
  fireEvent.change(input, { target: { value: 'aml' } })
  expect(screen.queryByRole('link')).toBeNull()
})

it('uses typed workflow arguments and discards an external response link', async () => {
  const request = vi.fn().mockResolvedValueOnce(reply({ href: '//example.test', nameEn: 'External' }))
  vi.stubGlobal('fetch', request)
  render(<OperatorNavigation />)
  fireEvent.change(screen.getByLabelText('Action'), { target: { value: 'admin.aml.queue' } })
  fireEvent.click(screen.getByLabelText('Oldest first'))
  fireEvent.click(screen.getByText('Prepare link'))
  await screen.findByText(/Action unavailable/)
  expect(JSON.parse(request.mock.calls[0][1].body).params).toEqual({ name: 'admin.aml.queue', arguments: { oldestFirst: true } })
  expect(screen.queryByRole('link')).toBeNull()
})

it('submits the selected entity type and UUID as structured fields', async () => {
  const id = '11111111-2222-4333-8444-555555555555'
  const request = vi.fn().mockResolvedValueOnce(reply({ href: '/cards/' + id, nameEn: 'Open record' }))
  vi.stubGlobal('fetch', request)
  render(<OperatorNavigation />)
  fireEvent.change(screen.getByLabelText('Action'), { target: { value: 'admin.ui.record' } })
  fireEvent.change(screen.getByLabelText('Record type'), { target: { value: 'card' } })
  fireEvent.change(screen.getByLabelText('Record ID'), { target: { value: id } })
  fireEvent.click(screen.getByText('Prepare link'))
  expect((await screen.findByRole('link')).getAttribute('href')).toBe('/cards/' + id)
  expect(JSON.parse(request.mock.calls[0][1].body).params).toEqual({ name: 'admin.ui.record', arguments: { entity: 'card', id } })
})

it('browses the current catalog in small batches without sending a query', async () => {
  const request = vi.fn()
    .mockResolvedValueOnce(reply({ destinations: [{ destination: '/accounts', nameEn: 'Accounts' }], nextOffset: 12 }))
    .mockResolvedValueOnce(reply({ destinations: [{ destination: '/aml', nameEn: 'AML' }], nextOffset: null }))
  vi.stubGlobal('fetch', request)
  render(<OperatorNavigation />)
  fireEvent.click(screen.getByText('Browse pages'))
  await screen.findByText('Accounts')
  fireEvent.click(screen.getByText('Next pages'))
  await screen.findByText('AML')
  expect(screen.queryByText('Next pages')).toBeNull()
  expect(screen.queryByText('Accounts')).toBeNull()
  expect(request.mock.calls.map(([, options]) => JSON.parse(options.body).params.arguments)).toEqual([{}, { offset: 12 }])
})
