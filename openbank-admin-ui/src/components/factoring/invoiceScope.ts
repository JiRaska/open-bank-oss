// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { z } from 'zod'
import { isView, type View } from './model'

export type InvoiceScope = { facilityId: string } | { debtorIco: string }

// A broken company link must never turn into a portfolio-wide request.
export function invoiceScope(params: Pick<URLSearchParams, 'keys' | 'has' | 'get'>): InvoiceScope | 'invalid' | null {
  const keys = [...params.keys()]
  if (new Set(keys).size !== keys.length) return 'invalid'
  const extra = keys.filter(key => !['view', 'search', 'tab'].includes(key))
  if (params.has('view') && !isView(params.get('view'))) return 'invalid'
  if (params.has('tab') && !['invoices', 'payments', 'limits'].includes(params.get('tab') ?? '')) return 'invalid'
  if (!extra.length) return null
  if (extra.length !== 1 || (params.has('tab') && params.get('tab') !== 'invoices')) return 'invalid'
  const value = params.get(extra[0])
  if (!value) return 'invalid'
  if (extra[0] === 'facilityId' && z.string().uuid().safeParse(value).success) return { facilityId: value }
  if (extra[0] === 'debtorIco' && /^[0-9]{8}$/.test(value)) return { debtorIco: value }
  return 'invalid'
}

export function scopedQuery(scope: InvoiceScope, view: View, search: string) {
  const query = new URLSearchParams(scope)
  if (view !== 'all') query.set('view', view)
  if (search) query.set('search', search)
  return `?${query}`
}
