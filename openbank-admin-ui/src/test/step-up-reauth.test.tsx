// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { act, render, renderHook, screen, waitFor, fireEvent } from '@testing-library/react'
import type { JWT } from 'next-auth/jwt'
import type { Session } from 'next-auth'
import { webcrypto } from 'node:crypto'

// jsdom has no SubtleCrypto; the browser (secure context) does.
if (!globalThis.crypto?.subtle) vi.stubGlobal('crypto', webcrypto)

vi.mock('next-auth/react', () => ({ signIn: vi.fn() }))
vi.mock('@/lib/i18n/LanguageContext', () => ({
  useLanguage: () => ({ language: 'en', t: (_cs: string, en: string) => en }),
}))
vi.mock('next-auth', () => ({ customFetch: Symbol.for('customFetch') }))
vi.mock('next-auth/providers/keycloak', () => ({ default: () => ({ id: 'keycloak' }) }))

import {
  detectUpstreamStepUp,
  readStepUpRequired,
  resumePendingStepUp,
  startStepUp,
  safeReturnPath,
  savePendingStepUp,
  PENDING_STEP_UP_KEY,
  PENDING_STEP_UP_TTL_MS,
  type StepUpRequest,
} from '@/lib/auth/stepUp'
import { extractAuthContext, looksSteppedUp } from '@/lib/auth/authContext'
import { useStepUpAction } from '@/lib/auth/useStepUpAction'
import { StepUpPrompt } from '@/components/auth/StepUpPrompt'

const json = (status: number, body: unknown, headers: Record<string, string> = {}) =>
  new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json', ...headers } })

const stepUpEnvelope = () => json(403, { error: 'step_up_required', acrValues: 'passkey-stepup', maxAge: 300 })

const REQ: StepUpRequest = {
  url: '/api/svc/product-catalog/api/v2/revisions/r-1/publish',
  method: 'POST',
  body: JSON.stringify({ reason: 'quarterly release' }),
  contentType: 'application/json',
}

function fakeJwt(payload: Record<string, unknown>): string {
  return `h.${Buffer.from(JSON.stringify(payload)).toString('base64url')}.s`
}

beforeEach(() => window.sessionStorage.clear())
afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  if (!globalThis.crypto?.subtle) vi.stubGlobal('crypto', webcrypto)
})

describe('BFF detection of an upstream step-up demand', () => {
  it('recognises the ApiError code, the problem reason and the RFC 9470 header', async () => {
    expect(await detectUpstreamStepUp(json(403, { code: 'STEP_UP_REQUIRED', message: 'Forbidden' }))).toEqual({ acrValues: 'passkey-stepup', maxAge: 300 })
    expect(await detectUpstreamStepUp(json(403, { reason: 'step_up_required' }), 120)).toEqual({ acrValues: 'passkey-stepup', maxAge: 120 })
    const hdr = json(401, {}, { 'www-authenticate': 'Bearer error="insufficient_user_authentication", acr_values="passkey-stepup", max_age=60' })
    expect(await detectUpstreamStepUp(hdr)).toEqual({ acrValues: 'passkey-stepup', maxAge: 60 })
  })

  it('does NOT treat an ordinary 403 (today\'s libs-runtime body) as a step-up', async () => {
    expect(await detectUpstreamStepUp(json(403, { code: 'FORBIDDEN', message: 'Forbidden' }))).toBeNull()
    expect(await detectUpstreamStepUp(new Response('nope', { status: 403 }))).toBeNull()
    expect(await detectUpstreamStepUp(json(200, { reason: 'step_up_required' }))).toBeNull()
  })

  it('browser side reads only the normalised envelope', async () => {
    expect(await readStepUpRequired(stepUpEnvelope())).toEqual({ acrValues: 'passkey-stepup', maxAge: 300 })
    expect(await readStepUpRequired(json(403, { error: 'forbidden' }))).toBeNull()
    expect(await readStepUpRequired(json(401, { error: 'step_up_required' }))).toBeNull()
  })
})

describe('starting the step-up', () => {
  it('signs in with acr_values=passkey-stepup and max_age, returning to the page', async () => {
    const signIn = vi.fn()
    await startStepUp({ actionId: 'catalog.publish-ir', request: REQ, demand: { acrValues: 'passkey-stepup', maxAge: 300 }, returnTo: '/product-studio?r=1', signIn })
    expect(signIn).toHaveBeenCalledWith('keycloak', { callbackUrl: '/product-studio?r=1' }, { acr_values: 'passkey-stepup', max_age: '300' })
    expect(window.sessionStorage.getItem(PENDING_STEP_UP_KEY)).not.toBeNull()
  })

  it('refuses an off-origin retry target and an off-origin return URL', async () => {
    const signIn = vi.fn()
    await expect(startStepUp({ actionId: 'a', request: { ...REQ, url: 'https://evil.example/x' }, demand: { acrValues: 'passkey-stepup', maxAge: 300 }, returnTo: '/', signIn })).rejects.toThrow()
    await startStepUp({ actionId: 'a', request: REQ, demand: { acrValues: 'passkey-stepup', maxAge: 300 }, returnTo: '//evil.example', signIn })
    expect(signIn.mock.calls[0][1]).toEqual({ callbackUrl: '/' })
  })
})

describe('step-up return URL validation', () => {
  const REJECTED: [string, string][] = [
    ['empty', ''],
    ['relative without slash', 'product-studio'],
    ['protocol-relative', '//evil.example'],
    ['slash-backslash', '/\\evil.example'],
    ['backslash-slash', '/\\/evil.example'],
    ['backslash later in path', '/a\\b'],
    ['leading backslash', '\\evil.example'],
    ['absolute https', 'https://evil.example/x'],
    ['absolute javascript', 'javascript:alert(1)'],
    ['tab', '/\tevil'],
    ['newline', '/a\nb'],
    ['carriage return', '/a\rb'],
    ['NUL', '/a\u0000b'],
    ['DEL', '/a\u007fb'],
    ['space', '/a b'],
    ['leading space', ' /a'],
    ['encoded double slash', '/%2f%2fevil.example'],
    ['encoded double slash upper', '/%2F%2Fevil.example'],
    ['encoded backslash', '/%5cevil.example'],
    ['encoded backslash upper', '/%5Cevil.example'],
    ['encoded tab', '/%09/evil.example'],
    ['encoded newline', '/a%0ab'],
    ['encoded space', '/a%20b'],
  ]
  it.each(REJECTED)('rejects %s', (_name, value) => {
    expect(safeReturnPath(value)).toBe('/')
  })

  const ACCEPTED = ['/', '/product-studio', '/product-studio?r=1&tab=draft', '/product-studio#section', '/a/b?q=x#h', '/a?next=%41']
  it.each(ACCEPTED)('accepts %s', value => {
    expect(safeReturnPath(value)).toBe(value)
  })

  it('rejects a non-string', () => {
    expect(safeReturnPath(undefined)).toBe('/')
  })

  it('falls back to / for a slash-backslash return URL passed to startStepUp', async () => {
    const signIn = vi.fn()
    await startStepUp({ actionId: 'a', request: REQ, demand: { acrValues: 'passkey-stepup', maxAge: 300 }, returnTo: '/\\evil.example', signIn })
    expect(signIn.mock.calls[0][1]).toEqual({ callbackUrl: '/' })
  })

  it('refuses a slash-backslash retry target', async () => {
    await expect(startStepUp({ actionId: 'a', request: { ...REQ, url: '/\\evil.example/x' }, demand: { acrValues: 'passkey-stepup', maxAge: 300 }, returnTo: '/', signIn: vi.fn() })).rejects.toThrow()
  })
})

describe('the single retry after return', () => {
  it('re-issues the stored action exactly once', async () => {
    await savePendingStepUp('catalog.publish-ir', { ...REQ, ifMatch: '"3"' })
    const fetchFn = vi.fn().mockResolvedValue(json(200, { ok: true }))
    const first = await resumePendingStepUp('catalog.publish-ir', fetchFn)
    const second = await resumePendingStepUp('catalog.publish-ir', fetchFn)
    expect(first.kind).toBe('retried')
    expect(second.kind).toBe('none')
    expect(fetchFn).toHaveBeenCalledTimes(1)
    const [url, init] = fetchFn.mock.calls[0]
    expect(url).toBe(REQ.url)
    expect(init.body).toBe(REQ.body)
    expect(init.method).toBe('POST')
    expect(new Headers(init.headers).get('if-match')).toBe('"3"')
  })

  it('never replays a tampered payload (digest mismatch)', async () => {
    await savePendingStepUp('catalog.publish-ir', REQ)
    const stored = JSON.parse(window.sessionStorage.getItem(PENDING_STEP_UP_KEY)!)
    stored.request.body = JSON.stringify({ reason: 'something else' })
    window.sessionStorage.setItem(PENDING_STEP_UP_KEY, JSON.stringify(stored))
    const fetchFn = vi.fn()
    expect(await resumePendingStepUp('catalog.publish-ir', fetchFn)).toEqual({ kind: 'discarded', why: 'digest_mismatch' })
    expect(fetchFn).not.toHaveBeenCalled()
    expect(window.sessionStorage.getItem(PENDING_STEP_UP_KEY)).toBeNull()
  })

  it('never replays for a different action or after the TTL', async () => {
    const fetchFn = vi.fn()
    await savePendingStepUp('catalog.publish-ir', REQ)
    expect(await resumePendingStepUp('other.action', fetchFn)).toEqual({ kind: 'discarded', why: 'other_action' })
    await savePendingStepUp('catalog.publish-ir', REQ, Date.now() - PENDING_STEP_UP_TTL_MS - 1)
    expect(await resumePendingStepUp('catalog.publish-ir', fetchFn)).toEqual({ kind: 'discarded', why: 'expired' })
    expect(fetchFn).not.toHaveBeenCalled()
  })

  it('a retry refused again is reported, not looped', async () => {
    await savePendingStepUp('catalog.publish-ir', REQ)
    const fetchFn = vi.fn().mockResolvedValue(stepUpEnvelope())
    expect((await resumePendingStepUp('catalog.publish-ir', fetchFn)).kind).toBe('still_required')
    expect(fetchFn).toHaveBeenCalledTimes(1)
    expect(window.sessionStorage.getItem(PENDING_STEP_UP_KEY)).toBeNull()
  })
})

describe('useStepUpAction + StepUpPrompt', () => {
  function Harness({ fetchFn, signIn }: { fetchFn: typeof fetch; signIn: ReturnType<typeof vi.fn> }) {
    const a = useStepUpAction({ actionId: 'catalog.publish-ir', fetchFn, signIn, returnTo: () => '/product-studio' })
    return (
      <>
        <button onClick={() => void a.run(REQ)}>go</button>
        <span data-testid="state">{a.state.kind}</span>
        <StepUpPrompt state={a.state} onConfirm={() => void a.confirm()} onCancel={a.cancel} />
      </>
    )
  }

  it('asks before redirecting, then signs in with the step-up params', async () => {
    const fetchFn = vi.fn().mockResolvedValue(stepUpEnvelope()) as unknown as typeof fetch
    const signIn = vi.fn()
    render(<Harness fetchFn={fetchFn} signIn={signIn} />)
    fireEvent.click(screen.getByText('go'))
    await screen.findByTestId('step-up-prompt')
    expect(signIn).not.toHaveBeenCalled()
    fireEvent.click(screen.getByText('Verify with passkey'))
    await waitFor(() => expect(signIn).toHaveBeenCalledWith('keycloak', { callbackUrl: '/product-studio' }, { acr_values: 'passkey-stepup', max_age: '300' }))
  })

  it('cancel sends nothing again and clears any stored retry', async () => {
    const fetchFn = vi.fn().mockResolvedValue(stepUpEnvelope()) as unknown as typeof fetch
    const signIn = vi.fn()
    render(<Harness fetchFn={fetchFn} signIn={signIn} />)
    fireEvent.click(screen.getByText('go'))
    await screen.findByTestId('step-up-prompt')
    fireEvent.click(screen.getByText('Cancel'))
    expect(screen.getByTestId('state').textContent).toBe('cancelled')
    expect(screen.getByRole('status').textContent).toMatch(/nothing was sent/)
    expect(signIn).not.toHaveBeenCalled()
    expect(fetchFn).toHaveBeenCalledTimes(1)
    expect(window.sessionStorage.getItem(PENDING_STEP_UP_KEY)).toBeNull()
  })

  it('a plain 403 is a normal result, not a step-up prompt', async () => {
    const fetchFn = vi.fn().mockResolvedValue(json(403, { error: 'forbidden' })) as unknown as typeof fetch
    const signIn = vi.fn()
    render(<Harness fetchFn={fetchFn} signIn={signIn} />)
    fireEvent.click(screen.getByText('go'))
    await waitFor(() => expect(screen.getByTestId('state').textContent).toBe('done'))
    expect(screen.queryByTestId('step-up-prompt')).toBeNull()
    expect(signIn).not.toHaveBeenCalled()
  })

  it('on mount after return, replays the stored action once', async () => {
    await savePendingStepUp('catalog.publish-ir', REQ)
    const fetchFn = vi.fn().mockResolvedValue(json(200, { ok: true })) as unknown as typeof fetch
    const { result, rerender } = renderHook(
      () => useStepUpAction({ actionId: 'catalog.publish-ir', fetchFn, signIn: vi.fn() }),
      { reactStrictMode: true },
    )
    await waitFor(() => expect(result.current.state.kind).toBe('done'))
    rerender()
    await act(async () => {})
    expect(fetchFn).toHaveBeenCalledTimes(1)
  })
})

describe('session exposes acr / auth_time (hint only)', () => {
  it('extracts the claims and judges freshness', () => {
    const now = 1_800_000_000_000
    const ctx = extractAuthContext(fakeJwt({ acr: 'passkey-stepup', auth_time: now / 1000 - 30 }))
    expect(ctx).toEqual({ acr: 'passkey-stepup', authTime: now / 1000 - 30 })
    expect(looksSteppedUp(ctx, 300, now)).toBe(true)
    expect(looksSteppedUp({ ...ctx, authTime: now / 1000 - 301 }, 300, now)).toBe(false)
    expect(looksSteppedUp({ acr: '1', authTime: now / 1000 }, 300, now)).toBe(false)
    expect(extractAuthContext('garbage')).toEqual({})
  })

  it('jwt + session callbacks carry acr/authTime from sign-in and from a refresh', async () => {
    const { authOptions } = await import('@/lib/auth/authOptions')
    const jwtCb = authOptions.callbacks!.jwt!
    const sessionCb = authOptions.callbacks!.session!
    const at = Math.floor(Date.now() / 1000)
    const signedIn = await jwtCb({
      token: {} as JWT,
      account: { access_token: fakeJwt({ acr: 'passkey-stepup', auth_time: at }), expires_at: at + 300 },
      profile: undefined,
    } as never) as JWT
    expect(signedIn.acr).toBe('passkey-stepup')
    expect(signedIn.authTime).toBe(at)
    const s = await sessionCb({ session: { user: {} } as Session, token: signedIn } as never) as Session
    expect(s.user.acr).toBe('passkey-stepup')
    expect(s.user.authTime).toBe(at)

    // A refreshed token without acr must not keep the stale step-up claim.
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ access_token: fakeJwt({ acr: '1', auth_time: at - 900 }), expires_in: 300, refresh_token: 'r2' }),
    }))
    const refreshed = await jwtCb({ token: { ...signedIn, refreshToken: 'r-unique-1', accessTokenExpires: 0 }, account: null, profile: undefined } as never) as JWT
    expect(refreshed.acr).toBe('1')
    expect(refreshed.authTime).toBe(at - 900)
  })
})
