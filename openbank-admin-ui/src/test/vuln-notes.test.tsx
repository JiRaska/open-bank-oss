// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// @vitest-environment jsdom
import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ROLES } from '@/lib/auth/roles'
import { NOTES_UNAVAILABLE, parseVulnNotes } from '@/lib/security/vulnNotes'
import { VulnTriageNotes } from '@/components/security/VulnTriageNotes'

const auth = vi.hoisted(() => vi.fn())
vi.mock('@/auth', () => ({ auth }))
vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ language: 'en', t: (_: string, en: string) => en }) }))
beforeEach(() => auth.mockReset())
afterEach(() => { cleanup(); vi.unstubAllGlobals() })

const now = Date.parse('2026-12-24T12:00:00Z')
const run = (over = {}) => ({ startedAt: '2026-12-24T06:00:00Z', finishedAt: '2026-12-24T06:01:00Z', outcome: 'SUCCEEDED', reason: null, ...over })
const finding = { vulnId: 'CVE-2026-1', matchedOn: 'm', advisoryUrl: 'https://api.osv.dev/v1/vulns/CVE-2026-1', affectedImages: ['openbank-ledger'],
  summary: 'A heap overflow.', mitigation: 'Update.', modelId: 'm1', recordedAt: '2026-12-24T06:00:30Z' }

describe('parseVulnNotes', () => {
  it.each([
    ['ok', { enabled: true, lastRun: run(), findings: [finding] }],
    ['disabled', { enabled: false, lastRun: run(), findings: [] }],
    ['never-ran', { enabled: true, lastRun: null, findings: [] }],
    ['partial', { enabled: true, lastRun: run({ outcome: 'PARTIAL', reason: 'r' }), findings: [] }],
    ['degraded', { enabled: true, lastRun: run({ outcome: 'DEGRADED', reason: 'r' }), findings: [] }],
    ['degraded', { enabled: true, lastRun: run({ outcome: null, finishedAt: null }), findings: [] }],
    ['stale', { enabled: true, lastRun: run({ startedAt: '2026-12-23T09:00:00Z' }), findings: [] }],
    ['stale', { enabled: true, lastRun: run({ startedAt: '2026-12-25T09:00:00Z' }), findings: [] }],
  ])('%s', (state, body) => expect(parseVulnNotes(body, now).state).toBe(state))

  it.each([[null], [[]], [{}], [{ enabled: true, findings: null }], [{ enabled: true, lastRun: run(), findings: [{ vulnId: 'CVE-1' }] }]])(
    'an answer it does not recognise is unavailable, never an empty list: %j', body => expect(parseVulnNotes(body, now)).toEqual(NOTES_UNAVAILABLE))

  it.each([
    ['https://api.osv.dev/v1/vulns/CVE-2026-1', 'https://osv.dev/vulnerability/CVE-2026-1'],
    ['https://cveawg.mitre.org/api/cve/CVE-2026-1', 'https://www.cve.org/CVERecord?id=CVE-2026-1'],
    ['https://cveawg.mitre.org/api/cve/CVE-2026-2', null],
    ['https://cveawg.mitre.org.evil.example/api/cve/CVE-2026-1', null],
    ['https://evil.example/x', null],
  ])('links a note only to the page of the record it was read from: %s', (advisoryUrl, page) => {
    const body = { enabled: true, lastRun: run(), findings: [{ ...finding, advisoryUrl }] }
    expect(parseVulnNotes(body, now).notes[0].recordUrl).toBe(page)
  })
})

describe('GET /api/security/vulns/notes', () => {
  const call = async () => (await import('@/app/api/security/vulns/notes/route')).GET()

  it('calls the agent only for a role with the detail permission, with that user\'s token', async () => {
    const upstream = vi.fn().mockResolvedValue(Response.json({ enabled: false, lastRun: null, findings: [] }))
    vi.stubGlobal('fetch', upstream)
    auth.mockResolvedValue({ user: { roles: [ROLES.DEMO], accessToken: 'tok' } })
    expect((await call()).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
    auth.mockResolvedValue({ user: { roles: [ROLES.OPERATOR], accessToken: 'tok' } })
    expect((await (await call()).json()).state).toBe('disabled')
    expect(upstream.mock.calls[0][1].headers.Authorization).toBe('Bearer tok')
  })

  it.each([[() => Promise.resolve(new Response('', { status: 401 }))], [() => Promise.reject(new Error('down'))]])(
    'a refused or unreachable agent is unavailable', async upstream => {
      vi.stubGlobal('fetch', vi.fn(upstream))
      auth.mockResolvedValue({ user: { roles: [ROLES.OPERATOR], accessToken: 'tok' } })
      expect(await (await call()).json()).toEqual(NOTES_UNAVAILABLE)
    })
})

describe('VulnTriageNotes', () => {
  const show = (body: unknown) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => body }))
    render(<VulnTriageNotes />)
  }

  it('shows the note as text and says who wrote it', async () => {
    show(parseVulnNotes({ enabled: true, lastRun: run(), findings: [{ ...finding, summary: '<b>x</b>' }] }, now))
    expect(await screen.findByText('<b>x</b>')).toBeTruthy()
    expect(screen.getByText(/written by a language model/)).toBeTruthy()
  })

  it('an empty list reads as "nothing found" only after a successful recent run', async () => {
    show(parseVulnNotes({ enabled: true, lastRun: run(), findings: [] }, now))
    expect(await screen.findByText(/found no critical vulnerability/)).toBeTruthy()
    cleanup()
    show(parseVulnNotes({ enabled: true, lastRun: run({ outcome: 'PARTIAL', reason: '3 not examined' }), findings: [] }, now))
    expect(await screen.findByText(/3 not examined/)).toBeTruthy()
    expect(screen.queryByText(/found no critical vulnerability/)).toBeNull()
    cleanup()
    show(NOTES_UNAVAILABLE)
    expect(await screen.findByText(/does not mean that nothing affects us/)).toBeTruthy()
    expect(screen.queryByText(/found no critical vulnerability/)).toBeNull()
  })
})
