// SPDX-License-Identifier: Apache-2.0

import type { Page } from '@playwright/test'
import { LosslessNumber, parse, stringify } from 'lossless-json'

const SPEC = { id: '10000000-0000-0000-0000-000000000001', code: 'SAV', schemaRef: { id: 'org.openbank.banking.deposit', version: 2 }, createdAt: '2026-10-29T00:00:00Z', revision: 0 }
export const OFFERING = { id: '20000000-0000-0000-0000-000000000001', specificationId: SPEC.id, code: 'SAV_CZ', market: {}, revision: 0 }
export const IR = { irVersion: 1, productCode: 'SAV', currency: 'EUR', hooks: {} }
const REVISION = {
  id: '30000000-0000-0000-0000-000000000001', offeringId: OFFERING.id, number: 1, schemaRef: SPEC.schemaRef, state: 'DRAFT',
  content: { name: { en: 'Savings' }, attributes: {}, prices: [], eligibility: [], relationships: [], documentCodes: [], behaviour: IR },
  makerId: 'maker', contentHash: 'a'.repeat(64), createdAt: '2026-10-29T00:00:00Z', updatedAt: '2026-10-29T00:00:00Z',
  effectiveFrom: null, effectiveTo: null, revision: 3,
}

export const EXACT_AMOUNT = '9007199254740993.0001'

export async function mockStudioCatalog(page: Page, exactDraft?: 'DRAFT' | 'PUBLISHED') {
  const writes: Array<{ method: string; path: string; ifMatch?: string; body: unknown; raw: string | null }> = []
  let current: typeof REVISION = exactDraft ? {
    ...REVISION,
    state: exactDraft,
    content: { ...REVISION.content, behaviour: { ...IR, hooks: { sample: new LosslessNumber(EXACT_AMOUNT) } } },
  } : REVISION
  await page.route('**/api/**', route => {
    const url = new URL(route.request().url())
    if (url.pathname.startsWith('/api/auth/')) return route.continue()
    const method = route.request().method()
    const raw = route.request().postData()
    let payload: Record<string, unknown> | undefined
    try { payload = raw ? JSON.parse(raw) as Record<string, unknown> : undefined } catch { payload = undefined }
    const json = (body: unknown, status = 200) => route.fulfill({ status, contentType: 'application/json', body: stringify(body) })
    if (method !== 'GET') writes.push({ method, path: url.pathname, ifMatch: route.request().headers()['if-match'], body: payload, raw })
    if (url.pathname.endsWith('/api/v2/product-ir/lint')) {
      const ir = (payload as { ir: Record<string, unknown> }).ir
      return json(ir.bogus
        ? { valid: false, problems: [{ path: '/bogus', message: 'unknown key' }] }
        : { valid: true, productCode: 'SAV', irVersion: 1, revisionHash: 'c'.repeat(64), canonicalIr: '{}', problems: [] })
    }
    if (url.pathname.endsWith('/api/v2/product-types')) return json(exactDraft ? [{
      ...SPEC.schemaRef, sha256: 'a'.repeat(64), registeredAt: SPEC.createdAt,
      document: { type: 'object', properties: { note: { type: 'string' } } },
    }] : [])
    if (url.pathname.endsWith('/api/v2/specifications')) return json([SPEC])
    if (url.pathname.endsWith('/api/v2/offerings')) return json([OFFERING])
    if (method === 'GET' && url.pathname.endsWith(`/offerings/${OFFERING.id}/legal-terms`)) {
      return json({ offeringId: OFFERING.id, bound: false, requiredRequirement: null, priceRules: [], jurisdictions: [] })
    }
    if (url.pathname.endsWith(`/offerings/${OFFERING.id}/revisions`)) {
      if (method === 'POST' && exactDraft) {
        return json({ ...current, id: '30000000-0000-0000-0000-000000000002', number: 2, revision: 0, state: 'DRAFT' }, 201)
      }
      return json([current])
    }
    if (method === 'PUT' && url.pathname.endsWith(`/revisions/${REVISION.id}`)) {
      const next = exactDraft ? parse(raw!) as typeof REVISION.content : undefined
      current = {
        ...current,
        revision: current.revision + 1,
        ...(payload && 'effectiveFrom' in payload ? { effectiveFrom: payload.effectiveFrom as null, effectiveTo: payload.effectiveTo as null } : {}),
        content: { ...current.content,
          name: next?.name ?? current.content.name,
          attributes: next?.attributes ?? current.content.attributes,
          behaviour: next?.behaviour ?? (payload as { behaviour: typeof IR }).behaviour,
        },
      }
      return json(current)
    }
    return route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ error: 'temporarily unavailable' }) })
  })
  return writes
}
