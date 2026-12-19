// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import React from 'react'
import { act, cleanup, render, screen } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { pathAllowedByRoles, ROLES } from '@/lib/auth/roles'
import { isProposer } from '@/lib/lending/fourEyes'

const authState: { user: { id: string; name?: string; email?: string } | undefined; roles: string[] } = { user: undefined, roles: [] }
vi.mock('@/lib/auth/useAuth', () => ({ useAuth: () => ({ user: authState.user, roles: authState.roles }) }))
vi.mock('@/components/entities/EntityChip', () => ({ EntityChip: ({ id }: { id: string }) => <span>{id}</span> }))

import ApplicationFlowPage from '@/app/lending/applications/[id]/page'

const APP = {
  id: 'app-1', partyId: 'party-1', status: 'FOUR_EYES', proposedBy: 'alice@example.test',
  requestedAmount: { amount: '10000.00', currency: 'EUR' },
}

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })

async function mount(app: Record<string, unknown>, evidence = () => json({ events: [] })) {
  vi.stubGlobal('fetch', vi.fn(async (url: string) =>
    String(url).includes('/evidence') ? evidence() : json(app)))
  await act(async () => {
    render(<LanguageProvider><ApplicationFlowPage params={Promise.resolve({ id: 'app-1' })} /></LanguageProvider>)
  })
}

beforeEach(() => {
  localStorage.clear()
  localStorage.setItem('openbank-admin-lang', 'cs')
  authState.user = undefined
  authState.roles = []
})
afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

describe('lending application in the four-eyes state', () => {
  it('says it awaits a second person and names the proposer, with no advance action anywhere', async () => {
    authState.user = { id: 'bob-sub', email: 'bob@example.test' }
    await mount(APP)
    expect(await screen.findByTestId('four-eyes-waiting')).toHaveTextContent('Čeká na rozhodnutí druhé osoby (čtyři oči)')
    expect(screen.getByTestId('four-eyes-proposer')).toHaveTextContent('alice@example.test')
    expect(screen.queryByRole('button', { name: /posun|advance/i })).toBeNull()
    expect(screen.queryByTestId('four-eyes-own')).toBeNull()
    expect(screen.getByTestId('decide-disabled')).toBeDisabled()
  })

  it('tells the proposer why they cannot decide their own application', async () => {
    authState.user = { id: 'alice-sub', email: 'Alice@example.test' }
    await mount(APP)
    expect(await screen.findByTestId('four-eyes-own')).toHaveTextContent('nemůžete rozhodnout')
    expect(screen.getByTestId('decide-disabled')).toHaveAttribute('aria-describedby', 'four-eyes-own')
  })

  it('shows no four-eyes notice outside the four-eyes state', async () => {
    authState.user = { id: 'alice-sub', email: 'alice@example.test' }
    await mount({ ...APP, status: 'OFFERED' })
    await screen.findByTestId('decide-disabled')
    expect(screen.queryByTestId('four-eyes-waiting')).toBeNull()
    expect(screen.queryByTestId('four-eyes-own')).toBeNull()
  })

  it.each([
    [ROLES.CREDIT_RISK, '/lending/decline-reviews', false],
    [ROLES.OPERATOR, '/lending', true],
  ])('links %s only to pages that role can open', async (role, back, inbox) => {
    authState.roles = [role]
    await mount(APP)
    const hrefs = (await screen.findAllByRole('link')).map(link => link.getAttribute('href')!)
    expect(hrefs).toContain(back)
    expect(hrefs.includes('/approvals')).toBe(inbox)
    for (const href of hrefs) expect(pathAllowedByRoles(href, [role]), href).toBe(true)
  })

  it('tells Credit Risk the truth about a declined application whose evidence trail the policy denies', async () => {
    localStorage.setItem('openbank-admin-lang', 'en')
    authState.roles = [ROLES.CREDIT_RISK]
    await mount({ ...APP, status: 'DECLINED' }, () => json({ error: 'forbidden' }, 403))

    const restricted = await screen.findByTestId('evidence-restricted')
    expect(restricted).toHaveTextContent('restricted to compliance and administrators')
    expect(restricted).not.toHaveTextContent(/credit.risk/i)
    expect(screen.queryByTestId('evidence-empty')).toBeNull()
    expect(screen.getByTestId('node-DECLINED')).toHaveAttribute('data-tone', 'stopped')
    expect(screen.getByTestId('path-unknown')).toHaveTextContent('only the current state is certain')
  })

  it('does not call the path unknown when the evidence trail was read', async () => {
    authState.roles = [ROLES.ADMIN]
    await mount({ ...APP, status: 'DECLINED' })
    expect(await screen.findByTestId('evidence-empty')).toBeInTheDocument()
    expect(screen.queryByTestId('path-unknown')).toBeNull()
  })

  it('matches the proposer on any identity the service may have recorded, and never on unknowns', () => {
    expect(isProposer('alice', { id: 'x', name: 'alice' })).toBe(true)
    expect(isProposer('sub-1', { id: 'sub-1' })).toBe(true)
    expect(isProposer('alice', { id: 'bob' })).toBe(false)
    expect(isProposer(undefined, { id: 'bob' })).toBe(false)
    expect(isProposer('alice', undefined)).toBe(false)
  })
})
