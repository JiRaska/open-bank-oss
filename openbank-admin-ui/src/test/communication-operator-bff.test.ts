// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextRequest } from 'next/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { webcrypto } from 'node:crypto'

const auth = vi.fn()
vi.mock('@/auth', () => ({ auth }))
vi.mock('@/lib/discovery', () => ({ inCluster: () => false, discoverServices: vi.fn() }))

const service = 'communication-service'
const base = ['api', 'v2', 'personas']
const submits = [...base, 'style-versions', '00000000-0000-7000-8000-000000000001', 'submit']
const saves = [...base, 'test-persona', 'style-versions']
const binding = 'x-communication-operator'
const issuer = 'https://issuer.example/realms/one'
const tokenFor = (sub: string, iss = issuer) => 'header.' + btoa(JSON.stringify({ iss, sub })) + '.test'
const actorHint = async (sub: string) => {
  const digest = await webcrypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify([issuer, sub])))
  return Buffer.from(digest).toString('hex')
}

const upstream = vi.fn()
beforeEach(() => {
  vi.clearAllMocks()
  vi.stubGlobal('crypto', webcrypto)
  vi.stubGlobal('fetch', upstream.mockImplementation(async () => Response.json({})))
  auth.mockResolvedValue({ user: { accessToken: tokenFor('maker-a') } })
})
afterEach(() => vi.unstubAllGlobals())

async function post(path: string[], headers: Record<string, string>) {
  const { POST } = await import('@/app/api/svc/[service]/[...path]/route')
  const request = new NextRequest('http://localhost/api/svc/treasury-service/api/svc/' + service + '/' + path.join('/'), {
    method: 'POST', headers, body: '{}',
  })
  return POST(request, { params: Promise.resolve({ service, path }) })
}

it.each([{ name: 'save', path: saves }, { name: 'submit', path: submits }])('rejects $name if the cookie switched since render', async ({ path }) => {
  const rendered = { [binding]: await actorHint('maker-a') }
  auth.mockResolvedValue({ user: { accessToken: tokenFor('maker-b') } })
  expect((await post(path, rendered)).status).toBe(401)
  auth.mockResolvedValue({ user: { accessToken: tokenFor('maker-a', 'https://issuer.example/realms/two') } })
  expect((await post(path, rendered)).status).toBe(401)
  expect(upstream).not.toHaveBeenCalled()
})

it('rejects an absent binding, opaque session or alternative bearer without relaying a write', async () => {
  const hint = { [binding]: await actorHint('maker-a') }
  expect((await post(submits, {})).status).toBe(401)
  expect((await post(submits, { ...hint, authorization: 'Bearer fixture' })).status).toBe(401)
  auth.mockResolvedValue({ user: { accessToken: 'opaque' } })
  expect((await post(submits, hint)).status).toBe(401)
  auth.mockResolvedValue({ user: { accessToken: tokenFor('maker-a'), error: 'RefreshAccessTokenError' } })
  expect((await post(submits, hint)).status).toBe(401)
  expect(upstream).not.toHaveBeenCalled()
})

it('relays only the session bearer after a match and keeps the UI hint out of the service contract', async () => {
  const hint = { [binding]: await actorHint('maker-a') }
  expect((await post(submits, hint)).status).toBe(200)
  const headers = new Headers(upstream.mock.calls[0][1].headers)
  expect(headers.get('authorization')).toBe('Bearer ' + tokenFor('maker-a'))
  expect(headers.has(binding)).toBe(false)
})

it('leaves the independently approved publish route outside draft recovery', async () => {
  expect((await post([...submits.slice(0, -1), 'publish'], {})).status).toBe(200)
  expect(upstream).toHaveBeenCalledTimes(1)
})

it.each([
  { name: 'submit matrix parameter', path: [...submits.slice(0, -1), 'submit;x=1'] },
  { name: 'save matrix parameter', path: [...saves.slice(0, -1), 'style-versions;x=1'] },
  { name: 'submit dot segment', path: ['api', 'v2', 'personas', 'x', '..', 'style-versions', '00000000-0000-7000-8000-000000000001', 'submit'] },
  { name: 'submit encoded slash', path: [...submits.slice(0, -1), 'x/../submit'] },
  { name: 'save encoded slash', path: [...saves.slice(0, -1), 'x/../style-versions'] },
  { name: 'submit encoded backslash', path: [...submits.slice(0, -1), 'x\\..\\submit'] },
  { name: 'submit backslash append', path: [...submits.slice(0, -2), '00000000-0000-7000-8000-000000000001\\submit'] },
  { name: 'save encoded backslash', path: [...saves.slice(0, -1), 'x\\..\\style-versions'] },
  { name: 'submit NUL suffix', path: [...submits.slice(0, -1), 'submit\0'] },
  { name: 'save NUL suffix', path: [...saves.slice(0, -1), 'style-versions\0'] },
  { name: 'submit trailing space', path: [...submits.slice(0, -1), 'submit '] },
  { name: 'save trailing space', path: [...saves.slice(0, -1), 'style-versions '] },
  { name: 'submit form feed', path: [...submits.slice(0, -1), 'submit\u000c'] },
  { name: 'save form feed', path: [...saves.slice(0, -1), 'style-versions\u000c'] },
  { name: 'submit vertical tab', path: [...submits.slice(0, -1), 'submit\u000b'] },
  { name: 'submit C0 start', path: [...submits.slice(0, -1), 'submit\u0001'] },
  { name: 'submit C0 end', path: [...submits.slice(0, -1), 'submit\u001f'] },
  { name: 'submit hash suffix', path: [...submits.slice(0, -1), 'submit#'] },
  { name: 'submit hash fragment', path: [...submits.slice(0, -1), 'submit#bypass'] },
  { name: 'submit query suffix', path: [...submits.slice(0, -1), 'submit?'] },
  { name: 'save hash suffix', path: [...saves.slice(0, -1), 'style-versions#'] },
  { name: 'save query suffix', path: [...saves.slice(0, -1), 'style-versions?'] },
  { name: 'save double-encoded style-versions', path: [...saves.slice(0, -1), '%2573tyle-versions'] },
  { name: 'submit double-encoded submit', path: [...submits.slice(0, -1), '%2573ubmit'] },
])('rejects $name without the operator binding', async ({ path }) => {
  expect((await post(path, {})).status).toBe(401)
  expect(upstream).not.toHaveBeenCalled()
})
