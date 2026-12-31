// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { ReactElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { parseAllDocuments } from 'yaml'
import { PERMISSIONS, ROLES, hasPermission, pathAllowedByRoles } from '@/lib/auth/roles'

const auth = vi.hoisted(() => vi.fn())
const overview = vi.hoisted(() => vi.fn())
const artifact = vi.hoisted(() => vi.fn())
vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth }))
vi.mock('@/lib/discovery', () => ({
  readSandboxPostureOverview: overview,
  readSandboxPostureArtifact: artifact,
}))
vi.mock('next/navigation', () => ({
  notFound: () => { throw new Error('NOT_FOUND') },
  redirect: (to: string) => { throw new Error(`REDIRECT ${to}`) },
}))
vi.mock('next-auth', () => ({ customFetch: Symbol.for('customFetch') }))
vi.mock('next-auth/providers/keycloak', () => ({ default: () => ({ id: 'keycloak' }) }))

import PostureReportsPage from '@/app/tools/posture-reports/page'
import PostureFindingsPage from '@/app/tools/posture-reports/findings/page'
import PostureFindingPage from '@/app/tools/posture-reports/findings/[id]/page'
import PostureMatrixPage from '@/app/tools/posture-reports/matrix/page'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { GET } from '@/app/tools/posture-reports/matrix/download/route'

const FLAG = 'OPENBANK_SANDBOX_POSTURE_REPORTS_URL'
const SITE = 'https://reports.example.invalid/'
const as = (...roles: string[]) => auth.mockResolvedValue({ user: { roles } })
const finding = {
  id: 'finding-1', title: 'Sample finding', severity: 'high', fact: 'Measured fact', triage: null,
  firstSeen: '2026-01-02T03:04:05Z', triagedIn: null,
}
const snapshot = {
  run: '20260102T030405Z', finished: '2026-01-02T03:10:00Z', active: 1, unverified: 2,
  findings: [finding], activeFindings: [finding],
  cis: [{ title: 'CIS', total: 3, verified: 1, failed: 1, partial: 0, missing: 2, manual: 0, gaps: [{ id: '1.1', reason: 'No evidence' }] }],
  fixes: [{ id: 'finding-1', title: 'Fix it', risk: 'Vysoké', action: 'Do this', cost: '1 h', status: 'open' }],
}
const html = (page: ReactElement, language: 'cs' | 'en' = 'cs') =>
  renderToStaticMarkup(<LanguageProvider initialLanguage={language}>{page}</LanguageProvider>)
const everyPage: [string, () => Promise<unknown>][] = [
  ['overview', () => PostureReportsPage()],
  ['findings', () => PostureFindingsPage()],
  ['finding detail', () => PostureFindingPage({ params: Promise.resolve({ id: 'finding-1' }) })],
  ['matrix', () => PostureMatrixPage()],
]

beforeEach(() => {
  vi.stubEnv(FLAG, SITE)
  overview.mockReset().mockResolvedValue(snapshot)
  artifact.mockReset().mockResolvedValue(Buffer.from('# Matrix'))
  auth.mockReset()
})
afterEach(() => vi.unstubAllEnvs())

describe('who may read the private sandbox reports', () => {
  it('requires both admin and the dedicated viewer role', () => {
    expect(PERMISSIONS['posture-reports:view']).toEqual([ROLES.POSTURE_REPORTS_VIEWER])
    for (const path of ['/tools/posture-reports', '/tools/posture-reports/matrix/download']) {
      expect(pathAllowedByRoles(path, [ROLES.ADMIN, ROLES.OPERATOR])).toBe(false)
      expect(pathAllowedByRoles(path, [ROLES.POSTURE_REPORTS_VIEWER])).toBe(false)
      expect(pathAllowedByRoles(path, [ROLES.ADMIN, ROLES.POSTURE_REPORTS_VIEWER])).toBe(true)
    }
    expect(hasPermission([ROLES.ADMIN], 'posture-reports:view')).toBe(false)
  })

  it.each(everyPage)('%s: not found for an admin, login without a session, and no data is read', async (_name, page) => {
    as(ROLES.ADMIN, ROLES.OPERATOR)
    await expect(page()).rejects.toThrow('NOT_FOUND')
    auth.mockResolvedValue(null)
    await expect(page()).rejects.toThrow('REDIRECT /auth/login')
    expect(overview).not.toHaveBeenCalled()
    expect(artifact).not.toHaveBeenCalled()
  })

  it.each(everyPage)('%s: not found when the environment has no report site', async (_name, page) => {
    vi.stubEnv(FLAG, '')
    as(ROLES.ADMIN, ROLES.POSTURE_REPORTS_VIEWER)
    await expect(page()).rejects.toThrow('NOT_FOUND')
    expect(overview).not.toHaveBeenCalled()
    expect(artifact).not.toHaveBeenCalled()
  })

  it('refuses the public demo account even if it is given the viewer role', async () => {
    as(ROLES.DEMO, ROLES.ADMIN, ROLES.POSTURE_REPORTS_VIEWER)
    await expect(PostureReportsPage()).rejects.toThrow('NOT_FOUND')
    expect((await GET()).status).toBe(403)
  })
})

describe('download', () => {
  it('answers 404, 401, 403, 200 and 503, never cached', async () => {
    as(ROLES.ADMIN, ROLES.POSTURE_REPORTS_VIEWER)
    const ok = await GET()
    expect(ok.status).toBe(200)
    expect(Buffer.from(await ok.arrayBuffer()).toString()).toBe('# Matrix')
    expect(ok.headers.get('Cache-Control')).toBe('private, no-store')
    artifact.mockRejectedValue(new Error('k8s 403: detail that must stay on the server'))
    const broken = await GET()
    expect([broken.status, await broken.text()]).toEqual([503, ''])
    as(ROLES.ADMIN)
    expect((await GET()).status).toBe(403)
    auth.mockResolvedValue(null)
    expect((await GET()).status).toBe(401)
    vi.stubEnv(FLAG, '')
    expect((await GET()).status).toBe(404)
  })
})

describe('what the viewer sees', () => {
  beforeEach(() => { as(ROLES.ADMIN, ROLES.POSTURE_REPORTS_VIEWER) })

  it('the latest run, its findings and the CIS gaps', async () => {
    const out = html(await PostureReportsPage())
    for (const text of ['20260102T030405Z', 'Sample finding', 'No evidence', 'Do this']) expect(out).toContain(text)
    expect(html(await PostureFindingsPage())).toContain('href="/tools/posture-reports/findings/finding-1"')
    expect(html(await PostureFindingPage({ params: Promise.resolve({ id: 'finding-1' }) }))).toContain('Measured fact')
  })

  it('in the language the reader picked', async () => {
    expect(html(await PostureReportsPage(), 'en')).toContain('Active findings')
    expect(html(await PostureReportsPage(), 'en')).not.toContain('Aktivní')
  })

  it.each([
    ['the cluster does not answer', () => overview.mockRejectedValue(new Error('k8s api timeout'))],
    ['the count and the list of active findings disagree', () => overview.mockResolvedValue({ ...snapshot, active: 5, activeFindings: [] })],
    ['the document has an unknown shape', () => overview.mockResolvedValue({ ...snapshot, active: undefined })],
  ])('says it could not load instead of showing zero findings when %s', async (_case, breakIt) => {
    breakIt()
    const out = html(await PostureReportsPage())
    expect(out).toContain('nepodařilo načíst')
    expect(out).not.toContain('Aktivní zjištění')
    const list = html(await PostureFindingsPage())
    expect(list).toContain('nepodařilo načíst')
    expect(list).not.toContain('nejsou žádné aktivní nálezy')
  })

  it('does not read a report without the list of active findings as an empty list', async () => {
    overview.mockResolvedValue({ ...snapshot, activeFindings: undefined })
    expect(html(await PostureFindingsPage())).toContain('nepodařilo načíst')
    expect(html(await PostureFindingPage({ params: Promise.resolve({ id: 'finding-1' }) }))).toContain('nepodařilo načíst')
  })

  it('opens a finding whose id needs encoding, as linked from the list', async () => {
    const item = { ...finding, id: 'check:ns/app name' }
    overview.mockResolvedValue({ ...snapshot, findings: [item], activeFindings: [item] })
    const id = encodeURIComponent(item.id)
    expect(html(await PostureFindingsPage())).toContain(`/findings/${id}"`)
    expect(html(await PostureFindingPage({ params: Promise.resolve({ id }) }))).toContain('Measured fact')
    await expect(PostureFindingPage({ params: Promise.resolve({ id: '%E0%A4%A' }) })).rejects.toThrow('NOT_FOUND')
  })

  it('warns when the report is more than two days old', async () => {
    const at = (hours: number) => new Date(Date.now() - hours * 3_600_000).toISOString()
    for (const page of [PostureReportsPage, PostureFindingsPage]) {
      overview.mockResolvedValue({ ...snapshot, finished: at(47) })
      expect(html(await page())).not.toContain('Zastaralé')
      overview.mockResolvedValue({ ...snapshot, finished: at(49) })
      expect(html(await page())).toContain('Zastaralé')
    }
  })

  describe('a daily overview that carries findings over from a full review', () => {
    const at = (hours: number) => new Date(Date.now() - hours * 3_600_000).toISOString()
    const carried = { ...finding, id: 'finding-2', title: 'Carried finding', carried: true, triage: 'Reviewed text' }
    const daily = {
      ...snapshot, run: '20260109T042500Z', finished: at(1), active: 2, activeFindings: [finding, carried],
      review: { run: '20260102T030405Z', finished: at(200), sha256: 'x', carried: 1, measuredChecks: 5 },
    }

    it('dates the review apart from the daily run on the overview and the list', async () => {
      overview.mockResolvedValue(daily)
      const page = html(await PostureReportsPage())
      expect(page).toContain('Zastaralá revize')
      expect(page).not.toContain('Zastaralé')
      expect(page.match(/Stav z úplné revize/g)).toHaveLength(2)
      expect(page).toContain('Zatím bez triáže')
      expect(html(await PostureFindingsPage()).match(/Převzato z revize/g)).toHaveLength(1)
    })

    it('does not call a recent review out of date, nor a full review a carried one', async () => {
      overview.mockResolvedValue({ ...daily, review: { ...daily.review, finished: at(20) } })
      expect(html(await PostureReportsPage())).not.toContain('Zastaral')
      overview.mockResolvedValue(snapshot)
      expect(html(await PostureReportsPage())).not.toContain('úplné revize')
    })

    it('names the run a finding was measured in', async () => {
      overview.mockResolvedValue(daily)
      const detail = async (id: string) => html(await PostureFindingPage({ params: Promise.resolve({ id }) }))
      const old = await detail('finding-2')
      expect(old).toContain('Důkaz z poslední úplné revize')
      expect(old).toContain(daily.review.run)
      expect(old).not.toContain(daily.run)
      expect(await detail('finding-1')).toContain(daily.run)
    })

    it.each([['no review', undefined], ['another count', { ...daily.review, carried: 0 }]])(
      'refuses carried findings with %s', async (_case, review) => {
        overview.mockResolvedValue({ ...daily, review })
        expect(html(await PostureReportsPage())).toContain('nepodařilo načíst')
      })
  })

  it('renders the matrix without raw HTML, images or non-https links', async () => {
    artifact.mockResolvedValue(Buffer.from([
      '# Matrix', '<script>alert(1)</script>', '![x](https://tracker.example.invalid/p.png)',
      '[bad](javascript:alert(1))', '[plain](http://plain.example.invalid/)', `[report](${SITE}run)`, '[cis](https://cis.example.invalid/)',
    ].join('\n\n')))
    const out = html(await PostureMatrixPage())
    for (const text of ['<script', '<img', 'javascript:', 'http://plain']) expect(out).not.toContain(text)
    expect(out).toContain('href="/tools/posture-reports"')
    expect(out).toContain('href="https://cis.example.invalid/"')
  })
})

describe('which published overview is read', () => {
  const encode = (document: unknown) => Buffer.from(JSON.stringify(document)).toString('base64')
  const review = { finished: '2026-01-02T00:00:00Z' }
  const sha256 = createHash('sha256').update(JSON.stringify(review)).digest('hex')
  const daily = { finished: '2026-01-03T00:00:00+00:00', review: { sha256 } }
  const load = async () => (await vi.importActual<typeof import('@/lib/discovery')>('@/lib/discovery')).latestPostureOverview

  it('the daily run, or the review alone when there is no daily run', async () => {
    const latest = await load()
    expect(latest({ 'overview.json': encode(review), 'overview-daily.json': encode(daily) })).toEqual(daily)
    expect(latest({ 'overview.json': encode(review) })).toEqual(review)
  })

  it('a review published after the daily run was projected, although it finished before that run', async () => {
    const latest = await load()
    const later = { finished: '2026-01-02T23:00:00Z' }
    expect(latest({ 'overview.json': encode(later), 'overview-daily.json': encode(daily) })).toEqual(later)
  })

  it('never the review in place of a broken daily run', async () => {
    const latest = await load()
    expect(latest({ 'overview.json': encode(review), 'overview-daily.json': encode({}) })).toEqual({})
    expect(() => latest({ 'overview.json': encode(review), 'overview-daily.json': 'bm90IGpzb24=' })).toThrow()
    expect(() => latest({ 'overview.json': 'A'.repeat(240_001) })).toThrow('Invalid posture overview')
    expect(() => latest({})).toThrow('Invalid posture overview')
  })
})

describe('Keycloak client role', () => {
  const token = (claims: object) => `h.${Buffer.from(JSON.stringify(claims)).toString('base64')}.s`
  let grant = 0
  const rolesFor = async (claims: object) => {
    const refreshToken = `refresh-${++grant}` // refreshes are shared per refresh token
    const { authOptions } = await import('@/lib/auth/authOptions')
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({ access_token: token(claims), expires_in: 300, refresh_token: 'r' }) }))
    const out = await authOptions.callbacks!.jwt!({ token: { accessToken: 'old', refreshToken, accessTokenExpires: 0 }, account: null } as never)
    vi.unstubAllGlobals()
    return (out as { roles?: string[] }).roles ?? []
  }

  it('maps only the viewer role of the report client, and only while the feature is on', async () => {
    const viewer = { resource_access: { 'sandbox-posture-reports': { roles: ['viewer'] } } }
    expect(await rolesFor(viewer)).toEqual([ROLES.POSTURE_REPORTS_VIEWER])
    expect(await rolesFor({ resource_access: { 'another-client': { roles: ['viewer'] } } })).toEqual([])
    expect(await rolesFor({ resource_access: { 'sandbox-posture-reports': { roles: ['uploader'] } } })).toEqual([])
    expect(await rolesFor({ resource_access: { 'sandbox-posture-reports': { roles: 'viewer' } } })).toEqual([])
    expect(await rolesFor({ realm_access: { roles: [ROLES.POSTURE_REPORTS_VIEWER] } })).toEqual([])
    vi.stubEnv(FLAG, '')
    expect(await rolesFor(viewer)).toEqual([])
  })
})

it('the sandbox manifest turns the feature on', () => {
  const docs = parseAllDocuments(readFileSync('../openbank-infra/gitops/components/admin-ui/admin-ui.yaml', 'utf8')).map(doc => doc.toJS())
  const deployment = docs.find(doc => doc?.kind === 'Deployment' && doc.metadata.name === 'admin-ui')
  const env = deployment.spec.template.spec.containers[0].env as { name: string; value?: string }[]
  expect(env.find(item => item.name === FLAG)?.value).toMatch(/^https:\/\//)
})
