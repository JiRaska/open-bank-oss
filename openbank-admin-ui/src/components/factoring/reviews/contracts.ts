// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { z } from 'zod'
import { parseAmount } from '../model'

const limit = z.string().regex(/^\d{1,17}\.\d{2}$/).refine(value => parseAmount(value) === value)
const instant = z.iso.datetime({ offset: true })

export const reviewSchema = z.object({
  id: z.uuid(),
  debtorIco: z.string().regex(/^\d{8}$/),
  proposedLimit: limit,
  used: z.literal('0.00').or(limit),
  baselineLimit: limit.nullable(),
  baselineVersion: z.number().int().nonnegative(),
  proposedAt: instant,
  expiresAt: instant,
  status: z.enum(['PENDING', 'APPROVED', 'REJECTED', 'EXPIRED']),
  canDecide: z.boolean(),
}).refine(row => Date.parse(row.expiresAt) > Date.parse(row.proposedAt))
  .refine(row => (row.baselineLimit === null) === (row.baselineVersion === 0))

export const pendingSchema = z.array(reviewSchema.refine(row => row.status === 'PENDING')).max(100)
  .refine(rows => new Set(rows.map(row => row.id)).size === rows.length)

export type Review = z.infer<typeof reviewSchema>
export type Buyer = { debtorIco: string; creditLimit: string; used: string }
export type Editor = { kind: 'proposal'; buyer?: Buyer } | { kind: 'decision'; review: Review }

export function validReason(reason: string) {
  return reason.trim().length > 0 && reason.length <= 500 && !/\p{Cc}/u.test(reason)
}
