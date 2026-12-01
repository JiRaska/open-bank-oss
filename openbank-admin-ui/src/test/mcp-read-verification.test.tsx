// SPDX-License-Identifier: Apache-2.0
import { render, screen } from '@testing-library/react'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { parse, parseAllDocuments } from 'yaml'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { auth } from '@/auth'
import { McpReadVerification } from '@/components/delegations/McpReadVerification'
import { GET } from '@/app/api/delegations/mcp-channel/verification/route'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

vi.mock('@/auth', () => ({ auth: vi.fn() }))
const session = { user: { accessToken: 'test', roles: ['ROLE_OPERATOR'] } }
const timestamp = 1800000000
const sample = (n: number, metric: Record<string, string> = {}) => ({ metric, value: [timestamp, String(n)] })
const vector = (...result: ReturnType<typeof sample>[]) => Response.json({ status: 'success', data: { resultType: 'vector', result } })
function mockQueries(measure: (query: string) => Response) {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => measure(new URL(url).searchParams.get('query')!)))
}
beforeEach(() => vi.mocked(auth).mockResolvedValue(session as never))
afterEach(() => { vi.unstubAllGlobals(); vi.clearAllMocks() })

it('requires a staff session with delegations:view before any metric query', async () => {
  vi.stubGlobal('fetch', vi.fn())
  vi.mocked(auth).mockResolvedValueOnce(null as never)
  expect((await GET()).status).toBe(401)
  vi.mocked(auth).mockResolvedValueOnce({ user: { accessToken: 'test', roles: [] } } as never)
  expect((await GET()).status).toBe(403)
  expect(fetch).not.toHaveBeenCalled()
})

it('shows a paused job with no success and the readiness of each approved input', async () => {
  mockQueries(q => {
    if (q.includes('spec_suspend')) return vector(sample(1))
    if (q.includes('externalsecret')) return vector(
      sample(0, { name: 'mcp-synthetic-fixture' }), sample(1, { name: 'mcp-synthetic-read-issuer-client-trust' }),
      sample(1, { name: 'unknown-identity', subject: 'sensitive-test-value' }),
    )
    return vector()
  })
  const body = await (await GET()).json()
  expect(body).toEqual({ schedule: 'paused', run: 'no-success-recorded', lastSuccess: null,
    inputs: { identity: 'pending', trust: 'ready', realm: 'unknown' } })
  vi.stubGlobal('fetch', vi.fn(async () => Response.json(body)))
  render(<LanguageProvider initialLanguage="en"><McpReadVerification /></LanguageProvider>)
  expect(await screen.findByText('Paused')).toBeInTheDocument()
  expect(screen.getByText('No verified success')).toBeInTheDocument()
  expect(screen.getByText('Not ready')).toBeInTheDocument()
})

it('shows a failed run after a past success, and retains the time of that success', async () => {
  let failedStart = timestamp + 1
  mockQueries(q => {
    if (q.includes('spec_suspend')) return vector(sample(0))
    if (q.includes('completion_time') || q.includes('kube_job_failed')) {
      expect(q).toContain('label_openbank_tech_mcp_journey="read-revoke"')
      expect(q).toContain('owner_name="mcp-synthetic-runner",owner_is_controller="true"')
    }
    if (q.includes('completion_time')) return vector(sample(timestamp))
    if (q.includes('kube_job_failed')) {
      expect(q).toContain('owner_is_controller="true"')
      return vector(sample(failedStart))
    }
    return vector()
  })
  const lastSuccess = new Date(timestamp * 1000).toISOString()
  expect(await (await GET()).json()).toMatchObject({ schedule: 'enabled', run: 'failed', lastSuccess })
  failedStart = timestamp - 1
  expect(await (await GET()).json()).toMatchObject({ run: 'succeeded', lastSuccess })
})

it('does not present a missing runner or an unavailable query as a test outcome', async () => {
  mockQueries(() => vector())
  expect(await (await GET()).json()).toMatchObject({ schedule: 'unknown', run: 'unknown' })
  mockQueries(q => q.includes('spec_suspend') ? vector(sample(0)) : new Response(null, { status: 503 }))
  expect(await (await GET()).json()).toEqual({ schedule: 'enabled', run: 'unknown', lastSuccess: null,
    inputs: { identity: 'unknown', trust: 'unknown', realm: 'unknown' } })
})

it('describes the actual scheduled read and revoke job', () => {
  const path = resolve(__dirname, '../../../openbank-infra/gitops/components/mcp-synthetic-sandbox/workloads/runner/resources.yaml')
  const job = parseAllDocuments(readFileSync(path, 'utf8')).map(doc => doc.toJS()).find(resource => resource.kind === 'CronJob')
  expect(job.metadata.name).toBe('mcp-synthetic-runner')
  expect(job.metadata.namespace).toBe('mcp-synthetic-sandbox')
  expect(job.spec.concurrencyPolicy).toBe('Forbid')
  expect(job.spec.jobTemplate.metadata.labels['openbank.tech/mcp-journey']).toBe('read-revoke')
  const stackPath = resolve(__dirname, '../../../openbank-infra/gitops/apps/kube-prometheus-stack.yaml')
  const values = parse(readFileSync(stackPath, 'utf8')).spec.source.helm.valuesObject
  expect(values['kube-state-metrics'].metricLabelsAllowlist).toContain('jobs=[openbank.tech/mcp-journey]')
  expect(job.spec.jobTemplate.spec.template.spec.containers[0].args).toEqual(['--read-only', '--verify-revocation'])
})
