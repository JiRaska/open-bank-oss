// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { z } from 'zod'

// Mirrors openbank-factoring-service/src/main/resources/openapi.yaml (0.3.0). Money is a decimal
// CZK string on the wire; it is never recalculated here, only shown.
export const RECEIVABLE_STATUSES = [
  'SUBMITTED', 'VERIFIED', 'APPROVED', 'FUNDING_PENDING', 'FUNDED', 'RECOURSE_PENDING', 'RECOURSED', 'SETTLED',
] as const
export const ACCOUNTING_STATUSES = ['PENDING', 'POSTED', 'RECORDED', 'FAILED'] as const
export const ACCOUNTING_KINDS = ['FUNDING', 'COLLECTION', 'CREDIT_NOTE', 'RECOURSE', 'RESERVE_RELEASE'] as const

const money = z.string().regex(/^\d+\.\d{2}$/)

export const receivableSchema = z.object({
  id: z.string(),
  facilityId: z.string(),
  sellerId: z.string(),
  debtorIco: z.string(),
  invoiceNumber: z.string(),
  originalValue: money,
  outstandingValue: money,
  fundedAmount: money,
  collectedAmount: money,
  creditedAmount: money,
  recourseAmount: money,
  dueDate: z.string(),
  status: z.enum(RECEIVABLE_STATUSES),
  verifiedBy: z.string().nullish(),
  approvedBy: z.string().nullish(),
})

export const accountingSchema = z.object({
  id: z.string(),
  kind: z.enum(ACCOUNTING_KINDS),
  receivableId: z.string(),
  amount: money,
  entryDate: z.string(),
  status: z.enum(ACCOUNTING_STATUSES),
  journalId: z.string().nullish(),
  failure: z.string().nullish(),
})
export const accountingListSchema = z.array(accountingSchema)

export const eventListSchema = z.array(z.object({
  id: z.string(), type: z.string(), actor: z.string(), details: z.string(), occurredAt: z.string(),
}))

const page = <T extends z.ZodTypeAny>(item: T) => z.object({ items: z.array(item), hasMore: z.boolean() })

export const receivableRowSchema = z.object({ receivable: receivableSchema, accounting: accountingSchema.nullish() })
export const receivablePageSchema = page(receivableRowSchema)

export const facilitySchema = z.object({
  id: z.string(), sellerId: z.string(), creditLimit: money, used: money, advanceRate: z.number(), feeRate: z.number(),
})
export const facilityPageSchema = page(facilitySchema)

export const debtorSchema = z.object({ debtorIco: z.string(), creditLimit: money, used: money })
export const debtorPageSchema = page(debtorSchema)

export const receiptSchema = z.object({
  id: z.string(), externalId: z.string(), amount: money, allocatedAmount: money, reservedAmount: money, availableAmount: money, receivedAt: z.string(),
})
export const receiptPageSchema = page(receiptSchema)

const counted = z.object({ count: z.number(), amount: money })
export const overviewSchema = z.object({
  businessDate: z.string(),
  stages: z.array(z.object({
    status: z.enum(RECEIVABLE_STATUSES), count: z.number(), originalValue: money, outstandingValue: money, fundedAmount: money,
  })),
  accountingFailed: z.number(),
  accountingInProgress: z.number(),
  overdue: counted,
  unallocatedCash: counted,
})

export const AGING_BUCKETS = ['CURRENT', 'DAYS_1_30', 'DAYS_31_60', 'DAYS_61_90', 'OVER_90'] as const
export const agingSchema = z.array(z.object({ bucket: z.enum(AGING_BUCKETS), count: z.number(), outstanding: money }))

export const availabilitySchema = z.object({
  facilityHeadroom: money, debtorHeadroom: money, eligibleAdvance: money, availableAdvance: money,
})

/** The POST /receipts answer; the list row above carries more. */
export const createdReceiptSchema = z.object({ id: z.string() })
export const allocationSchema = z.object({ id: z.string(), amount: money })

export type ReceivableStatus = (typeof RECEIVABLE_STATUSES)[number]
export type Receivable = z.infer<typeof receivableSchema>
export type ReceivableRow = z.infer<typeof receivableRowSchema>
export type Accounting = z.infer<typeof accountingSchema>
export type FactoringEvent = z.infer<typeof eventListSchema>[number]
export type Overview = z.infer<typeof overviewSchema>
export type Aging = z.infer<typeof agingSchema>
export type Facility = z.infer<typeof facilitySchema>
export type Debtor = z.infer<typeof debtorSchema>
export type Receipt = z.infer<typeof receiptSchema>
export type Availability = z.infer<typeof availabilitySchema>
